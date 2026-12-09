package com.itpilot.memory;

import com.itpilot.ticket.TicketStatus;
import com.itpilot.tool.ToolData;
import java.util.Set;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
public class ToolContext {
    private static final Set<String> FIELDS = Set.of("id", "messageId", "name", "arguments", "state", "result",
            "ticket", "records", "ticketId", "status", "priority", "title", "description", "message", "limit",
            "createdAt", "updatedAt", "decidedAt", "previousStatus", "newStatus", "fromStatus", "toStatus", "reason", "tool",
            "failureKind", "dataset", "devices", "deviceId", "userId", "os", "site", "serviceStatus", "service", "incidentId",
            "incidents", "summary", "sources", "reference", "documentName", "chunkId", "heading", "page", "excerpt", "ranking", "query");
    private final ObjectMapper json;

    public ToolContext(ObjectMapper json) { this.json = json; }

    public String compact(String payload) {
        try {
            JsonNode cleaned = compact(ToolData.redact(json.readTree(payload)), 0);
            if (cleaned instanceof ObjectNode result && result.path("state").isTextual()) {
                String state = result.path("state").asText();
                String name = result.path("name").asText(result.path("tool").asText());
                if (name.equals("create_ticket") || name.equals("update_ticket") || "PENDING".equals(state)) {
                    result.put("approvalState", state);
                    result.put("approvalLabel", approvalLabel(state));
                }
            }
            return json.writeValueAsString(cleaned);
        } catch (RuntimeException invalid) {
            return "{\"state\":\"FAILED\",\"message\":\"工具观察无法解析\"}";
        }
    }

    private JsonNode compact(JsonNode value, int depth) {
        if (value == null || value.isNull() || depth > 5) return json.nullNode();
        if (value.isArray()) {
            var rows = json.createArrayNode();
            for (int i = 0; i < Math.min(5, value.size()); i++) rows.add(compact(value.get(i), depth + 1));
            if (value.size() > rows.size()) rows.addObject().put("omittedRows", value.size() - rows.size());
            return rows;
        }
        if (value.isObject()) {
            var object = json.createObjectNode();
            value.properties().forEach(entry -> {
                if (FIELDS.contains(entry.getKey())) object.set(entry.getKey(), compact(entry.getValue(), depth + 1));
            });
            // status 是 Ticket 的业务字段。审批或工具状态始终通过 state / approvalState 表达。
            if (object.hasNonNull("status")
                    && (object.hasNonNull("title") || object.hasNonNull("ticketId"))) {
                try {
                    object.put("statusLabel", TicketStatus.valueOf(object.path("status").asText()).displayName());
                } catch (IllegalArgumentException ignored) {
                    // 未知状态保留原码供模型核对。
                }
            }
            return object;
        }
        if (value.isTextual()) return json.getNodeFactory().stringNode(ContextBudget.clip(value.stringValue(), 160));
        return value;
    }

    public static String approvalLabel(String state) {
        return switch (state) {
            case "PENDING" -> "待确认";
            case "EXECUTED" -> "已执行";
            case "CANCELLED" -> "已取消";
            case "FAILED" -> "失败";
            default -> state;
        };
    }
}
