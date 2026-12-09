package com.itpilot.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.tool.TicketTools;
import com.itpilot.tool.ToolData;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class ToolExecutorTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final AgentStore store = mock(AgentStore.class);
    private final TicketTools tickets = mock(TicketTools.class);
    private final ExecutionGuard guard = new ExecutionGuard(json);
    private final ToolExecutor tools = new ToolExecutor(store, tickets, guard, json);
    private final UUID request = UUID.randomUUID();
    private final AgentStore.Launch launch = new AgentStore.Launch(new Turn(1, 2, request),
            new AgentStore.Run(request, 1, 2, request, AgentState.RUNNING, null, null, 0, 0, 0), null);

    @AfterEach
    void close() {
        tools.shutdown();
    }

    @Test
    void retriesATransientReadFailureOnce() throws Exception {
        var tool = tool(ToolRegistry.Kind.READ);
        when(tool.callback().call(anyString())).thenThrow(new TransientDataAccessResourceException("test"))
                .thenReturn(json.writeValueAsString(call("EXECUTED")));
        var result = execute(tool);
        assertEquals("EXECUTED", result.call().state());
        verify(tool.callback(), times(2)).call(anyString());
    }

    @Test
    void neverRetriesAnApprovalTool() throws Exception {
        var tool = tool(ToolRegistry.Kind.APPROVAL);
        mockFailure();
        when(tool.callback().call(anyString())).thenThrow(new TransientDataAccessResourceException("test"));
        assertEquals("FAILED", execute(tool).call().state());
        verify(tool.callback()).call(anyString());
    }

    @Test
    void limitsAToolCallAndCancelsItsWorker() throws Exception {
        var tool = tool(ToolRegistry.Kind.READ);
        mockFailure();
        var interruption = new java.util.concurrent.CountDownLatch(1);
        var completed = new AtomicBoolean();
        when(tool.callback().call(anyString())).thenAnswer(ignored -> {
            try {
                Thread.sleep(20000);
                completed.set(true);
                return json.writeValueAsString(call("EXECUTED"));
            } catch (InterruptedException stopped) {
                interruption.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("test worker was interrupted");
            }
        });
        var result = execute(tool);
        assertTrue(result.observation().contains("工具执行超时"));
        assertTrue(interruption.await(2, TimeUnit.SECONDS));
        assertFalse(completed.get());
        verify(tool.callback()).call(anyString());
    }

    @Test
    void canonicalizesArgumentsAndRejectsUnexpectedFieldsAndExpiredTasks() {
        var tool = tool(ToolRegistry.Kind.READ);
        assertEquals(guard.arguments(tool, " { \"ticketId\" : 5 } ").fingerprint(),
                guard.arguments(tool, "{\"ticketId\":5}").fingerprint());
        assertThrows(ResponseStatusException.class, () -> guard.arguments(tool, "{\"ticketId\":5,\"password\":\"x\"}"));
        assertThrows(TimeoutException.class, () -> ExecutionGuard.remaining(System.nanoTime() - 1));
        var result = ToolData.redact(json.readTree("{\"ticket\":{\"description\":\"password: staging-test\"}}"));
        assertFalse(result.toString().contains("staging-test"));
    }

    private ToolExecutor.Result execute(ToolRegistry.Tool tool) throws Exception {
        return tools.execute(launch, 1, List.of(tool),
                new ToolCall("fixture", "function", "get_ticket", "{\"ticketId\":5}"), ExecutionGuard.deadline(0));
    }

    @Test
    void normalizesOmittedArgumentsForParameterlessMcpToolsOnly() {
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(
                ToolDefinition.builder().name("mcp__check_vpn_status").description("Fixture").inputSchema("{}").build());
        var remote = new ToolRegistry.Tool(callback, ToolRegistry.Kind.READ, Set.of());
        assertEquals(guard.arguments(remote, "{}"), guard.arguments(remote, ""));
        assertEquals(guard.arguments(remote, "{}"), guard.arguments(remote, null));
        assertThrows(ResponseStatusException.class, () -> guard.arguments(remote, "{\"deviceId\":\"DEV-0001\"}"));
        assertThrows(ResponseStatusException.class, () -> guard.arguments(tool(ToolRegistry.Kind.READ), ""));
    }

    private ToolRegistry.Tool tool(ToolRegistry.Kind kind) {
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(
                ToolDefinition.builder().name("get_ticket").description("Fixture").inputSchema("{}").build());
        return new ToolRegistry.Tool(callback, kind, Set.of("ticketId"));
    }

    private void mockFailure() {
        when(tickets.failed(any(), anyString(), anyString())).thenReturn(call("FAILED"));
    }

    private TicketTools.Call call(String state) {
        return new TicketTools.Call(UUID.randomUUID(), 2, "get_ticket", json.createObjectNode(), state,
                json.createObjectNode(), OffsetDateTime.now(), OffsetDateTime.now());
    }
}
