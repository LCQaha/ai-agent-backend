package com.lcq.aiagent.kb;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(basePackages = "com.lcq.aiagent.kb")
class UploadErrorHandler {
    record UploadError(String message) {}

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<UploadError> handle(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).headers(error.getHeaders())
                .body(new UploadError(error.getReason()));
    }
}
