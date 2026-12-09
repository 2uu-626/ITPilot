package com.itpilot.model;

import com.itpilot.common.ApiResponse;
import com.itpilot.knowledge.embedding.EmbeddingClient;
import com.itpilot.rag.rerank.RerankClient;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ai/rag-model/{kind}")
public class RagModelController {
    private final RagModelSettings settings;
    private final EmbeddingClient embedding;
    private final RerankClient rerank;

    public RagModelController(RagModelSettings settings, EmbeddingClient embedding, RerankClient rerank) {
        this.settings = settings;
        this.embedding = embedding;
        this.rerank = rerank;
    }

    @GetMapping
    public ApiResponse<RagModelSettings.View> get(@PathVariable String kind) {
        return ApiResponse.ok(settings.view(RagModelSettings.Kind.from(kind)));
    }

    @PutMapping
    public ApiResponse<RagModelSettings.View> save(@PathVariable String kind, @Valid @RequestBody RagModelSettings.Input input) {
        return ApiResponse.ok(settings.save(RagModelSettings.Kind.from(kind), input));
    }

    @PostMapping("/test")
    public ApiResponse<Map<String, Object>> test(@PathVariable String kind) {
        var type = RagModelSettings.Kind.from(kind);
        var connection = settings.connection(type);
        if (type == RagModelSettings.Kind.EMBEDDING) {
            embedding.embed(connection, List.of("ITPilot 企业IT知识库测试"));
            return ApiResponse.ok(Map.of("connected", true, "dimensions", connection.dimensions()));
        }
        rerank.rank(connection, "DNS排查", List.of("检查DNS解析", "办公软件安装"));
        return ApiResponse.ok(Map.of("connected", true));
    }
}
