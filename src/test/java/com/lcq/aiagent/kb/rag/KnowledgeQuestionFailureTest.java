package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.ai.config.ModelConfiguration;

import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.stream.Stream;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class KnowledgeQuestionFailureTest {
    private static final String DETAIL = "private-upstream-detail";
    private final EmbeddingModel embeddings = mock(EmbeddingModel.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ChatModel chat = mock(ChatModel.class);

    @Test
    void reportsAnUnavailableEmbeddingProviderBeforeDatabaseOrChat() throws Exception {
        when(embeddings.embed("你好")).thenThrow(new OpenAIIoException(DETAIL, new UnknownHostException(DETAIL)));
        expectFailure(502, "问题向量化");
        verifyNoInteractions(jdbc);
        verify(chat, never()).call(any(Prompt.class));
    }

    @Test
    void reportsInvalidEmbeddingAsAnEmbeddingFailure() throws Exception {
        when(embeddings.embed("你好")).thenReturn(new float[0]);
        expectFailure(502, "问题向量化");
        verifyNoInteractions(jdbc);
    }

    @Test
    void identifiesDatabaseUnavailabilityThroughTheAsyncAdvisor() throws Exception {
        when(embeddings.embed("你好")).thenReturn(new float[]{1});
        when(jdbc.query(anyString(), ArgumentMatchers.<RowMapper<Document>>any(), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException(DETAIL));
        expectFailure(503, "检索知识库");
        verify(chat, never()).call(any(Prompt.class));
    }

    static Stream<Arguments> chatFailures() {
        var limited = mock(OpenAIServiceException.class);
        when(limited.statusCode()).thenReturn(429);
        return Stream.of(
                Arguments.of(new OpenAIIoException(DETAIL, new UnknownHostException(DETAIL)), 502),
                Arguments.of(new OpenAIIoException(DETAIL, new SocketTimeoutException(DETAIL)), 504),
                Arguments.of(limited, 503));
    }

    @ParameterizedTest
    @MethodSource("chatFailures")
    void mapsModelFailuresAfterSuccessfulRetrieval(RuntimeException failure, int statusCode) throws Exception {
        givenSources();
        when(chat.call(any(Prompt.class))).thenThrow(failure);
        expectFailure(statusCode, "生成回答");
    }

    @Test
    void reportsAnEmptyGeneratedAnswer() throws Exception {
        givenSources();
        when(chat.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(" ")))));
        expectFailure(502, "生成回答");
    }

    private void givenSources() {
        var document = Document.builder().text("片段").metadata("path", "guide.md").metadata("section", "")
                .metadata("lineStart", 1).metadata("lineEnd", 1).metadata("score", 1.0).build();
        when(embeddings.embed("你好")).thenReturn(new float[]{1});
        when(jdbc.query(contains("<=>"), ArgumentMatchers.<RowMapper<Document>>any(), any(Object[].class)))
                .thenReturn(List.of(document));
    }

    private void expectFailure(int statusCode, String stage) throws Exception {
        when(chat.getOptions()).thenReturn(ChatOptions.builder().build());
        var retriever = new KnowledgeRetriever(jdbc, embeddings, "test-model", 5);
        var config = new ModelConfiguration();
        var service = new KnowledgeChatServiceImpl(ChatClient.builder(chat), retriever, List.of(),
                new ClassPathResource("prompts/knowledge-rag.txt"), config.sessionService(), 20, 10,
                config.chatModelSummarizer(chat));
        MockMvcBuilders.standaloneSetup(new KnowledgeQuestionController(service)).build()
                .perform(post("/ai/kb/ask").contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"你好\"}"))
                .andExpect(status().is(statusCode))
                .andExpect(jsonPath("$.message", containsString(stage)))
                .andExpect(content().string(not(containsString(DETAIL))));
    }
}
