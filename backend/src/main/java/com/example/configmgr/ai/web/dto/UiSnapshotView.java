package com.example.configmgr.ai.web.dto;

import com.example.configmgr.ai.run.UiRunSnapshot;
import com.fasterxml.jackson.annotation.JsonFormat;

import java.util.List;

/**
 * 权威 UI 快照的只读视图：字段与 {@link UiRunSnapshot} 同源，数字统一十进制字符串。
 *
 * <p>只由完整快照构造；没有"部分快照/complete=false"形态 —— 读不出就是失败，由调用方返回
 * {@code AI_SNAPSHOT_UNAVAILABLE}。
 */
public record UiSnapshotView(String runId,
                             String sessionId,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) long tenantId,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) long userId,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) long runEpoch,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) long snapshotVersion,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) long coveredSeq,
                             String status,
                             List<UiRunSnapshot.Part> parts,
                             List<UiRunSnapshot.Pending> pending,
                             UiRunSnapshot.Terminal terminal,
                             @JsonFormat(shape = JsonFormat.Shape.STRING) long materializedAtMs) {

    public static UiSnapshotView from(UiRunSnapshot snapshot) {
        return new UiSnapshotView(snapshot.runId(), snapshot.sessionId(), snapshot.tenantId(), snapshot.userId(),
                snapshot.runEpoch(), snapshot.snapshotVersion(), snapshot.coveredSeq(), snapshot.status(),
                snapshot.parts(), snapshot.pending(), snapshot.terminal(), snapshot.materializedAtMs());
    }

}
