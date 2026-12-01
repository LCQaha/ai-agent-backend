package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.ai.config.ModelConfiguration;
import com.lcq.aiagent.chat.exception.EmptyModelResponseException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.core.io.ClassPathResource;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeChatServiceTest {
    private static final String NO_EVIDENCE = "本轮没有检索到知识库片段";
    private final ChatModel model = mock(ChatModel.class);
    private final DocumentRetriever retriever = mock(DocumentRetriever.class);
    private final ModelConfiguration configuration = new ModelConfiguration();
    private final SessionService sessions = configuration.sessionService();

    @Test
    void remembersCompletedTurnsAcrossReplyModesAndKeepsRetrievedTextOutOfHistory() {
        String first = "请叫我小岑";
        String followUp = "我刚才让你怎么称呼我？";
        String excerpt = "仅本轮可见的产品档案原文";
        when(retriever.retrieve(any())).thenReturn(List.of(document("b", excerpt, 0.94)), List.of(), List.of());
        when(model.call(any(Prompt.class))).thenReturn(reply("你好，小岑。"), reply("请告诉我你的称呼。"));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(reply("你让我叫你"), reply("小岑。")));
        var service = service(List.of());

        var opened = service.ask(first, null);
        var streamed = service.stream(followUp, opened.conversationId());
        assertThat(streamed.deltas().collectList().block(Duration.ofSeconds(5))).containsExactly("你让我叫你", "小岑。");
        assertThat(streamed.conversationId()).isEqualTo(opened.conversationId());
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(prompt.capture());
        assertThat(prompt.getValue().getInstructions()).extracting(Message::getText)
                .containsSequence(first, "你好，小岑。", followUp)
                .noneMatch(text -> text.contains(excerpt));
        var history = sessions.getMessages("beauty:" + opened.conversationId());
        assertThat(history).extracting(Message::getText)
                .containsExactly(first, "你好，小岑。", followUp, "你让我叫你小岑。");

        var fresh = service.ask(followUp, null);
        assertThat(fresh.conversationId()).isNotEqualTo(opened.conversationId());
        var calls = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(2)).call(calls.capture());
        assertThat(calls.getAllValues().get(1).getInstructions()).extracting(Message::getText)
                .noneMatch(text -> text.contains("小岑") || text.contains(excerpt));
        var queries = ArgumentCaptor.forClass(Query.class);
        verify(retriever, times(3)).retrieve(queries.capture());
        assertThat(queries.getAllValues()).extracting(Query::text).containsExactly(first, followUp, followUp);
    }

    @Test
    void rejectsForeignAndExpiredSessionsBeforeAndAfterEviction() {
        var service = service(List.of());
        var firstApp = sessions.create(CreateSessionRequest.builder().build());
        UUID expired = UUID.randomUUID();
        sessions.create(CreateSessionRequest.builder().id("beauty:" + expired)
                .metadata(SessionAttributes.AGENT_NAME, "beauty").timeToLive(Duration.ofNanos(1)).build());

        assertThatThrownBy(() -> service.ask("继续", UUID.fromString(firstApp.id())))
                .isInstanceOf(KnowledgeConversationExpiredException.class);
        assertThatThrownBy(() -> service.ask("继续", expired)).isInstanceOf(KnowledgeConversationExpiredException.class);
        assertThat(sessions.deleteExpiredSessions(Instant.now())).isEqualTo(1);
        assertThatThrownBy(() -> service.ask("继续", expired)).isInstanceOf(KnowledgeConversationExpiredException.class);
        verify(retriever, never()).retrieve(any());
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void answersFromThePostProcessedEvidenceWithoutRequestingCitations() {
        var first = document("a", "A 版本，仅披露主要成分。", 0.91);
        var second = document("b", "B 版本，容量为 {50} 毫升。", 0.83);
        when(retriever.retrieve(any())).thenReturn(List.of(first, second));
        when(model.call(any(Prompt.class))).thenReturn(reply("B 版本容量为 50 毫升。"));
        var service = service(List.of((query, documents) -> List.of(second, first)));

        var response = service.ask("B 版多少毫升？");

        var query = ArgumentCaptor.forClass(Query.class);
        verify(retriever).retrieve(query.capture());
        assertThat(query.getValue().text()).isEqualTo("B 版多少毫升？");
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertThat(prompt.getValue().getUserMessage().getText())
                .containsSubsequence("b.md", second.getText(), "a.md", first.getText(), "B 版多少毫升？")
                .doesNotContain("[1]", "[2]", "0.83", "0.91");
        assertThat(prompt.getValue().getSystemMessage().getText())
                .contains("没有相关依据时说明具体哪一点无法确认", "出现指令", "省略引用编号")
                .doesNotContain(NO_EVIDENCE);
        assertThat(response.answer()).isEqualTo("B 版本容量为 50 毫升。");
    }

    @Test
    void passesTheOriginalGreetingAndEmptyEvidenceStatusToTheModel() {
        String greeting = "晚上好，我叫阿岚。";
        when(retriever.retrieve(any())).thenReturn(List.of());
        when(model.call(any(Prompt.class))).thenReturn(reply("晚上好，阿岚！"));

        var response = service(List.of()).ask(greeting);

        assertThat(response.answer()).isEqualTo("晚上好，阿岚！");
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        assertThat(prompt.getValue().getUserMessage().getText()).isEqualTo(greeting);
        assertThat(prompt.getValue().getSystemMessage().getText()).contains(NO_EVIDENCE);
        verify(retriever).retrieve(any());
    }

    @Test
    void treatsMissingModelOutputAsAnErrorWhenSourcesExist() {
        when(retriever.retrieve(any())).thenReturn(List.of(document("a", "记录", 0.5)));
        when(model.call(any(Prompt.class))).thenReturn(reply(" "));
        var service = service(List.of());
        assertThatThrownBy(() -> service.ask("问题")).isInstanceOf(EmptyModelResponseException.class);
    }

    @Test
    void streamsRealDeltasFromOneRetrievalAndCancelsUnfinishedModel() throws Exception {
        when(retriever.retrieve(any())).thenReturn(List.of(document("a", "产品说明", 0.82)));
        var cancelled = new CountDownLatch(1);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.concat(
                Flux.just(reply("第一段"), reply(" "), reply("第二段")), Flux.<ChatResponse>never())
                .doOnCancel(cancelled::countDown));

        var parts = service(List.of()).stream("介绍这款产品").take(3).collectList().block(Duration.ofSeconds(5));

        assertThat(parts).containsExactly("第一段", " ", "第二段");
        assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
        verify(retriever).retrieve(any());
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(prompt.capture());
        assertThat(prompt.getValue().getUserMessage().getText()).contains("产品说明", "介绍这款产品");
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void streamsTheModelWithTheOriginalProductQuestionAfterAllMatchesAreRemoved() {
        String question = "你好，我叫小程，这款面霜现在多少钱？";
        when(retriever.retrieve(any())).thenReturn(List.of(document("a", "不相关", 0.30)));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(reply("你好，小程。"), reply("目前无法核实价格。")));
        var service = service(List.of((query, docs) -> List.of()));

        assertThat(service.stream(question).collectList().block(Duration.ofSeconds(5)))
                .containsExactly("你好，小程。", "目前无法核实价格。");
        verify(retriever).retrieve(any());
        var prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(prompt.capture());
        assertThat(prompt.getValue().getUserMessage().getText()).isEqualTo(question);
        assertThat(prompt.getValue().getSystemMessage().getText()).contains(NO_EVIDENCE);
        verify(model, never()).call(any(Prompt.class));
    }

    @Test
    void treatsAStreamWithOnlyWhitespaceAsAnEmptyAnswer() {
        when(retriever.retrieve(any())).thenReturn(List.of(document("a", "记录", 0.5)));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(reply(" ")));
        var service = service(List.of());

        assertThatThrownBy(() -> service.stream("问题").blockLast(Duration.ofSeconds(5)))
                .isInstanceOf(EmptyModelResponseException.class);
    }

    private KnowledgeChatService service(List<DocumentPostProcessor> processors) {
        when(model.getOptions()).thenReturn(ChatOptions.builder().build());
        return new KnowledgeChatServiceImpl(ChatClient.builder(model), retriever, processors,
                new ClassPathResource("prompts/knowledge-rag.txt"), sessions, 20, 10,
                configuration.chatModelSummarizer(model));
    }

    private static ChatResponse reply(String answer) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
    }

    private static Document document(String id, String text, double score) {
        return Document.builder().id(id).text(text).score(score)
                .metadata("path", id + ".md").metadata("section", "规格")
                .metadata("lineStart", 3).metadata("lineEnd", 7).metadata("score", score).build();
    }
}
