package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.chat.exception.EmptyModelResponseException;
import com.lcq.aiagent.chat.session.ChatSessionAdvisors;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import org.springframework.ai.rag.generation.augmentation.ContextualQueryAugmenter;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.advisor.SessionMemoryAdvisor;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
class KnowledgeChatServiceImpl implements KnowledgeChatService {
    private final ChatClient client;
    private final SessionService sessions;

    KnowledgeChatServiceImpl(ChatClient.Builder builder, DocumentRetriever retriever,
                             List<DocumentPostProcessor> postProcessors,
                             @Value("classpath:/prompts/knowledge-rag.txt") Resource systemPrompt,
                             SessionService sessions, @Value("${app.ai.memory.trigger-turns}") int triggerTurns,
                             @Value("${app.ai.memory.keep-turns}") int keepTurns, ChatModelSummarizer summarizer) {
        this.sessions = sessions;
        var augmenter = ContextualQueryAugmenter.builder()
                .allowEmptyContext(true)
                .promptTemplate(new PromptTemplate("知识库片段：\n{context}\n\n用户问题：\n{query}"))
                .documentFormatter(KnowledgeChatServiceImpl::formatEvidence)
                .build();
        var advisor = RetrievalAugmentationAdvisor.builder()
                // Record the user's original words before RAG augments this turn's prompt.
                .order(SessionMemoryAdvisor.DEFAULT_ORDER + 1)
                .documentRetriever(retriever)
                .documentPostProcessors(postProcessors)
                .queryAugmenter(augmenter)
                .build();
        this.client = builder.defaultSystem(systemPrompt, StandardCharsets.UTF_8)
                .defaultAdvisors(ChatSessionAdvisors.build(sessions, triggerTurns, keepTurns, summarizer))
                .defaultAdvisors(advisor, new EmptyEvidenceAdvisor(advisor.getOrder() + 1))
                .build();
    }

    @Override
    public KnowledgeAnswer ask(String question, UUID conversationId) {
        Assert.hasText(question, "问题不能为空");
        UUID id = conversationId == null ? UUID.randomUUID() : conversationId;
        var session = openSession(id, conversationId == null);
        var answer = request(question, session).call().content();
        if (answer == null || answer.isBlank()) throw new EmptyModelResponseException();
        return new KnowledgeAnswer(answer, id, session.expiresAt());
    }

    @Override
    public StreamTurn stream(String question, UUID conversationId) {
        Assert.hasText(question, "问题不能为空");
        UUID id = conversationId == null ? UUID.randomUUID() : conversationId;
        var session = openSession(id, conversationId == null);
        var deltas = Flux.defer(() -> {
            var hasText = new AtomicBoolean();
            return request(question, session).stream().content()
                    .doOnNext(text -> {
                        if (!text.isBlank()) hasText.set(true);
                    })
                    .concatWith(Mono.defer(() -> hasText.get() ? Mono.empty() : Mono.error(new EmptyModelResponseException())));
        });
        return new StreamTurn(id, session.expiresAt(), deltas);
    }

    private Session openSession(UUID id, boolean create) {
        String key = "beauty:" + id;
        if (create) {
            return sessions.create(CreateSessionRequest.builder().id(key)
                    .metadata(SessionAttributes.AGENT_NAME, "beauty").build());
        }
        Session session = sessions.findById(key);
        if (session == null || !"beauty".equals(SessionAttributes.agentName(session))
                || (session.expiresAt() != null && !session.expiresAt().isAfter(Instant.now()))) {
            throw new KnowledgeConversationExpiredException();
        }
        return session;
    }

    private ChatClient.ChatClientRequestSpec request(String question, Session session) {
        return client.prompt().user(question).advisors(SessionAdvisors.session(session.id()));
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
