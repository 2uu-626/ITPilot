package com.itpilot.memory;

import com.itpilot.memory.ConversationMemory.Turn;
import com.itpilot.model.RagModelSettings.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

@Repository
class ContextStore {
    record Summary(long firstMessageId, long lastMessageId, String text, int count, Double score) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    ContextStore(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    long cursor(Turn turn) {
        return jdbc.queryForObject("""
                SELECT coalesce(max(last_message_id),0) FROM conversation_context_summary
                WHERE conversation_id=? AND last_message_id<?
                """, Long.class, turn.conversationId(), turn.assistantId());
    }

    void archive(Turn turn, Summary summary) {
        jdbc.update("""
                INSERT INTO conversation_context_summary (conversation_id,first_message_id,last_message_id,summary,message_count)
                VALUES (?,?,?,?,?) ON CONFLICT (conversation_id,last_message_id) DO NOTHING
                """, turn.conversationId(), summary.firstMessageId(), summary.lastMessageId(), summary.text(), summary.count());
    }

    List<Summary> recent(Turn turn, long before) {
        return jdbc.query("""
                SELECT *,NULL::float8 AS score FROM conversation_context_summary
                WHERE conversation_id=? AND last_message_id<? ORDER BY last_message_id DESC LIMIT 2
                """, this::summary, turn.conversationId(), before);
    }

    List<Summary> pending(Turn turn, long before, Connection model, String space) {
        return jdbc.query("""
                SELECT *,NULL::float8 AS score FROM conversation_context_summary
                WHERE conversation_id=? AND last_message_id<? AND
                  (embedding IS NULL OR embedding_revision<>? OR embedding_space<>? OR vector_dims(embedding)<>?)
                ORDER BY last_message_id LIMIT 6
                """, this::summary, turn.conversationId(), before, model.revision(), space, model.dimensions());
    }

    void index(Turn turn, Summary summary, Connection model, String space, String vector) {
        jdbc.update("""
                UPDATE conversation_context_summary SET embedding=CAST(? AS vector),embedding_revision=?,embedding_space=?
                WHERE conversation_id=? AND last_message_id=? AND (embedding_revision IS NULL OR embedding_revision<=?)
                """, vector, model.revision(), space, turn.conversationId(), summary.lastMessageId(), model.revision());
    }

    List<Summary> similar(Turn turn, long before, Connection model, String space, String vector) {
        return jdbc.query("""
                SELECT * FROM (
                  SELECT *,1-(embedding <=> CAST(? AS vector)) AS score FROM conversation_context_summary
                  WHERE conversation_id=? AND last_message_id<? AND embedding_revision=?
                    AND embedding_space=? AND vector_dims(embedding)=?
                ) candidates WHERE score>=0.35 ORDER BY score DESC,last_message_id DESC LIMIT 3
                """, this::summary, vector, turn.conversationId(), before, model.revision(), space, model.dimensions());
    }

    void save(Turn turn, ContextManager.Trace trace) {
        jdbc.update("""
                INSERT INTO conversation_context_trace (conversation_id,message_id,trace) VALUES (?,?,CAST(? AS jsonb))
                ON CONFLICT(message_id) DO UPDATE SET trace=excluded.trace
                """, turn.conversationId(), turn.assistantId(), json.writeValueAsString(trace));
    }

    List<ContextManager.Trace> traces(long conversationId) {
        return jdbc.query("""
                SELECT trace FROM conversation_context_trace WHERE conversation_id=? ORDER BY message_id
                """, (rs, row) -> json.readValue(rs.getString(1), ContextManager.Trace.class), conversationId);
    }

    private Summary summary(ResultSet row, int ignored) throws SQLException {
        return new Summary(row.getLong("first_message_id"), row.getLong("last_message_id"),
                row.getString("summary"), row.getInt("message_count"), row.getObject("score", Double.class));
    }
}
