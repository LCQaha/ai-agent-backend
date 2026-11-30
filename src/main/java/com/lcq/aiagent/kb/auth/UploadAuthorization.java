package com.lcq.aiagent.kb.auth;

import java.time.Instant;
import java.util.UUID;

public interface UploadAuthorization {
    Challenge requestCode();
    Instant nextCodeAt();
    Grant verify(UUID challengeId, String code);
    Instant requireGrant(String bearerHeader);

    record Challenge(UUID challengeId, Instant expiresAt, Instant resendAt) {}
    record Grant(String token, Instant expiresAt) {}
}
