package com.example.configmgr.ai.run;

import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 终态 outbox 的跨槽幂等 relay。
 *
 * <p>顺序固定：<b>全部 transcript entries 按 entryId 确认 → {@code HISTORY_WRITTEN} →
 * 严格条件清理/回指 {@code session:current} → 删除 outbox</b>。每一步失败都保留 outbox；
 * 下一次终态同步快路径或现有启动/续跑入口原样重入。
 *
 * <p><b>不新增线程/不新增无界扫描</b>：触发面只有终态快路径与既有 startup/resume 入口；
 * 本类只做一次有界推进。异步入口完成时不发第二 {@code done} —— 终帧仍由原终态出口唯一发出。
 *
 * <p><b>部分写入不重复</b>：每次先读已持久化条目，只 append 缺失 entryId；确认以 entryId
 * 存在为准，不重复写已确认条目。
 */
@Slf4j
@Component
public class TerminalOutboxRelay {

    private static final int PAGE_SIZE = 500;

    private final RunStore store;

    private final ConversationTranscriptStore transcript;

    @Autowired
    public TerminalOutboxRelay(RunStore store, ConversationTranscriptStore transcript) {
        this.store = store;
        this.transcript = transcript;
    }

    /**
     * relay 结果；{@code completed=true} 才表示 outbox 已删除。
     *
     * @param completed        四步全部完成（outbox 已删除）
     * @param historyComplete  全部 entries 已按 entryId 确认
     * @param totalEntries     待确认条目数
     * @param confirmedEntries 本次读到的已确认条目数
     * @param reason           未完成原因（完成时为 {@code null}）
     */
    public record Result(boolean completed, boolean historyComplete, int totalEntries, int confirmedEntries,
                         String reason) {

        static Result complete(int total) {
            return new Result(true, true, total, total, null);
        }

        static Result pending(int total, int confirmed, String reason) {
            return new Result(false, false, total, confirmed, reason);
        }

        /**
         * entries 已全部确认，仅 current 清理/outbox 删除未完成：历史仍完整，outbox 保留可重入。
         */
        static Result pendingHistory(int total, String reason) {
            return new Result(false, true, total, total, reason);
        }

    }

    /**
     * 读取并推进本轮的 outbox；不存在时返回 {@code ABSENT}（不得声称历史完整）。
     */
    public Result relay(String runId) {
        if (StringUtils.isBlank(runId)) {
            return Result.pending(0, 0, "ABSENT");
        }
        RunStore.TerminalOutboxState state;
        try {
            state = this.store.readTerminalOutbox(runId);
        } catch (RuntimeException ex) {
            log.warn("terminal outbox read failed runId={} (kept for reentry)", runId, ex);
            return Result.pending(0, 0, "STATE_UNAVAILABLE");
        }
        if (state == null) {
            return Result.pending(0, 0, "ABSENT");
        }
        TerminalOutbox outbox = state.payload();
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(outbox.tenantId(), outbox.userId())) {
            return relay(outbox, state.historyWritten());
        }
    }

    /**
     * 推进给定 outbox。{@code historyWritten} 表示上次已推进到 {@code HISTORY_WRITTEN}
     * （崩溃恢复后跳过 append/确认，直接做 current 清理与删除）。
     */
    Result relay(TerminalOutbox outbox, boolean historyWritten) {
        if (outbox == null) {
            return Result.pending(0, 0, "ABSENT");
        }
        int total = CollectionUtils.size(outbox.entries());
        if (total == 0) {
            // 0/0 不能证明任何条目已确认：默认视为未完成并保留 outbox 可重入；
            // 合法空条目场景必须由显式 complete 标记区分（当前协议没有该标记，不猜）。
            return Result.pending(0, 0, "EMPTY_OUTBOX");
        }
        if (!historyWritten) {
            Confirmation confirmation = isConfirmed(outbox);
            if (confirmation == null) {
                return Result.pending(total, 0, "TRANSCRIPT_UNAVAILABLE");
            }
            Set<String> persistedIds = confirmation.entryIds();
            List<TranscriptEntry> missing = outbox.entries().stream()
                    .filter(entry -> !persistedIds.contains(entry.entryId()))
                    .toList();
            if (!CollectionUtils.isEmpty(missing) && !isAppended(outbox, missing)) {
                return Result.pending(total, total - CollectionUtils.size(missing), "APPEND_REFUSED");
            }
            Confirmation after = CollectionUtils.isEmpty(missing) ? confirmation : isConfirmed(outbox);
            if (after == null) {
                return Result.pending(total, total - CollectionUtils.size(missing), "TRANSCRIPT_UNAVAILABLE");
            }
            if (after.confirmedCount() < total) {
                return Result.pending(total, after.confirmedCount(), "UNCONFIRMED");
            }
            if (!this.store.markTerminalOutboxHistoryWritten(outbox.runId())) {
                return Result.pendingHistory(total, "MARK_WRITTEN_FAILED");
            }
        }
        if (!isCurrentCleared(outbox)) {
            return Result.pendingHistory(total, "CURRENT_NOT_CLEARED");
        }
        if (!this.store.deleteTerminalOutbox(outbox.runId(), outbox.runEpoch())) {
            return Result.pendingHistory(total, "OUTBOX_DELETE_REFUSED");
        }
        this.store.clearTerminalOutboxDue(outbox.runId(), outbox.tenantId(), outbox.userId());
        return Result.complete(total);
    }

    private boolean isAppended(TerminalOutbox outbox, List<TranscriptEntry> missing) {
        try {
            return this.transcript.append(outbox.sessionId(), outbox.tenantId(), outbox.userId(), missing,
                    outbox.runEpoch());
        } catch (RuntimeException ex) {
            log.warn("terminal outbox transcript append failed runId={} missing={} (kept for reentry)",
                    outbox.runId(), CollectionUtils.size(missing), ex);
            return false;
        }
    }

    /**
     * 严格清理 current：失败不吞（抛错 ⇒ 保留 outbox），CAS 未命中他轮视为已完成。
     */
    private boolean isCurrentCleared(TerminalOutbox outbox) {
        try {
            return this.store.clearSessionCurrentStrict(outbox.sessionId(), outbox.runId());
        } catch (RuntimeException ex) {
            log.warn("terminal outbox session current cleanup failed runId={} (kept for reentry)",
                    outbox.runId(), ex);
            return false;
        }
    }

    /**
     * 读全部页并按 entryId 收集已确认条目；截断不失败（缺失条目会幂等 append 后重读），
     * 读失败/游标异常返回 {@code null}（不猜）。
     */
    private Confirmation isConfirmed(TerminalOutbox outbox) {
        Set<String> ids = new LinkedHashSet<>();
        Long before = null;
        for (int page = 0; page < ConversationTranscriptStore.MAX_ENTRIES / PAGE_SIZE; page++) {
            ConversationTranscriptStore.ReadPage persisted;
            try {
                persisted = this.transcript.readPage(outbox.sessionId(), outbox.tenantId(), outbox.userId(),
                        before, PAGE_SIZE);
            } catch (RuntimeException ex) {
                log.warn("terminal outbox transcript read failed runId={} (kept for reentry)", outbox.runId(), ex);
                return null;
            }
            if (persisted == null || persisted.entries() == null) {
                return null;
            }
            for (TranscriptEntry entry : persisted.entries()) {
                if (entry != null && StringUtils.isNotBlank(entry.entryId())) {
                    ids.add(entry.entryId());
                }
            }
            if (!persisted.hasMore()) {
                return new Confirmation(ids, entriesCount(ids, outbox));
            }
            if (StringUtils.isBlank(persisted.nextCursor())) {
                return null;
            }
            before = NumberUtils.createLong(persisted.nextCursor());
            if (before == null) {
                return null;
            }
        }
        return null;
    }

    private static int entriesCount(Set<String> persistedIds, TerminalOutbox outbox) {
        int count = 0;
        for (TranscriptEntry entry : CollectionUtils.emptyIfNull(outbox.entries())) {
            if (persistedIds.contains(entry.entryId())) {
                count++;
            }
        }
        return count;
    }

    private record Confirmation(Set<String> entryIds, int confirmedCount) {
    }

}
