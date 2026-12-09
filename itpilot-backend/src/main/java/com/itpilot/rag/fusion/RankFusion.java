package com.itpilot.rag.fusion;

import com.itpilot.rag.retrieval.RetrievalMapper.Hit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

public final class RankFusion {
    private RankFusion() {}
    public record Ranked(Hit hit, Double vectorScore, Double keywordScore, double score, Double rerankScore) {
        public Ranked reranked(double value) { return new Ranked(hit, vectorScore, keywordScore, score, value); }
    }

    public static List<Ranked> fuse(List<Hit> vector, List<Hit> keyword, boolean rrf, int k, int limit) {
        boolean mixed = !vector.isEmpty() && !keyword.isEmpty();
        var pooled = new HashMap<Long, Ranked>();
        for (int i = 0; i < vector.size(); i++) {
            Hit hit = vector.get(i);
            double contribution = mixed && rrf ? 1.0 / (k + i + 1) : hit.score();
            pooled.put(hit.chunkId(), new Ranked(hit, hit.score(), null, contribution, null));
        }
        double maximum = keyword.isEmpty() ? 1 : Math.max(keyword.getFirst().score(), 0.000001);
        for (int i = 0; i < keyword.size(); i++) {
            Hit hit = keyword.get(i);
            double contribution = mixed ? rrf ? 1.0 / (k + i + 1) : hit.score() / maximum : hit.score();
            var old = pooled.get(hit.chunkId());
            pooled.put(hit.chunkId(), new Ranked(hit, old == null ? null : old.vectorScore(), hit.score(),
                    contribution + (old == null ? 0 : old.score()), null));
        }
        return pooled.values().stream().sorted(Comparator.comparingDouble(Ranked::score).reversed()
                .thenComparingLong(hit -> hit.hit().chunkId())).limit(limit).toList();
    }
}
