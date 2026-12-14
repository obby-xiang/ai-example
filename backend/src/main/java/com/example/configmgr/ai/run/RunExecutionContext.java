package com.example.configmgr.ai.run;

import org.apache.commons.lang3.StringUtils;

/**
 * 一轮执行所需的显式上下文（B3d-b）：会话、run、turn 与 claim 的绑定。
 *
 * <p>只在调用链上<b>显式传递</b>，不使用 ThreadLocal 兜底：run 复用原 turn 时，
 * {@code runId} 与 {@code turnId} 必须由调用方同时给出，执行与事实写入才能明确落到哪一轮、哪条 turn。
 */
public record RunExecutionContext(String conversationId, String runId, String turnId, ClaimToken claimToken) {

    public RunExecutionContext {
        if (StringUtils.isAnyBlank(conversationId, runId, turnId)) {
            throw new IllegalArgumentException(
                    "run execution context requires conversationId/runId/turnId");
        }
        if (claimToken == null) {
            throw new IllegalArgumentException("run execution context requires a claim token");
        }
    }

    /**
     * 以<b>落库后的真实 turnId</b>派生同一上下文（会话、run 与 claim 不变）。
     *
     * <p>首轮入口只知道"这一轮要开"，turnId 由 {@code RunStore} 创建快照时落定；
     * 驱动侧拿到快照后用它把上下文收敛到快照上的 turn 身份，事实写入与幂等键才不会分叉。
     */
    public RunExecutionContext withTurnId(String turnId) {
        if (StringUtils.isBlank(turnId)) {
            throw new IllegalArgumentException("run execution context requires a non-blank turnId");
        }
        return new RunExecutionContext(this.conversationId, this.runId, turnId, this.claimToken);
    }
}
