package com.itpilot.rag.pipeline;

import com.itpilot.knowledge.embedding.EmbeddingClient;
import com.itpilot.knowledge.entity.KnowledgeData.Strategy;
import com.itpilot.knowledge.service.KnowledgeService;
import com.itpilot.model.RagModelSettings;
import com.itpilot.model.RagModelSettings.Kind;
import com.itpilot.rag.context.RagContext;
import com.itpilot.rag.context.RagContext.Trace;
import com.itpilot.rag.fusion.RankFusion;
import com.itpilot.rag.fusion.RankFusion.Ranked;
import com.itpilot.rag.query.QueryRewrite;
import com.itpilot.rag.rerank.RerankClient;
import com.itpilot.rag.retrieval.KeywordTerms;
import com.itpilot.rag.retrieval.RetrievalMapper;
import com.itpilot.rag.retrieval.RetrievalMapper.Hit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class RagPipeline {
    private final KnowledgeService knowledge;
    private final RetrievalMapper retrieval;
    private final RagModelSettings models;
    private final EmbeddingClient embedding;
    private final RerankClient rerank;
    private final QueryRewrite rewrite;

    public RagPipeline(KnowledgeService knowledge, RetrievalMapper retrieval, RagModelSettings models,
                       EmbeddingClient embedding, RerankClient rerank, QueryRewrite rewrite) {
        this.knowledge = knowledge;
        this.retrieval = retrieval;
        this.models = models;
        this.embedding = embedding;
        this.rerank = rerank;
        this.rewrite = rewrite;
    }

    public Trace search(long knowledgeId, String question, List<String> history, Strategy override) {
        var base = knowledge.get(knowledgeId);
        Strategy options = override == null ? base.strategy() : override;
        long started = System.nanoTime();
        var stages = new LinkedHashMap<String, Long>();
        var warnings = new ArrayList<String>();
        String query = question.strip();
        if (options.rewrite()) {
            long step = System.nanoTime();
            try { query = rewrite.rewrite(query, history); }
            catch (RuntimeException error) { warnings.add("查询重写失败，使用原始问题"); }
            stages.put("rewrite", elapsed(step));
        }

        List<Hit> vector = List.of();
        if (options.vector()) {
            long step = System.nanoTime();
            try {
                var connection = models.connection(Kind.EMBEDDING);
                String vectorQuery = embedding.embed(connection, List.of(query)).getFirst();
                vector = retrieval.vector(knowledgeId, connection.revision(), connection.dimensions(), vectorQuery,
                        options.minSimilarity() == 0 ? -1 : options.minSimilarity(), options.candidates());
            } catch (ResponseStatusException error) {
                if (!options.keyword()) throw error;
                warnings.add("向量检索未执行：" + error.getReason() + "。已尝试关键词检索。");
            }
            stages.put("vector", elapsed(step));
        }

        List<Hit> keyword = List.of();
        if (options.keyword()) {
            long step = System.nanoTime();
            keyword = retrieval.keyword(knowledgeId, KeywordTerms.query(query), options.candidates());
            stages.put("keyword", elapsed(step));
        }

        long step = System.nanoTime();
        List<Ranked> ranked = RankFusion.fuse(vector, keyword, options.rrf(), options.rrfK(), options.candidates());
        boolean mixed = !vector.isEmpty() && !keyword.isEmpty();
        String ranking = mixed ? options.rrf() ? "RRF" : "HYBRID_SCORE"
                : !vector.isEmpty() ? "VECTOR" : !keyword.isEmpty() ? "KEYWORD" : "NONE";
        stages.put("fusion", elapsed(step));

        if (options.rerank() && !ranked.isEmpty()) {
            step = System.nanoTime();
            try {
                List<Ranked> candidates = ranked;
                var scores = rerank.rank(models.connection(Kind.RERANK), query,
                        candidates.stream().map(result -> result.hit().text()).toList());
                ranked = IntStream.range(0, candidates.size())
                        .mapToObj(index -> candidates.get(index).reranked(scores.get(index)))
                        .sorted(Comparator.comparingDouble((Ranked result) -> result.rerankScore()).reversed())
                        .toList();
                ranking += "+RERANK";
            } catch (ResponseStatusException error) {
                warnings.add("Rerank未执行：" + error.getReason() + "。保留召回排序。");
            }
            stages.put("rerank", elapsed(step));
        }

        step = System.nanoTime();
        var sources = RagContext.sources(ranked, options.topK());
        stages.put("context", elapsed(step));
        return new Trace(knowledgeId, query, elapsed(started), ranking, Map.copyOf(stages), List.copyOf(warnings), sources);
    }

    private static long elapsed(long started) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }
}
