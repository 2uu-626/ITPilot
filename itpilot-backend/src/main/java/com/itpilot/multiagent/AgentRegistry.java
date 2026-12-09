package com.itpilot.multiagent;

import com.itpilot.agent.ToolRegistry;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Central registry managing specialist agents, declarative prompts, tool whitelists,
 * and execution limits with strict permission validation.
 */
@Service
public class AgentRegistry {
    public record AgentMetadata(String id, String name, String role, String responsibilities,
                                List<String> allowedTools, AgentLimits limits) {}

    private final Map<String, ItAgent> agents;

    public AgentRegistry(List<ItAgent> registeredAgents) {
        var map = new LinkedHashMap<String, ItAgent>();
        for (ItAgent agent : registeredAgents) {
            AgentDescriptor desc = agent.descriptor();
            if (desc == null || desc.id() == null || desc.id().isBlank()) {
                throw new IllegalArgumentException("Agent ID must not be blank");
            }
            if (map.containsKey(desc.id())) {
                throw new IllegalStateException("Duplicate Agent ID registered: " + desc.id());
            }
            validatePermissions(desc);
            map.put(desc.id(), agent);
        }
        this.agents = Map.copyOf(map);
    }

    private static void validatePermissions(AgentDescriptor desc) {
        if (!desc.limits().allowApprovalTools()) {
            if (ToolRegistry.isAllowed(desc.allowedTools(), "create_ticket")
                    || ToolRegistry.isAllowed(desc.allowedTools(), "update_ticket")) {
                throw new IllegalStateException("Agent " + desc.id() + " is not permitted to hold ticket write tools");
            }
        }
    }

    public Optional<ItAgent> find(String agentId) {
        return Optional.ofNullable(agents.get(agentId));
    }

    public ItAgent get(String agentId) {
        ItAgent agent = agents.get(agentId);
        if (agent == null) {
            throw new IllegalArgumentException("Unknown specialist agent: " + agentId);
        }
        return agent;
    }

    public Collection<ItAgent> specialists() {
        return agents.values();
    }

    public boolean isToolAllowed(String agentId, String toolName) {
        ItAgent agent = agents.get(agentId);
        if (agent == null) return false;
        return ToolRegistry.isAllowed(agent.descriptor().allowedTools(), toolName);
    }

    public String supervisorPromptCatalog() {
        return agents.values().stream().map(agent -> {
            var d = agent.descriptor();
            return "- `%s`（%s）：%s。职责：%s。允许工具：%s。".formatted(
                    d.id(), d.name(), d.role(), d.responsibilities(),
                    String.join(", ", d.allowedTools().stream().sorted().toList()));
        }).collect(Collectors.joining("\n"));
    }

    public List<AgentMetadata> metadata() {
        return agents.values().stream().map(agent -> {
            var d = agent.descriptor();
            return new AgentMetadata(d.id(), d.name(), d.role(), d.responsibilities(),
                    d.allowedTools().stream().sorted().toList(), d.limits());
        }).toList();
    }
}
