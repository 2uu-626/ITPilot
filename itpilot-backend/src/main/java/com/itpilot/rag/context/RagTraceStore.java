package com.itpilot.rag.context;

import com.itpilot.rag.context.RagContext.Saved;
import com.itpilot.rag.context.RagContext.Source;
import com.itpilot.rag.context.RagContext.Trace;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

@Repository
public class RagTraceStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public RagTraceStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Trace save(long messageId, Trace incoming) {
        Trace merged = forMessage(messageId)
                .map(previous -> merge(previous, incoming))
                .orElse(incoming);
        jdbc.update("""
                INSERT INTO rag_message_retrieval(message_id,knowledge_id,trace)
                VALUES (?,(SELECT id FROM knowledge_base WHERE id=?),?::jsonb)
                ON CONFLICT (message_id) DO UPDATE
                SET knowledge_id = COALESCE(EXCLUDED.knowledge_id, rag_message_retrieval.knowledge_id),
                    trace = EXCLUDED.trace
                """, messageId, merged.knowledgeId(), json.writeValueAsString(merged));
        return merged;
    }

    public static Trace merge(Trace previous, Trace incoming) {
        if (previous == null) return incoming;
        if (incoming == null) return previous;
        String query = mergeQueries(previous.query(), incoming.query());
        long elapsedMs = previous.elapsedMs() + incoming.elapsedMs();
        String ranking = pickRanking(previous.ranking(), incoming.ranking());
        var stages = new LinkedHashMap<String, Long>(previous.stages() == null ? Map.of() : previous.stages());
        if (incoming.stages() != null) {
            incoming.stages().forEach((stage, ms) -> stages.merge(stage, ms, Long::sum));
        }
        var warnings = new LinkedHashSet<String>();
        if (previous.warnings() != null) warnings.addAll(previous.warnings());
        if (incoming.warnings() != null) warnings.addAll(incoming.warnings());
        var byChunk = new LinkedHashMap<Long, Source>();
        if (previous.sources() != null) {
            for (Source s : previous.sources()) byChunk.put(s.chunkId(), s);
        }
        if (incoming.sources() != null) {
            for (Source s : incoming.sources()) {
                byChunk.merge(s.chunkId(), s, (a, b) -> scoreOf(b) >= scoreOf(a) ? b : a);
            }
        }
        var sorted = new ArrayList<>(byChunk.values());
        sorted.sort(Comparator.comparingDouble(RagTraceStore::scoreOf).reversed());
        var renumbered = new ArrayList<Source>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            Source s = sorted.get(i);
            renumbered.add(new Source("S" + (i + 1), s.chunkId(), s.documentId(), s.documentName(),
                    s.ordinal(), s.page(), s.heading(), s.startOffset(), s.endOffset(), s.text(),
                    s.vectorScore(), s.keywordScore(), s.rankScore(), s.rerankScore()));
        }
        long kbId = incoming.knowledgeId() > 0 ? incoming.knowledgeId() : previous.knowledgeId();
        return new Trace(kbId, query, elapsedMs, ranking, Map.copyOf(stages), List.copyOf(warnings), List.copyOf(renumbered));
    }

    private static String mergeQueries(String a, String b) {
        if (a == null || a.isBlank()) return b == null ? "" : b;
        if (b == null || b.isBlank()) return a;
        var parts = new LinkedHashSet<String>();
        for (String item : a.split("\\s*\\|\\s*")) {
            if (!item.isBlank()) parts.add(item.strip());
        }
        for (String item : b.split("\\s*\\|\\s*")) {
            if (!item.isBlank()) parts.add(item.strip());
        }
        return String.join(" | ", parts);
    }

    private static String pickRanking(String a, String b) {
        if (b == null || b.isBlank() || "NONE".equals(b)) return a != null ? a : "NONE";
        if (a == null || a.isBlank() || "NONE".equals(a)) return b;
        if (b.contains("RERANK")) return b;
        if (a.contains("RERANK")) return a;
        return b;
    }

    private static double scoreOf(Source s) {
        return s.rerankScore() != null ? s.rerankScore() : s.rankScore();
    }

    public java.util.Optional<Trace> forMessage(long messageId) {
        return jdbc.query("SELECT trace FROM rag_message_retrieval WHERE message_id=?",
                (row, n) -> json.readValue(row.getString(1), Trace.class), messageId).stream().findFirst();
    }

    public List<Saved> read(long conversationId) {
        return jdbc.query("""
                SELECT r.message_id,r.trace FROM rag_message_retrieval r
                JOIN conversation_message m ON m.id=r.message_id WHERE m.conversation_id=? ORDER BY m.id
                """, (row, n) -> new Saved(row.getLong(1), json.readValue(row.getString(2), Trace.class)), conversationId);
    }
}
