package com.itpilot.multiagent;

import com.itpilot.agent.AgentState;
import com.itpilot.agent.FailureKind;
import com.itpilot.tool.TicketTools;
import java.util.List;
import java.util.Map;

public record AgentOutput(
        String agentId,
        String agentName,
        AgentState state,
        String summary,
        String answerText,
        Map<String, Object> structuredData,
        TicketTools.Call approval,
        String question,
        List<TicketTools.Call> executedTools,
        long elapsedMs,
        FailureKind failureKind
) {}
