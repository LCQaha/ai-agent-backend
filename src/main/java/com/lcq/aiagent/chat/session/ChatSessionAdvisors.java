package com.lcq.aiagent.chat.session;

import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import org.springframework.util.Assert;

import java.util.List;

public final class ChatSessionAdvisors {
    private ChatSessionAdvisors() {}

    public static List<Advisor> build(SessionService sessions, int triggerTurns, int keepTurns,
                                      ChatModelSummarizer summarizer) {
        Assert.isTrue(keepTurns > 0 && keepTurns < triggerTurns,
                "会话压缩参数须满足 0 < keep-turns < trigger-turns");
        var window = WindowCompactionStrategy.builder().lastTurns(keepTurns).summarizer(summarizer).build();
        return SessionAdvisors.builder(sessions)
                .compaction(new TurnCountTrigger(triggerTurns), window)
                .asyncCompaction(true)
                .build();
    }
}
