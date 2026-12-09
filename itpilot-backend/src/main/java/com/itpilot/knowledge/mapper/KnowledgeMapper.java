package com.itpilot.knowledge.mapper;

import com.itpilot.knowledge.entity.KnowledgeData.*;
import com.itpilot.knowledge.splitter.ChunkSplitter.Draft;
import com.itpilot.model.RagModelSettings;
import com.itpilot.rag.retrieval.KeywordTerms;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
public class KnowledgeMapper {
    public record Job(long id, long knowledgeId, long revision, String format, byte[] bytes) {}

    private static final String BASE = """
            SELECT k.*, (SELECT count(*) FROM knowledge_document d WHERE d.knowledge_id=k.id) AS document_count
            FROM knowledge_base k
            """;
    private static final String DOCUMENT = """
            SELECT id,knowledge_id,name,format,file_size,state,progress,stage,error_message,vector_state,
                   chunk_count,created_at,updated_at FROM knowledge_document
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public KnowledgeMapper(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<Base> bases() { return jdbc.query(BASE + " ORDER BY k.id DESC", this::mapBase); }

    public Optional<Base> base(long id) {
        return jdbc.query(BASE + " WHERE k.id=?", this::mapBase, id).stream().findFirst();
    }

    public long create(Input input) {
        return jdbc.queryForObject("""
                INSERT INTO knowledge_base(name,description,chunk_size,chunk_overlap,strategy)
                VALUES (?,?,?,?,?::jsonb) RETURNING id
                """, Long.class, fields(input));
    }

    @Transactional
    public boolean update(long id, Input input) {
        Object[] fields = fields(input);
        List<Boolean> changes = jdbc.query("""
                WITH previous AS (SELECT id,chunk_size,chunk_overlap FROM knowledge_base WHERE id=? FOR UPDATE)
                UPDATE knowledge_base k SET name=?,description=?,chunk_size=?,chunk_overlap=?,strategy=?::jsonb
                FROM previous p WHERE p.id=k.id
                RETURNING k.chunk_size<>p.chunk_size OR k.chunk_overlap<>p.chunk_overlap
                """, (row, n) -> row.getBoolean(1), id, fields[0], fields[1], fields[2], fields[3], fields[4]);
        if (changes.contains(true)) enqueueAll(id);
        return !changes.isEmpty();
    }

    public boolean deleteBase(long id) { return jdbc.update("DELETE FROM knowledge_base WHERE id=?", id) == 1; }

    public List<Document> documents(long id) {
        return jdbc.query(DOCUMENT + " WHERE knowledge_id=? ORDER BY id DESC", this::mapDocument, id);
    }

    public Optional<Document> document(long base, long id) {
        return jdbc.query(DOCUMENT + " WHERE knowledge_id=? AND id=?", this::mapDocument, base, id).stream().findFirst();
    }

    public Optional<Long> insertDocument(long id, String name, String format, String hash, byte[] data) {
        return jdbc.query("""
                INSERT INTO knowledge_document(knowledge_id,name,format,sha256,file_content,file_size,state)
                VALUES (?,?,?,?,?,?,'QUEUED') ON CONFLICT (knowledge_id,sha256) DO NOTHING RETURNING id
                """, (row, n) -> row.getLong(1), id, name, format, hash, data, data.length).stream().findFirst();
    }

    public boolean deleteDocument(long base, long id) {
        return jdbc.update("DELETE FROM knowledge_document WHERE knowledge_id=? AND id=?", base, id) == 1;
    }

    public boolean enqueue(long base, long id) {
        return jdbc.update("""
                UPDATE knowledge_document SET revision=revision+1,state='QUEUED',progress=0,stage='QUEUED',
                    error_message=NULL,vector_state='PENDING',lease_until=NULL,updated_at=now()
                WHERE knowledge_id=? AND id=? AND state <> 'PROCESSING' AND state <> 'QUEUED'
                """, base, id) == 1;
    }

    private void enqueueAll(long base) {
        jdbc.update("""
                UPDATE knowledge_document SET revision=revision+1,state='QUEUED',progress=0,stage='QUEUED',
                    error_message=NULL,vector_state='PENDING',lease_until=NULL,updated_at=now()
                WHERE knowledge_id=?
                """, base);
    }

    public List<Chunk> chunks(long base, long document, int offset, int limit) {
        return jdbc.query("""
                SELECT id,document_id,ordinal,page,heading,start_offset,end_offset,body,embedding IS NOT NULL
                FROM knowledge_chunk WHERE knowledge_id=? AND document_id=? ORDER BY ordinal LIMIT ? OFFSET ?
                """, (row, n) -> new Chunk(row.getLong(1), row.getLong(2), row.getInt(3), row.getObject(4, Integer.class),
                row.getString(5), row.getInt(6), row.getInt(7), row.getString(8), row.getBoolean(9)),
                base, document, limit, offset);
    }

    public Optional<Job> claim() {
        return jdbc.query("""
                WITH next_job AS (
                    SELECT id FROM knowledge_document
                    WHERE state='QUEUED' OR (state='PROCESSING' AND lease_until < now())
                    ORDER BY updated_at,id FOR UPDATE SKIP LOCKED LIMIT 1
                )
                UPDATE knowledge_document d SET state='PROCESSING',revision=revision+1,progress=8,stage='PARSING',
                    lease_until=now()+interval '2 minutes',updated_at=now()
                FROM next_job n WHERE d.id=n.id
                RETURNING d.id,d.knowledge_id,d.revision,d.format,d.file_content
                """, (row, n) -> new Job(row.getLong(1), row.getLong(2), row.getLong(3),
                row.getString(4), row.getBytes(5))).stream().findFirst();
    }

    public boolean progress(Job job, String stage, int progress) {
        return jdbc.update("""
                UPDATE knowledge_document SET progress=?,stage=?,lease_until=now()+interval '2 minutes',updated_at=now()
                WHERE id=? AND revision=? AND state='PROCESSING'
                """, progress, stage, job.id(), job.revision()) == 1;
    }

    @Transactional
    public void finish(Job job, List<Draft> chunks, List<String> vectors, Integer dimensions,
                       long expectedModelRevision, String vectorState, String error) {
        jdbc.execute(RagModelSettings.EMBEDDING_CHANGE_LOCK);
        Long currentModelRevision = jdbc.queryForObject("""
                SELECT coalesce((SELECT revision FROM rag_model_settings WHERE kind='embedding'),0)
                """, Long.class);
        if (currentModelRevision == null || currentModelRevision != expectedModelRevision) {
            jdbc.update("""
                    UPDATE knowledge_document SET state='QUEUED',stage='QUEUED',progress=0,vector_state='PENDING',
                        lease_until=NULL,updated_at=now() WHERE id=? AND revision=? AND state='PROCESSING'
                    """, job.id(), job.revision());
            return;
        }
        // 在同一事务内抢占提交权并替换所有分块。过期、已删除或被重新排队的任务不会覆盖新索引。
        int matched = jdbc.update("""
                UPDATE knowledge_document SET state='READY',stage='READY',progress=100,chunk_count=?,
                    vector_state=?, error_message=?,lease_until=NULL,updated_at=now()
                WHERE id=? AND revision=? AND state='PROCESSING'
                """, chunks.size(), vectorState, error, job.id(), job.revision());
        if (matched != 1) return;
        jdbc.update("DELETE FROM knowledge_chunk WHERE document_id=?", job.id());
        var values = new ArrayList<Object[]>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Draft chunk = chunks.get(i);
            values.add(new Object[]{job.id(), job.knowledgeId(), chunk.ordinal(), chunk.page(), chunk.heading(),
                    chunk.startOffset(), chunk.endOffset(), chunk.text(),
                    KeywordTerms.document(chunk.heading() + " " + chunk.text()),
                    vectors == null ? null : vectors.get(i), dimensions, vectors == null ? null : expectedModelRevision});
        }
        jdbc.batchUpdate("""
                INSERT INTO knowledge_chunk(document_id,knowledge_id,ordinal,page,heading,start_offset,end_offset,
                    body,lexemes,embedding,dimensions,embedding_revision)
                VALUES (?,?,?,?,?,?,?,?,?,?::vector,?,?)
                """, values);
    }

    public void fail(Job job, String error) {
        jdbc.update("""
                UPDATE knowledge_document SET state='FAILED',stage='FAILED',error_message=?,vector_state='FAILED',
                    lease_until=NULL,updated_at=now() WHERE id=? AND revision=? AND state='PROCESSING'
                """, error, job.id(), job.revision());
    }

    private Object[] fields(Input input) {
        return new Object[]{input.name().strip(), input.description() == null ? "" : input.description().strip(),
                input.chunkSize(), input.chunkOverlap(),
                json.writeValueAsString(input.strategy() == null ? Strategy.defaults() : input.strategy())};
    }

    private Base mapBase(ResultSet row, int n) throws SQLException {
        return new Base(row.getLong("id"), row.getString("name"), row.getString("description"),
                row.getInt("chunk_size"), row.getInt("chunk_overlap"),
                json.readValue(row.getString("strategy"), Strategy.class), row.getInt("document_count"),
                row.getObject("created_at", OffsetDateTime.class));
    }

    private Document mapDocument(ResultSet row, int n) throws SQLException {
        return new Document(row.getLong(1), row.getLong(2), row.getString(3), row.getString(4), row.getInt(5),
                row.getString(6), row.getInt(7), row.getString(8), row.getString(9), row.getString(10),
                row.getInt(11), row.getObject(12, OffsetDateTime.class), row.getObject(13, OffsetDateTime.class));
    }
}
