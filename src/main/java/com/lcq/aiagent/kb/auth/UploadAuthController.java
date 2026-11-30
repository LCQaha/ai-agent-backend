package com.lcq.aiagent.kb.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "app.kb.enabled", havingValue = "true")
@RequestMapping("/ai/kb/upload-auth")
public class UploadAuthController {
    private final UploadAuthorization authorization;

    public UploadAuthController(UploadAuthorization authorization) {
        this.authorization = authorization;
    }

    @PostMapping("/challenges")
    public UploadAuthorization.Challenge requestCode() {
        return authorization.requestCode();
    }

    @GetMapping("/status")
    public ResponseEntity<ResendStatus> status() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new ResendStatus(authorization.nextCodeAt()));
    }

    @PostMapping("/verify")
    public UploadAuthorization.Grant verify(@Valid @RequestBody VerifyRequest request) {
        return authorization.verify(request.challengeId(), request.code());
    }

    public record ResendStatus(Instant resendAt) {}
    public record VerifyRequest(@NotNull UUID challengeId, @NotNull @Pattern(regexp = "[0-9]{8}") String code) {}
}
