package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 一轮终态的<b>待转发事务</b>（{@code ai:termout:{runTag}} 的 {@code payload} 字段）。
 *
 * <p>终态提交时与 {@code ai:run}/{@code ai:runstate}/{@code ai:uisnap}/{@code ai:uiver} 在同一个
 * run 槽 Lua 内一次写入；之后由 {@link TerminalOutboxRelay} 按
 * “transcript 全部 entryId 确认 → {@code HISTORY_WRITTEN} → 条件清理 session:current → 删除 outbox”
 * 推进。任何一步失败都保留 outbox，下一次真实终态快路径或 RecoveryCoordinator continuation 可原样重入。
 *
 * <p>条目只来自 {@link UiRunProjector} 的唯一投影，不再扫描 Stream 反推；{@code historyWritten}
 * 只表示全部条目已在展示历史中按 entryId 确认。
 *
 * @param runId           本轮标识
 * @param sessionId       会话标识
 * @param tenantId        记录归属租户
 * @param userId          记录归属用户
 * @param runEpoch        提交时的租约 epoch（0 = 无租约）
 * @param status          终态（DONE / FAILED / CANCELLED）
 * @param snapshotVersion 终态 UI 快照版本
 * @param entries         待转发的展示历史条目（按写入顺序）
 * @param historyWritten  transcript 全部条目是否已确认
 * @param createdAtMs     首次提交时刻
 */
public record TerminalOutbox(@JsonProperty("runId") String runId,
                             @JsonProperty("sessionId") String sessionId,
                             @JsonProperty("tenantId") @JsonFormat(shape = JsonFormat.Shape.STRING) long tenantId,
                             @JsonProperty("userId") @JsonFormat(shape = JsonFormat.Shape.STRING) long userId,
                             @JsonProperty("runEpoch") @JsonFormat(shape = JsonFormat.Shape.STRING) long runEpoch,
                             @JsonProperty("status") String status,
                             @JsonProperty("snapshotVersion") @JsonFormat(shape = JsonFormat.Shape.STRING) long snapshotVersion,
                             @JsonProperty("entries") List<TranscriptEntry> entries,
                             @JsonProperty("historyWritten") boolean historyWritten,
                             @JsonProperty("createdAtMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long createdAtMs) {

    /**
     * 未确认转发。
     */
    public static final String PENDING = "PENDING";

    /**
     * transcript 全部条目已确认（relay 的中间状态）。
     */
    public static final String HISTORY_WRITTEN = "HISTORY_WRITTEN";

    public TerminalOutbox {
        entries = entries == null ? List.of() : List.copyOf(entries);
    }

    /**
     * 标记全部条目已确认；同一对象重复标记幂等。
     */
    public TerminalOutbox withHistoryWritten() {
        if (this.historyWritten) {
            return this;
        }
        return new TerminalOutbox(this.runId, this.sessionId, this.tenantId, this.userId, this.runEpoch,
                this.status, this.snapshotVersion, this.entries, true, this.createdAtMs);
    }

    public String toJson() {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(this);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize terminal outbox " + this.runId, ex);
        }
    }

    public static TerminalOutbox fromJson(String json) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.readValue(json, TerminalOutbox.class);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to parse terminal outbox", ex);
        }
    }

}
