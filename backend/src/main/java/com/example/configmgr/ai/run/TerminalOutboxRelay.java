package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 终态 outbox 的跨槽幂等 relay。
 *
 * <p>顺序固定：<b>本轮 B1 turn 事实存在 → {@code HISTORY_WRITTEN} →
 * 严格条件清理/回指 {@code session:current} → 删除 outbox</b>。每一步失败都保留 outbox；
 * 下一次真实终态同步快路径、RecoveryCoordinator continuation 或
 * {@code OrphanRecoverySweeper} 后台重入原样推进。
 *
 * <p><b>不新增线程/不新增无界扫描</b>：后台触发统一由 {@code OrphanRecoverySweeper} 在
 * 恢复批次内同步推进一次（不跑模型、不新建 executor）；本类只做一次有界推进。异步入口完成时
 * 不发第二 {@code done} —— 终帧仍由原终态出口唯一发出。
 *
 * <p>本类不清理恢复 due 索引：outbox 删除成功只代表 relay 完成，发现面 member 的清理由后台
 * {@code OrphanRecoverySweeper} 按原 candidate 的 score-CAS 唯一裁决。
 */
@Slf4j
@Component
public class TerminalOutboxRelay {

    private static final int PAGE_SIZE = 500;

    private final RunStore store;

    @Autowired(required = false)
    private ConversationFactStore conversationFactStore;

    @Autowired
    public TerminalOutboxRelay(RunStore store) {
        this.store = store;
    }

    /**
     * B1 是否已有本轮 turn 事实；终态事实由 {@code appendTurnFacts} 一次写入。
     */
    private boolean isFactTurnPresent(TerminalOutbox outbox) {
        if (this.conversationFactStore == null) {
            return false;
        }
        try {
            ConversationSnapshot snapshot = this.conversationFactStore.load(outbox.sessionId());
            return snapshot.turns().stream()
                    .anyMatch(turn -> StringUtils.equals(turn.turnId(), outbox.runId()));
        } catch (RuntimeException ex) {
            log.warn("terminal outbox fact read failed runId={} (kept for reentry)", outbox.runId(), ex);
            return false;
        }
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
            if (!isFactTurnPresent(outbox)) {
                return Result.pending(total, 0, "FACT_NOT_WRITTEN");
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
        return Result.complete(total);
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

}
