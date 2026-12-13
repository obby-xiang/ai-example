package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.PendingStatus;

/**
 * 恢复视图中的卡状态快照：只暴露恢复所需字段，不含 toolCallId 或原始参数。
 */
public record RecoveryCardView(String id, String type, PendingStatus status, String runId,
                               int version) {
}
