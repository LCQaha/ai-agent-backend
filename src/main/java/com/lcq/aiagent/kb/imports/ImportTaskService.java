package com.lcq.aiagent.kb.imports;

import com.lcq.aiagent.kb.auth.UploadAuthorization;
import com.lcq.aiagent.kb.files.DocumentRepository;
import com.lcq.aiagent.kb.files.DocumentRepository.Revision;
import com.lcq.aiagent.kb.imports.ImportTaskController.CreateRequest;
import com.lcq.aiagent.kb.imports.ImportTaskRepository.Task;
import com.lcq.aiagent.kb.storage.UploadStorage;
import com.lcq.aiagent.kb.storage.UploadStorage.UploadedPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.text.Normalizer;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
class ImportTaskService {
    private static final Logger log = LoggerFactory.getLogger(ImportTaskService.class);
    private static final long MIB = 1024L * 1024;
    private static final long MAX_PARTS = 10_000;
    private static final long MAX_PART_SIZE = 5 * 1024 * MIB;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ImportTaskRepository tasks;
    private final DocumentRepository documents;
    private final TransactionTemplate transactions;
    private final UploadStorage storage;
    private final UploadAuthorization authorization;
    private final String bucket;
    private final long multipartThreshold;
    private final long basePartSize;

    ImportTaskService(ImportTaskRepository tasks, DocumentRepository documents, TransactionTemplate transactions,
                      UploadStorage storage, UploadAuthorization authorization,
                      @Value("${app.kb.storage.bucket}") String bucket,
                      @Value("${app.kb.upload.multipart-threshold-bytes:67108864}") long multipartThreshold,
                      @Value("${app.kb.upload.part-size-bytes:16777216}") long basePartSize) {
        if (multipartThreshold < 1 || multipartThreshold > MAX_PART_SIZE
                || basePartSize < 5 * MIB || basePartSize > MAX_PART_SIZE) {
            throw new IllegalArgumentException("单次上传阈值应为 1 字节至 5 GiB，分段大小应为 5 MiB 至 5 GiB");
        }
        this.multipartThreshold = multipartThreshold;
        this.basePartSize = basePartSize;
        this.tasks = tasks;
        this.transactions = transactions;
        this.documents = documents;
        this.storage = storage;
        this.authorization = authorization;
        this.bucket = bucket;
    }

    record Ticket(String url, Map<String, String> headers) {}
    record Created(UUID taskId, String taskToken, String state, String uploadMode, String bucket, String objectKey,
                   long size, long partSize, String url, Map<String, String> headers, UUID documentId, String disposition) {}
    record Status(UUID taskId, String state, String filename, String bucket, String objectKey, long size,
                  Long actualSize, String eTag, String versionId, String lastError, UUID documentId, String disposition) {
        static Status of(Task task) {
            return new Status(task.id(), task.state(), task.filename(), task.bucket(), task.key(), task.size(),
                    task.actualSize(), task.eTag(), task.versionId(), task.error(), task.documentId(), task.disposition());
        }
    }

    Created create(String grant, CreateRequest request, String suppliedToken) {
        Instant grantExpiry = authorization.requireGrant(grant);
        String type = request.contentType() == null || request.contentType().isBlank() ? "application/octet-stream" : request.contentType();
        String path = validatedPath(request, type);
        boolean clientKey = request.requestId() != null;
        if (clientKey != (suppliedToken != null) || clientKey && !suppliedToken.matches("[A-Za-z0-9_-]{43}")) {
            throw badRequest("重试标识需与有效的任务令牌一起提供");
        }
        UUID id = clientKey ? request.requestId() : UUID.randomUUID();
        String token = clientKey ? suppliedToken : newToken();
        var snapshot = documents.find(path);
        Revision prior = snapshot == null ? null : snapshot.current();
        String disposition = compare(prior, request);
        // Storage I/O precedes the short transaction; lockPath rechecks the observed version.
        Task task;
        try {
            task = transactions.execute(status -> register(request, path, type, prior, disposition, id, token));
        } catch (DuplicateKeyException ex) {
            throw conflict("上传请求标识已被占用");
        }
        if (task == null) {
            return new Created(prior.taskId(), null, "UNCHANGED", null, prior.bucket(), prior.objectKey(),
                    request.size(), 0, null, Map.of(), snapshot.documentId(), disposition);
        }
        Ticket ticket = new Ticket(null, Map.of());
        if ("PENDING_UPLOAD".equals(task.state())) {
            if (!task.expiresAt().isAfter(Instant.now())) throw conflict("上传任务已过期，请重新登记");
            if (!task.multipart()) {
                ticket = singleTicket(task.key(), task.contentType(), grantExpiry);
            } else if (task.uploadId() == null) {
                ensureMultipart(task);
                task = tasks.get(task.id());
            }
        }
        return new Created(task.id(), token, task.state(), task.mode(), task.bucket(), task.key(), task.size(),
                task.partSize(), ticket.url(), ticket.headers(), task.documentId(), task.disposition());
    }

    private static String validatedPath(CreateRequest request, String type) {
        String filename = request.filename();
        long size = request.size();
        if (filename == null || filename.isBlank() || filename.length() > 255 || filename.contains("/")
                || filename.contains("\\") || filename.chars().anyMatch(Character::isISOControl)) {
            throw badRequest("请提供有效的文件名");
        }
        if (size <= 0 || size > MAX_PART_SIZE * MAX_PARTS) {
            throw badRequest("文件大小必须为正且不能超过对象存储的分段上限");
        }
        if (type.length() > 255 || !type.chars().allMatch(c -> c >= 32 && c < 127)) {
            throw badRequest("文件类型无效");
        }

        String path = DocumentRepository.normalizePath(request.relativePath() == null ? filename : request.relativePath());
        if (!path.substring(path.lastIndexOf('/') + 1).equals(Normalizer.normalize(filename, Normalizer.Form.NFC))) {
            throw badRequest("文件名与相对路径不匹配");
        }
        boolean legacyRequest = request.relativePath() == null && request.requestId() == null && request.sha256() == null;
        if (!legacyRequest && (request.sha256() == null || !request.sha256().matches("[a-f0-9]{64}"))) {
            throw badRequest("请提供完整文件的 SHA-256 小写十六进制值");
        }
        return path;
    }

    private Task register(CreateRequest request, String path, String type, Revision prior,
                          String disposition, UUID id, String token) {
        String filename = request.filename();
        long size = request.size();
        var document = documents.lockPath(path);
        if (tasks.isRetired(id)) throw conflict("原上传任务已删除，请重新选择文件");

        var existing = request.requestId() != null ? tasks.findAuthorized(id, sha256(token)).orElse(null) : null;
        if (existing != null) {
            if (!document.documentId().equals(existing.documentId()) || size != existing.size()
                    || !Objects.equals(request.sha256(), existing.expectedSha256())
                    || !type.equals(existing.contentType())) {
                throw conflict("相同的请求标识已用于其他文件");
            }
            return existing;
        }
        UUID base = document.current() == null ? null : document.current().taskId();
        if (!Objects.equals(base, prior == null ? null : prior.taskId())) {
            throw conflict("文档版本已变化，请重新核对后继续");
        }
        if (tasks.hasActiveUpload(document.documentId())) {
            throw conflict("该路径正在上传或核验，请稍后重试");
        }
        if ("UNCHANGED".equals(disposition)) {
            return null;
        }
        boolean multipart = size > multipartThreshold;
        long partSize = multipart ? Math.max(basePartSize, (1 + (size - 1) / (MAX_PARTS * MIB)) * MIB) : 0;
        int dot = filename.lastIndexOf('.');
        String suffix = dot > 0 && filename.substring(dot + 1).matches("[a-zA-Z0-9]{1,16}") ? filename.substring(dot) : "";
        tasks.insert(id, sha256(token), filename, bucket, "imports/" + id + "/source" + suffix, type, size,
                multipart ? "multipart" : "single", partSize, document.documentId(), base, request.sha256(), disposition);
        return tasks.get(id);
    }

    private static String newToken() {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
    }

    private void ensureMultipart(Task task) {
        String uploadId = storage.createMultipart(task.key(), task.contentType());
        boolean bound;
        try {
            bound = tasks.bindUploadId(task.id(), uploadId);
        } catch (RuntimeException bindFailure) {
            // Autocommit's acknowledgement can be lost after PostgreSQL committed the upload ID.
            try {
                Task actual = tasks.get(task.id());
                if (uploadId.equals(actual.uploadId())) return;
                if (actual.uploadId() == null && "PENDING_UPLOAD".equals(actual.state())) {
                    // Retry the same CAS/ID; PostgreSQL serializes this with an unresolved first write.
                    if (tasks.bindUploadId(task.id(), uploadId)) return;
                    actual = tasks.get(task.id());
                    if (uploadId.equals(actual.uploadId())) return;
                }
                storage.abortMultipart(task.key(), uploadId);
            } catch (RuntimeException recoveryFailure) {
                // If the DB is unreachable we cannot prove the MPU is unbound. No part URL was issued.
                bindFailure.addSuppressed(recoveryFailure);
            }
            throw bindFailure;
        }
        if (!bound) {
            storage.abortMultipart(task.key(), uploadId);
        }
    }

    private String compare(Revision current, CreateRequest request) {
        if (current == null) return "NEW";
        if (request.sha256() == null || !Objects.equals(current.actualSize(), request.size())
                || current.verifiedSha256() != null && !request.sha256().equals(current.verifiedSha256())) {
            return "UPDATED";
        }
        if (current.versionId() == null || !current.bucket().equals(bucket)) return "UPDATED";
        if (storage.stat(current.objectKey(), current.versionId()).isEmpty()) return "REPAIRED";
        String previousHash = current.verifiedSha256();
        if (previousHash == null) {
            previousHash = storage.sha256(current.objectKey(), current.versionId());
            documents.cacheVerifiedHash(current.taskId(), current.versionId(), previousHash);
        }
        return request.sha256().equals(previousHash) ? "UNCHANGED" : "UPDATED";
    }

    Ticket part(UUID id, String token, String grant, int number) {
        Instant grantExpiry = authorization.requireGrant(grant);
        Task task = authorized(id, token);
        long count = task.multipart() ? 1 + (task.size() - 1) / task.partSize() : 1;
        if (number <= 0 || number > count) {
            throw badRequest("分段编号超出范围");
        }
        if (!tasks.renew(id)) {
            throw conflict("任务已完成或已过期");
        }
        if (!task.multipart()) {
            return singleTicket(task.key(), task.contentType(), grantExpiry);
        }
        if (task.uploadId() == null) {
            throw conflict("分段上传尚未登记完成，请使用原请求标识重试");
        }
        String url = storage.signPart(task.key(), task.uploadId(), number, ttl(grantExpiry));
        return new Ticket(url, Map.of());
    }

    private Ticket singleTicket(String key, String type, Instant expiry) {
        return new Ticket(storage.signPut(key, type, ttl(expiry)), Map.of("Content-Type", type, "If-None-Match", "*"));
    }

    private Duration ttl(Instant expiry) {
        Duration remaining = Duration.between(Instant.now(), expiry);
        if (remaining.toSeconds() < 1) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新验证上传授权");
        }
        return Duration.ofSeconds(Math.min(300, remaining.toSeconds()));
    }

    Status status(UUID id, String token) {
        return Status.of(authorized(id, token));
    }

    Status complete(UUID id, String token, List<UploadedPart> parts) {
        Task task = authorized(id, token);
        if ("EXPIRED".equals(task.state()) && inspect(task)) {
            // The PUT may have started before the signature expired and finished after the sweep.
            return Status.of(tasks.get(id));
        }
        if (!"PENDING_UPLOAD".equals(task.state())) {
            return Status.of(task);
        }
        // A previous request may have already completed the object, but lost the HTTP or SQL response.
        if (inspect(task)) {
            return Status.of(tasks.get(id));
        }
        if (!task.multipart()) {
            throw conflict("RustFS 尚未保存完整对象");
        }
        long expectedParts = 1 + (task.size() - 1) / task.partSize();
        if (parts == null || parts.size() != expectedParts) {
            throw conflict("请先完成全部分段");
        }
        for (int i = 0; i < parts.size(); i++) {
            UploadedPart part = parts.get(i);
            if (part == null || part.partNumber() != i + 1 || part.eTag() == null
                    || part.eTag().isBlank() || part.eTag().length() > 128 || part.eTag().chars().anyMatch(Character::isISOControl)) {
                throw badRequest("分段回执编号或 ETag 无效");
            }
        }
        storage.completeMultipart(task.key(), task.uploadId(), parts);
        if (!inspect(task)) {
            throw conflict("对象合并结果待确认，请重试");
        }
        return Status.of(tasks.get(id));
    }

    private boolean inspect(Task task) {
        var candidate = storage.stat(task.key()).orElse(null);
        if (candidate == null) return false;
        if (tasks.startVerification(task.id(), candidate.size(), candidate.eTag(), candidate.versionId())) {
            verifyVersion(task, candidate);
        }
        return true;
    }

    private void verifyVersion(Task task, UploadStorage.StoredObject object) {
        String hash = null;
        if (object.size() == task.size() && object.versionId() != null && !object.versionId().isBlank()
                && !"null".equals(object.versionId())) {
            hash = storage.sha256(task.key(), object.versionId());
        }
        documents.publish(task.id(), object.size(), object.eTag(), object.versionId(), hash);
    }

    @Scheduled(fixedDelayString = "${app.kb.upload.reconcile-interval:30s}")
    public void reconcile() {
        for (Task task : tasks.due(bucket)) {
            try {
                if ("VERIFYING".equals(task.state())) {
                    var version = task.versionId() == null ? null : storage.stat(task.key(), task.versionId()).orElse(null);
                    if (version == null) {
                        documents.publish(task.id(), task.actualSize(), task.eTag(), task.versionId(), null);
                    } else {
                        verifyVersion(task, version);
                    }
                    continue;
                }
                if (!inspect(task) && !task.expiresAt().isAfter(Instant.now())) {
                    boolean expired = "EXPIRED".equals(task.state()) || tasks.expireIfDue(task.id());
                    if (expired && task.uploadId() != null) {
                        storage.abortMultipart(task.key(), task.uploadId());
                        tasks.clearAbortedUpload(task.id());
                    }
                }
            } catch (RuntimeException failure) {
                // An unavailable database or object store is not evidence that a file is missing.
                log.warn("核对上传任务 {} 失败，将重试（{}）", task.id(), failure.getClass().getSimpleName());
            }
        }
    }

    private Task authorized(UUID id, String token) {
        if (token == null || token.length() != 43) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到上传任务");
        }
        var task = tasks.findAuthorized(id, sha256(token))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到上传任务"));
        if (!task.bucket().equals(bucket)) {
            throw conflict("任务属于其他存储桶");
        }
        return task;
    }

    private static String sha256(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
