package com.itpilot.knowledge.indexing;

import com.itpilot.knowledge.embedding.EmbeddingClient;
import com.itpilot.knowledge.mapper.KnowledgeMapper;
import com.itpilot.knowledge.mapper.KnowledgeMapper.Job;
import com.itpilot.knowledge.parser.DocumentParser;
import com.itpilot.knowledge.splitter.ChunkSplitter;
import com.itpilot.knowledge.splitter.ChunkSplitter.Draft;
import com.itpilot.model.RagModelSettings;
import com.itpilot.model.RagModelSettings.Kind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "itpilot.knowledge.worker.enabled", matchIfMissing = true)
public class IndexWorker {
    private static final Logger log = LoggerFactory.getLogger(IndexWorker.class);
    private final KnowledgeMapper store;
    private final DocumentParser parser;
    private final ChunkSplitter splitter;
    private final RagModelSettings models;
    private final EmbeddingClient embedding;

    public IndexWorker(KnowledgeMapper store, DocumentParser parser, ChunkSplitter splitter,
                       RagModelSettings models, EmbeddingClient embedding) {
        this.store = store;
        this.parser = parser;
        this.splitter = splitter;
        this.models = models;
        this.embedding = embedding;
    }

    @Scheduled(fixedDelay = 1500, initialDelay = 3000)
    public void tick() {
        store.claim().ifPresent(this::process);
    }

    private void process(Job job) {
        try {
            var base = store.base(job.knowledgeId()).orElse(null);
            if (base == null) return;
            var sections = parser.parse(job.format(), job.bytes());
            if (!store.progress(job, "SPLITTING", 26)) return;
            List<Draft> chunks = splitter.split(sections, base.chunkSize(), base.chunkOverlap());
            if (chunks.isEmpty()) throw new IOException("没有可索引的文本");
            var profile = models.view(Kind.EMBEDDING);
            if (!profile.configured()) {
                store.finish(job, chunks, null, null, profile.revision(), "UNCONFIGURED", null);
                return;
            }
            List<String> result = new ArrayList<>(chunks.size());
            RagModelSettings.Connection connection;
            try {
                connection = models.connection(Kind.EMBEDDING);
                int batch = connection.batchSize();
                for (int index = 0; index < chunks.size(); index += batch) {
                    if (!store.progress(job, "EMBEDDING", 34 + index * 62 / chunks.size())) return;
                    List<String> texts = chunks.subList(index, Math.min(chunks.size(), index + batch)).stream()
                            .map(Draft::text).toList();
                    result.addAll(embedding.embed(connection, texts));
                }
            } catch (ResponseStatusException e) {
                if (Thread.currentThread().isInterrupted()) return;
                // 供应商故障时保留可用的关键词索引，向量状态明确标记失败。
                store.finish(job, chunks, null, null, profile.revision(), "FAILED", e.getReason());
                return;
            }
            store.finish(job, chunks, result, connection.dimensions(), connection.revision(), "READY", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            store.fail(job, e.getMessage() == null ? "无法解析文档" : e.getMessage().substring(0, Math.min(280, e.getMessage().length())));
        } catch (RuntimeException e) {
            log.warn("Knowledge document {} processing failed: {}", job.id(), e.getClass().getSimpleName());
            store.fail(job, "索引处理失败，可重试");
        }
    }
}
