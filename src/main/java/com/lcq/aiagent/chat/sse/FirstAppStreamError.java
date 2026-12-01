package com.lcq.aiagent.chat.sse;

import com.lcq.aiagent.ai.ModelCallError;

public record FirstAppStreamError(String code, String message) {

    public static FirstAppStreamError from(Throwable failure) {
        var error = ModelCallError.from(failure);
        return new FirstAppStreamError(error.code(), error.message());
    }
}
