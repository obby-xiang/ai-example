package com.example.configmgr.ai.fact;

/**
 * 可进入模型/UI 投影的最小待决卡视图：只含 id、type、status。
 */
public record PendingCard(String id, String type, PendingStatus status) {
}
