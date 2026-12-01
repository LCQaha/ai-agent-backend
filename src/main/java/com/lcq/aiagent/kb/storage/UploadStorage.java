package com.lcq.aiagent.kb.storage;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

@Component
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
public class UploadStorage {

    private final String bucket;
    private final S3Client client;
    private final S3Presigner presigner;

    public UploadStorage(@Value("${app.kb.storage.endpoint:http://127.0.0.1:9000}") URI endpoint,
                         @Value("${app.kb.storage.public-endpoint:${app.kb.storage.endpoint:http://127.0.0.1:9000}}") URI publicEndpoint,
                         @Value("${app.kb.storage.region:us-east-1}") String region,
                         @Value("${app.kb.storage.bucket:ai-agent-kb}") String bucket) {
        this.bucket = bucket;
        var configuration = S3Configuration.builder().pathStyleAccessEnabled(true).build();
        this.client = S3Client.builder().endpointOverride(endpoint).region(Region.of(region))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .serviceConfiguration(configuration).build();
        this.presigner = S3Presigner.builder().endpointOverride(publicEndpoint).region(Region.of(region))
                .serviceConfiguration(configuration).build();
    }

    public record StoredObject(long size, String eTag, String versionId) {}

    public record UploadedPart(int partNumber, String eTag) {}

    public String signPut(String key, String contentType, Duration ttl) {
        return presigner.presignPutObject(signature -> signature.signatureDuration(ttl)
                        .putObjectRequest(request -> request.bucket(bucket).key(key)
                                .contentType(contentType).ifNoneMatch("*")))
                .url().toExternalForm();
    }

    public String signGet(String key, String versionId, String filename) {
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return presigner.presignGetObject(signature -> signature.signatureDuration(Duration.ofMinutes(5))
                        .getObjectRequest(request -> request.bucket(bucket).key(key).versionId(versionId)
                                .responseContentDisposition("attachment; filename*=UTF-8''" + encoded)
                                .responseContentType("application/octet-stream")))
                .url().toExternalForm();
    }

    /** Caller closes the stream. Require a concrete version so replacements cannot change the input. */
    public InputStream openVersion(String sourceBucket, String key, String versionId) {
        if (!bucket.equals(sourceBucket) || versionId == null || versionId.isBlank() || "null".equals(versionId)) {
            throw new IllegalArgumentException("无法定位指定版本的知识库原件");
        }
        return client.getObject(request -> request.bucket(bucket).key(key).versionId(versionId));
    }

    /** Hash the exact version observed at confirmation, using bounded memory for multipart objects too. */
    public String sha256(String key, String versionId) {
        try (var input = openVersion(bucket, key, versionId)) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException("无法读取指定版本的原件", e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public Optional<StoredObject> stat(String key) {
        return stat(key, null);
    }

    public Optional<StoredObject> stat(String key, String versionId) {
        try {
            var object = client.headObject(request -> request.bucket(bucket).key(key).versionId(versionId));
            return Optional.of(new StoredObject(object.contentLength(), object.eTag(), object.versionId()));
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                // A missing bucket must not expire every pending upload during reconciliation.
                client.headBucket(request -> request.bucket(bucket));
                return Optional.empty();
            }
            throw e;
        }
    }

    public String createMultipart(String key, String contentType) {
        return client.createMultipartUpload(request -> request.bucket(bucket).key(key)
                .contentType(contentType)).uploadId();
    }

    public String signPart(String key, String uploadId, int partNumber, Duration ttl) {
        return presigner.presignUploadPart(signature -> signature.signatureDuration(ttl)
                        .uploadPartRequest(request -> request.bucket(bucket).key(key)
                                .uploadId(uploadId).partNumber(partNumber)))
                .url().toExternalForm();
    }

    public void completeMultipart(String key, String uploadId, List<UploadedPart> parts) {
        var completedParts = parts.stream().map(part -> CompletedPart.builder()
                .partNumber(part.partNumber()).eTag(part.eTag()).build()).toList();
        try {
            client.completeMultipartUpload(request -> request.bucket(bucket).key(key)
                    .uploadId(uploadId).ifNoneMatch("*")
                    .multipartUpload(upload -> upload.parts(completedParts)));
        } catch (S3Exception e) {
            // A concurrent or previously completed attempt may have published this task's unique key.
            if ((e.statusCode() == 404 || e.statusCode() == 409 || e.statusCode() == 412)
                    && stat(key).isPresent()) {
                return;
            }
            throw e;
        }
    }

    public void abortMultipart(String key, String uploadId) {
        try {
            client.abortMultipartUpload(request -> request.bucket(bucket).key(key).uploadId(uploadId));
        } catch (S3Exception e) {
            if (e.statusCode() != 404) {
                throw e;
            }
        }
    }

    /** Read-only capability check before the directory entry is retired. */
    public void checkVersionListing(String key) {
        client.listObjectVersions(request -> request.bucket(bucket).prefix(key).maxKeys(1));
    }

    /** Physically remove every version and delete marker for this exact, task-owned key. */
    public void purgeObject(String key) {
        // Relist the first page after deletes: deleting the version used as a pagination marker
        // can invalidate that marker. Exact matches sort before keys merely sharing the prefix.
        while (true) {
            var page = client.listObjectVersions(request -> request.bucket(bucket).prefix(key));
            var versions = page.versions().stream().filter(version -> key.equals(version.key()));
            var markers = page.deleteMarkers().stream().filter(marker -> key.equals(marker.key()));
            var ids = java.util.stream.Stream.concat(
                    versions.map(version -> version.versionId()), markers.map(marker -> marker.versionId())).toList();
            if (ids.isEmpty()) return;
            for (String id : ids) {
                if (id == null || id.isBlank()) throw new IllegalStateException("原件缺少可删除的版本 ID");
                client.deleteObject(request -> request.bucket(bucket).key(key).versionId(id));
            }
        }
    }

    @PreDestroy
    public void close() {
        presigner.close();
        client.close();
    }
}
