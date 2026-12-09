package com.itpilot.knowledge.embedding;

import com.itpilot.model.RagModelSettings.Connection;
import com.itpilot.model.RagProviderHttp;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@Component
public class EmbeddingClient {
    private final RagProviderHttp http;
    public EmbeddingClient(RagProviderHttp http) { this.http = http; }

    public List<String> embed(Connection model, List<String> texts) {
        var items = http.post(model, "/embeddings", Map.of("model", model.model(), "input", texts,
                "encoding_format", "float")).path("data");
        if (!items.isArray() || items.size() != texts.size()) throw RagProviderHttp.invalidResponse();
        String[] vectors = new String[texts.size()];
        for (JsonNode item : items) {
            int index = item.path("index").asInt(-1);
            if (index < 0 || index >= vectors.length || vectors[index] != null) throw RagProviderHttp.invalidResponse();
            var values = item.path("embedding");
            if (!values.isArray()) throw RagProviderHttp.invalidResponse();
            if (values.size() != model.dimensions()) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Embedding维度不匹配。模型输出 "
                        + values.size() + " 维，配置为 " + model.dimensions() + " 维");
            }
            var vector = new StringJoiner(",", "[", "]");
            boolean nonZero = false;
            for (JsonNode value : values) {
                float number = (float)value.asDouble(Double.NaN);
                if (!value.isNumber() || !Float.isFinite(number)) throw RagProviderHttp.invalidResponse();
                nonZero |= number != 0;
                vector.add(Float.toString(number));
            }
            if (!nonZero) throw RagProviderHttp.invalidResponse();
            vectors[index] = vector.toString();
        }
        return Arrays.asList(vectors);
    }
}
