package com.example.configmgr.ai.context;

/**
 * 一次压缩规划的纯结果（无副作用，不修改 canonical 历史）：
 * fromSeq/toSeq/keepTail/summaryCoveredSeq 均按 {@code TurnFact.turnSeq} 口径，
 * 覆盖完整 turn 的可选非 reasoning parts，保留 turn 骨架、全部 reasoning 与 tool 配对。
 */
public record CompactionPlan(int P, int T, int B, long fromSeq, long toSeq, long keepTail,
                             long summaryCoveredSeq, double q, double h, int m,
                             boolean worthCompacting, SummaryRequest summaryRequest,
                             String reason, boolean overflowEligible) {
}
