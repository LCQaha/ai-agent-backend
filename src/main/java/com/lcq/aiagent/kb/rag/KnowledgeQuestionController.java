package com.lcq.aiagent.kb.rag;

import com.lcq.aiagent.ai.ModelCallError;
import com.lcq.aiagent.chat.exception.EmptyModelResponseException;
import com.lcq.aiagent.chat.sse.ChatEventType;
import com.openai.errors.OpenAIException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.Map;
import java.util.UUID;

import static com.lcq.aiagent.chat.sse.SSEUtil.event;

@RestController
@RequestMapping("/ai/kb")
@ConditionalOnProperty(name = {"app.kb.enabled", "app.kb.etl.enabled"}, havingValue = "true")
class KnowledgeQuestionController {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeQuestionController.class);
    private final KnowledgeChatService chat;

    KnowledgeQuestionController(KnowledgeChatService chat) {
        this.chat = chat;
    }

    @PostMapping("/ask")
    ResponseEntity<KnowledgeAnswer> ask(@Valid @RequestBody Question question) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(chat.ask(question.message(), question.conversationId()));
    }

    @PostMapping(value = "/ask/event-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<Flux<ServerSentEvent<Map<String, Object>>>> stream(@Valid @RequestBody Question question) {
        var events = Flux.defer(() -> {
            var turn = chat.stream(question.message(), question.conversationId());
            Map<String, Object> started = turn.expiresAt() == null
                    ? Map.of("conversationId", turn.conversationId())
                    : Map.of("conversationId", turn.conversationId(), "expiresAt", turn.expiresAt());
            return turn.deltas().map(text -> event(ChatEventType.ANSWER_DELTA, Map.of("text", text)))
                    .startWith(event(ChatEventType.TURN_STARTED, started), event(ChatEventType.GENERATION_STARTED, Map.of()))
                    .concatWithValues(event(ChatEventType.TURN_FINISHED, Map.of("status", "completed")));
        }).onErrorResume(cause -> {
            var failure = describeFailure(cause);
            return Flux.just(event(ChatEventType.TURN_FINISHED,
                    Map.of("status", "failed", "error", Map.of("code", failure.code(), "message", failure.message()))));
        });
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no").body(events);
    }

    record Question(@NotBlank String message, UUID conversationId) {}

    record Failure(String code, String message) {}

    private record Problem(HttpStatus status, String code, String message) {}

    @ExceptionHandler({KnowledgeRetriever.EmbeddingFailure.class, DataAccessException.class,
            OpenAIException.class, EmptyModelResponseException.class, KnowledgeConversationExpiredException.class})
    ResponseEntity<Failure> failed(RuntimeException cause) {
        var failure = describeFailure(cause);
        return ResponseEntity.status(failure.status()).cacheControl(CacheControl.noStore())
                .body(new Failure(failure.code(), failure.message()));
    }

    private static Problem describeFailure(Throwable cause) {
        var failure = classify(cause);
        log.warn("知识库问答失败，{} ({})", failure.code(),
                NestedExceptionUtils.getMostSpecificCause(cause).getClass().getSimpleName());
        return failure;
    }

    private static Problem classify(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof KnowledgeConversationExpiredException) {
                return new Problem(HttpStatus.GONE, "conversation_expired", cause.getMessage());
            }
            if (cause instanceof KnowledgeRetriever.EmbeddingFailure) {
                if (cause.getCause() == null) {
                    return new Problem(HttpStatus.BAD_GATEWAY, "embedding_failed", "问题向量化失败。模型返回的向量无效。");
                }
                return modelFailure("问题向量化", cause);
            }
            if (cause instanceof DataAccessException) {
                var status = cause instanceof DataAccessResourceFailureException || cause instanceof TransientDataAccessException
                        ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.INTERNAL_SERVER_ERROR;
                return new Problem(status, "retrieval_failed", "检索知识库失败。未能从向量库读取片段。");
            }
        }
        return modelFailure("生成回答", failure);
    }

    private static Problem modelFailure(String stage, Throwable failure) {
        var error = ModelCallError.from(failure);
        var status = switch (error.code()) {
            case "upstream_timeout" -> HttpStatus.GATEWAY_TIMEOUT;
            case "upstream_rate_limit", "upstream_unavailable" -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return new Problem(status, error.code(), stage + "失败。" + error.message());
    }
}
