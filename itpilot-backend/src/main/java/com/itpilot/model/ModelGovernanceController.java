package com.itpilot.model;

import com.itpilot.common.ApiResponse;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Multi-model governance, role routing, circuit state, and call observability endpoints.
 */
@RestController
@RequestMapping("/api/ai/models")
public class ModelGovernanceController {
    private final ChatModelRegistry registry;
    private final ModelClient client;
    private final ModelResilienceService resilience;

    public ModelGovernanceController(ChatModelRegistry registry, ModelClient client,
                                     ModelResilienceService resilience) {
        this.registry = registry;
        this.client = client;
        this.resilience = resilience;
    }

    @GetMapping
    public ApiResponse<List<ChatModelRegistry.ModelView>> list() {
        return ApiResponse.ok(registry.listViews());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ChatModelRegistry.ModelView> create(@Valid @RequestBody ChatModelRegistry.ModelInput input) {
        return ApiResponse.ok(registry.create(input));
    }

    @PutMapping("/{id}")
    public ApiResponse<ChatModelRegistry.ModelView> update(@PathVariable String id,
                                                           @Valid @RequestBody ChatModelRegistry.ModelInput input) {
        return ApiResponse.ok(registry.update(id, input));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        registry.delete(id);
    }

    @PostMapping("/{id}/test")
    public ApiResponse<ModelClient.TestResult> test(@PathVariable String id) {
        return ApiResponse.ok(client.test(id));
    }

    @PostMapping("/{id}/reset-circuit")
    public ApiResponse<Map<String, String>> resetCircuit(@PathVariable String id) {
        resilience.resetCircuit(id);
        return ApiResponse.ok(Map.of(
                "modelId", id,
                "circuitState", resilience.circuitState(id)));
    }

    @GetMapping("/routing")
    public ApiResponse<List<ChatModelRegistry.RoutingRuleView>> routing() {
        return ApiResponse.ok(registry.routingRules());
    }

    @PutMapping("/routing")
    public ApiResponse<List<ChatModelRegistry.RoutingRuleView>> saveRouting(
            @Valid @RequestBody List<ChatModelRegistry.RoutingRuleInput> rules) {
        return ApiResponse.ok(registry.saveRoutingRules(rules));
    }

    @GetMapping("/observability")
    public ApiResponse<ModelResilienceService.ObservabilityReport> observability(
            @RequestParam(defaultValue = "30") int limit) {
        return ApiResponse.ok(resilience.observability(registry.listViews(), limit));
    }
}
