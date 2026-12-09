package com.itpilot.rag.rerank;

import com.itpilot.model.RagModelSettings.Connection;
import com.itpilot.model.RagProviderHttp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
public class RerankClient {
    private final RagProviderHttp http;
    public RerankClient(RagProviderHttp http) { this.http = http; }

    public Map<Integer, Double> rank(Connection model, String query, List<String> texts) {
        var items = http.post(model, "/rerank", Map.of("model", model.model(), "query", query,
                "documents", texts, "top_n", texts.size(), "return_documents", false)).path("results");
        if (!items.isArray() || items.size() != texts.size()) throw RagProviderHttp.invalidResponse();
        var scores = new HashMap<Integer, Double>();
        for (JsonNode item : items) {
            int index = item.path("index").asInt(-1);
            double score = item.path("relevance_score").asDouble(Double.NaN);
            if (index < 0 || index >= texts.size() || !Double.isFinite(score) || scores.putIfAbsent(index, score) != null) {
                throw RagProviderHttp.invalidResponse();
            }
        }
        return scores;
    }
}
