package com.lcq.aiagent.kb.files;

import com.lcq.aiagent.kb.storage.UploadStorage;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
@DependsOn("uploadSchema")
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
public class DocumentDeletionService {
    private static final Logger log = LoggerFactory.getLogger(DocumentDeletionService.class);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final UploadStorage storage;
    private final String bucket;

    private record Target(UUID id, String key, String uploadId) {}

    public DocumentDeletionService(JdbcTemplate jdbc, TransactionTemplate transactions, UploadStorage storage,
                                   @Value("${app.kb.storage.bucket}") String bucket) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.storage = storage;
        this.bucket = bucket;
    }

    public boolean delete(UUID documentId) {
        return deleteDocuments(List.of(documentId), null);
    }

    public boolean deleteDirectory(String path) {
        String prefix = DocumentRepository.normalizePath(path) + "/";
        List<UUID> documentIds = descendants(prefix, false);
        if (documentIds.isEmpty()) throw new ResponseStatusException(NOT_FOUND, "找不到该知识库目录");
        return deleteDocuments(documentIds, prefix);
    }

    private List<UUID> descendants(String prefix, boolean lock) {
        return jdbc.queryForList("""
                SELECT document_id FROM public.kb_document WHERE kb_id = ? AND starts_with(relative_path, ?)
                ORDER BY document_id
                """ + (lock ? " FOR UPDATE" : ""), UUID.class, DocumentRepository.LIBRARY, prefix);
    }

    private boolean deleteDocuments(List<UUID> documentIds, String directoryPrefix) {
        var ids = new SqlArrayValue("uuid", documentIds.toArray());
        String key = checkTasks(ids, false);
        boolean storageAvailable = key == null || checkVersionListing(key);
        transactions.executeWithoutResult(status -> {
            // Serialize namespace edits with registration, then lock documents before tasks, as publication does.
            jdbc.execute("SELECT pg_advisory_xact_lock(610244, 2)");
            if (directoryPrefix != null) {
                if (!descendants(directoryPrefix, true).equals(documentIds)) {
                    throw new ResponseStatusException(CONFLICT, "目录内容已变化，请刷新后重新确认删除");
                }
            } else if (jdbc.queryForList("""
                    SELECT document_id FROM public.kb_document WHERE kb_id = ? AND document_id = ? FOR UPDATE
                    """, UUID.class, DocumentRepository.LIBRARY, documentIds.get(0)).isEmpty()) {
                return; // A repeated single-file deletion can still finish its pending tombstones below.
            }
            checkTasks(ids, true);
            retireDocuments(ids);
        });
        if (!storageAvailable) return false;
        // Bound foreground cleanup for the whole request, irrespective of folder size or revision count.
        var targets = jdbc.query("""
                SELECT task_id, object_key, multipart_upload_id FROM public.kb_deleted_object
                WHERE document_id = ANY(?) AND bucket = ? AND cleaned_at IS NULL
                ORDER BY task_id LIMIT 8
                """, (rs, n) -> new Target(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)),
                ids, bucket);
        for (var target : targets) {
            if (!clean(target)) break;
        }
        return !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT FROM public.kb_deleted_object WHERE document_id = ANY(?) AND cleaned_at IS NULL)
                """, Boolean.class, ids));
    }

    private boolean checkVersionListing(String key) {
        try {
            storage.checkVersionListing(key);
            return true;
        } catch (S3Exception failure) {
            if (failure.statusCode() == 401 || failure.statusCode() == 403
                    || (failure.awsErrorDetails() != null && "AccessDenied".equals(failure.awsErrorDetails().errorCode()))) {
                throw new ResponseStatusException(FORBIDDEN,
                        "RustFS 拒绝列出原件版本，请检查存储账号的 s3:ListBucketVersions 权限；文件仍保留在目录中");
            }
            if (failure.statusCode() >= 500 || failure.statusCode() == 429 || failure.statusCode() == 408) return false;
            throw new ResponseStatusException(BAD_GATEWAY, "RustFS 无法检查原件版本，请确认存储桶配置");
        } catch (SdkClientException offline) {
            return false;
        }
    }

    private void retireDocuments(SqlArrayValue ids) {
        jdbc.update("""
                INSERT INTO public.kb_deleted_object (task_id, document_id, bucket, object_key, multipart_upload_id)
                SELECT task_id, document_id, bucket, object_key, multipart_upload_id
                FROM public.kb_import_task WHERE document_id = ANY(?)
                """, ids);
        jdbc.update("UPDATE public.kb_document SET current_task_id = NULL WHERE document_id = ANY(?)", ids);
        jdbc.update("DELETE FROM public.kb_import_task WHERE document_id = ANY(?)", ids);
        jdbc.update("DELETE FROM public.kb_document WHERE document_id = ANY(?)", ids);
    }

    // Recheck under row locks when retiring; permissions are probed outside the transaction.
    private String checkTasks(SqlArrayValue ids, boolean lock) {
        String sql = """
                SELECT t.task_id, t.object_key, t.bucket, d.relative_path, t.state = 'VERIFYING' OR
                    (t.state = 'PENDING_UPLOAD' AND t.expires_at > now()) AS active
                FROM public.kb_import_task t JOIN public.kb_document d USING (document_id)
                WHERE t.document_id = ANY(?) AND d.kb_id = ? ORDER BY t.task_id
                """ + (lock ? " FOR UPDATE OF t" : "");
        return jdbc.query(sql, rs -> {
            String key = null;
            while (rs.next()) {
                key = rs.getString("object_key");
                if (rs.getBoolean("active")) {
                    throw new ResponseStatusException(CONFLICT, "文件「" + rs.getString("relative_path") + "」正在上传或核验，请完成后再删除");
                }
                if (!bucket.equals(rs.getString("bucket")) || !key.startsWith("imports/" + rs.getObject("task_id") + "/")) {
                    throw new ResponseStatusException(CONFLICT, "原件的存储位置与导入任务不匹配，无法删除");
                }
            }
            return key;
        }, ids, DocumentRepository.LIBRARY);
    }

    @Scheduled(fixedDelayString = "${app.kb.upload.reconcile-interval:30s}")
    public void reconcile() {
        List<Target> due = jdbc.query("""
                WITH due AS (
                    SELECT task_id FROM public.kb_deleted_object WHERE bucket = ? AND next_check_at <= now()
                    ORDER BY next_check_at, task_id LIMIT 32 FOR UPDATE SKIP LOCKED
                )
                UPDATE public.kb_deleted_object x SET next_check_at = now() + interval '2 minutes'
                FROM due WHERE x.task_id = due.task_id RETURNING x.task_id, x.object_key, x.multipart_upload_id
                """, (rs, n) -> new Target(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)), bucket);
        for (var target : due) clean(target);
    }

    private boolean clean(Target target) {
        try {
            if (target.uploadId() != null) storage.abortMultipart(target.key(), target.uploadId());
            storage.purgeObject(target.key());
        } catch (RuntimeException failure) {
            log.warn("删除 RustFS 原件 {} 失败，将重试（{}）", target.id(), failure.getClass().getSimpleName());
            jdbc.update("""
                    UPDATE public.kb_deleted_object SET cleaned_at = NULL, next_check_at = now() + interval '1 minute'
                    WHERE task_id = ?
                    """, target.id());
            return false;
        }
        // A presigned PUT started before expiry can finish later. Keep checking this retired key.
        jdbc.update("""
                UPDATE public.kb_deleted_object SET multipart_upload_id = NULL,
                    next_check_at = now() + CASE WHEN cleaned_at IS NULL THEN interval '5 minutes' ELSE interval '1 day' END,
                    cleaned_at = now() WHERE task_id = ?
                """, target.id());
        return true;
    }
}
