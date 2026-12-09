package com.itpilot.agent;

import com.itpilot.memory.ConversationMemory;
import com.itpilot.memory.ConversationMemory.Tokens;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.memory.ToolContext;
import com.itpilot.multiagent.ExecutionMode;
import com.itpilot.multiagent.TaskRouter;
import com.itpilot.ticket.TicketStatus;
import com.itpilot.tool.TicketTools;
import com.itpilot.tool.ToolData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class AgentStore {
    public record Run(UUID id, long conversationId, long messageId, UUID requestId, AgentState state,
                      UUID approvalId, String approvalState, int rounds, int calls, long elapsedMs,
                      String executionMode, String currentAgent, int dispatches, String failureKind,
                      JsonNode stateSnapshot, String traceId, String requestedMode, String routeReason,
                      Long routeElapsedMs, String usedModelId, String usedModelName, String usedProvider,
                      Long firstTokenMs, int retryCount, int circuitBreaks, int fallbackCount) {
        public Run(UUID id, long conversationId, long messageId, UUID requestId, AgentState state,
                   UUID approvalId, String approvalState, int rounds, int calls, long elapsedMs) {
            this(id, conversationId, messageId, requestId, state, approvalId, approvalState,
                    rounds, calls, elapsedMs, "SINGLE_AGENT", null, 0, null, null,
                    null, null, null, null, null, null, null, null, 0, 0, 0);
        }

        public Run(UUID id, long conversationId, long messageId, UUID requestId, AgentState state,
                   UUID approvalId, String approvalState, int rounds, int calls, long elapsedMs,
                   String executionMode, String currentAgent, int dispatches, String failureKind,
                   JsonNode stateSnapshot) {
            this(id, conversationId, messageId, requestId, state, approvalId, approvalState,
                    rounds, calls, elapsedMs, executionMode, currentAgent, dispatches, failureKind, stateSnapshot,
                    null, null, null, null, null, null, null, null, 0, 0, 0);
        }
    }

    public record Launch(Turn turn, Run run, TicketTools.Call approved) {}

    public record Step(long id, UUID agentId, String kind, String state, Integer round, String name,
                       UUID toolCallId, Integer attempt, Long elapsedMs, String summary, OffsetDateTime createdAt,
                       String agentName, String targetAgent, JsonNode detail) {
        public Step(long id, UUID agentId, String kind, String state, Integer round, String name,
                    UUID toolCallId, Integer attempt, Long elapsedMs, String summary, OffsetDateTime createdAt) {
            this(id, agentId, kind, state, round, name, toolCallId, attempt, elapsedMs, summary, createdAt,
                    null, null, null);
        }
    }

    public record Trace(Run run, List<Step> steps) {}

    private static final String RUNS = """
            SELECT a.*, t.state AS approval_state,
              a.elapsed_ms + CASE WHEN a.state='RUNNING' THEN
                greatest(0, extract(epoch FROM clock_timestamp()-a.segment_started_at)*1000)::bigint
                ELSE 0 END AS displayed_elapsed_ms
            FROM ai_agent_run a LEFT JOIN ai_tool_call t ON t.id=a.approval_id
            """;
    private static final String OPEN = "a.state IN ('RUNNING','WAITING_USER_INPUT','WAITING_APPROVAL')";
    private final JdbcTemplate jdbc;
    private final ConversationMemory memory;
    private final TicketTools tickets;
    private final ObjectMapper json;

    public AgentStore(JdbcTemplate jdbc, ConversationMemory memory, TicketTools tickets) {
        this(jdbc, memory, tickets, JsonMapper.builder().build());
    }

    @Autowired
    public AgentStore(JdbcTemplate jdbc, ConversationMemory memory, TicketTools tickets, ObjectMapper json) {
        this.jdbc = jdbc;
        this.memory = memory;
        this.tickets = tickets;
        this.json = json;
    }

    public Optional<ExecutionMode> activeWaitingMode(long conversationId) {
        return jdbc.query("""
                SELECT execution_mode FROM ai_agent_run
                WHERE conversation_id=? AND state IN ('RUNNING', 'WAITING_USER_INPUT', 'WAITING_APPROVAL')
                ORDER BY updated_at DESC LIMIT 1
                """, (rs, i) -> rs.getString(1), conversationId).stream().findFirst().map(raw -> {
            try { return ExecutionMode.valueOf(raw); }
            catch (IllegalArgumentException ignored) { return null; }
        });
    }

    @Transactional
    public Launch begin(long conversationId, UUID requestId, String question) {
        return begin(conversationId, requestId, question, "SINGLE_AGENT");
    }

    @Transactional
    public Launch begin(long conversationId, UUID requestId, String question, String executionMode) {
        return begin(conversationId, requestId, question, requestId.toString(), executionMode, executionMode, null, 0L);
    }

    @Transactional
    public Launch begin(long conversationId, UUID requestId, String question, String traceId,
                        String requestedMode, String executionMode, String routeReason, long routeElapsedMs) {
        memory.lock(conversationId);
        expireInterrupted(conversationId);
        Run existing = jdbc.query(RUNS + " WHERE a.conversation_id=? AND " + OPEN,
                this::row, conversationId).stream().findFirst().orElse(null);
        if (existing != null && existing.state() != AgentState.WAITING_USER_INPUT) {
            throw conflict("请先结束当前任务或处理待确认的操作");
        }
        Turn turn = memory.begin(conversationId, requestId, question);
        if (existing != null) return continueRun(existing, turn, null, "收到补充信息");
        String mode = executionMode == null || executionMode.isBlank() ? "SINGLE_AGENT" : executionMode;
        String reqMode = requestedMode == null || requestedMode.isBlank() ? mode : requestedMode;
        jdbc.update("""
                INSERT INTO ai_agent_run(id,conversation_id,message_id,request_id,state,execution_mode,
                    trace_id,requested_mode,route_reason,route_elapsed_ms)
                VALUES (?,?,?,?,'RUNNING',?,?,?,?,?)
                """, requestId, conversationId, turn.assistantId(), requestId, mode,
                traceId, reqMode, safeSummary(routeReason), routeElapsedMs);
        Run run = get(requestId);
        stateEvent(run, "开始执行任务");
        return new Launch(turn, run, null);
    }

    @Transactional
    public Launch resume(long conversationId, UUID agentId, UUID requestId) {
        memory.lock(conversationId);
        Run current = require(conversationId, agentId);
        if (current.state() != AgentState.WAITING_APPROVAL || !"EXECUTED".equals(current.approvalState())) {
            throw conflict("此任务当前没有可继续执行的已审批操作");
        }
        TicketTools.Call approved = tickets.forConversation(conversationId).stream()
                .filter(call -> call.id().equals(current.approvalId())).findFirst().orElseThrow();
        return continueRun(current, memory.resume(conversationId, requestId), approved, "人工审批通过，继续执行");
    }

    private Launch continueRun(Run current, Turn turn, TicketTools.Call approved, String summary) {
        jdbc.update("""
                UPDATE ai_agent_run SET message_id=?,request_id=?,state='RUNNING',approval_id=NULL,
                    failure_kind=NULL,segment_started_at=clock_timestamp(),updated_at=clock_timestamp() WHERE id=?
                """, turn.assistantId(), turn.requestId(), current.id());
        Run resumed = get(current.id());
        stateEvent(resumed, summary);
        return new Launch(turn, resumed, approved);
    }

    @Transactional
    public void progress(Run run, int round, int calls) {
        int changed = jdbc.update("""
                UPDATE ai_agent_run SET rounds=?,calls=?,updated_at=clock_timestamp()
                WHERE id=? AND request_id=? AND state='RUNNING'
                """, round, calls, run.id(), run.requestId());
        if (changed != 1) throw conflict("任务已停止");
    }

    @Transactional
    public void updateMultiAgentProgress(Run run, String currentAgent, int dispatches, int rounds, int calls,
                                         Object stateSnapshot) {
        String snapJson = stateSnapshot == null ? null : toJson(stateSnapshot);
        int changed = jdbc.update("""
                UPDATE ai_agent_run
                SET current_agent=?, dispatches=?, rounds=?, calls=?,
                    state_snapshot=COALESCE(?::jsonb, state_snapshot), updated_at=clock_timestamp()
                WHERE id=? AND request_id=? AND state='RUNNING'
                """, currentAgent, dispatches, rounds, calls, snapJson, run.id(), run.requestId());
        if (changed != 1) throw conflict("任务已停止");
    }

    public boolean repeated(UUID agentId, String fingerprint) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM ai_agent_event WHERE agent_id=? AND fingerprint=?
                  AND state IN ('EXECUTED','PENDING','FAILED'))
                """, Boolean.class, agentId, fingerprint));
    }

    public void step(Run run, int round, String name, UUID callId, String state, int attempt, long elapsedMs,
                     String summary, String fingerprint) {
        step(run, round, null, name, callId, state, attempt, elapsedMs, summary, fingerprint, null);
    }

    public void step(Run run, int round, String agentName, String name, UUID callId, String state, int attempt,
                     long elapsedMs, String summary, String fingerprint, Object detail) {
        jdbc.update("""
                INSERT INTO ai_agent_event(agent_id,message_id,kind,state,round,name,tool_call_id,attempt,elapsed_ms,summary,fingerprint,agent_name,detail)
                VALUES (?,?,'TOOL',?,?,?,?,?,?,?,?,?,?::jsonb)
                """, run.id(), run.messageId(), state, round, name, callId, attempt, elapsedMs,
                safeSummary(summary), fingerprint, agentName, detail == null ? null : toJson(detail));
    }

    public void supervisorEvent(Run run, int dispatch, String targetAgent, String state, long elapsedMs,
                                String summary, Object detail) {
        jdbc.update("""
                INSERT INTO ai_agent_event(agent_id,message_id,kind,state,round,name,elapsed_ms,summary,agent_name,target_agent,detail)
                VALUES (?,?,'SUPERVISOR',?,?,'supervisor',?,?,?,?,?::jsonb)
                """, run.id(), run.messageId(), state, dispatch, elapsedMs,
                safeSummary(summary), "supervisor", targetAgent, detail == null ? null : toJson(detail));
    }

    public void agentEvent(Run run, String agentName, String state, long elapsedMs, String summary, Object detail) {
        jdbc.update("""
                INSERT INTO ai_agent_event(agent_id,message_id,kind,state,name,elapsed_ms,summary,agent_name,detail)
                VALUES (?,?,'AGENT',?,?,?,?,?,?::jsonb)
                """, run.id(), run.messageId(), state, agentName, elapsedMs,
                safeSummary(summary), agentName, detail == null ? null : toJson(detail));
    }

    public void handoffEvent(Run run, String fromAgent, String toAgent, String summary, Object detail) {
        jdbc.update("""
                INSERT INTO ai_agent_event(agent_id,message_id,kind,state,name,summary,agent_name,target_agent,detail)
                VALUES (?,?,'HANDOFF','TRANSFERRED',?,?,?,?,?::jsonb)
                """, run.id(), run.messageId(), toAgent, safeSummary(summary), fromAgent, toAgent,
                detail == null ? null : toJson(detail));
    }

    public void routerEvent(Run run, TaskRouter.RouteDecision decision) {
        if (run == null || decision == null) return;
        jdbc.update("""
                INSERT INTO ai_agent_event(agent_id,message_id,kind,state,name,elapsed_ms,summary,agent_name,target_agent,detail)
                VALUES (?,?,'ROUTER','ROUTED','task_router',?,?,?,?,?::jsonb)
                """, run.id(), run.messageId(), decision.elapsedMs(),
                safeSummary("[" + decision.routeSource() + "] " + decision.requestedMode().name()
                        + " -> " + decision.resolvedMode().name() + "：" + decision.reason()),
                "task_router", decision.resolvedMode().name(),
                toJson(decision));
    }

    public void modelEvent(Run run, String state, long elapsedMs, String summary, Object detail) {
        if (run == null) return;
        jdbc.update("""
                INSERT INTO ai_agent_event(agent_id,message_id,kind,state,name,elapsed_ms,summary,agent_name,detail)
                VALUES (?,?,'MODEL',?,'model_router',?,?,?,?::jsonb)
                """, run.id(), run.messageId(), state, elapsedMs, safeSummary(summary),
                "model_router", detail == null ? null : toJson(detail));
    }

    @Transactional
    public void updateObservability(Run run, String modelId, String modelName, String provider,
                                    Long firstTokenMs, int retryCount, int circuitBreaks, int fallbackCount) {
        if (run == null) return;
        jdbc.update("""
                UPDATE ai_agent_run SET
                    used_model_id=COALESCE(?, used_model_id),
                    used_model_name=COALESCE(?, used_model_name),
                    used_provider=COALESCE(?, used_provider),
                    first_token_ms=COALESCE(first_token_ms, ?),
                    retry_count=?,
                    circuit_breaks=?,
                    fallback_count=?,
                    updated_at=clock_timestamp()
                WHERE id=?
                """, modelId, modelName, provider, firstTokenMs, retryCount, circuitBreaks, fallbackCount, run.id());
    }

    @Transactional
    public void finishTurn(Launch launch, String messageState, String answer, Tokens usage, AgentExecutor.Result result) {
        finishTurn(launch, messageState, answer, usage, result.state(),
                result.approval() == null ? null : result.approval().id(), result.summary(), null, null);
    }

    @Transactional
    public void finishTurn(Launch launch, String messageState, String answer, Tokens usage,
                           AgentState state, UUID approvalId, String summary,
                           FailureKind failureKind, Object stateSnapshot) {
        memory.finish(launch.turn(), messageState, answer, usage);
        finish(launch.run(), state, approvalId, summary, failureKind, stateSnapshot);
    }

    private void finish(Run run, AgentState state, UUID approvalId, String summary,
                        FailureKind failureKind, Object stateSnapshot) {
        memory.lock(run.conversationId());
        String snapJson = stateSnapshot == null ? null : toJson(stateSnapshot);
        String failureName = failureKind == null ? null : failureKind.name();
        boolean terminal = state == AgentState.COMPLETED || state == AgentState.FAILED || state == AgentState.CANCELLED;
        int changed = jdbc.update("""
                UPDATE ai_agent_run SET state=?,approval_id=?,failure_kind=?,
                  current_agent=CASE WHEN ? THEN NULL ELSE current_agent END,
                  state_snapshot=COALESCE(?::jsonb, state_snapshot),
                  updated_at=clock_timestamp(),
                  elapsed_ms=elapsed_ms+greatest(0,extract(epoch FROM clock_timestamp()-segment_started_at)*1000)::bigint
                WHERE id=? AND request_id=? AND state='RUNNING'
                """, state.name(), approvalId, failureName, terminal, snapJson, run.id(), run.requestId());
        if (changed == 1) stateEvent(get(run.id()), safeSummary(summary));
    }

    public TicketTools.Call decide(long conversationId, UUID approvalId, boolean approve) {
        return tickets.decide(conversationId, approvalId, approve, call -> {
            Run run = forMessage(call.messageId());
            if (run != null && (run.state() != AgentState.WAITING_APPROVAL || !call.id().equals(run.approvalId()))) {
                throw conflict("该审批已失效");
            }
        }, call -> {
            Run run = forMessage(call.messageId());
            if (run == null) return;
            updateSnapshotOnDecision(run, call);
            switch (call.state()) {
                case "CANCELLED" -> endWait(run, AgentState.CANCELLED, "用户拒绝了审批", FailureKind.CANCELLED);
                case "FAILED" -> endWait(run, AgentState.FAILED, "审批执行失败", FailureKind.UNKNOWN);
                default -> stateEvent(run, "审批已执行，等待继续任务");
            }
        });
    }

    @Transactional
    public void cancelWaiting(long conversationId, UUID requestId) {
        memory.lock(conversationId);
        Run run = jdbc.query(RUNS + """
                 WHERE a.conversation_id=? AND a.request_id=? AND a.state IN ('WAITING_USER_INPUT','WAITING_APPROVAL')
                """, this::row, conversationId, requestId).stream().findFirst().orElse(null);
        if (run == null) return;
        if ("PENDING".equals(run.approvalState())) tickets.decide(conversationId, run.approvalId(), false);
        Run latest = get(run.id());
        if (latest.stateSnapshot() instanceof ObjectNode snap) {
            snap.put("runState", AgentState.CANCELLED.name());
            snap.put("failureKind", FailureKind.CANCELLED.name());
            snap.put("failureMessage", "用户取消了任务");
            jdbc.update("UPDATE ai_agent_run SET state_snapshot=?::jsonb WHERE id=?", json.writeValueAsString(snap), latest.id());
        }
        endWait(latest, AgentState.CANCELLED, "用户取消了任务", FailureKind.CANCELLED);
    }

    @Transactional
    public List<Trace> forConversation(long conversationId) {
        memory.get(conversationId);
        expireInterrupted(conversationId);
        var runs = jdbc.query(RUNS + " WHERE a.conversation_id=? ORDER BY a.message_id", this::row, conversationId);
        var events = jdbc.query("""
                SELECT e.* FROM ai_agent_event e JOIN ai_agent_run a ON a.id=e.agent_id
                WHERE a.conversation_id=? ORDER BY e.id
                """, this::event, conversationId).stream().collect(Collectors.groupingBy(Step::agentId));
        return runs.stream().map(run -> new Trace(run, events.getOrDefault(run.id(), List.of()))).toList();
    }

    public Trace trace(UUID id) {
        return new Trace(get(id), jdbc.query("SELECT * FROM ai_agent_event WHERE agent_id=? ORDER BY id", this::event, id));
    }

    public List<TicketTools.Call> observations(Launch launch) {
        var savedIds = jdbc.query("""
                SELECT e.tool_call_id FROM ai_agent_event e JOIN ai_tool_call t ON t.id=e.tool_call_id
                WHERE e.agent_id=? AND t.state='EXECUTED' ORDER BY e.id
                """, (rs, row) -> rs.getObject(1, UUID.class), launch.run().id());
        if (savedIds.isEmpty()) return List.of();
        var calls = tickets.forConversation(launch.turn().conversationId()).stream()
                .collect(Collectors.toMap(TicketTools.Call::id, call -> call));
        return savedIds.stream().distinct()
                .filter(id -> launch.approved() == null || !id.equals(launch.approved().id()))
                .map(calls::get).toList();
    }

    private void expireInterrupted(long conversationId) {
        List<UUID> interrupted = jdbc.query("""
                UPDATE ai_agent_run SET state='FAILED',current_agent=NULL,updated_at=clock_timestamp(),
                    elapsed_ms=elapsed_ms+greatest(0,extract(epoch FROM updated_at-segment_started_at)*1000)::bigint
                WHERE conversation_id=? AND state='RUNNING' AND updated_at<clock_timestamp()-interval '3 minutes'
                RETURNING id
                """, (rs, row) -> rs.getObject(1, UUID.class), conversationId);
        interrupted.forEach(id -> stateEvent(get(id), "任务执行中断"));
    }

    private void endWait(Run run, AgentState state, String summary, FailureKind failureKind) {
        jdbc.update("UPDATE ai_agent_run SET state=?,failure_kind=?,current_agent=NULL,updated_at=clock_timestamp() WHERE id=?",
                state.name(), failureKind == null ? null : failureKind.name(), run.id());
        stateEvent(get(run.id()), summary);
    }

    private void updateSnapshotOnDecision(Run run, TicketTools.Call call) {
        if (!(run.stateSnapshot() instanceof ObjectNode original)) return;
        ObjectNode snap = original.deepCopy();
        ObjectNode approval = snap.path("approvalStatus").isObject()
                ? (ObjectNode) snap.get("approvalStatus")
                : snap.putObject("approvalStatus");
        approval.put("approvalId", call.id().toString());
        approval.put("toolName", call.name());
        approval.put("state", call.state());
        approval.put("label", ToolContext.approvalLabel(call.state()));
        if ("EXECUTED".equals(call.state()) && call.result() != null && call.result().path("id").asLong(0) > 0) {
            long ticketId = call.result().path("id").asLong();
            String ticketNumber = "IT-%05d".formatted(ticketId);
            String status = call.result().path("status").asText("PENDING");
            String statusLabel = status;
            try { statusLabel = TicketStatus.valueOf(status).displayName(); }
            catch (IllegalArgumentException ignored) {}
            approval.put("ticketId", ticketId);
            approval.put("ticketNumber", ticketNumber);
            ObjectNode ticket = snap.path("ticketInfo").isObject()
                    ? (ObjectNode) snap.get("ticketInfo")
                    : snap.putObject("ticketInfo");
            ticket.put("ticketId", ticketId);
            ticket.put("ticketNumber", ticketNumber);
            if (call.result().hasNonNull("title")) ticket.put("title", call.result().path("title").asText());
            if (call.result().hasNonNull("description")) ticket.put("description", call.result().path("description").asText());
            if (call.result().hasNonNull("priority")) ticket.put("priority", call.result().path("priority").asText());
            ticket.put("status", status);
            ticket.put("statusLabel", statusLabel);
            ticket.put("action", "create_ticket".equals(call.name()) ? "CREATED" : "UPDATED");
        } else if ("CANCELLED".equals(call.state())) {
            snap.put("runState", AgentState.CANCELLED.name());
            snap.put("failureKind", FailureKind.CANCELLED.name());
            snap.put("failureMessage", "用户拒绝了审批");
        } else if ("FAILED".equals(call.state())) {
            snap.put("runState", AgentState.FAILED.name());
            snap.put("failureKind", FailureKind.UNKNOWN.name());
            snap.put("failureMessage", call.result() != null ? call.result().path("message").asText("审批执行失败") : "审批执行失败");
        }
        jdbc.update("UPDATE ai_agent_run SET state_snapshot=?::jsonb WHERE id=?", json.writeValueAsString(snap), run.id());
    }

    private Run forMessage(long messageId) {
        return jdbc.query(RUNS + """
                 WHERE a.message_id=? OR EXISTS (SELECT 1 FROM ai_agent_event e WHERE e.agent_id=a.id AND e.message_id=?)
                """, this::row, messageId, messageId).stream().findFirst().orElse(null);
    }

    private Run require(long conversationId, UUID id) {
        return jdbc.query(RUNS + " WHERE a.id=? AND a.conversation_id=?", this::row, id, conversationId).stream()
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在"));
    }

    private Run get(UUID id) {
        return jdbc.queryForObject(RUNS + " WHERE a.id=?", this::row, id);
    }

    private void stateEvent(Run run, String summary) {
        jdbc.update("""
                INSERT INTO ai_agent_event(agent_id,message_id,kind,state,elapsed_ms,summary)
                VALUES (?,?,'STATE',?,?,?)
                """, run.id(), run.messageId(), run.state().name(), run.elapsedMs(), safeSummary(summary));
    }

    private String toJson(Object value) {
        return json.writeValueAsString(ToolData.redact(json.valueToTree(value)));
    }

    private static String safeSummary(String summary) {
        if (summary == null) return null;
        String clean = ToolData.redact(summary);
        return clean.length() > 950 ? clean.substring(0, 950) : clean;
    }

    private Run row(ResultSet rs, int ignored) throws SQLException {
        String snap = rs.getString("state_snapshot");
        return new Run(rs.getObject("id", UUID.class), rs.getLong("conversation_id"), rs.getLong("message_id"),
                rs.getObject("request_id", UUID.class), AgentState.valueOf(rs.getString("state")),
                rs.getObject("approval_id", UUID.class), rs.getString("approval_state"), rs.getInt("rounds"),
                rs.getInt("calls"), rs.getLong("displayed_elapsed_ms"),
                rs.getString("execution_mode"), rs.getString("current_agent"), rs.getInt("dispatches"),
                rs.getString("failure_kind"), snap == null ? null : json.readTree(snap),
                rs.getString("trace_id"), rs.getString("requested_mode"), rs.getString("route_reason"),
                rs.getObject("route_elapsed_ms", Long.class), rs.getString("used_model_id"),
                rs.getString("used_model_name"), rs.getString("used_provider"),
                rs.getObject("first_token_ms", Long.class), rs.getInt("retry_count"),
                rs.getInt("circuit_breaks"), rs.getInt("fallback_count"));
    }

    private Step event(ResultSet rs, int ignored) throws SQLException {
        String detail = rs.getString("detail");
        return new Step(rs.getLong("id"), rs.getObject("agent_id", UUID.class), rs.getString("kind"),
                rs.getString("state"), rs.getObject("round", Integer.class), rs.getString("name"),
                rs.getObject("tool_call_id", UUID.class), rs.getObject("attempt", Integer.class),
                rs.getObject("elapsed_ms", Long.class), rs.getString("summary"), rs.getObject("created_at", OffsetDateTime.class),
                rs.getString("agent_name"), rs.getString("target_agent"),
                detail == null ? null : json.readTree(detail));
    }

    private static ResponseStatusException conflict(String text) {
        return new ResponseStatusException(HttpStatus.CONFLICT, text);
    }
}
