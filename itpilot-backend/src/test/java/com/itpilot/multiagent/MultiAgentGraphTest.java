package com.itpilot.multiagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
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
import com.itpilot.memory.ContextManager;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.model.ModelClient;
import com.itpilot.rag.context.RagContext;
import com.itpilot.rag.context.RagContext.Source;
import com.itpilot.rag.context.RagContext.Trace;
import com.itpilot.rag.context.RagTraceStore;
import com.itpilot.rag.pipeline.AgentKnowledgeTool;
import com.itpilot.ticket.TicketPriority;
import com.itpilot.ticket.TicketRequests;
import com.itpilot.ticket.TicketStatus;
import com.itpilot.ticket.TicketView;
import com.itpilot.ticket.entity.Ticket;
import com.itpilot.tool.TicketTools;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;

class MultiAgentGraphTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void routesSimpleKnowledgeQueryToKnowledgeAgentOnly() throws Exception {
        FixtureEnv env = new FixtureEnv(TimeoutPolicy.defaults());
        Trace ragTrace = new Trace(1L, "VPN 验证码 有效期", 24L, "RRF+RERANK", Map.of("vector", 12L, "rerank", 12L),
                List.of(), List.of(new Source("S1", 77L, 2L, "vpn.md", 4, 1, "多因素认证", 0, 60,
                        "动态验证码有效期为 30 秒。", 0.91, 0.85, 0.032, 0.988)));
        when(env.traces.forMessage(2L)).thenReturn(Optional.of(ragTrace));
        when(env.knowledgeTool.enabled()).thenReturn(true);
        when(env.knowledgeTool.callback(any())).thenReturn(mockToolCallback("search_knowledge",
                () -> json.writeValueAsString(toolCall("search_knowledge", "EXECUTED", Map.of("sources", ragTrace.sources())))));

        MultiAgentRuntime runtime = env.runtime(2L, (msgs, tools, stream, onDelta) -> {
            String sys = msgs.getFirst().getText();
            if (sys.contains("主管智能体")) {
                String user = msgs.getLast().getText();
                if (!user.contains("knowledge_agent")) {
                    return textResponse("""
                            {"complexity":"SIMPLE","intent":"知识库问答","nextNode":"knowledge_agent",
                             "goal":"查询VPN动态验证码有效期","parameters":{},"stopCondition":"获取准确时长",
                             "reason":"仅需查询公司手册","useLastAgentAnswer":true,"question":null}
                            """);
                }
                return textResponse("""
                        {"complexity":"SIMPLE","intent":"汇总","nextNode":"synthesize",
                         "goal":"汇总知识库答案","parameters":{},"stopCondition":"完成",
                         "reason":"知识库专家已返回30秒结论","useLastAgentAnswer":true,"question":null}
                        """);
            }
            if (tools.stream().anyMatch(t -> t.getToolDefinition().name().equals("search_knowledge"))
                    && msgs.stream().noneMatch(m -> m instanceof org.springframework.ai.chat.messages.ToolResponseMessage)) {
                return toolResponse("call-k1", "search_knowledge", "{\"query\":\"VPN 验证码 有效期\"}");
            }
            return textResponse("根据公司VPN手册，动态验证码有效期为 30 秒。");
        });

        var result = env.graph.run(MultiAgentState.initial(ExecutionMode.MULTI_AGENT, "VPN验证码有效期多久？"), runtime);
        assertEquals(AgentState.COMPLETED, result.state().runState());
        assertEquals(1, result.state().completedTasks().size());
        assertEquals(KnowledgeAgent.ID, result.state().completedTasks().getFirst().agentId());
        assertEquals(1, result.state().ragEvidence().citations().size());
        assertTrue(result.finalAnswer().contains("30 秒"));
        assertTrue(env.graph.mermaidDiagram().contains("supervisor_node"));
    }

    @Test
    void routesSimpleTicketQueryToTicketAgentOnlyAndPreservesPendingDisplay() throws Exception {
        FixtureEnv env = new FixtureEnv(TimeoutPolicy.defaults());
        Ticket t = new Ticket();
        t.id = 7L;
        t.title = "测试待处理工单";
        t.description = "VPN断线";
        t.priority = TicketPriority.NORMAL;
        t.status = TicketStatus.PENDING;
        when(env.tickets.callbacks(any())).thenReturn(List.of(
                mockToolCallback("get_ticket", () -> json.writeValueAsString(
                        toolCall("get_ticket", "EXECUTED", Map.of("ticket", new TicketView(t, List.of()).ticket()))))));

        MultiAgentRuntime runtime = env.runtime(3L, (msgs, tools, stream, onDelta) -> {
            String sys = msgs.getFirst().getText();
            if (sys.contains("主管智能体")) {
                String user = msgs.getLast().getText();
                if (!user.contains("ticket_agent")) {
                    return textResponse("""
                            {"complexity":"SIMPLE","intent":"工单查询","nextNode":"ticket_agent",
                             "goal":"查询工单 IT-00007 状态","parameters":{"ticketId":7},"stopCondition":"获取真实状态",
                             "reason":"仅需查询工单","useLastAgentAnswer":true,"question":null}
                            """);
                }
                return textResponse("""
                        {"complexity":"SIMPLE","intent":"汇总","nextNode":"synthesize",
                         "goal":"汇总","parameters":{},"stopCondition":"完成",
                         "reason":"已完成查询","useLastAgentAnswer":true,"question":null}
                        """);
            }
            if (msgs.stream().noneMatch(m -> m instanceof org.springframework.ai.chat.messages.ToolResponseMessage)) {
                return toolResponse("call-t1", "get_ticket", "{\"ticketId\":7}");
            }
            return textResponse("工单 IT-00007 的业务状态为待处理（PENDING）。");
        });

        var result = env.graph.run(MultiAgentState.initial(ExecutionMode.MULTI_AGENT, "查询IT-00007"), runtime);
        assertEquals(AgentState.COMPLETED, result.state().runState());
        assertEquals(1, result.state().completedTasks().size());
        assertEquals(TicketAgent.ID, result.state().completedTasks().getFirst().agentId());
        assertEquals("PENDING", result.state().ticketInfo().status());
        assertEquals("待处理", result.state().ticketInfo().statusLabel());
        assertTrue(result.finalAnswer().contains("待处理"));
    }

    @Test
    void executesCrossAgentCollaborationWithApprovalAndResumeWithoutDuplication() throws Exception {
        FixtureEnv env = new FixtureEnv(TimeoutPolicy.defaults());
        Trace ragTrace = new Trace(1L, "VPN 故障", 15L, "RRF", Map.of("vector", 15L), List.of(),
                List.of(new Source("S1", 11L, 1L, "vpn.md", 1, 1, "故障排查", 0, 40,
                        "若VPN服务端降级需升级工单。", 0.88, 0.72, 0.031, null)));
        when(env.traces.forMessage(4L)).thenReturn(Optional.of(ragTrace));
        when(env.knowledgeTool.enabled()).thenReturn(true);
        when(env.knowledgeTool.callback(any())).thenReturn(mockToolCallback("search_knowledge",
                () -> json.writeValueAsString(toolCall("search_knowledge", "EXECUTED", Map.of("sources", ragTrace.sources())))));

        UUID approvalId = UUID.randomUUID();
        TicketTools.Call pendingApproval = new TicketTools.Call(approvalId, 4L, "create_ticket",
                json.readTree("{\"title\":\"VPN网关异常升级\",\"description\":\"模拟VPN降级 INC-0101\",\"priority\":\"HIGH\"}"),
                "PENDING", null, OffsetDateTime.now(), null);
        when(env.tickets.callbacks(any())).thenReturn(List.of(
                mockToolCallback("create_ticket", () -> json.writeValueAsString(pendingApproval))));

        var mcpCallback = mockToolCallback("mcp__check_vpn_status",
                () -> json.writeValueAsString(toolCall("mcp__check_vpn_status", "EXECUTED",
                        Map.of("dataset", "SIMULATED_COMPANY",
                                "serviceStatus", Map.of("service", "VPN", "status", "DEGRADED", "incidentId", "INC-0101", "summary", "VPN间歇失败")))));
        when(env.mcpTools.registrations(any())).thenReturn(List.of(new McpTools.Registration(mcpCallback, Set.of())));

        AtomicInteger ticketCalls = new AtomicInteger();
        MultiAgentRuntime runtime = env.runtime(4L, (msgs, tools, stream, onDelta) -> {
            String sys = msgs.getFirst().getText();
            if (sys.contains("主管智能体")) {
                String user = msgs.getLast().getText();
                if (!user.contains("diagnostic_agent")) {
                    return textResponse("{\"complexity\":\"COMPLEX\",\"intent\":\"诊断\",\"nextNode\":\"diagnostic_agent\",\"goal\":\"检查VPN状态\",\"parameters\":{},\"stopCondition\":\"诊断完成\",\"reason\":\"先排查故障\",\"useLastAgentAnswer\":false,\"question\":null}");
                }
                if (!user.contains("knowledge_agent")) {
                    return textResponse("{\"complexity\":\"COMPLEX\",\"intent\":\"查手册\",\"nextNode\":\"knowledge_agent\",\"goal\":\"检索VPN处理手册\",\"parameters\":{},\"stopCondition\":\"检索完成\",\"reason\":\"补充手册依据\",\"useLastAgentAnswer\":false,\"question\":null}");
                }
                if (!user.contains("ticket_agent")) {
                    return textResponse("{\"complexity\":\"COMPLEX\",\"intent\":\"建单\",\"nextNode\":\"ticket_agent\",\"goal\":\"创建高优先级工单\",\"parameters\":{\"priority\":\"HIGH\"},\"stopCondition\":\"待审批\",\"reason\":\"服务端降级需建单\",\"useLastAgentAnswer\":false,\"question\":null}");
                }
                return textResponse("{\"complexity\":\"COMPLEX\",\"intent\":\"汇总\",\"nextNode\":\"synthesize\",\"goal\":\"汇总结果\",\"parameters\":{},\"stopCondition\":\"完成\",\"reason\":\"工单已审批执行\",\"useLastAgentAnswer\":false,\"question\":null}");
            }
            if (sys.contains("故障诊断专家")) {
                if (msgs.stream().noneMatch(m -> m instanceof org.springframework.ai.chat.messages.ToolResponseMessage)) {
                    return toolResponse("call-d1", "mcp__check_vpn_status", "{}");
                }
                return textResponse("故障现象：VPN异常\n已执行检查：VPN状态\n相关证据：DEGRADED (INC-0101)，模拟企业数据\n可能原因：网关故障\n处理建议：升级工单\n未解决问题：VPN间歇失败\n是否需要人工介入：是");
            }
            if (sys.contains("知识库专家")) {
                if (msgs.stream().noneMatch(m -> m instanceof org.springframework.ai.chat.messages.ToolResponseMessage)) {
                    return toolResponse("call-k1", "search_knowledge", "{\"query\":\"VPN 故障\"}");
                }
                return textResponse("手册建议在VPN降级时升级处理。");
            }
            if (sys.contains("工单管理专家")) {
                ticketCalls.incrementAndGet();
                return toolResponse("call-t1", "create_ticket",
                        "{\"title\":\"VPN网关异常升级\",\"description\":\"模拟VPN降级 INC-0101\",\"priority\":\"HIGH\"}");
            }
            if (stream) onDelta.accept("已完成诊断并创建工单 IT-00009，当前状态为待处理（PENDING），以上诊断来自模拟企业环境数据。");
            return textResponse("已完成诊断并创建工单 IT-00009，当前状态为待处理（PENDING），以上诊断来自模拟企业环境数据。");
        });

        var paused = env.graph.run(MultiAgentState.initial(ExecutionMode.MULTI_AGENT, "检查VPN并查手册，不能解决就创建高优先级工单"), runtime);
        assertEquals(AgentState.WAITING_APPROVAL, paused.state().runState());
        assertNotNull(paused.approval());
        assertEquals(approvalId, paused.approval().id());
        assertEquals(3, paused.state().completedTasks().size());
        assertEquals(1, ticketCalls.get());

        // Resume after approval: must route to synthesize without re-running diagnostic/knowledge/create_ticket
        var resumedState = paused.state().withResumedApproval(
                new MultiAgentState.ApprovalInfo(approvalId.toString(), "create_ticket", "EXECUTED", "已执行", 9L, "IT-00009"),
                new MultiAgentState.TicketInfo(9L, "IT-00009", "VPN网关异常升级", "模拟VPN降级 INC-0101", "HIGH",
                        "PENDING", "待处理", "VPN降级", "CREATED"),
                "审批通过");
        MultiAgentRuntime resumeRuntime = env.runtime(5L, (msgs, tools, stream, onDelta) -> {
            String sys = msgs.getFirst().getText();
            if (sys.contains("主管智能体")) {
                return textResponse("{\"complexity\":\"COMPLEX\",\"intent\":\"汇报\",\"nextNode\":\"synthesize\",\"goal\":\"汇总\",\"parameters\":{},\"stopCondition\":\"完成\",\"reason\":\"审批已执行\",\"useLastAgentAnswer\":false,\"question\":null}");
            }
            if (stream) onDelta.accept("工单 IT-00009 已创建，业务状态为待处理（PENDING），诊断数据来自模拟企业环境。");
            return textResponse("工单 IT-00009 已创建，业务状态为待处理（PENDING），诊断数据来自模拟企业环境。");
        });
        var completed = env.graph.run(resumedState, resumeRuntime);
        assertEquals(AgentState.COMPLETED, completed.state().runState());
        assertEquals(1, ticketCalls.get(), "create_ticket must never be re-invoked after resume");
        assertTrue(completed.finalAnswer().contains("IT-00009"));
    }

    @Test
    void detectsDuplicateDispatchLoopAndRespectsMaxDispatchesAndSupplementalInput() throws Exception {
        FixtureEnv env = new FixtureEnv(new TimeoutPolicy(10000, 40000, 75000, 1200, 3500, 5000, 18000, 180000, 1, 4));
        when(env.knowledgeTool.enabled()).thenReturn(true);
        when(env.knowledgeTool.callback(any())).thenReturn(mockToolCallback("search_knowledge",
                () -> json.writeValueAsString(toolCall("search_knowledge", "EXECUTED", Map.of("sources", List.of())))));

        // Max dispatches = 1 exceeded on second dispatch attempt
        MultiAgentRuntime maxDispatchRuntime = env.runtime(6L, (msgs, tools, stream, onDelta) -> {
            if (msgs.getFirst().getText().contains("主管智能体")) {
                if (msgs.stream().noneMatch(m -> m.getText().contains("knowledge_agent"))) {
                    return textResponse("{\"complexity\":\"SIMPLE\",\"intent\":\"查知识\",\"nextNode\":\"knowledge_agent\",\"goal\":\"查询1\",\"parameters\":{},\"stopCondition\":\"ok\",\"reason\":\"step1\",\"useLastAgentAnswer\":false,\"question\":null}");
                }
                return textResponse("{\"complexity\":\"SIMPLE\",\"intent\":\"诊断\",\"nextNode\":\"diagnostic_agent\",\"goal\":\"查询2\",\"parameters\":{},\"stopCondition\":\"ok\",\"reason\":\"step2\",\"useLastAgentAnswer\":false,\"question\":null}");
            }
            return textResponse("知识库结果。");
        });
        var maxEx = assertThrows(AgentFailureException.class,
                () -> env.graph.run(MultiAgentState.initial(ExecutionMode.MULTI_AGENT, "测试超限"), maxDispatchRuntime));
        assertEquals(FailureKind.MAX_DISPATCHES_EXCEEDED, maxEx.kind());

        // Loop detection when Supervisor requests the same agent twice
        FixtureEnv loopEnv = new FixtureEnv(TimeoutPolicy.defaults());
        when(loopEnv.knowledgeTool.enabled()).thenReturn(true);
        when(loopEnv.knowledgeTool.callback(any())).thenReturn(mockToolCallback("search_knowledge",
                () -> json.writeValueAsString(toolCall("search_knowledge", "EXECUTED", Map.of("sources", List.of())))));
        MultiAgentRuntime loopRuntime = loopEnv.runtime(7L, (msgs, tools, stream, onDelta) -> {
            if (msgs.getFirst().getText().contains("主管智能体")) {
                return textResponse("{\"complexity\":\"SIMPLE\",\"intent\":\"循环\",\"nextNode\":\"knowledge_agent\",\"goal\":\"重复查\",\"parameters\":{},\"stopCondition\":\"ok\",\"reason\":\"repeat\",\"useLastAgentAnswer\":false,\"question\":null}");
            }
            return textResponse("单次结果。");
        });
        var loopEx = assertThrows(AgentFailureException.class,
                () -> loopEnv.graph.run(MultiAgentState.initial(ExecutionMode.MULTI_AGENT, "测试循环"), loopRuntime));
        assertEquals(FailureKind.AGENT_LOOP_DETECTED, loopEx.kind());

        // Supplemental input resets dispatch history for re-routing
        var state = MultiAgentState.initial(ExecutionMode.MULTI_AGENT, "帮我查设备")
                .withDecision(new MultiAgentState.SupervisorDecision("MEDIUM", "查设备", DiagnosticAgent.ID, "查设备",
                        Map.of(), "完成", "诊断", false, null), "diagnostic_agent:查设备", true)
                .toBuilder().lastAgentId(DiagnosticAgent.ID).build()
                .withSupplementalInput("DEV-0001");
        assertTrue(state.recentDispatchSignatures().isEmpty());
        assertEquals(null, state.lastAgentId());
        assertEquals(List.of("DEV-0001"), state.supplementalInputs());
    }

    @Test
    void mergesMultipleRagTracesWithoutOverwritingCitations() {
        Trace first = new Trace(1L, "VPN", 120L, "RRF", Map.of("vector", 60L, "keyword", 60L), List.of(),
                List.of(new Source("S1", 77L, 2L, "vpn.md", 4, 1, "多因素认证", 0, 50,
                        "动态验证码有效期30秒", 0.90, 0.80, 0.032, null)));
        Trace second = new Trace(1L, "VPN 故障", 200L, "RRF+RERANK", Map.of("vector", 100L, "rerank", 100L), List.of("warn"),
                List.of(
                        new Source("S1", 77L, 2L, "vpn.md", 4, 1, "多因素认证", 0, 50,
                                "动态验证码有效期30秒", 0.90, 0.80, 0.032, 0.99),
                        new Source("S2", 80L, 2L, "vpn.md", 7, 2, "常见报错", 100, 180,
                                "Error 619 请检查网络放行", 0.82, 0.70, 0.025, 0.85)));

        Trace merged = RagTraceStore.merge(first, second);
        assertEquals("VPN | VPN 故障", merged.query());
        assertEquals(320L, merged.elapsedMs());
        assertEquals("RRF+RERANK", merged.ranking());
        assertEquals(160L, merged.stages().get("vector"));
        assertEquals(2, merged.sources().size());
        assertEquals("S1", merged.sources().get(0).reference());
        assertEquals(77L, merged.sources().get(0).chunkId());
        assertEquals(0.99, merged.sources().get(0).rerankScore());
        assertEquals("S2", merged.sources().get(1).reference());
        assertEquals(80L, merged.sources().get(1).chunkId());
    }

    private ToolCallback mockToolCallback(String name, java.util.concurrent.Callable<String> action) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder().name(name).description(name).inputSchema("{}").build();
            }

            @Override
            public String call(String toolInput) {
                try { return action.call(); }
                catch (Exception e) { throw new RuntimeException(e); }
            }
        };
    }

    private TicketTools.Call toolCall(String name, String state, Object result) {
        return new TicketTools.Call(UUID.randomUUID(), 2L, name, json.createObjectNode(), state,
                json.valueToTree(result), OffsetDateTime.now(), OffsetDateTime.now());
    }

    private static ChatResponse textResponse(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse toolResponse(String callId, String name, String args) {
        var call = new AssistantMessage.ToolCall(callId, "function", name, args);
        return new ChatResponse(List.of(new Generation(
                AssistantMessage.builder().content("").toolCalls(List.of(call)).build())));
    }

    private final class FixtureEnv {
        final AgentStore store = mock(AgentStore.class);
        final TicketTools tickets = mock(TicketTools.class);
        final McpTools mcpTools = mock(McpTools.class);
        final AgentKnowledgeTool knowledgeTool = mock(AgentKnowledgeTool.class);
        final RagTraceStore traces = mock(RagTraceStore.class);
        final MultiAgentGraph graph;

        FixtureEnv(TimeoutPolicy timeouts) {
            var registry = new ToolRegistry(tickets,
                    jakarta.validation.Validation.buildDefaultValidatorFactory().getValidator(),
                    mcpTools, knowledgeTool);
            var toolExecutor = new ToolExecutor(store, tickets, new ExecutionGuard(json), json, timeouts);
            var executor = new AgentExecutor(store, registry, toolExecutor);
            var knowledge = new KnowledgeAgent(executor, timeouts, traces, json);
            var diagnostic = new DiagnosticAgent(executor, timeouts, json);
            var ticket = new TicketAgent(executor, timeouts, json);
            var agentRegistry = new AgentRegistry(List.of(knowledge, diagnostic, ticket));
            var supervisor = new SupervisorAgent(agentRegistry, timeouts, json);
            this.graph = new MultiAgentGraph(supervisor, agentRegistry, store, json);
        }

        MultiAgentRuntime runtime(long messageId, MultiAgentRuntime.PromptRunner runner) {
            UUID reqId = UUID.randomUUID();
            var launch = new AgentStore.Launch(new Turn(1L, messageId, reqId),
                    new AgentStore.Run(reqId, 1L, messageId, reqId, AgentState.RUNNING,
                            null, null, 0, 0, 0, "MULTI_AGENT", null, 0, null, null),
                    null);
            AtomicBoolean cancelled = new AtomicBoolean(false);
            return new MultiAgentRuntime(
                    launch,
                    new ModelClient.Session(null, true, 1024),
                    mock(ContextManager.Plan.class),
                    "",
                    ExecutionGuard.deadline(0, 30_000L),
                    true,
                    () -> { if (cancelled.get()) throw new IllegalStateException("cancelled"); },
                    runner,
                    s -> {},
                    c -> {},
                    t -> {},
                    () -> {},
                    s -> s);
        }
    }
}
