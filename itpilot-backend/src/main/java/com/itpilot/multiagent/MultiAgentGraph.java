package com.itpilot.multiagent;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig.node_async;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphRepresentation;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.itpilot.agent.AgentFailureException;
import com.itpilot.agent.AgentState;
import com.itpilot.agent.AgentStore;
import com.itpilot.agent.ExecutionGuard;
import com.itpilot.agent.FailureKind;
import com.itpilot.multiagent.MultiAgentState.ApprovalInfo;
import com.itpilot.multiagent.MultiAgentState.DiagnosisReport;
import com.itpilot.multiagent.MultiAgentState.HandoffRecord;
import com.itpilot.multiagent.MultiAgentState.McpResult;
import com.itpilot.multiagent.MultiAgentState.RagEvidence;
import com.itpilot.multiagent.MultiAgentState.TaskRecord;
import com.itpilot.multiagent.MultiAgentState.TicketInfo;
import com.itpilot.tool.TicketTools;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Service;
import reactor.core.Exceptions;
import tools.jackson.databind.ObjectMapper;

/**
 * Spring AI Alibaba {@link StateGraph} orchestrator implementing both the dynamic
 * Supervisor multi-agent graph and the fixed-workflow comparison graph.
 */
@Service
public class MultiAgentGraph {
    public static final String RUNTIME_KEY = "itpilot_multi_agent_runtime";
    private static final String KEY_STATE_JSON = "state_json";
    private static final String KEY_NEXT_NODE = "next_node";
    private static final String KEY_CURRENT_AGENT = "current_agent";
    private static final String KEY_DISPATCH_COUNT = "dispatch_count";
    private static final String KEY_EXECUTION_PATH = "execution_path";
    private static final String KEY_HANDOFF_LOGS = "handoff_logs";
    private static final String KEY_FINAL_ANSWER = "final_answer";
    private static final String KEY_RUN_STATE = "run_state";

    private final SupervisorAgent supervisor;
    private final AgentRegistry registry;
    private final AgentStore store;
    private final ObjectMapper json;
    private final CompiledGraph supervisorGraph;
    private final CompiledGraph fixedWorkflowGraph;

    public MultiAgentGraph(SupervisorAgent supervisor, AgentRegistry registry, AgentStore store, ObjectMapper json) {
        this.supervisor = supervisor;
        this.registry = registry;
        this.store = store;
        this.json = json;
        try {
            this.supervisorGraph = buildSupervisorGraph();
            this.fixedWorkflowGraph = buildFixedWorkflowGraph();
        } catch (GraphStateException error) {
            throw new IllegalStateException("Failed to compile Multi-Agent StateGraph", error);
        }
    }

    public record GraphResult(MultiAgentState state, TicketTools.Call approval, String finalAnswer) {}

    public String mermaidDiagram() {
        return supervisorGraph.getGraph(GraphRepresentation.Type.MERMAID, "ITPilot Multi-Agent").content();
    }

    public GraphResult run(MultiAgentState initialState, MultiAgentRuntime runtime) throws Exception {
        CompiledGraph graph = initialState.executionMode() == ExecutionMode.FIXED_WORKFLOW
                ? fixedWorkflowGraph
                : supervisorGraph;
        var config = RunnableConfig.builder()
                .threadId(runtime.launch().run().id().toString())
                .addMetadata(RUNTIME_KEY, runtime)
                .build();
        Map<String, Object> inputs = Map.of(
                KEY_STATE_JSON, json.writeValueAsString(initialState),
                KEY_CURRENT_AGENT, initialState.currentAgent() == null ? "supervisor" : initialState.currentAgent(),
                KEY_DISPATCH_COUNT, initialState.dispatchCount(),
                KEY_RUN_STATE, AgentState.RUNNING.name());
        runtime.setLatestState(initialState);
        try {
            OverAllState finalOverall = graph.invoke(inputs, config)
                    .orElseThrow(() -> new AgentFailureException(FailureKind.UNKNOWN, "多智能体状态图未返回执行结果"));
            MultiAgentState finalState = readState(finalOverall);
            runtime.setLatestState(finalState);
            TicketTools.Call approval = runtime.pendingApproval();
            return new GraphResult(finalState, approval, finalState.finalAnswer());
        } catch (RuntimeException error) {
            Throwable root = unwrap(error);
            if (root instanceof Exception ex) throw ex;
            if (root instanceof Error err) throw err;
            throw new AgentFailureException(FailureKind.UNKNOWN, "多智能体执行失败", root);
        }
    }

    private CompiledGraph buildSupervisorGraph() throws GraphStateException {
        StateGraph graph = new StateGraph("ITPilot-Supervisor-MultiAgent", keyStrategyFactory());
        graph.addNode("supervisor_node", node_async(this::supervisorNode));
        graph.addNode(KnowledgeAgent.ID, node_async((state, cfg) -> specialistNode(KnowledgeAgent.ID, state, cfg)));
        graph.addNode(DiagnosticAgent.ID, node_async((state, cfg) -> specialistNode(DiagnosticAgent.ID, state, cfg)));
        graph.addNode(TicketAgent.ID, node_async((state, cfg) -> specialistNode(TicketAgent.ID, state, cfg)));
        graph.addNode("synthesize_node", node_async(this::synthesizeNode));

        graph.addEdge(StateGraph.START, "supervisor_node");
        graph.addConditionalEdges("supervisor_node",
                edge_async(state -> state.value(KEY_NEXT_NODE, String.class).orElse("end")),
                Map.of(
                        KnowledgeAgent.ID, KnowledgeAgent.ID,
                        DiagnosticAgent.ID, DiagnosticAgent.ID,
                        TicketAgent.ID, TicketAgent.ID,
                        "synthesize", "synthesize_node",
                        "wait_user_input", StateGraph.END,
                        "end", StateGraph.END));

        for (String specialistId : List.of(KnowledgeAgent.ID, DiagnosticAgent.ID, TicketAgent.ID)) {
            graph.addConditionalEdges(specialistId,
                    edge_async(state -> AgentState.RUNNING.name()
                            .equals(state.value(KEY_RUN_STATE, String.class).orElse(""))
                            ? "supervisor" : "end"),
                    Map.of("supervisor", "supervisor_node", "end", StateGraph.END));
        }
        graph.addEdge("synthesize_node", StateGraph.END);
        return graph.compile(CompileConfig.builder().recursionLimit(24).build());
    }

    private CompiledGraph buildFixedWorkflowGraph() throws GraphStateException {
        StateGraph graph = new StateGraph("ITPilot-Fixed-Workflow", keyStrategyFactory());
        graph.addNode(DiagnosticAgent.ID, node_async((state, cfg) ->
                fixedSpecialistNode(DiagnosticAgent.ID, "收集设备、网络、VPN、DNS与历史故障状态", state, cfg)));
        graph.addNode(KnowledgeAgent.ID, node_async((state, cfg) ->
                fixedSpecialistNode(KnowledgeAgent.ID, "检索企业IT知识库中与当前请求和故障相关的手册", state, cfg)));
        graph.addNode(TicketAgent.ID, node_async((state, cfg) ->
                fixedSpecialistNode(TicketAgent.ID, "根据用户请求及诊断与手册结论处理或提议工单", state, cfg)));
        graph.addNode("synthesize_node", node_async(this::synthesizeNode));

        graph.addConditionalEdges(StateGraph.START,
                edge_async(state -> {
                    MultiAgentState current = readState(state);
                    if (current.approvalStatus() != null && "EXECUTED".equals(current.approvalStatus().state())) {
                        return "synthesize";
                    }
                    return DiagnosticAgent.ID;
                }),
                Map.of(DiagnosticAgent.ID, DiagnosticAgent.ID, "synthesize", "synthesize_node"));

        graph.addConditionalEdges(DiagnosticAgent.ID,
                edge_async(state -> AgentState.RUNNING.name()
                        .equals(state.value(KEY_RUN_STATE, String.class).orElse(""))
                        ? KnowledgeAgent.ID : "end"),
                Map.of(KnowledgeAgent.ID, KnowledgeAgent.ID, "end", StateGraph.END));

        graph.addConditionalEdges(KnowledgeAgent.ID,
                edge_async(state -> {
                    if (!AgentState.RUNNING.name().equals(state.value(KEY_RUN_STATE, String.class).orElse(""))) {
                        return "end";
                    }
                    MultiAgentState current = readState(state);
                    return shouldRunFixedTicket(current) ? TicketAgent.ID : "synthesize";
                }),
                Map.of(TicketAgent.ID, TicketAgent.ID, "synthesize", "synthesize_node", "end", StateGraph.END));

        graph.addConditionalEdges(TicketAgent.ID,
                edge_async(state -> AgentState.RUNNING.name()
                        .equals(state.value(KEY_RUN_STATE, String.class).orElse(""))
                        ? "synthesize" : "end"),
                Map.of("synthesize", "synthesize_node", "end", StateGraph.END));

        graph.addEdge("synthesize_node", StateGraph.END);
        return graph.compile(CompileConfig.builder().recursionLimit(16).build());
    }

    private Map<String, Object> supervisorNode(OverAllState overall, RunnableConfig config) throws Exception {
        MultiAgentRuntime runtime = runtime(config);
        MultiAgentState state = readState(overall);
        persistProgress(runtime, "supervisor", state);
        runtime.emitAgentTrace();

        List<String> missingRequired = TaskRequirements.missingRequiredAgents(state);
        boolean approvedDone = state.approvalStatus() != null && "EXECUTED".equals(state.approvalStatus().state())
                && missingRequired.isEmpty();
        boolean singleSpecialistDone = state.completedTasks() != null && state.completedTasks().size() == 1
                && state.lastDecision() != null && state.lastDecision().useLastAgentAnswer()
                && state.lastAgentAnswer() != null && !state.lastAgentAnswer().isBlank()
                && missingRequired.isEmpty();
        if (approvedDone || singleSpecialistDone) {
            String reason = approvedDone
                    ? "工单审批已执行且无剩余必需任务，直接进入最终汇总"
                    : "单一专业智能体已完成用户所需任务，直接采用结果汇总";
            var fastDecision = new MultiAgentState.SupervisorDecision(
                    state.lastDecision() != null ? state.lastDecision().complexity() : "SIMPLE",
                    approvedDone ? "审批后汇报" : "直接汇总",
                    "synthesize",
                    "汇总最终答案",
                    Map.of(),
                    "输出最终回答",
                    reason,
                    singleSpecialistDone,
                    null);
            MultiAgentState next = state.withDecision(fastDecision, null, false)
                    .withRunControl("supervisor", AgentState.RUNNING, null, null, null, state.finalAnswer());
            store.supervisorEvent(runtime.launch().run(), next.dispatchCount(), "synthesize",
                    "SYNTHESIZE", 0L, reason, Map.of("decision", fastDecision, "fastPath", true));
            persistProgress(runtime, "supervisor", next);
            runtime.emitAgentTrace();
            return Map.of(
                    KEY_STATE_JSON, json.writeValueAsString(next),
                    KEY_NEXT_NODE, "synthesize",
                    KEY_CURRENT_AGENT, "supervisor",
                    KEY_RUN_STATE, AgentState.RUNNING.name());
        }

        SupervisorAgent.RoutingResult routing = supervisor.decide(state, runtime);
        var decision = routing.decision();
        String target = decision.nextNode();

        if ("wait_user_input".equals(target)) {
            String question = (decision.question() != null && !decision.question().isBlank())
                    ? decision.question()
                    : "请补充设备编号、错误提示或工单编号以便继续处理。";
            MultiAgentState next = state.withDecision(decision, null, false)
                    .withRunControl("supervisor", AgentState.WAITING_USER_INPUT, null, null, question, null);
            store.supervisorEvent(runtime.launch().run(), next.dispatchCount(), "wait_user_input",
                    "WAITING_USER_INPUT", routing.elapsedMs(),
                    "主管请求补充信息：" + question, Map.of("decision", decision));
            persistProgress(runtime, "supervisor", next);
            runtime.emitAgentTrace();
            return Map.of(
                    KEY_STATE_JSON, json.writeValueAsString(next),
                    KEY_NEXT_NODE, "wait_user_input",
                    KEY_CURRENT_AGENT, "supervisor",
                    KEY_RUN_STATE, AgentState.WAITING_USER_INPUT.name());
        }

        if ("synthesize".equals(target)) {
            MultiAgentState next = state.withDecision(decision, null, false)
                    .withRunControl("supervisor", AgentState.RUNNING, null, null, null, state.finalAnswer());
            store.supervisorEvent(runtime.launch().run(), next.dispatchCount(), "synthesize",
                    "SYNTHESIZE", routing.elapsedMs(),
                    "主管决定结束调度并汇总结果：" + decision.reason(), Map.of("decision", decision));
            persistProgress(runtime, "supervisor", next);
            runtime.emitAgentTrace();
            return Map.of(
                    KEY_STATE_JSON, json.writeValueAsString(next),
                    KEY_NEXT_NODE, "synthesize",
                    KEY_CURRENT_AGENT, "supervisor",
                    KEY_RUN_STATE, AgentState.RUNNING.name());
        }

        String targetName = registry.get(target).descriptor().name();
        MultiAgentState next = state.withDecision(decision, routing.signature(), true)
                .withRunControl(target, AgentState.RUNNING, null, null, null, state.finalAnswer());
        store.supervisorEvent(runtime.launch().run(), next.dispatchCount(), target,
                "ROUTED", routing.elapsedMs(),
                "分配给 %s（%s）：%s".formatted(targetName, decision.goal(), decision.reason()),
                Map.of("decision", decision));
        store.handoffEvent(runtime.launch().run(), "supervisor", target,
                "supervisor → %s：%s".formatted(targetName, decision.goal()),
                Map.of("step", next.dispatchCount(), "parameters", decision.parameters(), "reason", decision.reason()));
        persistProgress(runtime, target, next);
        runtime.emitAgentTrace();
        return Map.of(
                KEY_STATE_JSON, json.writeValueAsString(next),
                KEY_NEXT_NODE, target,
                KEY_CURRENT_AGENT, target,
                KEY_DISPATCH_COUNT, next.dispatchCount(),
                KEY_EXECUTION_PATH, target,
                KEY_HANDOFF_LOGS, "supervisor->" + target + ":" + decision.goal(),
                KEY_RUN_STATE, AgentState.RUNNING.name());
    }

    private Map<String, Object> fixedSpecialistNode(String agentId, String goal,
                                                      OverAllState overall, RunnableConfig config) throws Exception {
        MultiAgentRuntime runtime = runtime(config);
        MultiAgentState state = readState(overall);
        var decision = new MultiAgentState.SupervisorDecision("FIXED", "固定工作流顺序执行", agentId, goal,
                Map.of(), "完成节点任务", "固定工作流阶段", false, null);
        MultiAgentState prepared = state.withDecision(decision, agentId + ":" + goal, true)
                .withRunControl(agentId, AgentState.RUNNING, null, null, null, state.finalAnswer());
        store.handoffEvent(runtime.launch().run(), "fixed_workflow", agentId,
                "固定流程进入 " + registry.get(agentId).descriptor().name(), Map.of("goal", goal));
        return executeSpecialist(agentId, prepared, goal, Map.of(), runtime);
    }

    private Map<String, Object> specialistNode(String agentId, OverAllState overall, RunnableConfig config)
            throws Exception {
        MultiAgentRuntime runtime = runtime(config);
        MultiAgentState state = readState(overall);
        String goal = state.currentGoal();
        Map<String, Object> params = state.lastDecision() != null && state.lastDecision().parameters() != null
                ? state.lastDecision().parameters() : Map.of();
        return executeSpecialist(agentId, state, goal, params, runtime);
    }

    private Map<String, Object> executeSpecialist(String agentId, MultiAgentState state, String goal,
                                                  Map<String, Object> params, MultiAgentRuntime runtime)
            throws Exception {
        runtime.checkCancellation();
        ExecutionGuard.requireTaskRemaining(runtime.deadline());
        ItAgent agent = registry.get(agentId);
        persistProgress(runtime, agentId, state);
        runtime.emitAgentTrace();

        AgentOutput output = agent.execute(state, goal, params, runtime);
        MultiAgentState updated = mergeOutput(state, goal, params, output);
        store.agentEvent(runtime.launch().run(), agentId, output.state().name(), output.elapsedMs(),
                output.summary(), Map.of("agentName", output.agentName(), "elapsedMs", output.elapsedMs()));

        if (output.state() == AgentState.WAITING_USER_INPUT) {
            MultiAgentState waiting = updated.withRunControl(agentId, AgentState.WAITING_USER_INPUT,
                    null, null, output.question(), null);
            persistProgress(runtime, agentId, waiting);
            runtime.emitAgentTrace();
            return Map.of(
                    KEY_STATE_JSON, json.writeValueAsString(waiting),
                    KEY_CURRENT_AGENT, agentId,
                    KEY_RUN_STATE, AgentState.WAITING_USER_INPUT.name());
        }

        if (output.state() == AgentState.WAITING_APPROVAL) {
            runtime.setPendingApproval(output.approval());
            MultiAgentState waiting = updated.withRunControl(agentId, AgentState.WAITING_APPROVAL,
                    null, null, null, null);
            persistProgress(runtime, agentId, waiting);
            runtime.emitAgentTrace();
            return Map.of(
                    KEY_STATE_JSON, json.writeValueAsString(waiting),
                    KEY_CURRENT_AGENT, agentId,
                    KEY_RUN_STATE, AgentState.WAITING_APPROVAL.name());
        }

        store.handoffEvent(runtime.launch().run(), agentId, "supervisor",
                "%s → supervisor：%s".formatted(output.agentName(), output.summary()),
                Map.of("elapsedMs", output.elapsedMs()));
        MultiAgentState running = updated.withRunControl("supervisor", AgentState.RUNNING,
                null, null, null, updated.finalAnswer());
        persistProgress(runtime, "supervisor", running);
        runtime.emitAgentTrace();
        return Map.of(
                KEY_STATE_JSON, json.writeValueAsString(running),
                KEY_CURRENT_AGENT, "supervisor",
                KEY_HANDOFF_LOGS, agentId + "->supervisor:" + output.summary(),
                KEY_RUN_STATE, AgentState.RUNNING.name());
    }

    private Map<String, Object> synthesizeNode(OverAllState overall, RunnableConfig config) throws Exception {
        MultiAgentRuntime runtime = runtime(config);
        MultiAgentState state = readState(overall);
        persistProgress(runtime, "supervisor", state);
        runtime.emitAgentTrace();

        long started = System.nanoTime();
        String answer = supervisor.synthesize(state, runtime);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        MultiAgentState completed = state.withRunControl(null, AgentState.COMPLETED, null, null, null, answer);
        store.supervisorEvent(runtime.launch().run(), completed.dispatchCount(), "synthesize",
                "COMPLETED", elapsedMs, "汇总最终结果完成", null);
        persistProgress(runtime, null, completed);
        runtime.emitAgentTrace();
        return Map.of(
                KEY_STATE_JSON, json.writeValueAsString(completed),
                KEY_FINAL_ANSWER, answer,
                KEY_RUN_STATE, AgentState.COMPLETED.name());
    }

    @SuppressWarnings("unchecked")
    private MultiAgentState mergeOutput(MultiAgentState state, String goal, Map<String, Object> params, AgentOutput output) {
        var b = state.toBuilder();
        List<String> toolsUsed = output.executedTools() == null ? List.of()
                : output.executedTools().stream().map(TicketTools.Call::name).toList();
        int stepNo = state.completedTasks() == null ? 1 : state.completedTasks().size() + 1;
        b.addCompletedTask(new TaskRecord(stepNo, output.agentId(), output.agentName(), goal,
                output.state().name(), output.summary(), output.elapsedMs(), toolsUsed));
        String reason = state.lastDecision() != null ? state.lastDecision().reason() : "";
        b.addHandoff(new HandoffRecord(stepNo, "supervisor", output.agentId(), goal, reason,
                params, output.summary(), output.elapsedMs()));
        b.lastAgentId(output.agentId());
        if (output.answerText() != null && !output.answerText().isBlank()) {
            b.lastAgentAnswer(output.answerText());
        }
        if (output.structuredData() != null) {
            if (output.structuredData().get("deviceInfo") instanceof Map<?, ?> dev) {
                b.putDeviceInfo((Map<String, Object>) dev);
            }
            if (output.structuredData().get("ragEvidence") instanceof RagEvidence rag) {
                b.ragEvidence(rag);
            }
            if (output.structuredData().get("mcpResults") instanceof List<?> mcp) {
                b.addMcpResults((List<McpResult>) mcp);
            }
            if (output.structuredData().get("diagnosis") instanceof DiagnosisReport diag) {
                b.diagnosis(diag);
            }
            if (output.structuredData().get("ticketInfo") instanceof TicketInfo ticket) {
                b.ticketInfo(ticket);
            }
            if (output.structuredData().get("approvalStatus") instanceof ApprovalInfo approval) {
                b.approvalStatus(approval);
            }
        }
        return b.build();
    }

    private void persistProgress(MultiAgentRuntime runtime, String currentAgent, MultiAgentState state) {
        runtime.setLatestState(state);
        store.updateMultiAgentProgress(runtime.launch().run(), currentAgent,
                state.dispatchCount(), runtime.totalRounds(), runtime.totalCalls(), state);
    }

    private static boolean shouldRunFixedTicket(MultiAgentState state) {
        String req = state.originalRequest() == null ? "" : state.originalRequest();
        return req.contains("工单") || req.contains("IT-") || req.toLowerCase(java.util.Locale.ROOT).contains("ticket");
    }

    private MultiAgentState readState(OverAllState overall) {
        String raw = overall.value(KEY_STATE_JSON, String.class)
                .orElseThrow(() -> new IllegalStateException("Missing MultiAgentState in OverAllState"));
        return json.readValue(raw, MultiAgentState.class);
    }

    private static MultiAgentRuntime runtime(RunnableConfig config) {
        return config.metadata(RUNTIME_KEY)
                .filter(MultiAgentRuntime.class::isInstance)
                .map(MultiAgentRuntime.class::cast)
                .orElseThrow(() -> new IllegalStateException("Missing MultiAgentRuntime in RunnableConfig"));
    }

    private static KeyStrategyFactory keyStrategyFactory() {
        return () -> Map.<String, KeyStrategy>of(
                KEY_STATE_JSON, new ReplaceStrategy(),
                KEY_NEXT_NODE, new ReplaceStrategy(),
                KEY_CURRENT_AGENT, new ReplaceStrategy(),
                KEY_DISPATCH_COUNT, new ReplaceStrategy(),
                KEY_EXECUTION_PATH, new AppendStrategy(),
                KEY_HANDOFF_LOGS, new AppendStrategy(),
                KEY_FINAL_ANSWER, new ReplaceStrategy(),
                KEY_RUN_STATE, new ReplaceStrategy());
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cur = Exceptions.unwrap(error);
        while ((cur instanceof GraphRunnerException || cur instanceof CompletionException) && cur.getCause() != null) {
            cur = Exceptions.unwrap(cur.getCause());
        }
        return cur;
    }
}
