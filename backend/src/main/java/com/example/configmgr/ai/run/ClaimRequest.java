package com.example.configmgr.ai.run;

/**
 * 会话单飞 claim 的请求参数。
 *
 * <p>每个 {@code conversationId} 只有一把 claim；{@code runId}/{@code kind} 只作诊断元数据，
 * 不参与键派生，也不允许据此分键。{@code ownerToken} 是调用方持有的 owner 标识，与 fence 一起
 * 构成续租/释放的比对条件。
 */
public record ClaimRequest(String conversationId, String runId, String kind, String ownerToken) {
}
