package com.itpilot.agent;

import com.itpilot.agent.AgentStore.Launch;
import com.itpilot.rag.pipeline.AgentKnowledgeTool;
import com.itpilot.tool.TicketTools;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AgentExecutor {
    @FunctionalInterface
    public interface ModelTurn {
        ChatResponse decide(List<Message> messages, List<ToolCallback> tools) throws Exception;
    }

    public record Context(Launch launch, List<Message> messages, long deadline, ModelTurn model,
                          Runnable checkCancellation, BooleanSupplier hasAnswer, Consumer<String> answer,
                          Consumer<TicketTools.Call> toolEvent, Runnable traceEvent, UnaryOperator<String> compactObservation,
                          boolean localDemo) {}

    public record Result(AgentState state, TicketTools.Call approval, String summary) {}

    public record Options(String agentId, Set<String> allowedTools, boolean allowUserInput,
                          int maxRounds, int maxCalls, boolean emitPauseText, int initialRounds, int initialCalls) {
        public static Options singleAgent(int initialRounds, int initialCalls) {
            return new Options(null, null, true, ExecutionGuard.MAX_ROUNDS, ExecutionGuard.MAX_CALLS,
                    true, initialRounds, initialCalls);
        }
    }

    public record ExecutionOutcome(AgentState state, TicketTools.Call approval, String summary,
                                   String finalText, String userQuestion, List<TicketTools.Call> toolCalls,
                                   int roundsUsed, int callsUsed, FailureKind lastToolFailureKind) {}

    private final AgentStore store;
    private final ToolRegistry registry;
    private final ToolExecutor tools;
    private final ExecutorService parallelReadPool = Executors.newVirtualThreadPerTaskExecutor();

    public AgentExecutor(AgentStore store, ToolRegistry registry, ToolExecutor tools) {
        this.store = store;
        this.registry = registry;
        this.tools = tools;
    }

    @PreDestroy
    void shutdown() {
        parallelReadPool.shutdownNow();
    }

    public Result execute(Context context) throws Exception {
        var run = context.launch().run();
        var outcome = execute(context, Options.singleAgent(run.rounds(), run.calls()));
        return new Result(outcome.state(), outcome.approval(), outcome.summary());
    }

    public ExecutionOutcome execute(Context context, Options options) throws Exception {
        var launch = context.launch();
        var registered = registry.availableFor(launch.turn(), context.localDemo(),
                options.allowedTools(), options.allowUserInput());
        var definitions = registered.stream().map(ToolRegistry.Tool::callback).toList();
        var messages = new ArrayList<>(context.messages());
        var executedTools = new ArrayList<TicketTools.Call>();
        FailureKind lastToolFailure = null;
        boolean singleMode = options.agentId() == null;
        int totalCalls = options.initialCalls();
        int localCalls = 0;
        int startRound = singleMode ? options.initialRounds() + 1 : 1;
        int maxRound = options.maxRounds();
        int roundsUsed = 0;
        int executedSuccessCount = 0;
        int consecutiveNoProgressRounds = 0;

        for (int round = startRound; round <= maxRound; round++) {
            context.checkCancellation().run();
            ExecutionGuard.requireTaskRemaining(context.deadline());
            roundsUsed++;
            int persistedRound = singleMode ? round : options.initialRounds() + roundsUsed;
            store.progress(launch.run(), persistedRound, totalCalls);

            // Prevent infinite duplicate/invalid-schema loops once useful observations already exist.
            boolean convergeNoProgress = executedSuccessCount > 0 && consecutiveNoProgressRounds >= 2;
            ChatResponse response = context.model().decide(
                    convergeNoProgress ? withFinalConvergenceHint(messages) : messages,
                    convergeNoProgress ? List.of() : definitions);
            if (!response.hasToolCalls()) {
                String text = response.getResult() == null ? "" : response.getResult().getOutput().getText();
                if (!context.hasAnswer().getAsBoolean() && (text == null || text.isBlank())) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型没有返回可显示的文本");
                }
                return new ExecutionOutcome(AgentState.COMPLETED, null, "任务完成",
                        text == null ? "" : text, null, List.copyOf(executedTools),
                        roundsUsed, localCalls, lastToolFailure);
            }
            var assistant = response.getResult().getOutput();
            var toolCalls = assistant.getToolCalls();
            int batchSize = toolCalls.size();
            if (round == maxRound || localCalls + batchSize > options.maxCalls()) {
                break;
            }

            var observations = new ArrayList<ToolResponseMessage.ToolResponse>();
            int roundExecutedCount = 0;
            int idx = 0;
            while (idx < batchSize) {
                int parallelEnd = findParallelReadGroupEnd(toolCalls, idx, registered, options.allowedTools());
                int groupSize = parallelEnd - idx;
                if (groupSize >= 2) {
                    context.checkCancellation().run();
                    totalCalls += groupSize;
                    localCalls += groupSize;
                    store.progress(launch.run(), persistedRound, totalCalls);

                    List<AssistantMessage.ToolCall> slice = toolCalls.subList(idx, parallelEnd);
                    List<ToolExecutor.Result> steps = executeParallelGroup(
                            launch, persistedRound, options, registered, slice, context.deadline(), context.checkCancellation());
                    for (int k = 0; k < slice.size(); k++) {
                        context.checkCancellation().run();
                        var call = slice.get(k);
                        var step = steps.get(k);
                        if (step.failureKind() != null) {
                            lastToolFailure = step.failureKind();
                        }
                        if (step.question() != null) {
                            if (options.emitPauseText()) {
                                context.answer().accept("\n\n" + step.question());
                            }
                            return new ExecutionOutcome(AgentState.WAITING_USER_INPUT, null, "等待用户补充信息",
                                    "", step.question(), List.copyOf(executedTools),
                                    roundsUsed, localCalls, lastToolFailure);
                        }
                        if (step.call() != null) {
                            executedTools.add(step.call());
                            if ("EXECUTED".equals(step.call().state())) {
                                roundExecutedCount++;
                                executedSuccessCount++;
                            }
                            if ("PENDING".equals(step.call().state())) {
                                if (options.emitPauseText()) {
                                    context.answer().accept("\n\n工单申请等待人工确认，请查看下方操作卡。");
                                }
                                return new ExecutionOutcome(AgentState.WAITING_APPROVAL, step.call(), "等待人工确认",
                                        "", null, List.copyOf(executedTools),
                                        roundsUsed, localCalls, lastToolFailure);
                            }
                            context.toolEvent().accept(step.call());
                        }
                        context.traceEvent().run();
                        observations.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                                context.compactObservation().apply(step.observation())));
                    }
                    idx = parallelEnd;
                } else {
                    var call = toolCalls.get(idx);
                    context.checkCancellation().run();
                    totalCalls++;
                    localCalls++;
                    store.progress(launch.run(), persistedRound, totalCalls);
                    ToolExecutor.Result step = tools.execute(launch, persistedRound, options.agentId(),
                            registered, options.allowedTools(), call, context.deadline());
                    context.checkCancellation().run();
                    if (step.failureKind() != null) {
                        lastToolFailure = step.failureKind();
                    }
                    if (step.question() != null) {
                        if (options.emitPauseText()) {
                            context.answer().accept("\n\n" + step.question());
                        }
                        return new ExecutionOutcome(AgentState.WAITING_USER_INPUT, null, "等待用户补充信息",
                                "", step.question(), List.copyOf(executedTools),
                                roundsUsed, localCalls, lastToolFailure);
                    }
                    if (step.call() != null) {
                        executedTools.add(step.call());
                        if ("EXECUTED".equals(step.call().state())) {
                            roundExecutedCount++;
                            executedSuccessCount++;
                        }
                        if ("PENDING".equals(step.call().state())) {
                            if (options.emitPauseText()) {
                                context.answer().accept("\n\n工单申请等待人工确认，请查看下方操作卡。");
                            }
                            return new ExecutionOutcome(AgentState.WAITING_APPROVAL, step.call(), "等待人工确认",
                                    "", null, List.copyOf(executedTools),
                                    roundsUsed, localCalls, lastToolFailure);
                        }
                        context.toolEvent().accept(step.call());
                    }
                    context.traceEvent().run();
                    observations.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                            context.compactObservation().apply(step.observation())));
                    idx++;
                }
            }
            if (roundExecutedCount > 0) {
                consecutiveNoProgressRounds = 0;
            } else {
                consecutiveNoProgressRounds++;
            }
            messages.add(assistant);
            messages.add(ToolResponseMessage.builder().responses(observations).build());
        }
        String limitMsg = singleMode
                ? "本次工具调用达到上限，请分成多个问题"
                : "智能体达到最大执行轮次或调用上限，请缩小问题范围";
        throw new AgentFailureException(FailureKind.MAX_ROUNDS_EXCEEDED, limitMsg);
    }

    private List<ToolExecutor.Result> executeParallelGroup(
            Launch launch,
            int persistedRound,
            Options options,
            List<ToolRegistry.Tool> registered,
            List<AssistantMessage.ToolCall> slice,
            long deadline,
            Runnable checkCancellation
    ) throws Exception {
        List<Future<ToolExecutor.Result>> futures = new ArrayList<>(slice.size());
        for (var call : slice) {
            futures.add(parallelReadPool.submit(() -> tools.execute(
                    launch, persistedRound, options.agentId(), registered, options.allowedTools(), call, deadline)));
        }
        var results = new ArrayList<ToolExecutor.Result>(slice.size());
        try {
            for (var future : futures) {
                checkCancellation.run();
                results.add(future.get());
            }
            return results;
        } catch (InterruptedException | RuntimeException error) {
            futures.forEach(f -> f.cancel(true));
            throw error;
        } catch (ExecutionException error) {
            futures.forEach(f -> f.cancel(true));
            Throwable cause = error.getCause();
            if (cause instanceof Exception ex) throw ex;
            if (cause instanceof Error err) throw err;
            throw new RuntimeException(cause);
        }
    }

    private static int findParallelReadGroupEnd(
            List<AssistantMessage.ToolCall> calls,
            int start,
            List<ToolRegistry.Tool> registered,
            Set<String> allowedPatterns
    ) {
        var seenSignatures = new HashSet<String>();
        boolean seenKnowledge = false;
        int end = start;
        while (end < calls.size()) {
            var call = calls.get(end);
            if (!isParallelSafeRead(call, registered, allowedPatterns)) {
                break;
            }
            if (AgentKnowledgeTool.NAME.equals(call.name())) {
                if (seenKnowledge) break;
                seenKnowledge = true;
            }
            String key = call.name() + "|" + (call.arguments() == null ? "" : call.arguments().strip());
            if (!seenSignatures.add(key)) {
                break;
            }
            end++;
        }
        return end;
    }

    private static boolean isParallelSafeRead(
            AssistantMessage.ToolCall call,
            List<ToolRegistry.Tool> registered,
            Set<String> allowedPatterns
    ) {
        if (call.name() == null || (allowedPatterns != null && !ToolRegistry.isAllowed(allowedPatterns, call.name()))) {
            return false;
        }
        return registered.stream()
                .filter(entry -> entry.name().equals(call.name()))
                .findFirst()
                .map(entry -> entry.kind() == ToolRegistry.Kind.READ)
                .orElse(false);
    }

    private static List<Message> withFinalConvergenceHint(List<Message> messages) {
        var copy = new ArrayList<>(messages);
        copy.add(new UserMessage("你已连续两轮未产生新的有效工具调用，请立即停止调用任何工具，直接依据已取得的真实观察结果输出最终结论。"));
        return copy;
    }
}
