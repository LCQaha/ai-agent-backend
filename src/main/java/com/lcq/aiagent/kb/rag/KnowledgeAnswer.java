package com.lcq.aiagent.kb.rag;

import java.time.Instant;
import java.util.UUID;

public record KnowledgeAnswer(String answer, UUID conversationId, Instant expiresAt) {}
