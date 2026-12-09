package com.itpilot.mcp;

import com.itpilot.common.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/mcp")
public class McpController {
    public record Overview(McpClient.Status server, List<McpTools.Stat> stats) {}
    private final McpClient client;
    private final McpTools tools;

    public McpController(McpClient client, McpTools tools) {
        this.client = client;
        this.tools = tools;
    }

    @GetMapping
    public ApiResponse<Overview> overview(HttpServletRequest request) {
        localOnly(request);
        var status = client.status();
        return ApiResponse.ok(new Overview(status, client.enabled() ? tools.stats() : List.of()));
    }

    @PostMapping("/tools/{name}/test")
    public ApiResponse<McpTools.Outcome> test(@PathVariable String name, @RequestBody JsonNode args, HttpServletRequest request) {
        localOnly(request);
        if (!client.enabled()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "MCP未启用");
        return ApiResponse.ok(tools.test(name, args));
    }

    private static void localOnly(HttpServletRequest request) {
        if (!List.of("127.0.0.1", "localhost", "[::1]").contains(request.getServerName().toLowerCase(Locale.ROOT))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "MCP工具面板仅供本地演示");
        }
    }
}
