package com.lcq.aiagent.kb.imports;

import com.lcq.aiagent.kb.storage.UploadStorage.UploadedPart;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/ai/kb/imports")
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
class ImportTaskController {
    record CreateRequest(String filename, long size, String contentType, String relativePath,
                         String sha256, UUID requestId) {}
    record CompleteRequest(@Size(max = 10000) List<UploadedPart> parts) {}

    private final ImportTaskService service;

    ImportTaskController(ImportTaskService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ImportTaskService.Created create(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant,
                                            @RequestHeader(value = "X-Task-Token", required = false) String token,
                                            @RequestBody CreateRequest request) {
        return service.create(grant, request, token);
    }

    @PostMapping("/{id}/parts/{number}")
    public ImportTaskService.Ticket signPart(@PathVariable UUID id, @PathVariable int number,
                                             @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String grant,
                                             @RequestHeader(value = "X-Task-Token", required = false) String token) {
        return service.part(id, token, grant, number);
    }

    @PostMapping("/{id}/complete")
    public ImportTaskService.Status complete(@PathVariable UUID id,
                                             @RequestHeader(value = "X-Task-Token", required = false) String token,
                                             @Valid @RequestBody(required = false) CompleteRequest request) {
        return service.complete(id, token, request == null ? null : request.parts());
    }

    @GetMapping("/{id}")
    public ImportTaskService.Status status(@PathVariable UUID id,
                                          @RequestHeader(value = "X-Task-Token", required = false) String token) {
        return service.status(id, token);
    }
}
