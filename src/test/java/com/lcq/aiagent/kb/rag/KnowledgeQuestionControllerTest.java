package com.lcq.aiagent.kb.rag;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class KnowledgeQuestionControllerTest {
    private final KnowledgeChatService chat = mock(KnowledgeChatService.class);
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new KnowledgeQuestionController(chat)).build();

    @Test
    void returnsOnlyTheAnswerWithoutLoginOrAnUploadGrant() throws Exception {
        when(chat.ask("有哪些资料？")).thenReturn(new KnowledgeAnswer("没有相关片段。"));
        mvc.perform(post("/ai/kb/ask")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"有哪些资料？\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(content().json("{\"answer\":\"没有相关片段。\"}", JsonCompareMode.STRICT));
        verify(chat).ask("有哪些资料？");
    }

    @Test
    void acceptsAnonymousStreamingAndWritesOrderedSseFrames() throws Exception {
        when(chat.stream("提问")).thenReturn(Flux.just("第一段", "第二段"));
        var body = streamResponse();

        assertThat(body).isEqualTo("""
                event:turn.started
                data: {}

                event:generation.started
                data: {}

                event:answer.delta
                data: {"text":"第一段"}

                event:answer.delta
                data: {"text":"第二段"}

                event:turn.finished
                data: {"status":"completed"}

                """);
    }

    @Test
    void closesPartialStreamWithOnlyOneSanitizedFailure() throws Exception {
        var failure = new IllegalStateException("private detail", new DataAccessResourceFailureException("private table"));
        when(chat.stream("提问")).thenReturn(Flux.just("收到").concatWith(Flux.error(failure)));

        assertThat(streamResponse())
                .containsSubsequence("event:answer.delta", "收到", "event:turn.finished")
                .containsOnlyOnce("event:turn.finished")
                .contains("\"status\":\"failed\"", "retrieval_failed", "检索知识库失败")
                .doesNotContain("private", "completed");
    }

    private String streamResponse() throws Exception {
        var request = mvc.perform(post("/ai/kb/ask/event-stream").contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM).content("{\"message\":\"提问\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        return mvc.perform(asyncDispatch(request)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void blankQuestionDoesNotStartRetrieval() throws Exception {
        mvc.perform(post("/ai/kb/ask")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"   \"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/ai/kb/ask/event-stream")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\" \"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(chat);
    }
}
