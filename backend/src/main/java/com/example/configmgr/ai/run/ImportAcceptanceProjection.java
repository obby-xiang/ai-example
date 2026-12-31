package com.example.configmgr.ai.run;

/**
 * 导入受理 COMMITTING 中间态的对外投影核对：DB commit 是唯一对外受理点。
 *
 * <p>未提交时正式行对其他连接不可见，投影必须仍为 PENDING；提交完整且本 attempt 的正式行/hash
 * 与 Redis 决策一致后才允许显示 APPROVED。实现失败关闭（异常按未提交处理）。
 */
public interface ImportAcceptanceProjection {

    boolean isCommitted(PendingToolCall pending);
}
