package com.example.configmgr.ai.web;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.lang3.StringUtils;

import java.util.regex.Pattern;

/**
 * POST /api/ai/frontend-tool-claim 请求体：自动前端工具的<b>执行权认领</b>。
 *
 * <p>多页签会同时收到同一张 post-snapshot 请求帧；谁先认领谁执行，其余页签拿 {@code LOST}。
 * {@code executionToken} 必须等于该条目当前的执行令牌（reissue 签发、随请求帧下发）：
 * 旧帧的令牌在重复 reissue 后已作废，拿旧令牌认领得到 {@code STALE}。
 *
 * @param runId          进行中那一轮的 runId
 * @param runEpoch       调用方快照里的轮次 epoch（与当前不符 ⇒ {@code STALE}）
 * @param toolCallId     待认领的自动前端工具调用 id
 * @param executionToken 请求帧下发的执行令牌（同一帧广播给所有页签）
 * @param claimantId     页签级认领者标识（浏览器 {@code sessionStorage} 持有）：
 *                       令牌相同但 claimant 不同的第二个页签只会得到 {@code LOST}
 */
public record FrontendToolClaimRequest(@JsonProperty("runId") String runId,
                                       @JsonProperty("runEpoch") Long runEpoch,
                                       @JsonProperty("toolCallId") String toolCallId,
                                       @JsonProperty("executionToken") String executionToken,
                                       @JsonProperty("claimantId") String claimantId) {

    /**
     * 认领者标识白名单：1–64 位字母/数字/下划线/连字符（UUID、常见安全 ID 都在内）。
     *
     * <p>该值会写进 pending HASH、认领 HASH 与快照，属于外部输入：空白、控制字符、路径/JSON
     * 特殊字符与超长值一律拒绝，不做静默清洗（清洗后两个不同页签可能撞成同一个 ID）。
     */
    private static final Pattern CLAIMANT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    public static boolean isValidClaimantId(String raw) {
        return StringUtils.isNotEmpty(raw) && CLAIMANT_ID.matcher(raw).matches();
    }

    @Override
    public String toString() {
        return "FrontendToolClaimRequest[runId=" + this.runId + ", runEpoch=" + this.runEpoch
                + ", toolCallId=" + this.toolCallId + "]";
    }
}
