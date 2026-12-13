package com.example.configmgr.ai.run;

/**
 * 恢复/执行的业务结局。正常业务拒绝以返回值表达，不用异常控制流。
 */
public enum RecoveryOutcome {

    /**
     * 只读恢复视图可用；或显式执行已完成。
     */
    READY,

    /**
     * 显式执行已被受理（新 run）。
     */
    ACCEPTED,

    /**
     * 卡版本与命令不一致：现场已变化，不执行。
     */
    VERSION_MISMATCH,

    /**
     * 卡不存在、已终态或不属于该 run：需重新询问，不执行。
     */
    STALE_CARD,

    /**
     * 同会话已有工作持有 claim。
     */
    CLAIM_HELD,

    /**
     * Redis/状态不可确认，按安全错误处理。
     */
    UNAVAILABLE,

    /**
     * 会话/轮次不存在或越权（不泄露存在性）。
     */
    NOT_FOUND,

    /**
     * 会话已过期（B0：HTTP 410），属正常业务结局，不是基础设施故障。
     */
    EXPIRED,

    /**
     * 会话正在系统清理（PURGING；B0：HTTP 409/425），属正常业务结局。
     */
    PURGING
}
