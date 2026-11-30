package com.lcq.aiagent.kb.files;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

@Repository
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
public class DocumentRepository {
    static final String LIBRARY = "cosmetics";
    public record Revision(UUID taskId, String state, String filename, String bucket, String objectKey, String versionId,
                           Long actualSize, String verifiedSha256, String lastError, Instant createdAt) {}
    public record Detail(UUID documentId, String path, Revision current, Revision latest) {}
    public record Entry(String kind, String name, String path, UUID documentId, UUID currentTaskId, String latestState) {}
    public record Directory(String parent, List<Entry> entries, Integer nextOffset) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public DocumentRepository(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    public static String normalizePath(String path) {
        if (path == null || path.isBlank() || path.contains("\\") || path.matches("^[A-Za-z]:.*")
                || path.chars().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(BAD_REQUEST, "请提供知识库内的相对路径");
        }
        String normalized = Normalizer.normalize(path, Normalizer.Form.NFC);
        if (normalized.getBytes(StandardCharsets.UTF_8).length > 1600) {
            throw new ResponseStatusException(BAD_REQUEST, "路径过长");
        }
        for (String segment : normalized.split("/", -1)) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..") || segment.length() > 255) {
                throw new ResponseStatusException(BAD_REQUEST, "路径包含无效的目录或文件名");
            }
        }
        return normalized;
    }

    private static final String DETAIL = """
            SELECT d.document_id, d.relative_path, d.current_task_id, last.task_id latest_id,
                   t.task_id, t.state, t.original_name, t.bucket, t.object_key, t.object_version_id,
                   t.actual_size, t.verified_sha256, t.last_error, t.created_at
            FROM public.kb_document d
            LEFT JOIN LATERAL (
                SELECT task_id FROM public.kb_import_task WHERE document_id = d.document_id
                ORDER BY created_at DESC, task_id DESC LIMIT 1
            ) last ON true
            LEFT JOIN public.kb_import_task t ON t.document_id = d.document_id
                AND t.task_id IN (d.current_task_id, last.task_id)
            WHERE d.kb_id = ?
            """;

    public Detail find(String path) {
        return jdbc.query(DETAIL + " AND d.relative_path = ?", detailReader(), LIBRARY, normalizePath(path));
    }

    public Detail get(UUID id) {
        var detail = jdbc.query(DETAIL + " AND d.document_id = ?", detailReader(), LIBRARY, id);
        if (detail == null) throw new ResponseStatusException(NOT_FOUND, "找不到这份知识库文档");
        return detail;
    }

    private ResultSetExtractor<Detail> detailReader() {
        return rs -> {
            if (!rs.next()) return null;
            UUID id = rs.getObject("document_id", UUID.class);
            String path = rs.getString("relative_path");
            UUID currentId = rs.getObject("current_task_id", UUID.class);
            UUID latestId = rs.getObject("latest_id", UUID.class);
            Revision current = null, latest = null;
            do {
                UUID taskId = rs.getObject("task_id", UUID.class);
                if (taskId != null) {
                    Revision item = revision(rs, taskId);
                    if (taskId.equals(currentId)) current = item;
                    if (taskId.equals(latestId)) latest = item;
                }
            } while (rs.next());
            return new Detail(id, path, current, latest);
        };
    }

    private static Revision revision(ResultSet rs, UUID taskId) throws SQLException {
        return new Revision(taskId, rs.getString("state"), rs.getString("original_name"),
                rs.getString("bucket"), rs.getString("object_key"), rs.getString("object_version_id"),
                rs.getObject("actual_size", Long.class), rs.getString("verified_sha256"),
                rs.getString("last_error"), rs.getTimestamp("created_at").toInstant());
    }

    public Directory list(String parent, int offset, int limit) {
        if (offset < 0 || limit < 1 || limit > 500) {
            throw new ResponseStatusException(BAD_REQUEST, "offset 应为非负数，limit 应在 1～500 之间");
        }
        String dir = parent == null || parent.isEmpty() ? "" : normalizePath(parent);
        String prefix = dir.isEmpty() ? "" : dir + "/";
        List<Entry> rows = jdbc.query("""
                WITH descendants AS (
                    SELECT document_id, current_task_id, substring(relative_path FROM char_length(?::text)+1) tail
                    FROM public.kb_document WHERE kb_id = ? AND starts_with(relative_path, ?)
                ), children AS (
                    SELECT DISTINCT 'folder' kind, split_part(tail, '/', 1) name, null::uuid doc, null::uuid current_id
                    FROM descendants WHERE strpos(tail, '/') > 0
                    UNION ALL
                    SELECT 'file', tail, document_id, current_task_id FROM descendants WHERE strpos(tail, '/') = 0
                ), page AS (
                    SELECT * FROM children ORDER BY (kind='folder') DESC, name COLLATE "C" LIMIT ? OFFSET ?
                )
                SELECT page.*, last.state FROM page
                LEFT JOIN LATERAL (
                    SELECT state FROM public.kb_import_task WHERE document_id = page.doc
                    ORDER BY created_at DESC, task_id DESC LIMIT 1
                ) last ON true ORDER BY (kind='folder') DESC, name COLLATE "C"
                """, (rs, n) -> new Entry(rs.getString("kind"), rs.getString("name"), prefix + rs.getString("name"),
                rs.getObject("doc", UUID.class), rs.getObject("current_id", UUID.class), rs.getString("state")),
                prefix, LIBRARY, prefix, limit + 1, offset);
        return rows.size() > limit ? new Directory(dir, rows.subList(0, limit), offset + limit)
                : new Directory(dir, rows, null);
    }

    /** Registering a task and choosing its base version must share the caller's short SQL transaction. */
    public Detail lockPath(String path) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("lockPath requires a transaction");
        }
        String normalized = normalizePath(path);
        // Two different new paths may still collide as directory and file. Serialize namespace edits only.
        jdbc.execute("SELECT pg_advisory_xact_lock(610244, 2)");
        boolean collision = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM public.kb_document WHERE kb_id = ? AND
                  (starts_with(relative_path, ? || '/') OR starts_with(?, relative_path || '/')))
                """, Boolean.class, LIBRARY, normalized, normalized));
        if (collision) throw new ResponseStatusException(CONFLICT, "文件与目录路径冲突");
        jdbc.update("""
                INSERT INTO public.kb_document (document_id, kb_id, relative_path) VALUES (?, ?, ?)
                ON CONFLICT (kb_id, relative_path) DO NOTHING
                """, UUID.randomUUID(), LIBRARY, normalized);
        jdbc.queryForObject("""
                SELECT document_id FROM public.kb_document WHERE kb_id = ? AND relative_path = ? FOR UPDATE
                """, UUID.class, LIBRARY, normalized);
        return find(normalized);
    }

    public void cacheVerifiedHash(UUID taskId, String versionId, String hash) {
        jdbc.update("""
                UPDATE public.kb_import_task SET verified_sha256 = ?, verified_at = now()
                WHERE task_id = ? AND object_version_id = ? AND state = 'READY' AND verified_sha256 IS NULL
                """, hash, taskId, versionId);
    }

    public void publish(UUID taskId, long size, String eTag, String version, String actualSha256) {
        transactions.executeWithoutResult(tx -> {
            if (jdbc.queryForList("""
                    SELECT d.document_id FROM public.kb_document d JOIN public.kb_import_task t
                      ON t.document_id = d.document_id WHERE t.task_id = ? FOR UPDATE OF d
                    """, UUID.class, taskId).isEmpty()) return; // A late verifier can race a completed deletion.
            // Once a revision is published, a late retry or reconciler cannot replace its bytes or its state.
            int changed = jdbc.update("""
                    UPDATE public.kb_import_task t
                    SET actual_size = ?, object_etag = ?, object_version_id = ?,
                        state = verdict.state, last_error = verdict.reason,
                        verified_sha256 = verdict.hash, verified_at = CASE WHEN verdict.hash IS NOT NULL THEN now() END,
                        ready_at = CASE WHEN verdict.state = 'READY' THEN now() END
                    FROM (
                        SELECT x.task_id, coalesce(result.reason,
                                   CASE WHEN ordering.superseded THEN '已有更新的导入任务，此次原件未发布' END) reason,
                               CASE WHEN result.reason IS NOT NULL THEN 'FAILED'
                                    WHEN ordering.superseded THEN 'SUPERSEDED'
                                    ELSE 'READY' END state,
                               CASE WHEN result.reason IS NULL THEN ?::text END hash
                        FROM public.kb_import_task x JOIN public.kb_document d USING (document_id)
                        CROSS JOIN LATERAL (
                            SELECT d.current_task_id IS DISTINCT FROM x.base_task_id OR EXISTS (
                                SELECT FROM public.kb_import_task newer WHERE newer.document_id = x.document_id
                                  AND (newer.created_at, newer.task_id) > (x.created_at, x.task_id)
                            ) superseded
                        ) ordering
                        CROSS JOIN LATERAL (
                            SELECT CASE WHEN x.expected_size <> ? THEN '对象大小与上传申请不符'
                                        WHEN nullif(?::text, '') IS NULL THEN '未取得原件版本'
                                        WHEN ?::text IS NULL THEN '未取得原件指纹'
                                        WHEN x.expected_sha256 IS NOT NULL AND x.expected_sha256 <> ?
                                            THEN '原件 SHA-256 与上传申请不符' END reason
                        ) result WHERE x.task_id = ?
                    ) verdict
                    WHERE t.task_id = verdict.task_id AND t.state IN ('PENDING_UPLOAD', 'VERIFYING', 'EXPIRED')
                    """, size, eTag, version, actualSha256, size, version, actualSha256, actualSha256, taskId);
            if (changed == 1) {
                jdbc.update("""
                        UPDATE public.kb_document d SET current_task_id = t.task_id, updated_at = now()
                        FROM public.kb_import_task t WHERE t.task_id = ? AND t.document_id = d.document_id
                          AND t.state = 'READY' AND d.current_task_id IS NOT DISTINCT FROM t.base_task_id
                        """, taskId);
            }
        });
    }
}
