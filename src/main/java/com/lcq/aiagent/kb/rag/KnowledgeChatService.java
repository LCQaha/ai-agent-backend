package com.lcq.aiagent.kb.rag;

import reactor.core.publisher.Flux;

public interface KnowledgeChatService {
    KnowledgeAnswer ask(String question);

    Flux<String> stream(String question);
}
