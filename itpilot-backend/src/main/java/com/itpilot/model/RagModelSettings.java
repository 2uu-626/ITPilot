package com.itpilot.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.*;
import java.net.URI;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RagModelSettings {
    public static final String EMBEDDING_CHANGE_LOCK = "SELECT pg_advisory_xact_lock(817420301)";
    public enum Kind {
        EMBEDDING("embedding", "https://api.openai.com/v1"),
        RERANK("rerank", "https://api.jina.ai/v1");

        private final String key;
        private final String defaultUrl;

        Kind(String key, String defaultUrl) {
            this.key = key;
            this.defaultUrl = defaultUrl;
        }

        public static Kind from(String value) {
            return switch (value) {
                case "embedding" -> EMBEDDING;
                case "rerank" -> RERANK;
                default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未知模型类型");
            };
        }
    }

    public record Input(@NotBlank @Size(max = 512) String baseUrl, @NotBlank @Size(max = 160) String model,
                        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) @Size(max = 4096) String apiKey,
                        @Min(1) @Max(4096) Integer dimensions, @Min(1) @Max(64) Integer batchSize,
                        Boolean rebuild) {
        @Override public String toString() { return "RAG model input"; }
    }

    public record View(String baseUrl, String model, int dimensions, int batchSize, long revision,
                       boolean keyConfigured, boolean keyStorageEnabled, boolean configured,
                       boolean hasDocuments) {}

    public record Connection(String baseUrl, String model, String key, int dimensions,
                             int batchSize, long revision) {
        @Override public String toString() { return "RAG model connection"; }
    }

    private record Stored(String baseUrl, String model, String encrypted, int dimensions, int batch, long revision) {
        @Override public String toString() { return "Stored RAG model"; }
    }

    private final JdbcTemplate jdbc;
    private final ModelKeyCipher cipher;
    private final ModelSettings targets;
    private final Environment environment;

    public RagModelSettings(JdbcTemplate jdbc, ModelKeyCipher cipher, ModelSettings targets, Environment environment) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.targets = targets;
        this.environment = environment;
    }

    public View view(Kind kind) {
        return view(kind, read(kind));
    }

    @Transactional
    public View save(Kind kind, Input input) {
        if (kind == Kind.EMBEDDING) jdbc.execute(EMBEDDING_CHANGE_LOCK);
        URI endpoint = ModelSettings.parse(input.baseUrl());
        targets.validateTarget(endpoint, trustedUrl(kind));
        String base = endpoint.toASCIIString();
        String model = input.model().strip();
        int dimensions = input.dimensions() == null ? 1536 : input.dimensions();
        int batch = input.batchSize() == null ? 16 : input.batchSize();
        Stored old = read(kind);
        String supplied = input.apiKey() == null ? "" : input.apiKey().strip();
        String key = supplied.isEmpty() && base.equals(old.baseUrl()) ? old.encrypted() : null;
        if (!supplied.isEmpty()) key = cipher.encrypt(supplied, kind.key + "|" + base);
        if (key == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请为此模型提供API Key");

        boolean vectorChanged = kind == Kind.EMBEDDING && (old.revision() == 0
                || !base.equals(old.baseUrl()) || !model.equals(old.model()) || dimensions != old.dimensions());
        boolean hasDocuments = kind == Kind.EMBEDDING && hasDocuments();
        if (vectorChanged && hasDocuments && !Boolean.TRUE.equals(input.rebuild())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "切换Embedding将使旧向量失效。请确认重新构建索引后保存");
        }
        long revision = vectorChanged ? old.revision() + 1 : Math.max(1, old.revision());
        jdbc.update("""
                INSERT INTO rag_model_settings(kind,base_url,model_name,encrypted_key,dimensions,batch_size,revision)
                VALUES (?,?,?,?,?,?,?)
                ON CONFLICT (kind) DO UPDATE SET base_url=excluded.base_url, model_name=excluded.model_name,
                    encrypted_key=excluded.encrypted_key, dimensions=excluded.dimensions,
                    batch_size=excluded.batch_size, revision=excluded.revision, updated_at=now()
                """, kind.key, base, model, key, dimensions, batch, revision);
        if (vectorChanged) {
            // 先更新文档版本，正在运行的旧模型任务提交时会被拒绝。
            jdbc.update("""
                    UPDATE knowledge_document SET revision=revision+1, state='QUEUED', progress=0,
                        stage='QUEUED', vector_state='PENDING', error_message=NULL, lease_until=NULL, updated_at=now()
                    """);
            jdbc.update("UPDATE knowledge_chunk SET embedding=NULL, dimensions=NULL, embedding_revision=NULL");
        }
        return view(kind, new Stored(base, model, key, dimensions, batch, revision));
    }

    public Connection connection(Kind kind) {
        Stored stored = read(kind);
        if (stored.encrypted() == null || !cipher.available()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请先配置" + kind.key + "模型");
        }
        targets.validateTarget(ModelSettings.parse(stored.baseUrl()), trustedUrl(kind));
        return new Connection(stored.baseUrl(), stored.model(),
                cipher.decrypt(stored.encrypted(), kind.key + "|" + stored.baseUrl()),
                stored.dimensions(), stored.batch(), stored.revision());
    }

    private URI trustedUrl(Kind kind) {
        return ModelSettings.parse(environment.getProperty("ITPILOT_" + kind.name() + "_BASE_URL", kind.defaultUrl));
    }

    private Stored read(Kind kind) {
        return jdbc.query("""
                SELECT base_url,model_name,encrypted_key,dimensions,batch_size,revision
                FROM rag_model_settings WHERE kind=?
                """, (row, n) -> new Stored(row.getString(1), row.getString(2), row.getString(3),
                row.getInt(4), row.getInt(5), row.getLong(6)), kind.key).stream().findFirst()
                .orElseGet(() -> new Stored(trustedUrl(kind).toASCIIString(), "", null, 1536, 16, 0));
    }

    private View view(Kind kind, Stored stored) {
        boolean keyConfigured = stored.encrypted() != null;
        return new View(stored.baseUrl(), stored.model(), stored.dimensions(), stored.batch(), stored.revision(),
                keyConfigured, cipher.available(), keyConfigured && cipher.available(),
                kind == Kind.EMBEDDING && hasDocuments());
    }

    private boolean hasDocuments() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM knowledge_document)", Boolean.class));
    }
}
