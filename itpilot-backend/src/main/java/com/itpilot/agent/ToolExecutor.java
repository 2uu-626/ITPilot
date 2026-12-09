package com.itpilot.agent;

import com.itpilot.agent.AgentStore.Launch;
import com.itpilot.rag.pipeline.AgentKnowledgeTool;
import com.itpilot.tool.TicketTools;
import jakarta.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Component
public class ToolExecutor {
    public record Result(String observation, TicketTools.Call call, String question, FailureKind failureKind) {
        public Result(String observation, TicketTools.Call call, String question) {
            this(observation, call, question, null);
        }
    }

    private static final String UNAVAILABLE = "工单工具暂时无法执行";
    private final AgentStore store;
    private final TicketTools tickets;
    private final ExecutionGuard guard;
    private final ObjectMapper json;
    private final TimeoutPolicy timeouts;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    ToolExecutor(AgentStore store, TicketTools tickets, ExecutionGuard guard, ObjectMapper json) {
        this(store, tickets, guard, json, TimeoutPolicy.defaults());
    }

    @Autowired
    public ToolExecutor(AgentStore store, TicketTools tickets, ExecutionGuard guard, ObjectMapper json,
                        TimeoutPolicy timeouts) {
        this.store = store;
        this.tickets = tickets;
        this.guard = guard;
        this.json = json;
        this.timeouts = timeouts == null ? TimeoutPolicy.defaults() : timeouts;
    }

    public Result execute(Launch launch, int round, List<ToolRegistry.Tool> tools,
                          AssistantMessage.ToolCall call, long deadline)
            throws InterruptedException, TimeoutException {
        return execute(launch, round, null, tools, null, call, deadline);
    }

    public Result execute(Launch launch, int round, String agentName, List<ToolRegistry.Tool> tools,
                          Set<String> allowedPatterns, AssistantMessage.ToolCall call, long deadline)
            throws InterruptedException, TimeoutException {
        if (allowedPatterns != null && !ToolRegistry.isAllowed(allowedPatterns, call.name())) {
            return fail(launch, round, agentName, call.name(), 0, 0,
                    "当前智能体无权调用工具: " + call.name(), null, "FAILED", FailureKind.TOOL_PERMISSION_DENIED);
        }
        var tool = tools.stream().filter(entry -> entry.name().equals(call.name())).findFirst().orElse(null);
        if (tool == null) {
            String missingName = call.name() == null || call.name().isBlank() ? "unknown" : call.name();
            return fail(launch, round, agentName, missingName, 0, 0,
                    "工具不在允许列表中", null, "FAILED", FailureKind.TOOL_PERMISSION_DENIED);
        }
        ExecutionGuard.Arguments arguments;
        try {
            arguments = guard.arguments(tool, call.arguments());
        } catch (RuntimeException error) {
            return fail(launch, round, agentName, tool.name(), 0, 0,
                    publicError(error, "工具参数不是有效的JSON对象"), null, "FAILED", FailureKind.UNKNOWN);
        }
        if (store.repeated(launch.run().id(), arguments.fingerprint())) {
            return fail(launch, round, agentName, tool.name(), 0, 0,
                    "该工具已用相同参数执行，使用已有结果继续", null, "DUPLICATE", null);
        }

        long timeoutMs = AgentKnowledgeTool.NAME.equals(tool.name()) ? timeouts.ragToolMs() : timeouts.toolMs();
        long taskRemaining = ExecutionGuard.requireTaskRemaining(deadline);
        long toolDeadline = System.nanoTime() + Math.min(taskRemaining, TimeUnit.MILLISECONDS.toNanos(timeoutMs));
        for (int attempt = 1; ; attempt++) {
            long started = System.nanoTime();
            Future<String> future = workers.submit(() -> tool.callback().call(arguments.json()));
            try {
                long waitNanos = Math.max(1L, toolDeadline - System.nanoTime());
                String observation = future.get(waitNanos, TimeUnit.NANOSECONDS);
                long elapsed = millisSince(started);
                if (tool.kind() == ToolRegistry.Kind.USER_INPUT) {
                    String question = json.readValue(observation, ToolRegistry.UserInput.class).question();
                    store.step(launch.run(), round, agentName, tool.name(), null, "WAITING_USER_INPUT",
                            attempt, elapsed, "已向用户请求补充信息", arguments.fingerprint(), null);
                    return new Result(observation, null, question, null);
                }
                var reported = json.readValue(observation, TicketTools.Call.class);
                String summary = "PENDING".equals(reported.state()) ? "等待人工确认" : "已获得业务结果";
                FailureKind reportedFailure = null;
                if ("FAILED".equals(reported.state())) {
                    summary = reported.result().path("message").asText(UNAVAILABLE);
                    reportedFailure = FailureKind.fromName(reported.result().path("failureKind").asText(null));
                }
                Map<String, Object> detail = reportedFailure == null ? null : Map.of("failureKind", reportedFailure.name());
                store.step(launch.run(), round, agentName, tool.name(), reported.id(), reported.state(),
                        attempt, elapsed, summary, arguments.fingerprint(), detail);
                return new Result(observation, reported, null, reportedFailure);
            } catch (TimeoutException error) {
                future.cancel(true);
                ExecutionGuard.requireTaskRemaining(deadline);
                return fail(launch, round, agentName, tool.name(), attempt, millisSince(started),
                        "工具执行超时", arguments.fingerprint(), "FAILED", FailureKind.TOOL_EXECUTION_TIMEOUT);
            } catch (InterruptedException error) {
                future.cancel(true);
                throw error;
            } catch (ExecutionException error) {
                String reason = publicError(error, UNAVAILABLE);
                if (attempt == 1 && tool.kind() == ToolRegistry.Kind.READ && transientFailure(error)
                        && toolDeadline - System.nanoTime() > TimeUnit.MILLISECONDS.toNanos(100)) {
                    store.step(launch.run(), round, agentName, tool.name(), null, "RETRYING",
                            attempt, millisSince(started), "只读工具遇到暂时错误，重试一次", null, null);
                    continue;
                }
                return fail(launch, round, agentName, tool.name(), attempt, millisSince(started),
                        reason, arguments.fingerprint(), "FAILED", FailureKind.UNKNOWN);
            }
        }
    }

    private Result fail(Launch launch, int round, String agentName, String name, int attempt, long elapsed,
                        String reason, String fingerprint, String state, FailureKind failureKind) {
        String kindName = failureKind == null ? null : failureKind.name();
        var failed = kindName == null
                ? tickets.failed(launch.turn(), name, reason)
                : tickets.failed(launch.turn(), name, reason, kindName);
        if (failed == null) {
            failed = tickets.failed(launch.turn(), name, reason);
        }
        Map<String, Object> detail = kindName == null ? null : Map.of("failureKind", kindName);
        store.step(launch.run(), round, agentName, name, failed.id(), state, attempt, elapsed, reason, fingerprint, detail);
        var obs = new LinkedHashMap<String, Object>();
        obs.put("state", state);
        obs.put("message", reason);
        if (kindName != null) obs.put("failureKind", kindName);
        return new Result(json.writeValueAsString(obs), failed, null, failureKind);
    }

    private static String publicError(Throwable error, String fallback) {
        for (Throwable cause = error; cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            if (cause instanceof ResponseStatusException status && status.getReason() != null
                    && status.getStatusCode().is4xxClientError()) return status.getReason();
        }
        return fallback;
    }

    private static boolean transientFailure(Throwable error) {
        for (Throwable cause = error; cause != null && cause != cause.getCause(); cause = cause.getCause()) {
            if (cause instanceof TransientDataAccessException || cause instanceof RecoverableDataAccessException) return true;
        }
        return false;
    }

    private static long millisSince(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    @PreDestroy
    void shutdown() {
        workers.shutdownNow();
    }
}
