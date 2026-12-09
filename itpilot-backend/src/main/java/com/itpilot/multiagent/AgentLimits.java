package com.itpilot.multiagent;

public record AgentLimits(int maxRounds, int maxCalls, boolean allowApprovalTools, boolean allowUserInput) {}
