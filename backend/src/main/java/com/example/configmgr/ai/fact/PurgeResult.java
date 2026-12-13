package com.example.configmgr.ai.fact;

import java.util.List;

/**
 * 系统 purge 的分批结果。部分失败时 {@code completed=false} 且 guard 保持 PURGING。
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
        return new PurgeResult(true, false, 0, List.of(), "ABSENT");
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
