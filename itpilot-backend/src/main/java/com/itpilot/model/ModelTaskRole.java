package com.itpilot.model;

/**
 * Logical model invocation roles that allow distinct primary/fallback models and capability matching.
 */
public enum ModelTaskRole {
    DIRECT_CHAT("普通问答", false, true, false),
    INTENT_ROUTING("意图识别", false, false, true),
    SUPERVISOR("Supervisor任务调度", false, false, true),
    KNOWLEDGE_AGENT("Knowledge Agent", true, false, false),
    DIAGNOSTIC_AGENT("Diagnostic Agent", true, false, false),
    TICKET_AGENT("Ticket Agent", true, false, false),
    HISTORY_SUMMARY("历史消息摘要", false, false, false),
    FINAL_SYNTHESIS("最终答案生成", false, true, false);

    private final String displayName;
    private final boolean defaultRequiresTools;
    private final boolean defaultRequiresSse;
    private final boolean defaultRequiresStructuredOutput;

    ModelTaskRole(String displayName, boolean defaultRequiresTools, boolean defaultRequiresSse,
                  boolean defaultRequiresStructuredOutput) {
        this.displayName = displayName;
        this.defaultRequiresTools = defaultRequiresTools;
        this.defaultRequiresSse = defaultRequiresSse;
        this.defaultRequiresStructuredOutput = defaultRequiresStructuredOutput;
    }

    public String displayName() { return displayName; }
    public boolean defaultRequiresTools() { return defaultRequiresTools; }
    public boolean defaultRequiresSse() { return defaultRequiresSse; }
    public boolean defaultRequiresStructuredOutput() { return defaultRequiresStructuredOutput; }

    public static ModelTaskRole fromName(String raw) {
        if (raw == null || raw.isBlank()) return DIRECT_CHAT;
        return ModelTaskRole.valueOf(raw.strip());
    }
}
