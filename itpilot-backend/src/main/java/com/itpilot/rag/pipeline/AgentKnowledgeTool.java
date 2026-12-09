package com.itpilot.rag.pipeline;

import com.itpilot.knowledge.service.KnowledgeService;
import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.rag.context.RagContext;
import com.itpilot.rag.context.RagTraceStore;
import com.itpilot.tool.TicketTools;
import com.itpilot.tool.ToolData;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class AgentKnowledgeTool {
    public static final String NAME = "search_knowledge";
    public record Input(String query) {}
    public record SearchResult(TicketTools.Call call, RagContext.Trace trace) {}

    private final long knowledgeId;
    private final RagPipeline pipeline;
    private final RagTraceStore traces;
    private final TicketTools records;
    private final KnowledgeService knowledgeService;

    public AgentKnowledgeTool(long knowledgeId, RagPipeline pipeline, RagTraceStore traces, TicketTools records) {
        this(knowledgeId, pipeline, traces, records, null);
    }

    @Autowired
    public AgentKnowledgeTool(@Value("${ITPILOT_AGENT_KNOWLEDGE_ID:0}") long knowledgeId, RagPipeline pipeline,
                              RagTraceStore traces, TicketTools records, KnowledgeService knowledgeService) {
        this.knowledgeId = knowledgeId;
        this.pipeline = pipeline;
        this.traces = traces;
        this.records = records;
        this.knowledgeService = knowledgeService;
    }

    public long effectiveKnowledgeId() {
        if (knowledgeId > 0) return knowledgeId;
        if (knowledgeService != null) {
            var list = knowledgeService.list();
            if (!list.isEmpty()) return list.getFirst().id();
        }
        return 0L;
    }

    public boolean enabled() { return effectiveKnowledgeId() > 0; }

    public SearchResult search(Turn turn, String query) {
        long targetId = effectiveKnowledgeId();
        if (targetId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当前未配置可用知识库");
        }
        if (query == null || query.isBlank() || query.length() > 250) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识检索词须为1至250字符");
        }
        String cleanQuery = query.strip();
        // 沿用知识库已保存的检索策略。文档只作为证据，工具权限由执行器控制。
        var trace = pipeline.search(targetId, cleanQuery, List.of(), null);
        var merged = traces.save(turn.assistantId(), trace);
        var excerpts = trace.sources().stream().limit(4).map(source -> Map.of(
                "reference", source.reference(),
                "documentName", ToolData.redact(source.documentName()),
                "chunkId", source.chunkId(),
                "heading", source.heading() == null ? "" : ToolData.redact(source.heading()),
                "page", source.page() == null ? 0 : source.page(),
                "excerpt", ToolData.redact(source.text()))).toList();
        var call = records.recordRead(turn, NAME, new Input(cleanQuery),
                Map.of("sources", excerpts, "ranking", trace.ranking(), "query", trace.query()));
        return new SearchResult(call, merged);
    }

    public ToolCallback callback(Turn turn) {
        return FunctionToolCallback.builder(NAME, (Input input) -> {
            if (input == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识检索词须为1至250字符");
            }
            return search(turn, input.query()).call();
        }).inputType(Input.class)
                .description("Search the local IT handbook for source excerpts before giving company-specific troubleshooting or escalation advice. Use a short topical query.")
                .build();
    }
}
