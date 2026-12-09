package com.itpilot.mcp;

import com.itpilot.agent.FailureKind;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.tool.TicketTools;
import com.itpilot.tool.ToolData;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class McpTools {
    public record Registration(ToolCallback callback, Set<String> fields) {}
    public record Outcome(boolean succeeded, JsonNode result, String error, int elapsedMs, String failureKind) {}
    public record Stat(String name, long calls, int lastElapsedMs, String lastError) {}
    private static final Logger log = LoggerFactory.getLogger(McpTools.class);
    private static final Set<String> RESULT_FIELDS = Set.of("dataset", "devices", "deviceId", "userId", "os", "status",
            "site", "serviceStatus", "service", "summary", "incidentId", "incidents", "title");
    private final McpClient client;
    private final TicketTools records;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public McpTools(McpClient client, TicketTools records, JdbcTemplate jdbc, ObjectMapper json) {
        this.client = client;
        this.records = records;
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<Registration> registrations(Turn turn) {
        return client.tools().stream().map(tool -> new Registration(callback(turn, tool),
                tool.schema().path("properties").properties().stream().map(Map.Entry::getKey)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()))).toList();
    }

    private ToolCallback callback(Turn turn, McpClient.Tool tool) {
        var definition = ToolDefinition.builder().name(McpClient.PREFIX + tool.name())
                .description(tool.description()).inputSchema(json.writeValueAsString(tool.schema())).build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() { return definition; }

            @Override
            public String call(String input) {
                var args = json.readTree(input);
                var outcome = run(tool, args, turn.assistantId());
                var call = outcome.succeeded()
                        ? records.recordRead(turn, definition.name(), args, outcome.result())
                        : records.failed(turn, definition.name(), outcome.error(), outcome.failureKind());
                return json.writeValueAsString(call);
            }
        };
    }

    Outcome test(String name, JsonNode args) {
        var tool = client.tools().stream().filter(entry -> entry.name().equals(name)).findFirst().orElse(null);
        if (tool == null) return new Outcome(false, null, "MCP工具未授权或尚未发现", 0, FailureKind.TOOL_PERMISSION_DENIED.name());
        return run(tool, args, null);
    }

    List<Stat> stats() {
        return jdbc.query("""
                SELECT tool_name, count(*) AS calls, (array_agg(elapsed_ms ORDER BY id DESC))[1] AS last_elapsed,
                    (array_agg(error ORDER BY id DESC) FILTER (WHERE error IS NOT NULL))[1] AS last_error
                FROM ai_mcp_tool_log GROUP BY tool_name ORDER BY tool_name
                """, (row, n) -> new Stat(row.getString("tool_name"), row.getLong("calls"),
                row.getInt("last_elapsed"), row.getString("last_error")));
    }

    private Outcome run(McpClient.Tool tool, JsonNode args, Long messageId) {
        long start = System.nanoTime();
        JsonNode data = null;
        String error = null;
        String failureKind = null;
        try {
            if (!valid(tool, args)) {
                error = schemaHint(tool);
                failureKind = FailureKind.UNKNOWN.name();
            } else {
                data = project(client.call(tool, args), 0);
            }
        } catch (McpClient.Failure failed) {
            error = failed.getMessage();
            failureKind = failed.kind().name();
        }
        int elapsed = (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        jdbc.update("""
                INSERT INTO ai_mcp_tool_log(tool_name,origin,message_id,elapsed_ms,succeeded,error)
                VALUES (?,?,?,?,?,?)
                """, tool.name(), messageId == null ? "MANAGEMENT" : "AGENT", messageId, elapsed, error == null, error);
        log.info("MCP tool {} finished in {} ms, success={}", tool.name(), elapsed, error == null);
        return new Outcome(error == null, data, error, elapsed, failureKind);
    }

    private static boolean valid(McpClient.Tool tool, JsonNode args) {
        var properties = tool.schema().path("properties");
        if (args == null || !args.isObject() || args.size() != properties.size()) return false;
        for (var entry : properties.properties()) {
            JsonNode argument = args.path(entry.getKey());
            if (!argument.isTextual()) return false;
            String value = argument.asText();
            if (!ToolData.redact(value).equals(value) || value.isBlank() || value.length() > 60) return false;
            var rule = entry.getValue();
            if (value.length() < rule.path("minLength").asInt(1) || value.length() > rule.path("maxLength").asInt(60)) return false;
            switch (entry.getKey()) {
                case "deviceId" -> { if (!value.matches("DEV-[0-9]{4}")) return false; }
                case "userId" -> { if (!value.matches("USR-[0-9]{4}")) return false; }
                case "keyword" -> { if (!value.matches("[\\p{L}\\p{M}\\p{N} _.-]+")) return false; }
                case "service" -> {
                    if (!Set.of("VPN", "NETWORK", "DNS", "EMAIL", "SSO").contains(value)) return false;
                    boolean found = false;
                    for (var choice : rule.path("enum")) if (value.equals(choice.asText())) found = true;
                    if (!found) return false;
                }
                default -> { return false; }
            }
        }
        return true;
    }

    private static String schemaHint(McpClient.Tool tool) {
        var reqNode = tool.schema().path("required");
        var keys = new java.util.ArrayList<String>();
        if (reqNode.isArray()) {
            for (int i = 0; i < reqNode.size(); i++) {
                String k = reqNode.get(i).asText("");
                if (!k.isBlank()) keys.add(k);
            }
        }
        if (keys.isEmpty()) {
            for (var entry : tool.schema().path("properties").properties()) {
                keys.add(entry.getKey());
            }
        }
        if (keys.isEmpty()) {
            return "MCP工具参数不符合Schema（该工具无需参数，请传 {}）";
        }
        return "MCP工具参数不符合Schema（必需参数：" + String.join(", ", keys) + "）";
    }

    // 对远程结果做字段白名单和限长，避免把未知字段、凭据或整段响应写入上下文与审计表。
    private JsonNode project(JsonNode value, int depth) {
        if (depth > 4) return json.nullNode();
        if (value.isObject()) {
            var safe = json.createObjectNode();
            value.properties().forEach(entry -> {
                if (RESULT_FIELDS.contains(entry.getKey())) safe.set(entry.getKey(), project(entry.getValue(), depth + 1));
            });
            return safe;
        }
        if (value.isArray()) {
            var safe = json.createArrayNode();
            for (int i = 0; i < Math.min(8, value.size()); i++) safe.add(project(value.get(i), depth + 1));
            return safe;
        }
        if (!value.isTextual()) return json.nullNode();
        String text = ToolData.redact(value.asText());
        return json.getNodeFactory().stringNode(text.substring(0, Math.min(300, text.length())));
    }
}
