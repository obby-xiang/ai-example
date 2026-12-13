package com.example.configmgr.ai.fact;

import java.time.Instant;

/**
 * 摘要派生视图；独立键存储，不写回 turn/message 事实。
 */
public record SummaryView(String summaryId, long summaryCoveredSeq, String model, String promptVersion,
                          boolean degraded, Instant createdAt, String content) {

    public SummaryView withCoveredSeq(long seq) {
        return new SummaryView(this.summaryId, seq, this.model, this.promptVersion,
                this.degraded, this.createdAt, this.content);
    }
}
