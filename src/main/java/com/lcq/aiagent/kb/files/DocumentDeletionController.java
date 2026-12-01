package com.lcq.aiagent.kb.files;

import com.lcq.aiagent.kb.auth.UploadAuthorization;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
class DocumentDeletionController {
    private final UploadAuthorization authorization;
    private final DocumentDeletionService deletions;

    DocumentDeletionController(UploadAuthorization authorization, DocumentDeletionService deletions) {
        this.authorization = authorization;
        this.deletions = deletions;
    }

    @DeleteMapping("/ai/kb/files/{id}")
    ResponseEntity<Void> delete(@PathVariable UUID id,
                                @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant) {
        authorization.requireGrant(grant);
        return deletions.delete(id) ? ResponseEntity.noContent().build() : ResponseEntity.accepted().build();
    }

    @DeleteMapping("/ai/kb/directories")
    ResponseEntity<Void> deleteDirectory(@RequestParam String path,
                                         @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant) {
        authorization.requireGrant(grant);
        return deletions.deleteDirectory(path) ? ResponseEntity.noContent().build() : ResponseEntity.accepted().build();
    }
}
