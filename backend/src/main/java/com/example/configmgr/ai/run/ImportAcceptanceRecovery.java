package com.example.configmgr.ai.run;

/**
 * 导入 COMMITTING guarded undo / 标记清理的有界恢复入口（由既有恢复发现入口调用）。
 */
public interface ImportAcceptanceRecovery {

    void recoverRun(String runId, long tenantId, long userId);
}
