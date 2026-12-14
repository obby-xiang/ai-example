package com.example.configmgr.ai.projection;

/**
 * 投影消费的 ACTIVE 摘要视图（来自 B1 派生摘要，不写回历史）。
 * {@code summaryCoveredSeq} 是最后一个被覆盖 {@code TurnFact.turnSeq} 的包含式高水位。
 */
public record ProjectionSummary(String summaryId, long version, long summaryCoveredSeq,
                                String coveredHash, String promptVersion, String status, String content) {
}
