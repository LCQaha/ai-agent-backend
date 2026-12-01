package com.lcq.aiagent.kb.etl;

import java.util.UUID;
import com.lcq.aiagent.kb.auth.UploadAuthorization;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DocumentIndexControllerTest {
    @Test void bothReadingIndexStatusAndStartingWorkRequireManagementAuthorization() throws Exception {
        var authorization = mock(UploadAuthorization.class);
        when(authorization.requireGrant(null)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        var service = mock(EtlService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new DocumentIndexController(service, authorization)).build();
        String url = "/ai/kb/files/" + UUID.randomUUID() + "/index";

        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(post(url)).andExpect(status().isUnauthorized());

        verifyNoInteractions(service);
    }
}
