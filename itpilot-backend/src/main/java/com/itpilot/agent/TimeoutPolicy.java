package com.itpilot.agent;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Central configurable timeout and execution budget policy distinguishing model,
 * MCP, tool, and overall multi-agent task limits.
 */
@Component
public class TimeoutPolicy {
    public static final long DEFAULT_MODEL_CONNECT_MS = 10_000L;
    public static final long DEFAULT_MODEL_READ_MS = 60_000L;
    public static final long DEFAULT_MODEL_CALL_MS = 90_000L;
    public static final long DEFAULT_MCP_CONNECT_MS = 1_200L;
    public static final long DEFAULT_MCP_CALL_MS = 3_500L;
    public static final long DEFAULT_TOOL_MS = 5_000L;
    public static final long DEFAULT_RAG_TOOL_MS = 18_000L;
    public static final long DEFAULT_TASK_MS = 420_000L;
    public static final int DEFAULT_MAX_DISPATCHES = 6;
    public static final int DEFAULT_MAX_ROUNDS = 6;

    private final long modelConnectMs;
    private final long modelReadMs;
    private final long modelCallMs;
    private final long mcpConnectMs;
    private final long mcpCallMs;
    private final long toolMs;
    private final long ragToolMs;
    private final long taskMs;
    private final int maxDispatches;
    private final int maxRounds;

    @Autowired
    public TimeoutPolicy(Environment env) {
        this(
                readLong(env, "ITPILOT_MODEL_CONNECT_TIMEOUT_MS", DEFAULT_MODEL_CONNECT_MS, 200L, 120_000L),
                readLong(env, "ITPILOT_MODEL_READ_TIMEOUT_MS", DEFAULT_MODEL_READ_MS, 300L, 300_000L),
                readLong(env, "ITPILOT_MODEL_CALL_TIMEOUT_MS", DEFAULT_MODEL_CALL_MS, 300L, 300_000L),
                readLong(env, "ITPILOT_MCP_CONNECT_TIMEOUT_MS", DEFAULT_MCP_CONNECT_MS, 200L, 60_000L),
                readLong(env, "ITPILOT_MCP_CALL_TIMEOUT_MS", DEFAULT_MCP_CALL_MS, 200L, 60_000L),
                readLong(env, "ITPILOT_TOOL_TIMEOUT_MS", DEFAULT_TOOL_MS, 200L, 120_000L),
                readLong(env, "ITPILOT_RAG_TOOL_TIMEOUT_MS", DEFAULT_RAG_TOOL_MS, 500L, 120_000L),
                readLong(env, "ITPILOT_TASK_TIMEOUT_MS", DEFAULT_TASK_MS, 500L, 600_000L),
                readInt(env, "ITPILOT_MULTI_AGENT_MAX_DISPATCHES", DEFAULT_MAX_DISPATCHES, 1, 20),
                readInt(env, "ITPILOT_MULTI_AGENT_MAX_ROUNDS", DEFAULT_MAX_ROUNDS, 1, 10)
        );
    }

    public TimeoutPolicy(long modelConnectMs, long modelReadMs, long modelCallMs,
                         long mcpConnectMs, long mcpCallMs, long toolMs, long ragToolMs,
                         long taskMs, int maxDispatches, int maxRounds) {
        this.modelConnectMs = modelConnectMs;
        this.modelReadMs = modelReadMs;
        this.modelCallMs = modelCallMs;
        this.mcpConnectMs = mcpConnectMs;
        this.mcpCallMs = mcpCallMs;
        this.toolMs = toolMs;
        this.ragToolMs = ragToolMs;
        this.taskMs = taskMs;
        this.maxDispatches = maxDispatches;
        this.maxRounds = maxRounds;
    }

    public static TimeoutPolicy defaults() {
        return new TimeoutPolicy(
                DEFAULT_MODEL_CONNECT_MS, DEFAULT_MODEL_READ_MS, DEFAULT_MODEL_CALL_MS,
                DEFAULT_MCP_CONNECT_MS, DEFAULT_MCP_CALL_MS, DEFAULT_TOOL_MS, DEFAULT_RAG_TOOL_MS,
                DEFAULT_TASK_MS, DEFAULT_MAX_DISPATCHES, DEFAULT_MAX_ROUNDS);
    }

    public long modelConnectMs() { return modelConnectMs; }
    public long modelReadMs() { return modelReadMs; }
    public long modelCallMs() { return modelCallMs; }
    public long mcpConnectMs() { return mcpConnectMs; }
    public long mcpCallMs() { return mcpCallMs; }
    public long toolMs() { return toolMs; }
    public long ragToolMs() { return ragToolMs; }
    public long taskMs() { return taskMs; }
    public int maxDispatches() { return maxDispatches; }
    public int maxRounds() { return maxRounds; }

    private static long readLong(Environment env, String key, long fallback, long min, long max) {
        if (env == null) return fallback;
        Long value = env.getProperty(key, Long.class);
        if (value == null) return fallback;
        return Math.max(min, Math.min(max, value));
    }

    private static int readInt(Environment env, String key, int fallback, int min, int max) {
        if (env == null) return fallback;
        Integer value = env.getProperty(key, Integer.class);
        if (value == null) return fallback;
        return Math.max(min, Math.min(max, value));
    }
}
