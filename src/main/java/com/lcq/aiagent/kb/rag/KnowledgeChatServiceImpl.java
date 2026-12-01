package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.chat.exception.EmptyModelResponseException;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
class KnowledgeChatServiceImpl implements KnowledgeChatService {
    private final ChatClient client;

    KnowledgeChatServiceImpl(ChatClient.Builder builder, DocumentRetriever retriever,
                             List<DocumentPostProcessor> postProcessors,
                             @Value("classpath:/prompts/knowledge-rag.txt") Resource systemPrompt) {
        var augmenter = ContextualQueryAugmenter.builder()
                .promptTemplate(new PromptTemplate("知识库片段：\n{context}\n\n用户问题：\n{query}"))
                .documentFormatter(KnowledgeChatServiceImpl::formatEvidence)
                .build();
        var advisor = RetrievalAugmentationAdvisor.builder()
                .documentRetriever(retriever)
                .documentPostProcessors(postProcessors)
                .queryAugmenter(augmenter)
                .build();
        this.client = builder.defaultSystem(systemPrompt, StandardCharsets.UTF_8)
                .defaultAdvisors(advisor, new EmptyEvidenceAdvisor(advisor.getOrder() + 1))
                .build();
    }

    @Override
    public KnowledgeAnswer ask(String question) {
        Assert.hasText(question, "问题不能为空");
        var answer = client.prompt().user(question).call().content();
        if (answer == null || answer.isBlank()) throw new EmptyModelResponseException();
        return new KnowledgeAnswer(answer);
    }

    @Override
    public Flux<String> stream(String question) {
        Assert.hasText(question, "问题不能为空");
        return Flux.defer(() -> {
            var hasText = new AtomicBoolean();
            return client.prompt().user(question).stream().content()
                    .doOnNext(text -> {
                        if (!text.isBlank()) hasText.set(true);
                    })
                    .concatWith(Mono.defer(() -> hasText.get() ? Mono.empty() : Mono.error(new EmptyModelResponseException())));
        });
    }

    private static String formatEvidence(List<Document> documents) {
        return documents.stream().map(document -> {
            var metadata = document.getMetadata();
            // File and section names can identify a product when the chunk only contains its specifications.
            return "%s\n%s\n%s".formatted(metadata.getOrDefault("path", ""),
                    metadata.getOrDefault("section", ""), document.getText()).strip();
        }).collect(Collectors.joining("\n\n"));
    }
}
