package com.itpilot.multiagent;

import java.util.Map;

/**
 * Unified contract implemented by every specialist agent managed in {@link AgentRegistry}.
 */
public interface ItAgent {
    AgentDescriptor descriptor();

    AgentOutput execute(MultiAgentState state, String goal, Map<String, Object> parameters,
                        MultiAgentRuntime runtime) throws Exception;
}
