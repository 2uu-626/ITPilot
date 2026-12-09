package com.itpilot.multiagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.itpilot.agent.AgentExecutor;
import com.itpilot.agent.AgentFailureException;
import com.itpilot.agent.AgentState;
import com.itpilot.agent.AgentStore;
import com.itpilot.agent.ExecutionGuard;
import com.itpilot.agent.FailureKind;
import com.itpilot.agent.TimeoutPolicy;
import com.itpilot.agent.ToolExecutor;
import com.itpilot.agent.ToolRegistry;
import com.itpilot.mcp.McpTools;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.rag.context.RagTraceStore;
import com.itpilot.rag.pipeline.AgentKnowledgeTool;
import com.itpilot.tool.TicketTools;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;

class AgentOptimizationTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void executesIndependentReadOnlyToolsInParallelWhilePreservingOrder() throws Exception {
        AgentStore store = mock(AgentStore.class);
        TicketTools tickets = mock(TicketTools.class);
        McpTools mcpTools = mock(McpTools.class);
        AgentKnowledgeTool kb = mock(AgentKnowledgeTool.class);

        ToolCallback devTool = delayedMcpTool("mcp__get_device_info", 220);
        ToolCallback netTool = delayedMcpTool("mcp__check_network_status", 220);
        ToolCallback vpnTool = delayedMcpTool("mcp__check_vpn_status", 220);
        when(mcpTools.registrations(any())).thenReturn(List.of(
                new McpTools.Registration(devTool, Set.of("deviceId")),
                new McpTools.Registration(netTool, Set.of()),
                new McpTools.Registration(vpnTool, Set.of())));

        var registry = new ToolRegistry(tickets,
                jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator(), mcpTools, kb);
        var toolExecutor = new ToolExecutor(store, tickets, new ExecutionGuard(json), json, TimeoutPolicy.defaults());
        var agentExecutor = new AgentExecutor(store, registry, toolExecutor);

        UUID reqId = UUID.randomUUID();
        var launch = new AgentStore.Launch(new Turn(1L, 10L, reqId),
                new AgentStore.Run(reqId, 1L, 10L, reqId, AgentState.RUNNING, null, null, 0, 0, 0), null);
        AtomicInteger rounds = new AtomicInteger(0);
        long started = System.nanoTime();
        var ctx = new AgentExecutor.Context(
                launch,
                List.of(new UserMessage("检查 DEV-0001 设备、网络和VPN")),
                ExecutionGuard.deadline(0, 10_000L),
                (msgs, defs) -> {
                    if (rounds.getAndIncrement() == 0) {
                        var calls = List.of(
                                new AssistantMessage.ToolCall("c1", "function", "mcp__get_device_info", "{\"deviceId\":\"DEV-0001\"}"),
                                new AssistantMessage.ToolCall("c2", "function", "mcp__check_network_status", "{}"),
                                new AssistantMessage.ToolCall("c3", "function", "mcp__check_vpn_status", "{}"));
                        return new ChatResponse(List.of(new Generation(
                                AssistantMessage.builder().content("").toolCalls(calls).build())));
                    }
                    return new ChatResponse(List.of(new Generation(new AssistantMessage("三项检查已并行完成。"))));
                },
                () -> {},
                () -> false,
                s -> {},
                c -> {},
                () -> {},
                s -> s,
                true);

        var outcome = agentExecutor.execute(ctx, new AgentExecutor.Options(
                DiagnosticAgent.ID, Set.of("mcp__*"), false, 4, 6, false, 0, 0));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertEquals(AgentState.COMPLETED, outcome.state());
        assertEquals(3, outcome.toolCalls().size());
        assertEquals(List.of("mcp__get_device_info", "mcp__check_network_status", "mcp__check_vpn_status"),
                outcome.toolCalls().stream().map(TicketTools.Call::name).toList());
        assertTrue(elapsedMs < 550, "Parallel read-only tools took too long: " + elapsedMs + "ms");
    }

    @Test
    void prunesUnusedDiagnosticToolsByTaskAndEnforcesRequiredKnowledgeAgent() throws Exception {
        var state = MultiAgentState.initial(ExecutionMode.MULTI_AGENT,
                "我的电脑DEV-0001 VPN连接不上，帮我检查设备、网络和VPN服务状态，再查一下公司的处理手册。如果不能解决，就帮我创建高优先级工单。");

        assertEquals(List.of(DiagnosticAgent.ID, KnowledgeAgent.ID, TicketAgent.ID), state.requiredAgents());

        Set<String> scoped = DiagnosticAgent.scopedToolsFor(state, "检查设备、网络和VPN状态");
        assertTrue(scoped.contains("mcp__get_device_info"));
        assertTrue(scoped.contains("mcp__check_network_status"));
        assertTrue(scoped.contains("mcp__check_vpn_status"));
        assertFalse(scoped.contains("mcp__search_fault_history"),
                "mcp__search_fault_history must be pruned unless user explicitly requested fault history");
        assertFalse(scoped.contains("mcp__check_dns_status"));

        // Supervisor tries to skip knowledge_agent and jump straight to ticket_agent after diagnosis
        var afterDiagnosis = state.toBuilder()
                .addCompletedTask(new MultiAgentState.TaskRecord(
                        1, DiagnosticAgent.ID, "故障诊断专家", "诊断VPN", "COMPLETED",
                        "VPN=DEGRADED", 100L, List.of("mcp__check_vpn_status")))
                .diagnosis(new MultiAgentState.DiagnosisReport("VPN连接失败", List.of("VPN"),
                        List.of("DEGRADED INC-0101"), List.of("网关降级"), List.of("升级"),
                        List.of("VPN降级"), true, DiagnosticAgent.SIMULATED_NOTICE, "VPN降级"))
                .build();

        AgentStore store = mock(AgentStore.class);
        TicketTools tickets = mock(TicketTools.class);
        McpTools mcpTools = mock(McpTools.class);
        AgentKnowledgeTool kb = mock(AgentKnowledgeTool.class);
        var registry = new ToolRegistry(tickets,
                jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator(), mcpTools, kb);
        var agentExecutor = new AgentExecutor(store, registry,
                new ToolExecutor(store, tickets, new ExecutionGuard(json), json, TimeoutPolicy.defaults()));
        var agentRegistry = new AgentRegistry(List.of(
                new KnowledgeAgent(agentExecutor, TimeoutPolicy.defaults(), mock(RagTraceStore.class), json),
                new DiagnosticAgent(agentExecutor, TimeoutPolicy.defaults(), json),
                new TicketAgent(agentExecutor, TimeoutPolicy.defaults(), json)));
        var supervisor = new SupervisorAgent(agentRegistry, TimeoutPolicy.defaults(), json);

        UUID reqId = UUID.randomUUID();
        var runtime = new MultiAgentRuntime(
                new AgentStore.Launch(new Turn(1L, 11L, reqId),
                        new AgentStore.Run(reqId, 1L, 11L, reqId, AgentState.RUNNING, null, null, 0, 0, 0), null),
                new com.itpilot.model.ModelClient.Session(null, true, 1024),
                mock(com.itpilot.memory.ContextManager.Plan.class),
                "",
                ExecutionGuard.deadline(0, 10_000L),
                true,
                () -> {},
                (msgs, tools, stream, onDelta) -> new ChatResponse(List.of(new Generation(new AssistantMessage(
                        "{\"complexity\":\"COMPLEX\",\"intent\":\"建单\",\"nextNode\":\"ticket_agent\",\"goal\":\"创建工单\",\"parameters\":{},\"stopCondition\":\"ok\",\"reason\":\"跳过手册\",\"useLastAgentAnswer\":false,\"question\":null}")))),
                s -> {}, c -> {}, t -> {}, () -> {}, s -> s);

        var decision = supervisor.decide(afterDiagnosis, runtime).decision();
        assertEquals(KnowledgeAgent.ID, decision.nextNode(),
                "Supervisor must enforce missing required knowledge_agent before ticket_agent");
    }

    @Test
    void convergesDuplicateNoProgressLoopWhenUsefulDataAlreadyExists() throws Exception {
        AgentStore store = mock(AgentStore.class);
        TicketTools tickets = mock(TicketTools.class);
        McpTools mcpTools = mock(McpTools.class);
        AgentKnowledgeTool kb = mock(AgentKnowledgeTool.class);

        ToolCallback devTool = delayedMcpTool("mcp__get_device_info", 5);
        when(mcpTools.registrations(any())).thenReturn(List.of(new McpTools.Registration(devTool, Set.of("deviceId"))));

        var registry = new ToolRegistry(tickets,
                jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator(), mcpTools, kb);
        var toolExecutor = new ToolExecutor(store, tickets, new ExecutionGuard(json), json, TimeoutPolicy.defaults());
        var agentExecutor = new AgentExecutor(store, registry, toolExecutor);

        UUID reqId = UUID.randomUUID();
        when(tickets.failed(any(), any(), any())).thenReturn(
                new TicketTools.Call(UUID.randomUUID(), 12L, "mcp__get_device_info", json.createObjectNode(), "FAILED",
                        json.createObjectNode(), OffsetDateTime.now(), OffsetDateTime.now()));
        when(store.repeated(any(), any())).thenReturn(false).thenReturn(true);
        var launch = new AgentStore.Launch(new Turn(1L, 12L, reqId),
                new AgentStore.Run(reqId, 1L, 12L, reqId, AgentState.RUNNING, null, null, 0, 0, 0), null);

        AtomicInteger turn = new AtomicInteger(0);
        var outcome = agentExecutor.execute(new AgentExecutor.Context(
                launch,
                List.of(new UserMessage("查 DEV-0001")),
                ExecutionGuard.deadline(0, 10_000L),
                (msgs, defs) -> {
                    int t = turn.getAndIncrement();
                    if (t < 3 && !defs.isEmpty()) {
                        return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                                .toolCalls(List.of(new AssistantMessage.ToolCall("c" + t, "function",
                                        "mcp__get_device_info", "{\"deviceId\":\"DEV-0001\"}")))
                                .build())));
                    }
                    assertTrue(defs.isEmpty(), "Convergence turn must strip tool schemas");
                    return new ChatResponse(List.of(new Generation(new AssistantMessage("已基于设备信息收敛输出。"))));
                },
                () -> {}, () -> false, s -> {}, c -> {}, () -> {}, s -> s, true),
                new AgentExecutor.Options(DiagnosticAgent.ID, Set.of("mcp__*"), false, 6, 8, false, 0, 0));

        assertEquals(AgentState.COMPLETED, outcome.state());
        assertEquals("已基于设备信息收敛输出。", outcome.finalText());

        // Verify fresh valid tool calls hitting maxRounds STILL throw MAX_ROUNDS_EXCEEDED
        when(store.repeated(any(), any())).thenReturn(false);
        assertThrows(AgentFailureException.class, () -> agentExecutor.execute(new AgentExecutor.Context(
                launch,
                List.of(new UserMessage("无限调用")),
                ExecutionGuard.deadline(0, 10_000L),
                (msgs, defs) -> new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                        .toolCalls(List.of(new AssistantMessage.ToolCall("c" + Math.random(), "function",
                                "mcp__get_device_info", "{\"deviceId\":\"DEV-0001\"}")))
                        .build()))),
                () -> {}, () -> false, s -> {}, c -> {}, () -> {}, s -> s, true),
                new AgentExecutor.Options(DiagnosticAgent.ID, Set.of("mcp__*"), false, 2, 8, false, 0, 0)));
    }

    private ToolCallback delayedMcpTool(String name, long delayMs) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description(name).inputSchema("{}").build();
            }

            @Override
            public String call(String toolInput) {
                try {
                    Thread.sleep(delayMs);
                    var res = new TicketTools.Call(UUID.randomUUID(), 10L, name, json.createObjectNode(), "EXECUTED",
                            json.valueToTree(Map.of("dataset", "SIMULATED_COMPANY")), OffsetDateTime.now(), OffsetDateTime.now());
                    return json.writeValueAsString(res);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        };
    }
}
