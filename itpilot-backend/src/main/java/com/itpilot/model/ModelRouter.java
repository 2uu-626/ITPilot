package com.itpilot.model;

import com.itpilot.agent.AgentFailureException;
import com.itpilot.agent.FailureKind;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Capability-aware, health-aware model router assigning primary and fallback models per {@link ModelTaskRole}.
 */
@Service
public class ModelRouter {
    private final ChatModelRegistry registry;
    private final ModelResilienceService resilience;

    public ModelRouter(ChatModelRegistry registry, ModelResilienceService resilience) {
        this.registry = registry;
        this.resilience = resilience;
    }

    public List<ChatModelRegistry.ResolvedModel> resolveCandidates(
            ModelTaskRole role,
            boolean requiresTools,
            boolean requiresSse,
            boolean requiresStructuredOutput
    ) {
        List<ChatModelRegistry.ResolvedModel> enabled = registry.listResolvedEnabled();
        if (enabled.isEmpty()) {
            throw new AgentFailureException(FailureKind.MODEL_UNAVAILABLE, "当前没有可用的Chat模型配置，请先在模型管理中启用并配置API Key");
        }

        Map<String, ChatModelRegistry.ResolvedModel> byId = new LinkedHashMap<>();
        for (var m : enabled) {
            if (m.matchesCapabilities(requiresTools, requiresSse, requiresStructuredOutput)) {
                byId.put(m.id(), m);
            }
        }
        if (byId.isEmpty()) {
            throw new AgentFailureException(FailureKind.MODEL_UNAVAILABLE,
                    "当前启用的模型均不满足能力要求（工具调用=" + requiresTools
                            + " / SSE=" + requiresSse + " / 结构化输出=" + requiresStructuredOutput + "）");
        }

        ChatModelRegistry.RoutingRuleView rule = registry.ruleFor(role);
        var ordered = new ArrayList<ChatModelRegistry.ResolvedModel>();
        if (rule != null && rule.primaryModelId() != null && byId.containsKey(rule.primaryModelId())) {
            ordered.add(byId.get(rule.primaryModelId()));
        }
        if (rule != null && rule.fallbackModelId() != null && !rule.fallbackModelId().equals(rule.primaryModelId())
                && byId.containsKey(rule.fallbackModelId())) {
            ordered.add(byId.get(rule.fallbackModelId()));
        }

        enabled.stream()
                .filter(m -> byId.containsKey(m.id()))
                .filter(m -> ordered.stream().noneMatch(existing -> existing.id().equals(m.id())))
                .sorted(Comparator.comparingInt(ChatModelRegistry.ResolvedModel::priority)
                        .thenComparing((ChatModelRegistry.ResolvedModel m) -> !m.isDefault())
                        .thenComparing(ChatModelRegistry.ResolvedModel::id))
                .forEach(ordered::add);

        // Partition non-open models ahead of OPEN models so healthy primary/fallback run immediately,
        // while keeping OPEN candidates at the tail to trigger accurate CIRCUIT_OPEN telemetry if all are open.
        var available = new ArrayList<ChatModelRegistry.ResolvedModel>();
        var openCircuits = new ArrayList<ChatModelRegistry.ResolvedModel>();
        for (var candidate : ordered) {
            CircuitBreaker.State state = resilience.breaker(candidate.id()).getState();
            if (state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN) {
                openCircuits.add(candidate);
            } else {
                available.add(candidate);
            }
        }
        available.addAll(openCircuits);
        return List.copyOf(available);
    }

    public int estimatedDefaultContextWindow() {
        return registry.listResolvedEnabled().stream()
                .findFirst()
                .map(ChatModelRegistry.ResolvedModel::contextWindow)
                .orElse(16384);
    }
}
