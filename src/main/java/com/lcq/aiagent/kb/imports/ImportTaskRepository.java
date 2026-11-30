package com.lcq.aiagent.kb.imports;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.NOT_FOUND;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
class ImportTaskRepository {
    record Task(UUID id, String filename, String bucket, String key, String contentType, long size,
                String state, String mode, long partSize, String uploadId, Long actualSize,
                String eTag, String versionId, String error, Instant expiresAt,
                UUID documentId, String expectedSha256, String disposition) {
        boolean multipart() {
            return "multipart".equals(mode);
        }
    }

    private final JdbcTemplate jdbc;

    ImportTaskRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insert(UUID id, String tokenHash, String filename, String bucket, String key, String type,
                long size, String mode, long partSize, UUID documentId, UUID baseId, String digest, String disposition) {
        jdbc.update("""
                INSERT INTO public.kb_import_task
                (task_id, task_token_hash, original_name, bucket, object_key, content_type, expected_size, upload_mode, part_size,
                 document_id, base_task_id, expected_sha256, disposition)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, tokenHash, filename, bucket, key, type, size, mode, partSize, documentId, baseId, digest, disposition);
    }

    boolean isRetired(UUID taskId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM public.kb_deleted_object WHERE task_id = ?)
                """, Boolean.class, taskId));
    }

    boolean bindUploadId(UUID id, String uploadId) {
        return jdbc.update("""
                UPDATE public.kb_import_task SET multipart_upload_id = ?
                WHERE task_id = ? AND state = 'PENDING_UPLOAD' AND multipart_upload_id IS NULL
                """, uploadId, id) == 1;
    }

    boolean hasActiveUpload(UUID documentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM public.kb_import_task WHERE document_id = ?
                   AND (state = 'VERIFYING' OR (state = 'PENDING_UPLOAD' AND expires_at > now())))
                """, Boolean.class, documentId));
    }

    Task get(UUID id) {
        return jdbc.query("SELECT * FROM public.kb_import_task WHERE task_id = ?", this::map, id)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "未找到上传任务"));
    }

    Optional<Task> findAuthorized(UUID id, String hash) {
        return jdbc.query("SELECT * FROM public.kb_import_task WHERE task_id = ? AND task_token_hash = ?",
                this::map, id, hash).stream().findFirst();
    }

    boolean renew(UUID id) {
        return jdbc.update("""
                UPDATE public.kb_import_task SET expires_at = now() + interval '24 hours'
                WHERE task_id = ? AND state = 'PENDING_UPLOAD' AND expires_at > now()
                """, id) == 1;
    }

    boolean startVerification(UUID id, long size, String eTag, String version) {
        return jdbc.update("""
                UPDATE public.kb_import_task SET actual_size = ?, object_etag = ?, object_version_id = ?,
                    state = 'VERIFYING', next_check_at = now() + interval '10 minutes'
                WHERE task_id = ? AND state IN ('PENDING_UPLOAD', 'EXPIRED')
                """, size, eTag, version, id) == 1;
    }

    boolean expireIfDue(UUID id) {
        return jdbc.update("""
                UPDATE public.kb_import_task SET state = 'EXPIRED'
                WHERE task_id = ? AND state = 'PENDING_UPLOAD' AND expires_at <= now()
                """, id) == 1;
    }

    void clearAbortedUpload(UUID id) {
        jdbc.update("UPDATE public.kb_import_task SET multipart_upload_id = NULL WHERE task_id = ? AND state = 'EXPIRED'", id);
    }

    List<Task> due(String bucket) {
        // Claim only the check, never hold a row lock across an S3 call.
        return jdbc.query("""
                WITH candidates AS (
                    SELECT task_id FROM public.kb_import_task
                    WHERE bucket = ? AND state IN ('PENDING_UPLOAD', 'EXPIRED', 'VERIFYING') AND next_check_at <= now()
                    ORDER BY next_check_at LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE public.kb_import_task t SET next_check_at = now() +
                  CASE WHEN state = 'EXPIRED' AND multipart_upload_id IS NULL
                       THEN interval '1 day' WHEN state = 'VERIFYING' THEN interval '10 minutes' ELSE interval '1 minute' END
                FROM candidates c WHERE t.task_id = c.task_id RETURNING t.*
                """, this::map, bucket);
    }

    private Task map(ResultSet rs, int ignored) throws SQLException {
        return new Task(rs.getObject("task_id", UUID.class), rs.getString("original_name"),
                rs.getString("bucket"), rs.getString("object_key"), rs.getString("content_type"),
                rs.getLong("expected_size"), rs.getString("state"), rs.getString("upload_mode"),
                rs.getLong("part_size"), rs.getString("multipart_upload_id"),
                rs.getObject("actual_size", Long.class), rs.getString("object_etag"),
                rs.getString("object_version_id"), rs.getString("last_error"), rs.getTimestamp("expires_at").toInstant(),
                rs.getObject("document_id", UUID.class), rs.getString("expected_sha256"), rs.getString("disposition"));
    }
}
