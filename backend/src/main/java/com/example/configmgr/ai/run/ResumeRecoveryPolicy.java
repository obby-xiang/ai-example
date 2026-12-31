package com.example.configmgr.ai.run;

import java.util.List;

/**
 * 续跑恢复的统一判据：禁止 defer（存在任意非 BACKEND 外部项）与允许续跑（不存在 PENDING 非 BACKEND 外部项）分离。
 */
public final class ResumeRecoveryPolicy {

    private ResumeRecoveryPolicy() {
    }

    public static boolean hasNonBackendExternalItem(List<PendingToolCall> pendings) {
        if (pendings == null) {
            return false;
        }
        for (PendingToolCall pending : pendings) {
            if (pending != null && !PendingToolCall.KIND_BACKEND.equals(pending.getKind())) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasPendingExternalItem(List<PendingToolCall> pendings) {
        if (pendings == null) {
            return false;
        }
        for (PendingToolCall pending : pendings) {
            if (pending != null
                    && (PendingToolCall.PENDING.equals(pending.getStatus()) || pending.isCommitting())
                    && !PendingToolCall.KIND_BACKEND.equals(pending.getKind())) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasNonBackendExternalItem(RunSnapshot snapshot) {
        return snapshot != null && hasNonBackendExternalItem(snapshot.getInFlightToolCalls());
    }

    public static boolean isSuspendedWithExternalItem(RunSnapshot snapshot) {
        return snapshot != null
                && RunSnapshot.SUSPENDED.equals(snapshot.getStatus())
                && hasNonBackendExternalItem(snapshot);
    }

    public static boolean isResumeAllowed(RunSnapshot snapshot, List<PendingToolCall> pendings) {
        return snapshot != null
                && RunSnapshot.SUSPENDED.equals(snapshot.getStatus())
                && !hasPendingExternalItem(pendings);
    }

}
