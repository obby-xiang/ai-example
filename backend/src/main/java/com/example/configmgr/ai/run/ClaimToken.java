package com.example.configmgr.ai.run;

import java.time.Instant;

/**
 * 已取得的会话 claim 句柄。
 *
 * <p>{@code ownerToken} + {@code fence} 是续租/释放的完整所有权证明；{@code expiresAt} 由
 * {@link ClaimCoordinator} 的注入时钟生成，仅用于展示/决策参考 —— Redis TTL 才是失效权威。
 */
public record ClaimToken(String ownerToken, long fence, Instant expiresAt) {
}
