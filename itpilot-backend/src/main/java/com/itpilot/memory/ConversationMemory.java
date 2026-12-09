package com.itpilot.memory;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ConversationMemory {
    private static final String DEMO = "(SELECT id FROM sys_user WHERE username='demo')";

    public record Conversation(long id, String title, OffsetDateTime createdAt, OffsetDateTime updatedAt) {}
    public record Tokens(Integer promptTokens, Integer completionTokens, Integer totalTokens) {}
    public record SavedMessage(long id, String role, String content, String state, UUID requestId,
                               OffsetDateTime createdAt, Tokens usage) {}
    public record Turn(long conversationId, long assistantId, UUID requestId) {}

    private final JdbcTemplate jdbc;

    public ConversationMemory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Conversation> list() {
        return jdbc.query("SELECT * FROM conversation WHERE user_id=" + DEMO + " ORDER BY updated_at DESC,id DESC",
                this::conversation);
    }

    public Conversation create() {
        return jdbc.queryForObject("INSERT INTO conversation(user_id,title) VALUES (" + DEMO + ",'新会话') RETURNING *",
                this::conversation);
    }

    public Conversation get(long id) {
        return find(id, false);
    }

    public void lock(long id) {
        find(id, true);
    }

    public List<SavedMessage> messages(long id) {
        get(id);
        return jdbc.query("""
                SELECT * FROM conversation_message WHERE conversation_id=? ORDER BY id
                """, this::message, id);
    }

    public List<SavedMessage> recentContext(Turn turn, int limit) {
        return jdbc.query("""
                SELECT * FROM conversation_message
                WHERE conversation_id=? AND id<? AND (role='USER' OR (state='COMPLETE' AND content<>''))
                ORDER BY id DESC LIMIT ?
                """, this::message, turn.conversationId(), turn.assistantId(), limit).reversed();
    }

    public List<SavedMessage> contextRange(Turn turn, long after, long before, int limit) {
        return jdbc.query("""
                SELECT * FROM conversation_message WHERE conversation_id=? AND id>? AND id<?
                  AND (role='USER' OR (state='COMPLETE' AND content<>'')) ORDER BY id LIMIT ?
                """, this::message, turn.conversationId(), after, Math.min(before, turn.assistantId()), limit);
    }

    @Transactional
    public Turn begin(long conversationId, UUID requestId, String prompt) {
        Turn turn = openTurn(conversationId, requestId, prompt);
        int titleEnd = prompt.offsetByCodePoints(0, Math.min(32, prompt.codePointCount(0, prompt.length())));
        jdbc.update("""
                UPDATE conversation SET title=CASE WHEN title='新会话' THEN ? ELSE title END,updated_at=now()
                WHERE id=?
                """, prompt.substring(0, titleEnd).replaceAll("\\s+", " "), conversationId);
        return turn;
    }

    @Transactional
    public Turn resume(long conversationId, UUID requestId) {
        return openTurn(conversationId, requestId, null);
    }

    private Turn openTurn(long conversationId, UUID requestId, String prompt) {
        lock(conversationId);
        expireInterrupted(conversationId);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM conversation_message WHERE conversation_id=? AND request_id=?)
                """, Boolean.class, conversationId, requestId))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "这条消息已经提交，请刷新会话");
        }
        requireIdle(conversationId);
        if (prompt != null) {
            jdbc.update("""
                    INSERT INTO conversation_message(conversation_id,role,content,request_id) VALUES (?,'USER',?,?)
                    """, conversationId, prompt, requestId);
        }
        long assistantId = jdbc.queryForObject("""
                INSERT INTO conversation_message(conversation_id,role,content,request_id,state)
                VALUES (?,'ASSISTANT','',?,'GENERATING') RETURNING id
                """, Long.class, conversationId, requestId);
        return new Turn(conversationId, assistantId, requestId);
    }

    @Transactional
    public void finish(Turn turn, String state, String content, Tokens usage) {
        lock(turn.conversationId());
        int changed = jdbc.update("""
                UPDATE conversation_message SET content=?,state=?,prompt_tokens=?,completion_tokens=?,total_tokens=?
                WHERE id=? AND conversation_id=? AND state='GENERATING'
                """, content, state, usage.promptTokens(), usage.completionTokens(), usage.totalTokens(),
                turn.assistantId(), turn.conversationId());
        if (changed != 0) jdbc.update("UPDATE conversation SET updated_at=now() WHERE id=?", turn.conversationId());
    }

    @Transactional
    public void delete(long conversationId) {
        lock(conversationId);
        expireInterrupted(conversationId);
        requireIdle(conversationId);
        jdbc.update("DELETE FROM conversation WHERE id=?", conversationId);
    }

    private Conversation find(long id, boolean lock) {
        return jdbc.query("SELECT * FROM conversation WHERE id=? AND user_id=" + DEMO + (lock ? " FOR UPDATE" : ""),
                this::conversation, id).stream().findFirst().orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在"));
    }

    private void requireIdle(long id) {
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM conversation_message WHERE conversation_id=? AND state='GENERATING')
                """, Boolean.class, id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此会话正在生成，请先停止或等待完成");
        }
    }

    private void expireInterrupted(long id) {
        jdbc.update("""
                UPDATE conversation_message SET state='STOPPED' WHERE conversation_id=? AND state='GENERATING'
                AND created_at < now() - interval '3 minutes'
                """, id);
    }

    private Conversation conversation(ResultSet rs, int row) throws SQLException {
        return new Conversation(rs.getLong("id"), rs.getString("title"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class));
    }

    private SavedMessage message(ResultSet rs, int row) throws SQLException {
        return new SavedMessage(rs.getLong("id"), rs.getString("role"), rs.getString("content"), rs.getString("state"),
                rs.getObject("request_id", UUID.class), rs.getObject("created_at", OffsetDateTime.class),
                new Tokens(rs.getObject("prompt_tokens", Integer.class), rs.getObject("completion_tokens", Integer.class),
                        rs.getObject("total_tokens", Integer.class)));
    }
}
