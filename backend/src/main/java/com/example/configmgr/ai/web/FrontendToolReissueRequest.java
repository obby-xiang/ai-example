package com.example.configmgr.ai.web;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * POST /api/ai/runs/{runId}/frontend-tool-requests/reissue 请求体。
 *
 * <p>两个字段都是<b>调用方事实</b>而非建议：{@code runEpoch} 证明调用方看到的是当前这一轮
 * （不是换主前的旧轮），{@code snapshotVersion} 锁定"基于哪一版快照重发"——同一版本只允许
 * 一个重发赢家，重复调用返回 {@code STALE}，客户端重取快照后再决定。
 *
 * @param runEpoch        调用方快照里的轮次 epoch
 * @param snapshotVersion 调用方快照的版本（服务端据此做同槽 CAS）
 */
public record FrontendToolReissueRequest(@JsonProperty("runEpoch") Long runEpoch,
                                         @JsonProperty("snapshotVersion") Long snapshotVersion) {

    @Override
    public String toString() {
        return "FrontendToolReissueRequest[runEpoch=" + this.runEpoch + ", snapshotVersion="
                + this.snapshotVersion + "]";
    }
}
