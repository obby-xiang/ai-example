package com.example.configmgr.ai.run;

/**
 * 取消/停止路径清理本次未受理导入临时上传候选（已受理正式文件不在候选内）。
 */
public interface ImportCandidateCleaner {

    void cleanupToolCandidates(String runId, PendingToolCall pending);
}
