package com.lcq.aiagent.kb.rag;

import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.UUID;

public interface KnowledgeChatService {
    KnowledgeAnswer ask(String question, UUID conversationId);

    StreamTurn stream(String question, UUID conversationId);

    default KnowledgeAnswer ask(String question) {
        return ask(question, null);
    }

    default Flux<String> stream(String question) {
        return Flux.defer(() -> stream(question, null).deltas());
    }

    record StreamTurn(UUID conversationId, Instant expiresAt, Flux<String> deltas) {}
}
