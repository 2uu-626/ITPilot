package com.itpilot.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.itpilot.mcp.McpClient;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.model.ModelClient;
import com.itpilot.multiagent.TicketAgent;
import com.itpilot.tool.TicketTools;
import com.openai.errors.OpenAIIoException;
import com.sun.net.httpserver.HttpServer;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;

class TimeoutGovernanceTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void classifiesModelStreamTimeoutConnectTimeoutAndUnavailableSeparately() {
        var streamTimeout = new OpenAIIoException("Stream failed", new InterruptedIOException("timeout"));
        assertEquals(FailureKind.MODEL_STREAM_TIMEOUT, ModelClient.classifyFailure(streamTimeout));
        assertTrue(ModelClient.publicError(streamTimeout).contains("流式响应超时"));

        var connectTimeout = new OpenAIIoException("Connect failed", new SocketTimeoutException("connect timed out"));
        assertEquals(FailureKind.MODEL_CONNECT_TIMEOUT, ModelClient.classifyFailure(connectTimeout));
        assertTrue(ModelClient.publicError(connectTimeout).contains("连接模型服务超时"));

        var reactorTimeout = new IllegalStateException("Timeout on blocking read for 1500 MILLISECONDS");
        assertEquals(FailureKind.MODEL_STREAM_TIMEOUT, ModelClient.classifyFailure(reactorTimeout));

        var unavailable = new OpenAIIoException("Refused", new ConnectException("Connection refused"));
        assertEquals(FailureKind.MODEL_UNAVAILABLE, ModelClient.classifyFailure(unavailable));
        assertTrue(ModelClient.publicError(unavailable).contains("无法连接模型服务"));
    }

    @Test
    void distinguishesMcpConnectTimeoutCallTimeoutAndUnavailable() throws Exception {
        // 1. Unavailable port
        var unavailablePolicy = new TimeoutPolicy(1000, 1000, 1000, 400, 400, 1000, 1000, 5000, 4, 4);
        var downClient = new McpClient(json, true, "http://127.0.0.1:59997/mcp", "check_vpn_status", unavailablePolicy);
        var downStatus = downClient.status();
        assertEquals("UNAVAILABLE", downStatus.state());

        // 2. Slow MCP handshake -> MCP_CONNECT_TIMEOUT
        CountDownLatch release = new CountDownLatch(1);
        HttpServer slowInitServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        slowInitServer.createContext("/mcp", exchange -> {
            try {
                release.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        slowInitServer.start();
        try {
            String url = "http://127.0.0.1:" + slowInitServer.getAddress().getPort() + "/mcp";
            var fastTimeout = new TimeoutPolicy(1000, 1000, 1000, 350, 1000, 1000, 1000, 5000, 4, 4);
            var slowClient = new McpClient(json, true, url, "check_vpn_status", fastTimeout);
            assertEquals("UNAVAILABLE", slowClient.status().state());
            assertTrue(slowClient.status().error().contains("超时"));
        } finally {
            release.countDown();
            slowInitServer.stop(0);
        }

        // 3. Handshake succeeds, tools/call hangs -> MCP_CALL_TIMEOUT
        CountDownLatch callRelease = new CountDownLatch(1);
        AtomicInteger phase = new AtomicInteger(0);
        HttpServer slowCallServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        slowCallServer.createContext("/mcp", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            var reqNode = json.readTree(reqBytes);
            long reqId = reqNode.path("id").asLong(1);
            String method = reqNode.path("method").asText("");
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().set("Mcp-Session-Id", "sess-1");
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] res = ("{\"jsonrpc\":\"2.0\",\"id\":" + reqId + ",\"result\":{\"protocolVersion\":\"2025-11-25\","
                        + "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"itpilot-mcp-server\",\"version\":\"1.0\"}}}").getBytes();
                exchange.sendResponseHeaders(200, res.length);
                exchange.getResponseBody().write(res);
            } else if ("notifications/initialized".equals(method)) {
                exchange.sendResponseHeaders(202, -1);
            } else if ("tools/list".equals(method)) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] res = ("{\"jsonrpc\":\"2.0\",\"id\":" + reqId + ",\"result\":{\"tools\":[{\"name\":\"check_vpn_status\","
                        + "\"description\":\"Check VPN\",\"inputSchema\":{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{},\"required\":[]}}]}}").getBytes();
                exchange.sendResponseHeaders(200, res.length);
                exchange.getResponseBody().write(res);
            } else if ("ping".equals(method)) {
                phase.incrementAndGet();
                try { callRelease.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                exchange.sendResponseHeaders(200, -1);
            }
            exchange.close();
        });
        slowCallServer.start();
        try {
            String url = "http://127.0.0.1:" + slowCallServer.getAddress().getPort() + "/mcp";
            var callPolicy = new TimeoutPolicy(1000, 1000, 1000, 1500, 350, 1000, 1000, 5000, 4, 4);
            var client = new McpClient(json, true, url, "check_vpn_status", callPolicy);
            var status = client.status();
            assertEquals("UNAVAILABLE", status.state());
            assertTrue(phase.get() >= 1);
            assertTrue(status.error().contains("MCP工具调用超时"));
        } finally {
            callRelease.countDown();
            slowCallServer.stop(0);
        }
    }

    @Test
    void distinguishesToolTimeoutFromTaskTimeoutAndExcludesWaitTime() throws Exception {
        AgentStore store = mock(AgentStore.class);
        TicketTools tickets = mock(TicketTools.class);
        when(tickets.failed(any(), anyString(), anyString(), anyString())).thenReturn(
                new TicketTools.Call(UUID.randomUUID(), 2, "get_ticket", json.createObjectNode(),
                        "FAILED", json.createObjectNode(), OffsetDateTime.now(), OffsetDateTime.now()));
        var shortPolicy = new TimeoutPolicy(1000, 1000, 1000, 500, 500, 300, 500, 10_000, 4, 4);
        var toolExecutor = new ToolExecutor(store, tickets, new ExecutionGuard(json), json, shortPolicy);

        ToolCallback slowTool = mock(ToolCallback.class);
        when(slowTool.getToolDefinition()).thenReturn(
                ToolDefinition.builder().name("get_ticket").description("slow").inputSchema("{}").build());
        when(slowTool.call(anyString())).thenAnswer(inv -> {
            Thread.sleep(2000);
            return "{}";
        });
        var tool = new ToolRegistry.Tool(slowTool, ToolRegistry.Kind.READ, Set.of("ticketId"));
        UUID reqId = UUID.randomUUID();
        var launch = new AgentStore.Launch(new Turn(1, 2, reqId),
                new AgentStore.Run(reqId, 1, 2, reqId, AgentState.RUNNING, null, null, 0, 0, 0), null);

        // Single tool timeout (task still has ~10s remaining)
        var toolTimeoutRes = toolExecutor.execute(launch, 1, TicketAgent.ID, List.of(tool), Set.of("get_ticket"),
                new ToolCall("1", "function", "get_ticket", "{\"ticketId\":1}"),
                ExecutionGuard.deadline(0, shortPolicy.taskMs()));
        assertEquals(FailureKind.TOOL_EXECUTION_TIMEOUT, toolTimeoutRes.failureKind());

        // Expired task deadline -> TASK_TIMEOUT
        long expiredDeadline = ExecutionGuard.deadline(10_000, shortPolicy.taskMs());
        var taskEx = assertThrows(AgentFailureException.class, () -> toolExecutor.execute(
                launch, 1, TicketAgent.ID, List.of(tool), Set.of("get_ticket"),
                new ToolCall("2", "function", "get_ticket", "{\"ticketId\":1}"), expiredDeadline));
        assertEquals(FailureKind.TASK_TIMEOUT, taskEx.kind());

        // Active elapsedMs excludes wait time: 2s active out of 10s leaves ~8s remaining
        long resumedDeadline = ExecutionGuard.deadline(2000, 10_000);
        long remainingMs = TimeUnit.NANOSECONDS.toMillis(ExecutionGuard.requireTaskRemaining(resumedDeadline));
        assertTrue(remainingMs > 7000 && remainingMs <= 8000);
    }
}
