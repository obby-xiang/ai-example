package com.example.configmgr.ai.fact;

import java.util.List;

/**
 * B1 facts 删除的分批结果。{@code completed=true} 只表示 facts 已删净；
 * guard/due/run/claim 的编排与 PURGED 由上层 {@code ConversationPurgeService} 负责。
 */
public record PurgeResult(boolean completed, boolean stale, int deletedKeys,
                          List<String> failedKeys, String phase) {

    public PurgeResult {
        failedKeys = failedKeys == null ? List.of() : List.copyOf(failedKeys);
    }

    public static PurgeResult completed(int deletedKeys) {
        return new PurgeResult(true, false, deletedKeys, List.of(), "DONE");
    }

    public static PurgeResult absent() {
        return new PurgeResult(false, false, 0, List.of(), "ABSENT");
    }

    public static PurgeResult staleFence() {
        return new PurgeResult(false, true, 0, List.of(), "STALE_FENCE");
    }

    public static PurgeResult inProgress() {
        return new PurgeResult(false, false, 0, List.of(), "IN_PROGRESS");
    }

    public static PurgeResult partial(String phase, int deletedKeys, List<String> failedKeys) {
        return new PurgeResult(false, false, deletedKeys, failedKeys, phase);
    }
}
