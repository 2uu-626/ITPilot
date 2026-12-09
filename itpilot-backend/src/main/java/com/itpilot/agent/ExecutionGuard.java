package com.itpilot.agent;

import com.itpilot.mcp.McpClient;
import com.itpilot.tool.ToolData;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
public class ExecutionGuard {
    public static final int MAX_ROUNDS = 4;
    public static final int MAX_CALLS = 12;
    public static final long MAX_ACTIVE_MS = 110_000;
    public static final long TOOL_TIMEOUT_MS = 5000;
    public record Arguments(String json, String fingerprint) {}

    private final ObjectMapper json;

    public ExecutionGuard(ObjectMapper json) {
        this.json = json;
    }

    public static long deadline(long elapsedMs) {
        return deadline(elapsedMs, MAX_ACTIVE_MS);
    }

    public static long deadline(long elapsedMs, long maxActiveMs) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, maxActiveMs - elapsedMs));
    }

    public static long remaining(long deadline) throws TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException("Agent task timed out");
        return remaining;
    }

    public static long requireTaskRemaining(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new AgentFailureException(FailureKind.TASK_TIMEOUT, "整体任务执行超时，请缩小问题范围或稍后重试");
        }
        return remaining;
    }

    Arguments arguments(ToolRegistry.Tool tool, String raw) {
        if (tool.name().startsWith(McpClient.PREFIX) && tool.fields().isEmpty() && (raw == null || raw.isBlank())) {
            raw = "{}";
        }
        if (raw == null || raw.length() > 12000) throw invalid();
        JsonNode parsed = json.readTree(raw);
        if (!(parsed instanceof ObjectNode object)) throw invalid();
        var fields = new TreeMap<String, Object>();
        for (var field : object.properties()) {
            var value = field.getValue();
            String name = field.getKey();
            if (!tool.fields().contains(name) || !value.isValueNode()) throw invalid();
            if (value.isTextual()) {
                String text = value.stringValue();
                if (text.indexOf('\0') >= 0) throw invalid();
                if (!ToolData.redact(text).equals(text)) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工具参数含凭据，请移除后重试");
                }
                if (name.equals("ticketId") || name.equals("limit")) throw invalid();
                fields.put(name, text.strip());
            } else {
                if ((!name.equals("ticketId") && !name.equals("limit")) || (!value.isIntegralNumber() && !value.isNull())) {
                    throw invalid();
                }
                fields.put(name, value);
            }
        }
        if (tool.name().equals("list_tickets") && !object.hasNonNull("limit")) fields.put("limit", 8);
        String canonical = json.writeValueAsString(fields);
        try {
            return new Arguments(canonical, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((tool.name() + "\n" + canonical).getBytes(StandardCharsets.UTF_8))));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "工具参数无效或超出允许范围");
    }
}
