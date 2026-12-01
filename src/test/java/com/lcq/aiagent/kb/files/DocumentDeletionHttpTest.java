package com.lcq.aiagent.kb.files;

import com.lcq.aiagent.kb.auth.UploadAuthorization;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DocumentDeletionHttpTest {
    private final UploadAuthorization authorization = mock(UploadAuthorization.class);
    private final DocumentDeletionService deletion = mock(DocumentDeletionService.class);
    private final MockMvc http = MockMvcBuilders.standaloneSetup(new DocumentDeletionController(authorization, deletion)).build();
    private final UUID id = UUID.randomUUID();
    private final String endpoint = "/ai/kb/files/" + id;
    private final String grant = "Bearer valid-test-grant";

    @Test
    void missingOrExpiredGrantCannotStartDeletion() throws Exception {
        when(authorization.requireGrant(nullable(String.class)))
                .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        http.perform(delete(endpoint)).andExpect(status().isUnauthorized());
        http.perform(delete(endpoint).header(HttpHeaders.AUTHORIZATION, "Bearer expired"))
                .andExpect(status().isUnauthorized());
        http.perform(delete("/ai/kb/directories").param("path", "guides"))
                .andExpect(status().isUnauthorized());
        http.perform(delete("/ai/kb/directories").param("path", "guides")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer expired"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(deletion);
    }

    @Test
    void distinguishesCompletedDeletionFromQueuedCleanupAndUploadConflict() throws Exception {
        when(deletion.delete(id)).thenReturn(true, false)
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT));
        http.perform(delete(endpoint).header(HttpHeaders.AUTHORIZATION, grant))
                .andExpect(status().isNoContent()).andExpect(content().string(""));
        http.perform(delete(endpoint).header(HttpHeaders.AUTHORIZATION, grant)).andExpect(status().isAccepted());
        http.perform(delete(endpoint).header(HttpHeaders.AUTHORIZATION, grant)).andExpect(status().isConflict());
        verify(authorization, times(3)).requireGrant(grant);
    }

    @Test
    void deletesTheNamedDirectoryWithTheSameCompletionContractAsAFile() throws Exception {
        String path = "docs/成分 100%_有效";
        when(deletion.deleteDirectory(path)).thenReturn(true, false)
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        var request = delete("/ai/kb/directories").param("path", path).header(HttpHeaders.AUTHORIZATION, grant);
        http.perform(request).andExpect(status().isNoContent());
        http.perform(request).andExpect(status().isAccepted());
        http.perform(request).andExpect(status().isNotFound());
        verify(authorization, times(3)).requireGrant(grant);
    }
}
