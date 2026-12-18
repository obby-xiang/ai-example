package com.example.configmgr.ai.recovery;

/**
 * 单链恢复 work 状态迁移结果。
 */
public record TransitionOutcome(boolean applied, boolean lastRemoved, String reason) {

    public static TransitionOutcome applied(boolean lastRemoved) {
        return new TransitionOutcome(true, lastRemoved, "OK");
    }

    public static TransitionOutcome rejected(String reason) {
        return new TransitionOutcome(false, false, reason);
    }

}
