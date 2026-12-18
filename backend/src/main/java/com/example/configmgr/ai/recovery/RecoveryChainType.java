package com.example.configmgr.ai.recovery;

/**
 * AI 恢复时间型任务的封闭逻辑链类型。
 */
public enum RecoveryChainType {

    CONFIRM_RETRY,

    PARK_EXPIRY,

    STARTUP_FOLLOW_UP,

    NOTIFY_VERIFY

}
