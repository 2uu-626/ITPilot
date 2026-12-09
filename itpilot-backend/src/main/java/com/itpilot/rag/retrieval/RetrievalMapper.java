package com.itpilot.rag.retrieval;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class RetrievalMapper {
    public record Hit(long chunkId, long documentId, String documentName, int ordinal, Integer page,
                      String heading, int startOffset, int endOffset, String text, double score) {}

    private final JdbcTemplate jdbc;
    public RetrievalMapper(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public List<Hit> vector(long knowledgeId, long revision, int dimensions, String queryVector, double minimum, int limit) {
        // 按当前模型版本和维度隔离候选，避免距离运算接触不兼容向量。
        return jdbc.query("""
                WITH scoped AS MATERIALIZED (
                    SELECT c.*,d.name FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id
                    WHERE c.knowledge_id=? AND c.embedding_revision=? AND c.dimensions=? AND d.state='READY'
                ), scored AS (
                    SELECT id,document_id,name,ordinal,page,heading,start_offset,end_offset,body,
                           1-(embedding <=> ?::vector) AS score FROM scoped
                )
                SELECT * FROM scored WHERE score>=? ORDER BY score DESC,id LIMIT ?
                """, this::hit, knowledgeId, revision, dimensions, queryVector, minimum, limit);
    }

    public List<Hit> keyword(long knowledgeId, String query, int limit) {
        if (query.isBlank()) return List.of();
        return jdbc.query("""
                SELECT c.id,c.document_id,d.name,c.ordinal,c.page,c.heading,c.start_offset,c.end_offset,c.body,
                       ts_rank_cd(c.search_terms,q.terms,32) AS score
                FROM knowledge_chunk c JOIN knowledge_document d ON d.id=c.document_id,
                     to_tsquery('simple',?) AS q(terms)
                WHERE c.knowledge_id=? AND d.state='READY' AND c.search_terms @@ q.terms
                ORDER BY score DESC,c.id LIMIT ?
                """, this::hit, query, knowledgeId, limit);
    }

    private Hit hit(ResultSet row, int n) throws SQLException {
        return new Hit(row.getLong(1), row.getLong(2), row.getString(3), row.getInt(4), row.getObject(5, Integer.class),
                row.getString(6), row.getInt(7), row.getInt(8), row.getString(9), row.getDouble(10));
    }
}
