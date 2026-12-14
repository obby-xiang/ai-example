package com.example.configmgr.ai.context;

/**
 * 摘要模型调用结果（供 B7-C 负责的摘要客户端返回并发布/审计）。
 */
public record SummaryResult(String content, String model, long inputTokens, long outputTokens,
                            long cachedTokens, boolean cacheHit, String reasonCode) {
}
