package com.itpilot.multiagent;

import java.util.Set;

/**
 * Unified declarative metadata and permission profile for each specialist agent.
 */
public record AgentDescriptor(
        String id,
        String name,
        String role,
        String systemPrompt,
        String responsibilities,
        Set<String> allowedTools,
        AgentLimits limits
) {}
