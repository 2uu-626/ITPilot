package com.itpilot.multiagent;

import com.itpilot.common.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/chat/agents")
public class AgentController {
    public record Overview(List<AgentRegistry.AgentMetadata> agents, String mermaid) {}

    private final AgentRegistry registry;
    private final MultiAgentGraph graph;

    public AgentController(AgentRegistry registry, MultiAgentGraph graph) {
        this.registry = registry;
        this.graph = graph;
    }

    @GetMapping
    public ApiResponse<Overview> overview() {
        return ApiResponse.ok(new Overview(registry.metadata(), graph.mermaidDiagram()));
    }
}
