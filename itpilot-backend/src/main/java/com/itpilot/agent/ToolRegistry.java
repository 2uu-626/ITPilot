package com.itpilot.agent;

import com.itpilot.mcp.McpClient;
import com.itpilot.mcp.McpTools;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.rag.pipeline.AgentKnowledgeTool;
import com.itpilot.tool.TicketTools;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class ToolRegistry {
    public record UserInput(@NotBlank @Size(max = 400) String question) {}
    public enum Kind { READ, APPROVAL, USER_INPUT }
    public record Tool(ToolCallback callback, Kind kind, Set<String> fields) {
        public String name() { return callback.getToolDefinition().name(); }
    }

    private final TicketTools tickets;
    private final Validator validator;
    private final McpTools mcp;
    private final AgentKnowledgeTool knowledge;

    public ToolRegistry(TicketTools tickets, Validator validator, McpTools mcp, AgentKnowledgeTool knowledge) {
        this.tickets = tickets;
        this.validator = validator;
        this.mcp = mcp;
        this.knowledge = knowledge;
    }

    public List<Tool> available(Turn turn, boolean localDemo) {
        return availableFor(turn, localDemo, null, true);
    }

    public List<Tool> availableFor(Turn turn, boolean localDemo, Set<String> allowedPatterns, boolean allowUserInput) {
        var registered = new ArrayList<Tool>();
        for (ToolCallback callback : tickets.callbacks(turn)) {
            String name = callback.getToolDefinition().name();
            if (allowedPatterns != null && !isAllowed(allowedPatterns, name)) continue;
            registered.add(switch (name) {
                case "get_ticket" -> new Tool(callback, Kind.READ, Set.of("ticketId"));
                case "list_tickets" -> new Tool(callback, Kind.READ, Set.of("limit"));
                case "create_ticket" -> new Tool(callback, Kind.APPROVAL, Set.of("title", "description", "priority"));
                case "update_ticket" -> new Tool(callback, Kind.APPROVAL, Set.of("ticketId", "status"));
                default -> throw new IllegalStateException("Unregistered IT tool");
            });
        }
        if (allowUserInput && (allowedPatterns == null || isAllowed(allowedPatterns, "request_user_input"))) {
            registered.add(new Tool(userInputCallback(), Kind.USER_INPUT, Set.of("question")));
        }
        if (localDemo) {
            for (var registration : mcp.registrations(turn)) {
                String mcpName = registration.callback().getToolDefinition().name();
                if (allowedPatterns != null && !isAllowed(allowedPatterns, mcpName)) continue;
                // MCP参数由已发现的Schema二次校验，且所有远程工具始终为只读。
                registered.add(new Tool(registration.callback(), Kind.READ, registration.fields()));
            }
        }
        if (knowledge.enabled() && (localDemo || (allowedPatterns != null && allowedPatterns.contains(AgentKnowledgeTool.NAME)))
                && (allowedPatterns == null || isAllowed(allowedPatterns, AgentKnowledgeTool.NAME))) {
            registered.add(new Tool(knowledge.callback(turn), Kind.READ, Set.of("query")));
        }
        return List.copyOf(registered);
    }

    public static boolean isAllowed(Set<String> allowedPatterns, String toolName) {
        if (allowedPatterns == null) return true;
        if (toolName == null || toolName.isBlank()) return false;
        if (allowedPatterns.contains(toolName)) return true;
        return allowedPatterns.contains("mcp__*") && toolName.startsWith(McpClient.PREFIX);
    }

    private ToolCallback userInputCallback() {
        return FunctionToolCallback.builder("request_user_input", (UserInput request) -> {
            if (request == null || !validator.validate(request).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "补充问题为空或过长");
            }
            if (request.question().matches("(?isu).*(?:密码|验证码|密钥|访问令牌|api[ _-]?key|password|access token).*")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "补充问题不得索取凭据");
            }
            return new UserInput(request.question().strip());
        }).inputType(UserInput.class).description("Pause the task to ask the user one question if essential facts or "
                + "required tool arguments are missing. Never request passwords, verification codes, or API keys.").build();
    }
}
