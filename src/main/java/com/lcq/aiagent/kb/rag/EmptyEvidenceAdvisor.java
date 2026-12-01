package com.lcq.aiagent.kb.rag;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import reactor.core.publisher.Flux;

import java.util.List;

/** Reports an empty retrieval to the model separately from the user's own words. */
record EmptyEvidenceAdvisor(int order) implements CallAdvisor, StreamAdvisor {
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        return chain.nextCall(withEvidenceStatus(request));
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return chain.nextStream(withEvidenceStatus(request));
    }

    private ChatClientRequest withEvidenceStatus(ChatClientRequest request) {
        if (request.context().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT) instanceof List<?> evidence
                && !evidence.isEmpty()) {
            return request;
        }
        var prompt = request.prompt().augmentSystemMessage(message -> message.mutate()
                .text(message.getText() + "\n本轮没有检索到知识库片段。").build());
        return new ChatClientRequest(prompt, request.context());
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public String getName() {
        return "EmptyEvidenceAdvisor";
    }
}
