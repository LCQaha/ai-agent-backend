package com.lcq.aiagent.kb.rag;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import reactor.core.publisher.Flux;

import java.util.List;

/** Uses the final, post-processed evidence from RAG before any model tokens can reach the client. */
record EmptyEvidenceAdvisor(int order) implements CallAdvisor, StreamAdvisor {
    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        return hasEvidence(request) ? chain.nextCall(request) : fallback(request);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        return hasEvidence(request) ? chain.nextStream(request) : Flux.just(fallback(request));
    }

    private boolean hasEvidence(ChatClientRequest request) {
        return request.context().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT) instanceof List<?> evidence
                && !evidence.isEmpty();
    }

    private ChatClientResponse fallback(ChatClientRequest request) {
        var message = new AssistantMessage("知识库中没有找到可用于回答这个问题的资料。");
        return new ChatClientResponse(new ChatResponse(List.of(new Generation(message))), request.context());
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
