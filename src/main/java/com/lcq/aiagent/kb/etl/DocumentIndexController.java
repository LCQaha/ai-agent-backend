package com.lcq.aiagent.kb.etl;

import java.util.UUID;
import com.lcq.aiagent.kb.auth.UploadAuthorization;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/ai/kb/files/{id}/index")
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
class DocumentIndexController {
    private final EtlService etl;
    private final UploadAuthorization authorization;

    DocumentIndexController(EtlService etl, UploadAuthorization authorization) {
        this.etl = etl;
        this.authorization = authorization;
    }

    @GetMapping
    ResponseEntity<EtlService.Status> status(@PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant) {
        authorization.requireGrant(grant);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(etl.status(id));
    }

    @PostMapping
    ResponseEntity<EtlService.Status> enqueue(@PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant) {
        authorization.requireGrant(grant);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(etl.enqueue(id));
    }
}
