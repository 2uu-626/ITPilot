package com.itpilot.multiagent;

import com.itpilot.agent.AgentExecutor;
import com.itpilot.agent.AgentState;
import com.itpilot.agent.TimeoutPolicy;
import com.itpilot.memory.ToolContext;
import com.itpilot.model.ModelTaskRole;
import com.itpilot.multiagent.MultiAgentState.ApprovalInfo;
import com.itpilot.multiagent.MultiAgentState.TicketInfo;
import com.itpilot.ticket.TicketStatus;
import com.itpilot.tool.TicketTools;
import com.itpilot.tool.ToolData;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Specialist agent responsible for querying tickets and proposing ticket creation or status
 * updates through the existing {@link TicketTools} Human-in-the-Loop and idempotency mechanisms.
 */
@Component
public class TicketAgent extends AbstractSpecialistAgent {
    public static final String ID = "ticket_agent";
    private static final String SYSTEM_PROMPT = """
            你是ITPilot企业IT服务台的【工单管理专家】，负责工单查询以及依据故障诊断和知识证据生成/更新工单申请。
            严格规则：
            1. 查询类操作请直接调用 get_ticket 或 list_tickets。
            2. 必须严格区分状态：工单业务字段 status 为 PENDING 时中文名称是“待处理”（statusLabel=待处理），绝不能写成“待确认”；人工审批字段 approvalState 为 PENDING 表示“待确认”，EXECUTED 表示“已执行”。
            3. 创建（create_ticket）或修改（update_ticket）工单只能提交待确认申请，系统会暂停并交由人工确认，绝对禁止在确认前宣称工单已创建或已更新。
            4. 当提供上游诊断结论或知识库依据时，生成 create_ticket 的 description 必须关联：故障现象、已查模拟设备/网络/VPN状态、相关事件编号及知识库参考要点，并按用户要求或严重程度设置优先级（LOW/NORMAL/HIGH）。
            5. 若审批状态已为 EXECUTED 或 CANCELLED，禁止重复提交同一工单写入操作。
            6. 若缺少必要参数且无法推断，才调用 request_user_input。
            """;

    private final ObjectMapper json;

    public TicketAgent(AgentExecutor executor, TimeoutPolicy timeouts, ObjectMapper json) {
        super(executor, timeouts);
        this.json = json;
    }

    @Override
    public AgentDescriptor descriptor() {
        return new AgentDescriptor(
                ID,
                "工单管理专家",
                "IT工单查询、状态管理与人工审批建单专家",
                SYSTEM_PROMPT.strip(),
                "创建工单、查询工单、查询工单列表、更新工单状态，将诊断与知识记录关联到工单并通过人工审批创建或更新工单",
                Set.of("get_ticket", "list_tickets", "create_ticket", "update_ticket", "request_user_input"),
                new AgentLimits(3, 4, true, true));
    }

    @Override
    public AgentOutput execute(MultiAgentState state, String goal, Map<String, Object> parameters,
                               MultiAgentRuntime runtime) throws Exception {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("originalRequest", state.originalRequest());
        payload.put("goal", goal);
        if (parameters != null && !parameters.isEmpty()) payload.put("parameters", parameters);
        if (!state.supplementalInputs().isEmpty()) payload.put("supplementalInputs", state.supplementalInputs());
        if (!runtime.memorySummary().isBlank()) payload.put("conversationMemory", runtime.memorySummary());
        if (!state.deviceInfo().isEmpty()) payload.put("deviceInfo", state.deviceInfo());
        if (state.diagnosis() != null) payload.put("diagnosis", state.diagnosis());
        if (state.ragEvidence() != null && !state.ragEvidence().citations().isEmpty()) {
            payload.put("ragSummary", state.ragEvidence().citations().stream()
                    .limit(3)
                    .map(c -> Map.of("document", c.documentName(), "heading", c.heading() == null ? "" : c.heading(),
                            "excerpt", c.excerpt().substring(0, Math.min(220, c.excerpt().length()))))
                    .toList());
        }
        if (state.approvalStatus() != null) payload.put("approvalStatus", state.approvalStatus());
        if (state.ticketInfo() != null) payload.put("existingTicketInfo", state.ticketInfo());

        List<Message> messages = List.of(
                new SystemMessage(descriptor().systemPrompt()),
                new UserMessage("请根据以下任务目标与关联业务数据执行工单操作：\n"
                        + json.writeValueAsString(ToolData.redact(json.valueToTree(payload)))));

        Set<String> scopedTools = scopedToolsFor(state, goal);
        ReActResult run = runReAct(messages, runtime, scopedTools, ModelTaskRole.TICKET_AGENT);
        var outcome = run.outcome();

        if (outcome.state() == AgentState.WAITING_USER_INPUT) {
            return new AgentOutput(ID, descriptor().name(), AgentState.WAITING_USER_INPUT,
                    "需要用户补充工单信息", "", Map.of(), null, outcome.userQuestion(),
                    outcome.toolCalls(), run.elapsedMs(), outcome.lastToolFailureKind());
        }

        if (outcome.state() == AgentState.WAITING_APPROVAL && outcome.approval() != null) {
            TicketTools.Call approval = outcome.approval();
            var structured = new LinkedHashMap<String, Object>();
            ApprovalInfo approvalInfo = new ApprovalInfo(
                    approval.id().toString(),
                    approval.name(),
                    approval.state(),
                    ToolContext.approvalLabel(approval.state()),
                    null,
                    null);
            TicketInfo ticketInfo = draftTicketInfo(approval, state);
            structured.put("approvalStatus", approvalInfo);
            if (ticketInfo != null) structured.put("ticketInfo", ticketInfo);
            String summary = "已提交" + ("create_ticket".equals(approval.name()) ? "创建工单" : "更新工单")
                    + "申请，等待人工确认";
            return new AgentOutput(ID, descriptor().name(), AgentState.WAITING_APPROVAL,
                    summary, "", Map.copyOf(structured),
                    approval, null, outcome.toolCalls(), run.elapsedMs(), outcome.lastToolFailureKind());
        }

        var structured = new LinkedHashMap<String, Object>();
        TicketInfo queried = extractQueriedTicket(outcome.toolCalls());
        if (queried != null) structured.put("ticketInfo", queried);

        String summary = queried != null
                ? "已查询工单 %s（状态：%s / %s）".formatted(queried.ticketNumber(), queried.statusLabel(), queried.status())
                : (outcome.toolCalls().stream().anyMatch(c -> "list_tickets".equals(c.name()) && "EXECUTED".equals(c.state()))
                        ? "已查询工单列表"
                        : "工单任务处理完成");

        return new AgentOutput(
                ID,
                descriptor().name(),
                outcome.state(),
                summary,
                run.answerText(),
                Map.copyOf(structured),
                null,
                null,
                outcome.toolCalls(),
                run.elapsedMs(),
                outcome.lastToolFailureKind());
    }

    static Set<String> scopedToolsFor(MultiAgentState state, String goal) {
        String combined = (state.originalRequest() == null ? "" : state.originalRequest())
                + (goal == null || goal.isBlank() ? "" : " " + goal);
        TaskRequirements req = TaskRequirements.analyze(combined, state.supplementalInputs());
        if (req.requiresTicketRead() && !req.requiresTicketWrite() && state.diagnosis() == null) {
            return Set.of("get_ticket", "list_tickets");
        }
        return Set.of("get_ticket", "list_tickets", "create_ticket", "update_ticket", "request_user_input");
    }

    private static TicketInfo draftTicketInfo(TicketTools.Call approval, MultiAgentState state) {
        JsonNode args = approval.arguments();
        String diagSummary = state.diagnosis() != null ? state.diagnosis().summary() : null;
        if ("create_ticket".equals(approval.name()) && args != null) {
            return new TicketInfo(
                    null,
                    null,
                    args.path("title").asText(""),
                    args.path("description").asText(""),
                    args.path("priority").asText("NORMAL"),
                    "PENDING_APPROVAL",
                    "待人工确认",
                    diagSummary,
                    "PROPOSED_CREATE");
        }
        if ("update_ticket".equals(approval.name()) && args != null) {
            long id = args.path("ticketId").asLong(0);
            String nextStatus = args.path("status").asText("");
            return new TicketInfo(
                    id > 0 ? id : null,
                    id > 0 ? "IT-%05d".formatted(id) : null,
                    null,
                    null,
                    null,
                    nextStatus,
                    "待人工确认更新",
                    diagSummary,
                    "PROPOSED_UPDATE");
        }
        return null;
    }

    private static TicketInfo extractQueriedTicket(List<TicketTools.Call> calls) {
        for (int i = calls.size() - 1; i >= 0; i--) {
            TicketTools.Call call = calls.get(i);
            if (!"EXECUTED".equals(call.state()) || call.result() == null) continue;
            if ("get_ticket".equals(call.name())) {
                JsonNode ticket = call.result().path("ticket");
                if (ticket.isObject() && ticket.hasNonNull("id")) {
                    long id = ticket.path("id").asLong();
                    String status = ticket.path("status").asText("PENDING");
                    String statusLabel = status;
                    try { statusLabel = TicketStatus.valueOf(status).displayName(); }
                    catch (IllegalArgumentException ignored) {}
                    return new TicketInfo(
                            id,
                            "IT-%05d".formatted(id),
                            ticket.path("title").asText(""),
                            ticket.path("description").asText(""),
                            ticket.path("priority").asText(""),
                            status,
                            statusLabel,
                            null,
                            "QUERIED");
                }
            }
        }
        return null;
    }
}
