package com.lcq.aiagent.kb.etl;

import com.lcq.aiagent.kb.files.DocumentRepository;
import com.lcq.aiagent.kb.files.DocumentRepository.PublishedRevision;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
@DependsOn("etlSchema")
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
public class EtlService {
    public record Status(String state, int chunkCount, String error) {}
    record Work(UUID taskId, UUID runId, String path, String bucket, String key, String version) {}
    private record Current(String path, UUID taskId, String state, int count, String error) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final String model;

    public EtlService(JdbcTemplate jdbc, TransactionTemplate transactions,
                      @Value("${spring.ai.openai.embedding.model}") String model) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.model = model;
    }

    // The upload pointer and durable job commit together. Registering the listener does not backfill earlier uploads.
    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onPublished(PublishedRevision revision) {
        UUID id = jdbc.queryForObject("SELECT document_id FROM public.kb_import_task WHERE task_id=?", UUID.class, revision.taskId());
        Current doc = current(id, false);
        if (!revision.taskId().equals(doc.taskId())) return;
        if (KnowledgeFileReader.supports(doc.path())) put(id, doc.taskId());
    }

    public Status status(UUID documentId) {
        return describe(current(documentId, false));
    }

    public Status enqueue(UUID documentId) {
        return transactions.execute(tx -> {
            Current doc = current(documentId, true);
            if (!KnowledgeFileReader.supports(doc.path())) throw new ResponseStatusException(CONFLICT, "暂不支持这种文件格式");
            if (doc.taskId() == null) throw new ResponseStatusException(CONFLICT, "原件尚未核验完成");
            put(documentId, doc.taskId());
            return status(documentId);
        });
    }

    private void put(UUID documentId, UUID taskId) {
        // The same active or indexed revision is idempotent. Failed runs can be retried from the UI.
        jdbc.update("""
                INSERT INTO public.kb_etl_job(task_id,document_id,state,model) VALUES (?,?,'QUEUED',?)
                ON CONFLICT (task_id) DO UPDATE SET state='QUEUED', model=excluded.model, run_id=NULL,
                    lease_until=NULL, chunk_count=0, queued_at=now(), last_error=NULL
                WHERE kb_etl_job.state='FAILED' OR kb_etl_job.model<>excluded.model
                """, taskId, documentId, model);
    }

    private Current current(UUID documentId, boolean lock) {
        var docs = jdbc.query("""
                SELECT d.relative_path, d.current_task_id, j.state, j.chunk_count, j.last_error
                FROM public.kb_document d LEFT JOIN public.kb_etl_job j ON j.task_id=d.current_task_id AND j.model=?
                WHERE d.kb_id=? AND d.document_id=?
                """ + (lock ? " FOR UPDATE OF d" : ""), (r, n) -> new Current(r.getString(1),
                r.getObject(2, UUID.class), r.getString(3), r.getInt(4), r.getString(5)), model, DocumentRepository.LIBRARY, documentId);
        if (docs.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "找不到这份知识库文档");
        return docs.get(0);
    }

    private Status describe(Current doc) {
        if (!KnowledgeFileReader.supports(doc.path())) return new Status("UNSUPPORTED", 0, null);
        return new Status(doc.state() == null ? "NOT_INDEXED" : doc.state(), doc.count(), doc.error());
    }

    Work claim() {
        return transactions.execute(tx -> {
            UUID runId = UUID.randomUUID();
            var jobs = jdbc.query("""
                    SELECT j.task_id,d.relative_path,t.bucket,t.object_key,t.object_version_id
                    FROM public.kb_etl_job j JOIN public.kb_document d ON d.current_task_id=j.task_id
                    JOIN public.kb_import_task t ON j.task_id=t.task_id
                    WHERE j.model=? AND t.state='READY' AND (j.state='QUEUED' OR
                        (j.state='PROCESSING' AND j.lease_until<now()))
                    ORDER BY j.queued_at,j.task_id LIMIT 1 FOR UPDATE OF j SKIP LOCKED
                    """, (r, n) -> new Work(r.getObject(1, UUID.class), runId, r.getString(2), r.getString(3),
                    r.getString(4), r.getString(5)), model);
            if (jobs.isEmpty()) return null;
            Work job = jobs.get(0);
            jdbc.update("""
                    UPDATE public.kb_etl_job SET state='PROCESSING',run_id=?,lease_until=now()+interval '10 minutes',
                        chunk_count=0,last_error=NULL WHERE task_id=?
                    """, runId, job.taskId());
            jdbc.update("DELETE FROM public.kb_etl_chunk WHERE task_id=?", job.taskId());
            return job;
        });
    }

    // Every write locks and verifies the generation token. A replacement or reclaimed lease invalidates late work.
    boolean renew(Work job) {
        return jdbc.update("""
                UPDATE public.kb_etl_job j SET lease_until=now()+interval '10 minutes'
                FROM public.kb_document d WHERE j.task_id=? AND j.run_id=? AND j.state='PROCESSING'
                AND d.current_task_id=j.task_id
                """, job.taskId(), job.runId()) == 1;
    }

    boolean append(Work job, int start, List<KnowledgeFileReader.Chunk> chunks, List<float[]> vectors) {
        return Boolean.TRUE.equals(transactions.execute(tx -> {
            if (!renew(job)) return false;
            var rows = new ArrayList<Object[]>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                var chunk = chunks.get(i);
                rows.add(new Object[]{job.taskId(), start + i, chunk.text(), chunk.section(),
                        chunk.lineStart(), chunk.lineEnd(), Arrays.toString(vectors.get(i))});
            }
            jdbc.batchUpdate("""
                    INSERT INTO public.kb_etl_chunk(task_id,ordinal,text_content,section,line_start,line_end,embedding)
                    VALUES (?,?,?,?,?,?,?::vector)
                    """, rows);
            jdbc.update("UPDATE public.kb_etl_job SET chunk_count=? WHERE task_id=?", start + chunks.size(), job.taskId());
            return true;
        }));
    }

    void finish(Work job) {
        jdbc.update("""
                UPDATE public.kb_etl_job j SET state='INDEXED',run_id=NULL,lease_until=NULL
                FROM public.kb_document d WHERE j.task_id=? AND j.run_id=? AND j.state='PROCESSING'
                    AND d.current_task_id=j.task_id AND j.chunk_count>0
                """, job.taskId(), job.runId());
    }

    void fail(Work job, String reason) {
        transactions.executeWithoutResult(tx -> {
            int updated = jdbc.update("""
                    UPDATE public.kb_etl_job SET state='FAILED',last_error=?,run_id=NULL,lease_until=NULL,chunk_count=0
                    WHERE task_id=? AND run_id=? AND state='PROCESSING'
                    """, reason, job.taskId(), job.runId());
            if (updated == 1) jdbc.update("DELETE FROM public.kb_etl_chunk WHERE task_id=?", job.taskId());
        });
    }
}
