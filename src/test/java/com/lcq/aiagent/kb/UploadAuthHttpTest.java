package com.lcq.aiagent.kb;

import com.lcq.aiagent.kb.auth.UploadAuthController;
import com.lcq.aiagent.kb.auth.UploadAuthorization;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UploadAuthHttpTest {
    @Test
    void issuanceReturnsTimingsWhileCooldownDisclosesOnlyWhenToRetry() throws Exception {
        var authorization = mock(UploadAuthorization.class);
        var mvc = MockMvcBuilders.standaloneSetup(new UploadAuthController(authorization))
                .setControllerAdvice(new UploadErrorHandler()).build();
        String base = "/ai/kb/upload-auth";
        var resend = Instant.parse("2026-11-30T11:01:00Z");
        var issued = new UploadAuthorization.Challenge(UUID.randomUUID(), resend.plusSeconds(240), resend);
        when(authorization.requestCode()).thenReturn(issued);
        mvc.perform(post(base + "/challenges")).andExpect(status().isOk())
                .andExpect(jsonPath("$.challengeId").value(issued.challengeId().toString()))
                .andExpect(jsonPath("$.resendAt").value(resend.toString()))
                .andExpect(jsonPath("$.expiresAt").value(issued.expiresAt().toString()));

        when(authorization.nextCodeAt()).thenReturn(resend);
        mvc.perform(get(base + "/status")).andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().string("{\"resendAt\":\"" + resend + "\"}"));

        var throttled = mock(ResponseStatusException.class);
        var headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "37");
        when(throttled.getStatusCode()).thenReturn(HttpStatus.TOO_MANY_REQUESTS);
        when(throttled.getHeaders()).thenReturn(headers);
        when(authorization.requestCode()).thenThrow(throttled);
        mvc.perform(post(base + "/challenges")).andExpect(status().isTooManyRequests())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "37"))
                .andExpect(jsonPath("$.challengeId").doesNotExist());
    }
}
