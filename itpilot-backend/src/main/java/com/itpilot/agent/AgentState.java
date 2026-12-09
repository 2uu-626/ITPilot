package com.itpilot.agent;

public enum AgentState {
    RUNNING,
    WAITING_USER_INPUT,
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    CANCELLED
}
