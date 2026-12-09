package com.itpilot.mcpserver;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class McpServer {
    private static final String VERSION = "2025-11-25";
    private static final String PREVIOUS = "2025-03-26";
    private static final String SESSION = "Mcp-Session-Id";
    private static final String PROTOCOL = "MCP-Protocol-Version";
    private static final long SESSION_TTL = Duration.ofHours(1).toNanos();
    private static final int MAX_REQUEST_BYTES = 8192;
    private final ObjectMapper json = new ObjectMapper();
    private final DemoCatalog catalog = new DemoCatalog();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private record Session(String protocol, long accessed, boolean ready) {}

    public static void main(String[] args) throws IOException {
        var app = new McpServer();
        var env = System.getenv();
        var address = new InetSocketAddress(env.getOrDefault("MCP_BIND", "127.0.0.1"),
                Integer.parseInt(env.getOrDefault("MCP_PORT", "8080")));
        HttpServer server = HttpServer.create(address, 32);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mcp", app::handle);
        server.start();
        System.out.println("ITPilot MCP Streamable HTTP listening on port " + address.getPort());
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"/mcp".equals(exchange.getRequestURI().getPath())) { empty(exchange, 404); return; }
            // Docker客户端不发送Origin，拒绝浏览器跨源请求。
            if (exchange.getRequestHeaders().containsKey("Origin")) { empty(exchange, 403); return; }
            var method = exchange.getRequestMethod();
            if ("GET".equals(method)) {
                exchange.getResponseHeaders().set("Allow", "POST, DELETE");
                empty(exchange, 405);
                return;
            }
            String sessionId = exchange.getRequestHeaders().getFirst(SESSION);
            if ("DELETE".equals(method)) {
                if (!validSession(exchange, sessionId)) return;
                sessions.remove(sessionId);
                empty(exchange, 204);
                return;
            }
            if (!"POST".equals(method)) { empty(exchange, 405); return; }
            var headers = exchange.getRequestHeaders();
            String contentType = headers.getFirst("Content-Type");
            String accept = headers.getFirst("Accept");
            if (contentType == null || !"application/json".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
                empty(exchange, 415);
                return;
            }
            if (accept == null || !accept.toLowerCase(Locale.ROOT).contains("application/json")
                    || !accept.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
                empty(exchange, 406);
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
            if (body.length > MAX_REQUEST_BYTES) { empty(exchange, 413); return; }
            JsonNode request;
            try { request = json.readTree(body); }
            catch (RuntimeException invalid) { error(exchange, json.nullNode(), -32700, "Parse error", 400); return; }
            if (request == null) { error(exchange, json.nullNode(), -32700, "Parse error", 400); return; }
            JsonNode id = request.path("id");
            if (!request.isObject() || !"2.0".equals(request.path("jsonrpc").asText())
                    || !request.path("method").isTextual() || (request.has("id") && !id.isIntegralNumber() && !id.isTextual())) {
                error(exchange, json.nullNode(), -32600, "Invalid Request", 400);
                return;
            }
            String action = request.path("method").asText();
            if ("initialize".equals(action) && !id.isMissingNode()) {
                initialize(exchange, id, request.path("params"));
                return;
            }
            if (!validSession(exchange, sessionId)) return;
            var session = sessions.computeIfPresent(sessionId, (key, previous) ->
                    new Session(previous.protocol(), System.nanoTime(),
                            previous.ready() || ("notifications/initialized".equals(action) && id.isMissingNode())));
            if (session == null) { empty(exchange, 404); return; }
            if (id.isMissingNode()) { empty(exchange, 202); return; }
            if (!session.ready() && !"ping".equals(action)) {
                error(exchange, id, -32002, "Session not initialized", 200);
                return;
            }
            switch (action) {
                case "ping" -> result(exchange, id, Map.of());
                case "tools/list" -> result(exchange, id, Map.of("tools", catalog.list()));
                case "tools/call" -> call(exchange, id, request.path("params"));
                default -> error(exchange, id, -32601, "Method not found", 200);
            }
        }
    }

    private synchronized void initialize(HttpExchange exchange, JsonNode id, JsonNode params) throws IOException {
        if (!params.path("protocolVersion").isTextual() || !params.path("capabilities").isObject()
                || !params.path("clientInfo").path("name").isTextual() || !params.path("clientInfo").path("version").isTextual()) {
            error(exchange, id, -32602, "Invalid initialization parameters", 200);
            return;
        }
        long now = System.nanoTime();
        sessions.values().removeIf(session -> now - session.accessed() > SESSION_TTL);
        if (sessions.size() >= 128) { empty(exchange, 503); return; }
        String protocol = PREVIOUS.equals(params.path("protocolVersion").asText()) ? PREVIOUS : VERSION;
        String session = UUID.randomUUID().toString();
        sessions.put(session, new Session(protocol, now, false));
        exchange.getResponseHeaders().set(SESSION, session);
        result(exchange, id, Map.of("protocolVersion", protocol, "capabilities", Map.of("tools", Map.of("listChanged", false)),
                "serverInfo", Map.of("name", "itpilot-mcp-server", "version", "1.0.0")));
    }

    private boolean validSession(HttpExchange exchange, String sessionId) throws IOException {
        if (sessionId == null) { empty(exchange, 400); return false; }
        Session session = sessions.get(sessionId);
        if (session == null || System.nanoTime() - session.accessed() > SESSION_TTL) { empty(exchange, 404); return false; }
        String version = exchange.getRequestHeaders().getFirst(PROTOCOL);
        if (version == null) version = PREVIOUS;
        if (!session.protocol().equals(version)) { empty(exchange, 400); return false; }
        return true;
    }

    private void call(HttpExchange exchange, JsonNode id, JsonNode params) throws IOException {
        var tool = catalog.tool(params.path("name").asText());
        if (tool == null) { error(exchange, id, -32602, "Unknown tool", 200); return; }
        try {
            var data = catalog.call(tool, params.path("arguments"));
            result(exchange, id, Map.of("structuredContent", data, "isError", false,
                    "content", List.of(Map.of("type", "text", "text", json.writeValueAsString(data)))));
        } catch (IllegalArgumentException invalid) {
            result(exchange, id, Map.of("isError", true, "content", List.of(Map.of("type", "text", "text", "Invalid tool arguments"))));
        }
    }

    private void result(HttpExchange exchange, JsonNode id, Object value) throws IOException {
        write(exchange, 200, Map.of("jsonrpc", "2.0", "id", id, "result", value));
    }

    private void error(HttpExchange exchange, JsonNode id, int code, String message, int status) throws IOException {
        write(exchange, status, Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", code, "message", message)));
    }

    private void write(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void empty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
    }
}
