package com.lcq.aiagent.kb.rag;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class KnowledgeQuestionControllerTest {
    private final UUID id = UUID.randomUUID();
    private final Instant expires = Instant.parse("2026-12-31T12:00:00Z");
    private final KnowledgeChatService chat = mock(KnowledgeChatService.class);
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new KnowledgeQuestionController(chat)).build();

    @Test
    void returnsTheSessionAndAnswerWithoutLoginOrAnUploadGrant() throws Exception {
        when(chat.ask("有哪些资料？", null)).thenReturn(new KnowledgeAnswer("没有相关片段。", id, expires));
        mvc.perform(post("/ai/kb/ask")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"有哪些资料？\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(jsonPath("$.answer").value("没有相关片段。"))
                .andExpect(jsonPath("$.conversationId").value(id.toString()))
                .andExpect(jsonPath("$.expiresAt").value(expires.toString()));
        verify(chat).ask("有哪些资料？", null);
    }

    @Test
    void acceptsAnonymousStreamingAndWritesOrderedSseFrames() throws Exception {
        when(chat.stream("提问", id)).thenReturn(new KnowledgeChatService.StreamTurn(id, expires, Flux.just("第一段", "第二段")));
        var body = streamResponse();

        assertThat(body).containsSubsequence("event:turn.started", "event:generation.started", "event:answer.delta",
                "第一段", "event:answer.delta", "第二段", "event:turn.finished", "completed");
        String started = body.substring(0, body.indexOf("event:generation.started"));
        assertThat(started).contains("\"conversationId\":\"" + id + "\"", "\"expiresAt\":\"" + expires + "\"");
        verify(chat).stream("提问", id);
    }

    @Test
    void closesPartialStreamWithOnlyOneSanitizedFailure() throws Exception {
        var failure = new IllegalStateException("private detail", new DataAccessResourceFailureException("private table"));
        when(chat.stream("提问", id)).thenReturn(new KnowledgeChatService.StreamTurn(id, expires,
                Flux.just("收到").concatWith(Flux.error(failure))));

        assertThat(streamResponse())
                .containsSubsequence("event:answer.delta", "收到", "event:turn.finished")
                .containsOnlyOnce("event:turn.finished")
                .contains("\"status\":\"failed\"", "retrieval_failed", "检索知识库失败")
                .doesNotContain("private", "completed");
    }

    private String streamResponse() throws Exception {
        var request = mvc.perform(post("/ai/kb/ask/event-stream").contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM).content("{\"message\":\"提问\",\"conversationId\":\"" + id + "\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        return mvc.perform(asyncDispatch(request)).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void oldIdsGetAnExplicitErrorFromBothEndpoints() throws Exception {
        when(chat.ask("提问", id)).thenThrow(new KnowledgeConversationExpiredException());
        when(chat.stream("提问", id)).thenThrow(new KnowledgeConversationExpiredException());
        mvc.perform(post("/ai/kb/ask").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"提问\",\"conversationId\":\"" + id + "\"}"))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("conversation_expired"));
        assertThat(streamResponse()).containsOnlyOnce("event:turn.finished")
                .contains("conversation_expired", "failed").doesNotContain("turn.started", "completed");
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
