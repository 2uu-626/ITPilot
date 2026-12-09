package com.itpilot.chat;

import com.itpilot.agent.AgentStore;
import com.itpilot.common.ApiResponse;
import com.itpilot.memory.ConversationMemory;
import com.itpilot.memory.ContextManager;
import com.itpilot.multiagent.ExecutionMode;
import com.itpilot.rag.context.RagContext;
import com.itpilot.rag.context.RagTraceStore;
import com.itpilot.tool.TicketTools;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/chat/conversations")
public class ChatController {
    public record Ask(@NotNull UUID requestId, @NotBlank @Size(max = 4000) String text,
                      @Positive Long knowledgeId, ExecutionMode mode) {}
    public record Resume(@NotNull UUID requestId) {}
    public record Detail(ConversationMemory.Conversation conversation, List<ConversationMemory.SavedMessage> messages,
                         List<TicketTools.Call> tools, List<RagContext.Saved> retrievals, List<AgentStore.Trace> agents,
                         List<ContextManager.Trace> contextTraces) {}

    private final ConversationMemory memory;
    private final ChatGeneration generation;
    private final TicketTools tools;
    private final RagTraceStore traces;
    private final AgentStore agents;
    private final ContextManager contexts;

    public ChatController(ConversationMemory memory, ChatGeneration generation, TicketTools tools, RagTraceStore traces,
                          AgentStore agents, ContextManager contexts) {
        this.memory = memory;
        this.generation = generation;
        this.tools = tools;
        this.traces = traces;
        this.agents = agents;
        this.contexts = contexts;
    }

    @GetMapping
    public ApiResponse<List<ConversationMemory.Conversation>> list() {
        return ApiResponse.ok(memory.list());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ConversationMemory.Conversation> create() {
        return ApiResponse.ok(memory.create());
    }

    @GetMapping("/{id}")
    public ApiResponse<Detail> detail(@PathVariable long id) {
        return ApiResponse.ok(new Detail(memory.get(id), memory.messages(id), tools.forConversation(id), traces.read(id),
                agents.forConversation(id), contexts.traces(id)));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) {
        memory.delete(id);
    }

    @PostMapping(value = "/{id}/messages", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> send(@PathVariable long id, @Valid @RequestBody Ask ask, HttpServletRequest request) {
        return stream(generation.start(id, ask.requestId(), ask.text(), ask.knowledgeId(), ask.mode(), isLocalDemo(request)));
    }

    @PostMapping(value = "/{id}/agents/{agentId}/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> resume(@PathVariable long id, @PathVariable UUID agentId,
                                             @Valid @RequestBody Resume resume, HttpServletRequest request) {
        return stream(generation.resume(id, agentId, resume.requestId(), isLocalDemo(request)));
    }

    private static boolean isLocalDemo(HttpServletRequest request) {
        return List.of("localhost", "127.0.0.1", "[::1]").contains(request.getServerName().toLowerCase(java.util.Locale.ROOT));
    }

    private ResponseEntity<SseEmitter> stream(SseEmitter emitter) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .header("Cache-Control", "no-store").header("X-Accel-Buffering", "no")
                .body(emitter);
    }

    @PostMapping("/{id}/turns/{requestId}/stop")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void stop(@PathVariable long id, @PathVariable UUID requestId) {
        generation.stop(id, requestId);
    }

    @PostMapping("/{id}/tools/{approvalId}/decision")
    public ApiResponse<TicketTools.Call> decide(@PathVariable long id, @PathVariable UUID approvalId,
                                               @Valid @RequestBody TicketTools.Decision decision) {
        return ApiResponse.ok(agents.decide(id, approvalId, decision.approve()));
    }
}
