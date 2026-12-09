package com.itpilot.mcp;

import com.itpilot.agent.FailureKind;
import com.itpilot.agent.TimeoutPolicy;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class McpClient {
    public static final String PREFIX = "mcp__";
    private static final String VERSION = "2025-11-25";
    private static final String SESSION = "Mcp-Session-Id";
    private static final int MAX_RESPONSE = 65536;
    private static final Map<String, String> DEMO_TOOLS = Map.of("get_device_info", "deviceId", "list_user_devices", "userId",
            "check_network_status", "", "check_vpn_status", "", "check_dns_status", "", "search_fault_history", "keyword",
            "get_service_status", "service");
    public record Tool(String name, String description, JsonNode schema) {}
    public record Status(String serverName, String protocolVersion, String state, String error, List<Tool> tools) {}
    private record Session(String id, String serverName, List<Tool> tools) {}

    public static final class Failure extends RuntimeException {
        private final FailureKind kind;
        private final boolean expired;
        Failure(String message) { this(FailureKind.MCP_UNAVAILABLE, message, false); }
        Failure(FailureKind kind, String message) { this(kind, message, false); }
        Failure(String message, boolean expired) { this(FailureKind.MCP_UNAVAILABLE, message, expired); }
        Failure(FailureKind kind, String message, boolean expired) {
            super(message);
            this.kind = kind == null ? FailureKind.MCP_UNAVAILABLE : kind;
            this.expired = expired;
        }
        public FailureKind kind() { return kind; }
    }

    private final ObjectMapper json;
    private final URI endpoint;
    private final List<String> allowed;
    private final TimeoutPolicy timeouts;
    private final HttpClient http;
    private final AtomicLong ids = new AtomicLong();
    private final ReentrantLock connectionLock = new ReentrantLock();
    private final java.util.concurrent.ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor();
    private volatile Session session;
    private volatile List<Tool> catalog = List.of();
    private volatile Status status;

    public McpClient(ObjectMapper json, boolean enabled, String url, String whitelist) {
        this(json, enabled, url, whitelist, TimeoutPolicy.defaults());
    }

    @Autowired
    public McpClient(ObjectMapper json, @Value("${ITPILOT_MCP_ENABLED:false}") boolean enabled,
                     @Value("${ITPILOT_MCP_URL:http://mcp-server:8080/mcp}") String url,
                     @Value("${ITPILOT_MCP_ALLOWED_TOOLS:get_device_info,list_user_devices,check_network_status,check_vpn_status,check_dns_status,search_fault_history,get_service_status}") String whitelist,
                     TimeoutPolicy timeouts) {
        this.json = json;
        this.endpoint = enabled ? endpoint(url) : null;
        this.allowed = java.util.Arrays.stream(whitelist.split(",")).map(String::strip)
                .filter(DEMO_TOOLS::containsKey).distinct().toList();
        this.timeouts = timeouts == null ? TimeoutPolicy.defaults() : timeouts;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(this.timeouts.mcpConnectMs()))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        this.status = new Status("itpilot-mcp-server", null, enabled ? "CONNECTING" : "DISABLED", null, List.of());
    }

    public boolean enabled() { return endpoint != null; }
    public List<Tool> tools() { return catalog; }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (enabled()) monitor.scheduleWithFixedDelay(this::status, 0, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void close() {
        monitor.shutdownNow();
        http.close();
    }

    public Status status() {
        if (!enabled()) return status;
        try {
            Session current = connect(connectDeadline());
            try { send("ping", Map.of(), current.id(), false, callDeadline(), FailureKind.MCP_CALL_TIMEOUT); }
            catch (Failure failure) {
                if (!failure.expired) throw failure;
                forget(current);
                current = connect(connectDeadline());
            }
            status = new Status(current.serverName(), VERSION, "CONNECTED", null, current.tools());
        } catch (Failure failure) {
            status = new Status(status.serverName(), status.protocolVersion(), "UNAVAILABLE", failure.getMessage(), catalog);
        }
        return status;
    }

    JsonNode call(Tool tool, JsonNode args) {
        long callDeadline = callDeadline();
        Session current = connect(connectDeadline());
        var params = Map.of("name", tool.name(), "arguments", args);
        try { return invoke(current, tool, params, callDeadline); }
        catch (Failure failure) {
            if (!failure.expired) throw failure;
            forget(current);
            return invoke(connect(connectDeadline()), tool, params, callDeadline());
        }
    }

    private JsonNode invoke(Session current, Tool tool, Map<String, ?> params, long deadline) {
        if (!allowed.contains(tool.name()) || current.tools().stream().noneMatch(entry ->
                entry.name().equals(tool.name()) && entry.schema().equals(tool.schema()))) {
            throw new Failure(FailureKind.TOOL_PERMISSION_DENIED, "MCP工具未授权或定义已变更，请重试任务");
        }
        var result = send("tools/call", params, current.id(), false, deadline, FailureKind.MCP_CALL_TIMEOUT).result();
        if (result.path("isError").asBoolean()) throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP服务拒绝执行工具");
        var data = result.path("structuredContent");
        if (!data.isObject() || !"SIMULATED_COMPANY".equals(data.path("dataset").asText())) {
            throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP工具结果格式无效");
        }
        return data;
    }

    private Session connect(long deadline) {
        if (!enabled()) throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP服务未启用");
        Session existing = session;
        if (existing != null) return existing;
        try {
            if (!connectionLock.tryLock(remaining(deadline, FailureKind.MCP_CONNECT_TIMEOUT), TimeUnit.NANOSECONDS)) {
                throw timeout(FailureKind.MCP_CONNECT_TIMEOUT);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Failure(FailureKind.CANCELLED, "MCP调用已取消");
        }
        try {
            if (session != null) return session;
            var init = send("initialize", Map.of("protocolVersion", VERSION, "capabilities", Map.of(),
                    "clientInfo", Map.of("name", "itpilot-backend", "version", "1.0.0")),
                    null, false, deadline, FailureKind.MCP_CONNECT_TIMEOUT);
            String id = init.sessionId();
            if (id == null || !id.matches("[!-~]{1,128}") || !VERSION.equals(init.result().path("protocolVersion").asText())
                    || !init.result().path("capabilities").path("tools").isObject()) {
                throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP协议版本或工具能力不兼容");
            }
            String server = init.result().path("serverInfo").path("name").asText();
            if (!"itpilot-mcp-server".equals(server)) throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP服务身份不符");
            send("notifications/initialized", Map.of(), id, true, deadline, FailureKind.MCP_CONNECT_TIMEOUT);
            var page = send("tools/list", Map.of(), id, false, deadline, FailureKind.MCP_CONNECT_TIMEOUT).result();
            if (!page.path("tools").isArray() || page.hasNonNull("nextCursor")) {
                throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP工具目录无效或超出单页");
            }
            List<Tool> tools = new ArrayList<>();
            for (var entry : page.path("tools")) {
                String name = entry.path("name").asText();
                if (!allowed.contains(name)) continue;
                if (tools.stream().anyMatch(tool -> tool.name().equals(name))) {
                    throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP工具名重复");
                }
                var schema = entry.path("inputSchema");
                var rule = schema.path("properties");
                String arg = DEMO_TOOLS.get(name);
                var required = schema.path("required");
                if (!"object".equals(schema.path("type").asText()) || !rule.isObject() || !required.isArray()
                        || !schema.path("additionalProperties").isBoolean() || schema.path("additionalProperties").asBoolean()
                        || (arg.isEmpty() ? rule.size() != 0 || !required.isEmpty()
                            : rule.size() != 1 || !"string".equals(rule.path(arg).path("type").asText())
                                || required.size() != 1 || !arg.equals(required.path(0).asText()))) {
                    throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP工具参数定义不兼容");
                }
                String description = entry.path("description").asText();
                if (description.isBlank() || description.length() > 250) {
                    throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP工具描述无效");
                }
                tools.add(new Tool(name, description, schema));
            }
            catalog = List.copyOf(tools);
            session = new Session(id, server, catalog);
            return session;
        } finally {
            connectionLock.unlock();
        }
    }

    private void forget(Session current) {
        connectionLock.lock();
        try { if (session == current) session = null; }
        finally { connectionLock.unlock(); }
    }

    private record Response(JsonNode result, String sessionId) {}

    private Response send(String method, Map<String, ?> params, String sessionId, boolean notification,
                          long deadline, FailureKind timeoutKind) {
        long id = ids.incrementAndGet();
        var request = json.createObjectNode().put("jsonrpc", "2.0").put("method", method);
        if (!notification) request.put("id", id);
        request.set("params", json.valueToTree(params));
        var builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofNanos(remaining(deadline, timeoutKind)))
                .header("Accept", "application/json, text/event-stream").header("Content-Type", "application/json");
        if (sessionId != null) builder.header(SESSION, sessionId).header("MCP-Protocol-Version", VERSION);
        var body = new ByteArrayOutputStream();
        var pending = http.sendAsync(builder.POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(request))).build(),
                HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk -> chunk.ifPresent(bytes -> {
                    if (body.size() + bytes.length > MAX_RESPONSE) throw new Failure("MCP响应超出大小限制");
                    body.writeBytes(bytes);
                })));
        try {
            var response = pending.get(remaining(deadline, timeoutKind), TimeUnit.NANOSECONDS);
            if (response.statusCode() == 404 && sessionId != null) throw new Failure("MCP会话失效", true);
            if (notification && response.statusCode() == 202) return new Response(null, null);
            if (response.statusCode() != 200) throw new Failure("MCP服务返回HTTP " + response.statusCode());
            if (!response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT).startsWith("application/json")) {
                throw new Failure("MCP服务响应传输格式不兼容");
            }
            JsonNode reply;
            try { reply = json.readTree(body.toByteArray()); }
            catch (RuntimeException invalid) { throw new Failure("MCP响应JSON无效"); }
            if (reply == null || !"2.0".equals(reply.path("jsonrpc").asText())
                    || !reply.path("id").isIntegralNumber() || reply.path("id").asLong() != id
                    || !reply.path("result").isObject() || reply.has("error")) {
                throw new Failure("MCP协议响应无效或请求被拒绝");
            }
            return new Response(reply.path("result"), response.headers().firstValue(SESSION).orElse(null));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new Failure(FailureKind.CANCELLED, "MCP调用已取消");
        } catch (TimeoutException timedOut) {
            throw timeout(timeoutKind);
        } catch (ExecutionException unavailable) {
            Throwable cause = unavailable.getCause();
            if (cause instanceof HttpConnectTimeoutException) throw timeout(FailureKind.MCP_CONNECT_TIMEOUT);
            if (cause instanceof HttpTimeoutException) throw timeout(timeoutKind);
            if (cause instanceof Failure failure) throw failure;
            throw new Failure(FailureKind.MCP_UNAVAILABLE, "MCP服务无法连接");
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    private static URI endpoint(String url) {
        var uri = URI.create(url);
        if (!List.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null || !"/mcp".equals(uri.getPath())) {
            throw new IllegalArgumentException("Invalid ITPILOT_MCP_URL");
        }
        return uri;
    }

    private static Failure timeout(FailureKind kind) {
        return new Failure(kind, kind == FailureKind.MCP_CONNECT_TIMEOUT ? "MCP连接或握手超时" : "MCP工具调用超时");
    }

    private long connectDeadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeouts.mcpConnectMs());
    }

    private long callDeadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeouts.mcpCallMs());
    }

    private static long remaining(long deadline, FailureKind kind) {
        long time = deadline - System.nanoTime();
        if (time <= 0) throw timeout(kind);
        return time;
    }
}
