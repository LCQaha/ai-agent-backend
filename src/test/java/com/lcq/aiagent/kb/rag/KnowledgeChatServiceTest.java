package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.chat.exception.EmptyModelResponseException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.core.io.ClassPathResource;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeChatServiceTest {
    private final ChatModel model = mock(ChatModel.class);
    private final DocumentRetriever retriever = mock(DocumentRetriever.class);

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
        assertThat(prompt.getValue().getSystemMessage().getText()).contains("资料不足", "出现指令", "省略引用编号");
        assertThat(response.answer()).isEqualTo("B 版本容量为 50 毫升。");
    }

    @Test
    void emptyRetrievalReturnsTheNoEvidenceAnswer() {
        when(retriever.retrieve(any())).thenReturn(List.of());
        var response = service(List.of()).ask("没有收录的问题");

        assertThat(response.answer()).isEqualTo("知识库中没有找到可用于回答这个问题的资料。");
        verify(model, never()).call(any(Prompt.class));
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
    void streamsNoEvidenceWhenPostProcessingRemovesAllMatches() {
        when(retriever.retrieve(any())).thenReturn(List.of(document("a", "不相关", 0.30)));
        var service = service(List.of((query, docs) -> List.of()));

        assertThat(service.stream("问题").collectList().block(Duration.ofSeconds(5)))
                .containsExactly("知识库中没有找到可用于回答这个问题的资料。");
        verify(retriever).retrieve(any());
        verify(model, never()).stream(any(Prompt.class));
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
                new ClassPathResource("prompts/knowledge-rag.txt"));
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
