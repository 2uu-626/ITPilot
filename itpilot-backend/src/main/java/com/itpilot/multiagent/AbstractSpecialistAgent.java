package com.itpilot.multiagent;

import com.itpilot.agent.AgentExecutor;
import com.itpilot.agent.TimeoutPolicy;
import com.itpilot.agent.ToolRegistry;
import com.itpilot.model.ModelTaskRole;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.ai.chat.messages.Message;

/**
 * Shared ReAct runner for specialist agents, delegating inner tool execution and
 * guards to the existing {@link AgentExecutor}.
 */
abstract class AbstractSpecialistAgent implements ItAgent {
    protected record ReActResult(AgentExecutor.ExecutionOutcome outcome, String answerText, long elapsedMs) {}

    private final AgentExecutor executor;
    protected final TimeoutPolicy timeouts;

    protected AbstractSpecialistAgent(AgentExecutor executor, TimeoutPolicy timeouts) {
        this.executor = executor;
        this.timeouts = timeouts == null ? TimeoutPolicy.defaults() : timeouts;
    }

    protected ReActResult runReAct(List<Message> messages, MultiAgentRuntime runtime) throws Exception {
        return runReAct(messages, runtime, null, ModelTaskRole.KNOWLEDGE_AGENT);
    }

    protected ReActResult runReAct(List<Message> messages, MultiAgentRuntime runtime,
                                   Set<String> scopedTools, ModelTaskRole role) throws Exception {
        var desc = descriptor();
        Set<String> effectiveTools = intersectAllowed(desc.allowedTools(), scopedTools);
        ModelTaskRole effectiveRole = role == null ? ModelTaskRole.KNOWLEDGE_AGENT : role;
        var buffer = new StringBuilder();
        long started = System.nanoTime();
        int maxRounds = Math.min(desc.limits().maxRounds(), timeouts.maxRounds());
        var context = new AgentExecutor.Context(
                runtime.launch(),
                messages,
                runtime.deadline(),
                (history, defs) -> runtime.callModel(effectiveRole, desc.id(), history, defs, false, false, text -> {}),
                runtime::checkCancellation,
                () -> !buffer.isEmpty(),
                buffer::append,
                runtime::emitTool,
                runtime::emitAgentTrace,
                runtime::compactObservation,
                runtime.localDemo());
        var options = new AgentExecutor.Options(
                desc.id(),
                effectiveTools,
                desc.limits().allowUserInput(),
                maxRounds,
                desc.limits().maxCalls(),
                false,
                runtime.totalRounds(),
                runtime.totalCalls());
        var outcome = executor.execute(context, options);
        runtime.addUsageCounts(outcome.roundsUsed(), outcome.callsUsed());
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        String text = (outcome.finalText() != null && !outcome.finalText().isBlank())
                ? outcome.finalText()
                : buffer.toString();
        return new ReActResult(outcome, text, elapsedMs);
    }

    private static Set<String> intersectAllowed(Set<String> baseAllowed, Set<String> scoped) {
        if (scoped == null || scoped.isEmpty()) {
            return baseAllowed;
        }
        var result = new LinkedHashSet<String>();
        for (String tool : scoped) {
            if (ToolRegistry.isAllowed(baseAllowed, tool)) {
                result.add(tool);
            }
        }
        return result.isEmpty() ? baseAllowed : Set.copyOf(result);
    }
}
