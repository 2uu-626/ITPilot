package com.itpilot.agent;

/**
 * Classifies execution failures and timeouts across model requests, MCP transport,
 * tool execution, and multi-agent orchestration.
 */
public enum FailureKind {
    MODEL_CONNECT_TIMEOUT("连接模型超时"),
    MODEL_STREAM_TIMEOUT("模型流式响应超时"),
    MODEL_RATE_LIMITED("模型限流(429)"),
    MODEL_SERVICE_ERROR("模型服务异常(5xx)"),
    MODEL_CIRCUIT_OPEN("模型熔断保护"),
    MODEL_UNAVAILABLE("模型服务不可用"),
    MCP_CONNECT_TIMEOUT("MCP连接或握手超时"),
    MCP_CALL_TIMEOUT("MCP工具调用超时"),
    MCP_UNAVAILABLE("MCP服务不可用"),
    TOOL_EXECUTION_TIMEOUT("单工具执行超时"),
    TASK_TIMEOUT("整体任务超时"),
    AGENT_LOOP_DETECTED("智能体重复调度"),
    MAX_DISPATCHES_EXCEEDED("超出最大智能体调度次数"),
    MAX_ROUNDS_EXCEEDED("超出最大执行轮次"),
    TOOL_PERMISSION_DENIED("工具权限受限"),
    CANCELLED("任务已取消"),
    UNKNOWN("执行失败");

    private final String displayName;

    FailureKind(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }

    public static FailureKind fromName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return FailureKind.valueOf(raw.strip());
        } catch (IllegalArgumentException ignored) {
            return UNKNOWN;
        }
    }
}
