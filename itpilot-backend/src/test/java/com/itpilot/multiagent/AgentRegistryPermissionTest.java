package com.itpilot.multiagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.itpilot.agent.AgentExecutor;
import com.itpilot.agent.AgentState;
import com.itpilot.agent.AgentStore;
import com.itpilot.agent.ExecutionGuard;
import com.itpilot.agent.FailureKind;
import com.itpilot.agent.TimeoutPolicy;
import com.itpilot.agent.ToolExecutor;
import com.itpilot.agent.ToolRegistry;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.rag.context.RagTraceStore;
import com.itpilot.tool.TicketTools;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;

class AgentRegistryPermissionTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void enforcesStrictToolIsolationAcrossSpecialists() {
        AgentExecutor executor = mock(AgentExecutor.class);
        RagTraceStore traces = mock(RagTraceStore.class);
        TimeoutPolicy policy = TimeoutPolicy.defaults();

        var knowledge = new KnowledgeAgent(executor, policy, traces, json);
        var diagnostic = new DiagnosticAgent(executor, policy, json);
        var ticket = new TicketAgent(executor, policy, json);
        var registry = new AgentRegistry(List.of(knowledge, diagnostic, ticket));

        assertEquals(3, registry.specialists().size());

        // Knowledge Agent: read-only RAG only
        assertTrue(registry.isToolAllowed(KnowledgeAgent.ID, "search_knowledge"));
        assertFalse(registry.isToolAllowed(KnowledgeAgent.ID, "create_ticket"));
        assertFalse(registry.isToolAllowed(KnowledgeAgent.ID, "update_ticket"));
        assertFalse(registry.isToolAllowed(KnowledgeAgent.ID, "get_ticket"));
        assertFalse(registry.isToolAllowed(KnowledgeAgent.ID, "mcp__check_vpn_status"));

        // Diagnostic Agent: MCP read-only + user input only
        assertTrue(registry.isToolAllowed(DiagnosticAgent.ID, "mcp__check_vpn_status"));
        assertTrue(registry.isToolAllowed(DiagnosticAgent.ID, "mcp__get_device_info"));
        assertTrue(registry.isToolAllowed(DiagnosticAgent.ID, "request_user_input"));
        assertFalse(registry.isToolAllowed(DiagnosticAgent.ID, "create_ticket"));
        assertFalse(registry.isToolAllowed(DiagnosticAgent.ID, "update_ticket"));
        assertFalse(registry.isToolAllowed(DiagnosticAgent.ID, "get_ticket"));
        assertFalse(registry.isToolAllowed(DiagnosticAgent.ID, "search_knowledge"));

        // Ticket Agent: ticket tools + user input only
        assertTrue(registry.isToolAllowed(TicketAgent.ID, "get_ticket"));
        assertTrue(registry.isToolAllowed(TicketAgent.ID, "list_tickets"));
        assertTrue(registry.isToolAllowed(TicketAgent.ID, "create_ticket"));
        assertTrue(registry.isToolAllowed(TicketAgent.ID, "update_ticket"));
        assertFalse(registry.isToolAllowed(TicketAgent.ID, "mcp__check_vpn_status"));
        assertFalse(registry.isToolAllowed(TicketAgent.ID, "search_knowledge"));
    }

    @Test
    void rejectsMisconfiguredAgentWithApprovalWriteTools() {
        ItAgent badAgent = new ItAgent() {
            @Override
            public AgentDescriptor descriptor() {
                return new AgentDescriptor("bad_agent", "Bad", "Role", "Prompt", "Resp",
                        Set.of("create_ticket"), new AgentLimits(2, 2, false, false));
            }

            @Override
            public AgentOutput execute(MultiAgentState state, String goal, Map<String, Object> parameters,
                                       MultiAgentRuntime runtime) {
                return null;
            }
        };
        assertThrows(IllegalStateException.class, () -> new AgentRegistry(List.of(badAgent)));
    }

    @Test
    void toolExecutorBlocksUnauthorizedToolCallEvenIfCallbackPresent() throws Exception {
        AgentStore store = mock(AgentStore.class);
        TicketTools tickets = mock(TicketTools.class);
        when(tickets.failed(any(), anyString(), anyString(), anyString())).thenReturn(
                new TicketTools.Call(UUID.randomUUID(), 2, "create_ticket", json.createObjectNode(),
                        "FAILED", json.createObjectNode(), OffsetDateTime.now(), OffsetDateTime.now()));
        var toolExecutor = new ToolExecutor(store, tickets, new ExecutionGuard(json), json, TimeoutPolicy.defaults());

        ToolCallback createCallback = mock(ToolCallback.class);
        when(createCallback.getToolDefinition()).thenReturn(
                ToolDefinition.builder().name("create_ticket").description("Create ticket").inputSchema("{}").build());
        var leakedTool = new ToolRegistry.Tool(createCallback, ToolRegistry.Kind.APPROVAL,
                Set.of("title", "description", "priority"));

        UUID reqId = UUID.randomUUID();
        var launch = new AgentStore.Launch(new Turn(1, 2, reqId),
                new AgentStore.Run(reqId, 1, 2, reqId, AgentState.RUNNING, null, null, 0, 0, 0), null);

        var result = toolExecutor.execute(
                launch, 1, KnowledgeAgent.ID, List.of(leakedTool), Set.of("search_knowledge"),
                new ToolCall("c1", "function", "create_ticket", "{\"title\":\"x\",\"description\":\"y\",\"priority\":\"HIGH\"}"),
                ExecutionGuard.deadline(0));

        assertEquals(FailureKind.TOOL_PERMISSION_DENIED, result.failureKind());
        assertEquals("FAILED", result.call().state());
        assertTrue(result.observation().contains("TOOL_PERMISSION_DENIED"));
        verify(createCallback, never()).call(anyString());
    }
}
