package com.itpilot.agent;

/**
 * Runtime exception carrying a structured {@link FailureKind} and a user-facing error message.
 */
public class AgentFailureException extends RuntimeException {
    private final FailureKind kind;

    public AgentFailureException(FailureKind kind, String publicMessage) {
        this(kind, publicMessage, null);
    }

    public AgentFailureException(FailureKind kind, String publicMessage, Throwable cause) {
        super(publicMessage, cause);
        this.kind = kind == null ? FailureKind.UNKNOWN : kind;
    }

    public FailureKind kind() {
        return kind;
    }
}
