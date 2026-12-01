package com.lcq.aiagent.kb.files;

import com.lcq.aiagent.kb.auth.UploadAuthorization;
import com.lcq.aiagent.kb.storage.UploadStorage;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/ai/kb/files")
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
class DocumentController {
    private final DocumentRepository documents;
    private final UploadAuthorization authorization;
    private final UploadStorage storage;
    private final String bucket;
    private final String indexModel;

    DocumentController(DocumentRepository documents, UploadAuthorization authorization, UploadStorage storage,
                       @Value("${app.kb.storage.bucket}") String bucket,
                       @Value("${app.kb.etl.enabled:false}") boolean etlEnabled,
                       @Value("${spring.ai.openai.embedding.model:}") String embeddingModel) {
        this.documents = documents;
        this.authorization = authorization;
        this.storage = storage;
        this.bucket = bucket;
        this.indexModel = etlEnabled ? embeddingModel : null;
    }

    @GetMapping
    ResponseEntity<DocumentRepository.Directory> list(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant,
            @RequestParam(defaultValue = "") String parent, @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "200") int limit) {
        authorization.requireGrant(grant);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(documents.list(parent, offset, limit, indexModel));
    }

    @GetMapping("/{id}")
    ResponseEntity<DocumentRepository.Detail> detail(@PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant) {
        authorization.requireGrant(grant);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(documents.get(id));
    }

    @GetMapping("/{id}/download")
    ResponseEntity<Map<String, String>> download(@PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant) {
        authorization.requireGrant(grant);
        var current = documents.get(id).current();
        if (current == null || current.versionId() == null || !bucket.equals(current.bucket())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前没有可下载的原件版本");
        }
        String url = storage.signGet(current.objectKey(), current.versionId(), current.filename());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("url", url));
    }
}
