package com.itpilot.multiagent;

import com.itpilot.agent.AgentStore.Launch;
import com.itpilot.memory.ContextManager;
import com.itpilot.model.ModelClient;
import com.itpilot.model.ModelTaskRole;
import com.itpilot.rag.context.RagContext;
import com.itpilot.tool.TicketTools;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;

/**
 * Per-request transient runtime callbacks and budget handles passed via Spring AI Alibaba
 * {@code RunnableConfig} metadata so non-serializable handles stay outside {@code OverAllState}.
 */
public final class MultiAgentRuntime {
    @FunctionalInterface
    public interface PromptRunner {
        ChatResponse run(List<Message> messages, List<ToolCallback> tools, boolean streamToClient,
                         Consumer<String> onDelta) throws Exception;
    }

    @FunctionalInterface
    public interface RolePromptRunner {
        ChatResponse run(ModelTaskRole role, String agentName, List<Message> messages, List<ToolCallback> tools,
                         boolean streamToClient, boolean structuredOutput, Consumer<String> onDelta) throws Exception;
    }

    private final Launch launch;
    private final ModelClient.Session session;
    private final ContextManager.Plan contextPlan;
    private final String memorySummary;
    private final long deadline;
    private final boolean localDemo;
    private final Runnable checkCancellation;
    private final RolePromptRunner promptRunner;
    private final Consumer<String> streamDelta;
    private final Consumer<TicketTools.Call> emitTool;
    private final Consumer<RagContext.Trace> emitSources;
    private final Runnable emitAgentTrace;
    private final UnaryOperator<String> compactObservation;
    private final AtomicInteger totalRounds;
    private final AtomicInteger totalCalls;
    private final AtomicInteger modelCallCount = new AtomicInteger(0);
    private final StringBuilder streamedText = new StringBuilder();
    private volatile TicketTools.Call pendingApproval;
    private volatile MultiAgentState latestState;

    public MultiAgentRuntime(
            Launch launch,
            ModelClient.Session session,
            ContextManager.Plan contextPlan,
            String memorySummary,
            long deadline,
            boolean localDemo,
            Runnable checkCancellation,
            PromptRunner promptRunner,
            Consumer<String> streamDelta,
            Consumer<TicketTools.Call> emitTool,
            Consumer<RagContext.Trace> emitSources,
            Runnable emitAgentTrace,
            UnaryOperator<String> compactObservation) {
        this(launch, session, contextPlan, memorySummary, deadline, localDemo, checkCancellation,
                (role, agentName, msgs, tools, stream, structured, onDelta) ->
                        promptRunner.run(msgs, tools, stream, onDelta),
                streamDelta, emitTool, emitSources, emitAgentTrace, compactObservation);
    }

    public MultiAgentRuntime(
            Launch launch,
            ModelClient.Session session,
            ContextManager.Plan contextPlan,
            String memorySummary,
            long deadline,
            boolean localDemo,
            Runnable checkCancellation,
            RolePromptRunner promptRunner,
            Consumer<String> streamDelta,
            Consumer<TicketTools.Call> emitTool,
            Consumer<RagContext.Trace> emitSources,
            Runnable emitAgentTrace,
            UnaryOperator<String> compactObservation) {
        this.launch = launch;
        this.session = session;
        this.contextPlan = contextPlan;
        this.memorySummary = memorySummary == null ? "" : memorySummary;
        this.deadline = deadline;
        this.localDemo = localDemo;
        this.checkCancellation = checkCancellation;
        this.promptRunner = promptRunner;
        this.streamDelta = streamDelta;
        this.emitTool = emitTool;
        this.emitSources = emitSources;
        this.emitAgentTrace = emitAgentTrace;
        this.compactObservation = compactObservation;
        this.totalRounds = new AtomicInteger(launch == null ? 0 : launch.run().rounds());
        this.totalCalls = new AtomicInteger(launch == null ? 0 : launch.run().calls());
    }

    public Launch launch() { return launch; }
    public ModelClient.Session session() { return session; }
    public ContextManager.Plan contextPlan() { return contextPlan; }
    public String memorySummary() { return memorySummary; }
    public long deadline() { return deadline; }
    public boolean localDemo() { return localDemo; }
    public void checkCancellation() { checkCancellation.run(); }

    public ChatResponse callModel(List<Message> messages, List<ToolCallback> tools,
                                  boolean streamToClient, Consumer<String> onDelta) throws Exception {
        return callModel(ModelTaskRole.FINAL_SYNTHESIS, "supervisor", messages, tools, streamToClient, false, onDelta);
    }

    public ChatResponse callModel(ModelTaskRole role, String agentName, List<Message> messages,
                                  List<ToolCallback> tools, boolean streamToClient, boolean structuredOutput,
                                  Consumer<String> onDelta) throws Exception {
        modelCallCount.incrementAndGet();
        return promptRunner.run(role, agentName, messages, tools, streamToClient, structuredOutput, onDelta);
    }

    public void appendDelta(String text) {
        if (text == null || text.isEmpty()) return;
        synchronized (streamedText) {
            streamedText.append(text);
        }
        streamDelta.accept(text);
    }

    public String streamedText() {
        synchronized (streamedText) {
            return streamedText.toString();
        }
    }

    public void emitTool(TicketTools.Call call) { emitTool.accept(call); }
    public void emitSources(RagContext.Trace trace) { emitSources.accept(trace); }
    public void emitAgentTrace() { emitAgentTrace.run(); }
    public String compactObservation(String payload) { return compactObservation.apply(payload); }
    public int totalRounds() { return totalRounds.get(); }
    public int totalCalls() { return totalCalls.get(); }
    public void addUsageCounts(int rounds, int calls) {
        totalRounds.addAndGet(rounds);
        totalCalls.addAndGet(calls);
    }
    public int modelCallCount() { return modelCallCount.get(); }
    public TicketTools.Call pendingApproval() { return pendingApproval; }
    public void setPendingApproval(TicketTools.Call approval) { this.pendingApproval = approval; }
    public MultiAgentState latestState() { return latestState; }
    public void setLatestState(MultiAgentState state) { this.latestState = state; }
}
