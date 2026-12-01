package com.lcq.aiagent.kb.rag;

class KnowledgeConversationExpiredException extends RuntimeException {
    KnowledgeConversationExpiredException() {
        super("这段会话已过期或不存在，请新建会话。");
    }
}
