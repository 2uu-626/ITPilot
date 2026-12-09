package com.itpilot.tool;

import com.itpilot.memory.ConversationMemory;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.ticket.TicketPriority;
import com.itpilot.ticket.TicketRequests;
import com.itpilot.ticket.TicketStatus;
import com.itpilot.ticket.service.TicketService;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class TicketTools {
    public record ReadInput(@Positive long ticketId) {}
    public record ListInput(@Min(1) @Max(20) Integer limit) {}
    public record UpdateInput(@Positive long ticketId, @NotNull TicketStatus status) {}
    public record Decision(@NotNull Boolean approve) {}
    public record Call(UUID id, long messageId, String name, JsonNode arguments, String state,
                       JsonNode result, OffsetDateTime createdAt, OffsetDateTime decidedAt) {}

    private static final Logger log = LoggerFactory.getLogger(TicketTools.class);
    private final TicketService tickets;
    private final ConversationMemory memory;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper json;
    private final Validator validator;

    public TicketTools(TicketService tickets, ConversationMemory memory, JdbcTemplate jdbc,
                       org.springframework.transaction.PlatformTransactionManager manager,
                       ObjectMapper json, Validator validator) {
        this.tickets = tickets;
        this.memory = memory;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.json = json;
        this.validator = validator;
    }

    public List<ToolCallback> callbacks(Turn turn) {
        return List.of(
                FunctionToolCallback.builder("create_ticket", (TicketRequests.Create input) -> {
                    validate(input);
                    if (input.title().indexOf('\0') >= 0 || input.description().indexOf('\0') >= 0) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工单字段包含无效字符");
                    }
                    var args = new TicketRequests.Create(input.title().strip(), input.description().strip(), input.priority());
                    return store(turn, "create_ticket", args, "PENDING", null);
                }).description("Propose a new IT ticket for the user to confirm. Requires a title, description and priority LOW, NORMAL, or HIGH.")
                        .inputType(TicketRequests.Create.class).build(),
                FunctionToolCallback.builder("get_ticket", (ReadInput input) -> {
                    validate(input);
                    return store(turn, "get_ticket", input, "EXECUTED", tickets.get(input.ticketId()));
                }).description("Read an IT ticket by its numeric ID, e.g. 12 for IT-00012.")
                        .inputType(ReadInput.class).build(),
                FunctionToolCallback.builder("list_tickets", (ListInput input) -> {
                    validate(input);
                    int limit = input.limit() == null ? 8 : input.limit();
                    var result = tickets.list().stream().limit(limit).map(ticket ->
                            Map.of("id", ticket.id, "title", ticket.title, "status", ticket.status, "priority", ticket.priority)).toList();
                    return store(turn, "list_tickets", new ListInput(limit), "EXECUTED", result);
                }).description("List the latest IT tickets. The limit is between 1 and 20.")
                        .inputType(ListInput.class).build(),
                FunctionToolCallback.builder("update_ticket", (UpdateInput input) -> {
                    validate(input);
                    tickets.get(input.ticketId());
                    return store(turn, "update_ticket", input, "PENDING", null);
                }).description("Propose updating an existing IT ticket status for the user to confirm. Use a numeric ticket ID.")
                        .inputType(UpdateInput.class).build());
    }

    public Call failed(Turn turn, String tool, String reason) {
        return failed(turn, tool, reason, null);
    }

    public Call failed(Turn turn, String tool, String reason, String failureKind) {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("message", reason);
        if (failureKind != null && !failureKind.isBlank()) payload.put("failureKind", failureKind);
        return store(turn, tool.matches("[a-zA-Z0-9_-]{1,32}") ? tool : "unknown",
                Map.of(), "FAILED", payload);
    }

    public Call recordRead(Turn turn, String name, Object arguments, Object result) {
        return store(turn, name, arguments, "EXECUTED", result);
    }

    public List<Call> forConversation(long conversationId) {
        memory.get(conversationId);
        return jdbc.query("""
                SELECT t.* FROM ai_tool_call t JOIN conversation_message m ON m.id=t.message_id
                WHERE m.conversation_id=? AND (t.state<>'PENDING'
                    OR NOT EXISTS (SELECT 1 FROM ai_agent_event e WHERE e.message_id=t.message_id)
                    OR EXISTS (SELECT 1 FROM ai_agent_run a WHERE a.approval_id=t.id AND a.state='WAITING_APPROVAL'))
                ORDER BY t.created_at,t.id
                """, this::call, conversationId);
    }

    public List<Map<String, Object>> recentDecisions(long conversationId) {
        return jdbc.query("""
                SELECT t.tool_name,t.state,t.result->>'id' AS ticket_id
                FROM ai_tool_call t JOIN conversation_message m ON m.id=t.message_id
                WHERE m.conversation_id=? AND t.tool_name IN ('create_ticket','update_ticket')
                ORDER BY t.created_at DESC,t.id LIMIT 12
                """, (rs, row) -> Map.of("tool", rs.getString("tool_name"), "state", rs.getString("state"),
                "ticketId", rs.getString("ticket_id") == null ? "" : rs.getString("ticket_id")), conversationId);
    }

    public Call decide(long conversationId, UUID approvalId, boolean approve) {
        return decide(conversationId, approvalId, approve, call -> {}, call -> {});
    }

    public Call decide(long conversationId, UUID approvalId, boolean approve,
                       Consumer<Call> beforeDecision, Consumer<Call> afterDecision) {
        try {
            return transaction.execute(status -> {
                Call current = lockedCall(conversationId, approvalId);
                if (!"PENDING".equals(current.state())) return current;
                beforeDecision.accept(current);
                if (!approve) {
                    Call cancelled = settle(current, "CANCELLED", Map.of("message", "用户取消了操作"));
                    afterDecision.accept(cancelled);
                    return cancelled;
                }
                try {
                    Object result = switch (current.name()) {
                        case "create_ticket" -> tickets.create(json.treeToValue(current.arguments(), TicketRequests.Create.class));
                        case "update_ticket" -> {
                            var request = json.treeToValue(current.arguments(), UpdateInput.class);
                            yield tickets.updateStatus(request.ticketId(), request.status());
                        }
                        default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工具不支持确认");
                    };
                    Call executed = settle(current, "EXECUTED", result);
                    afterDecision.accept(executed);
                    return executed;
                } catch (ResponseStatusException rejected) {
                    // Roll back any business writes before persisting the failure result separately.
                    throw new Rejected(rejected.getReason());
                }
            });
        } catch (Rejected rejected) {
            return transaction.execute(status -> {
                Call current = lockedCall(conversationId, approvalId);
                if (!"PENDING".equals(current.state())) return current;
                beforeDecision.accept(current);
                Call failed = settle(current, "FAILED", Map.of("message", rejected.getMessage()));
                afterDecision.accept(failed);
                return failed;
            });
        }
    }

    private Call lockedCall(long conversationId, UUID id) {
        memory.lock(conversationId);
        return jdbc.query("""
                SELECT t.* FROM ai_tool_call t JOIN conversation_message m ON m.id=t.message_id
                WHERE m.conversation_id=? AND t.id=? FOR UPDATE OF t
                """, this::call, conversationId, id).stream().findFirst().orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "工单操作不存在"));
    }

    private Call settle(Call current, String state, Object result) {
        Call updated = jdbc.queryForObject("""
                UPDATE ai_tool_call SET state=?,result=?::jsonb,decided_at=now() WHERE id=? RETURNING *
                """, this::call, state, auditJson(result), current.id());
        log.info("IT tool {} {} {}", updated.name(), updated.id(), state);
        return updated;
    }

    private Call store(Turn turn, String name, Object args, String state, Object result) {
        String arguments = json.writeValueAsString(args);
        String fingerprint = fingerprint(name + ":" + arguments);
        UUID id = UUID.randomUUID();
        List<Call> added = jdbc.query("""
                INSERT INTO ai_tool_call(id,message_id,tool_name,arguments,fingerprint,state,result,decided_at)
                VALUES (?,?,?,?::jsonb,?,?,?::jsonb,CASE WHEN ?='PENDING' THEN NULL ELSE now() END)
                ON CONFLICT (message_id,fingerprint) DO NOTHING RETURNING *
                """, this::call, id, turn.assistantId(), name, arguments, fingerprint, state,
                result == null ? null : auditJson(result), state);
        if (!added.isEmpty()) {
            log.info("IT tool {} {} {}", name, id, state);
            return added.getFirst();
        }
        return jdbc.queryForObject("SELECT * FROM ai_tool_call WHERE message_id=? AND fingerprint=?",
                this::call, turn.assistantId(), fingerprint);
    }

    private Call call(ResultSet rs, int row) throws SQLException {
        String result = rs.getString("result");
        return new Call(rs.getObject("id", UUID.class), rs.getLong("message_id"), rs.getString("tool_name"),
                json.readTree(rs.getString("arguments")), rs.getString("state"), result == null ? null : json.readTree(result),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("decided_at", OffsetDateTime.class));
    }

    private String auditJson(Object value) {
        return json.writeValueAsString(ToolData.redact(json.valueToTree(value)));
    }

    private void validate(Object input) {
        if (input == null || !validator.validate(input).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工单工具参数不完整或超出允许范围");
        }
    }

    private static String fingerprint(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class Rejected extends RuntimeException {
        Rejected(String message) {
            super(message == null ? "工单操作被拒绝" : message);
        }
    }
}
