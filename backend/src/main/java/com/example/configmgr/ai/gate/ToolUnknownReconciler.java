package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 历史结局为 {@code unknown} 的条目的<b>最小对账器</b>（UNKNOWN 首跳，设计稿 §2.4）。
 *
 * <h2>为什么需要它</h2>
 * 工具执行是"先认领、再执行、最后落台账"的三段式。进程若死在第二段与第三段之间，重启后的续跑
 * 只能看到一条 {@code outcome=unknown} 的条目：<b>执行可能已经发生</b>（副作用不可撤销），也可能
 * 根本没开始。此时既不能当成功复用，也不能"重试一次"（导入/发布不可重放）。
 *
 * <h2>三跳判定（成本从低到高、判据从硬到软）</h2>
 * <ol>
 * <li><b>台账</b>（{@link RunStore#idemFor}，O(1) 索引）—— 有记录就是"执行过"，且记录里带着结局；
 * 非 {@code unknown} 的结局<b>直接采用</b>（原文与执行者一并取回）；</li>
 * <li><b>认领</b>（{@link RunStore#claimedBy}）—— 没有台账但有认领 ⇒ 某个实例拿了执行权还没交付：
 * 保持 UNKNOWN，文案点明"已在执行中"；</li>
 * <li><b>资源锁</b>（{@link ToolResourceLocks#isHeld}）—— 台账与认领都没有，但目标任务上仍有锁
 * ⇒ 同类动作正在跑（可能是另一次调用），同样无法判定；没有锁 ⇒ 老老实实说"无法判定，需人工对账"。</li>
 * </ol>
 * <b>三条路径都不改结局为 OK</b>：unknown 只在"台账里有非 unknown 的结论"时才被替换。
 * 这就是"收敛规则"的全部 —— 其余一律保持 UNKNOWN，把不确定性如实交给人工。
 *
 * <h2>不参与的通道</h2>
 * {@code FRONTEND} 通道的条目由浏览器侧回灌，后端既没有执行痕迹也没有认领记录，
 * 拿后端的三跳去对账只会得出"无法判定"的噪声结论 ⇒ 直接返回 null（调用方保持原样）。
 * 前端通道的 {@code unknown} 收敛责任在<b>前端回执</b>（批 A：非下载类超时一律由前端产出
 * 可判定的 {@code timeout + UI_BUDGET_EXHAUSTED}，{@code unknown} 只留给下载类白名单），
 * 本类不对前端通道做任何猜测或改写。
 *
 * <h2>缺 outcome 的统一口径</h2>
 * 对账与台账重放（{@code SpToolCallingManager#replayLedger}）使用同一口径：台账里的
 * {@code outcome} 缺失或无法识别时一律映射为 {@code UNKNOWN}，不推断成功。对账器只接受
 * "台账里有明确且非 unknown 的结论"这一种收敛证据；把"没写结局"猜成成功，正是本专项要
 * 消灭的那类静默假设。
 */
@Slf4j
@Component
public class ToolUnknownReconciler {

    private final RunStore store;

    private final ToolResourceLocks resourceLocks;

    public ToolUnknownReconciler(RunStore store, ToolResourceLocks resourceLocks) {
        this.store = store;
        this.resourceLocks = resourceLocks;
    }

    /**
     * 对一条 outcome=unknown 的条目做三跳判定。
     *
     * @return 对账结论；{@code null} = 不参与（前端通道），调用方保持原样
     */
    public Reconciliation reconcile(String runId, PendingToolCall pending) {
        if (pending == null) {
            return null;
        }
        if (PendingToolCall.KIND_FRONTEND.equals(pending.getKind())) {
            if (log.isDebugEnabled()) {
                log.debug("UNKNOWN reconciliation skips frontend channel runId={} toolCallId={}", runId, pending.getToolCallId());
            }
            return null;
        }
        String toolCallId = pending.getToolCallId();

        // ① 台账：唯一能给出确定结局的一跳（空表 = 没查到，不是"命中一条空记录"）
        Map<String, Object> ledger = this.store.idemFor(runId, toolCallId);
        if (MapUtils.isNotEmpty(ledger)) {
            return reconcileLedgerHit(runId, pending, ledger);
        }

        // ② 认领：有人拿了执行权、尚未交付
        String claimedBy = this.store.claimedBy(runId, toolCallId);
        if (claimedBy != null) {
            log.warn("UNKNOWN reconciliation hit an in-flight claim (stays UNKNOWN) runId={} toolCallId={} claimedBy={}", runId,
                    toolCallId, claimedBy);
            return unknown("该调用已由实例 " + claimedBy + " 认领，已在执行中；结果尚未落台账，"
                    + "本次保持 UNKNOWN，需人工对账。");
        }

        // ③ 资源锁：目标资源上是否还有动作在跑
        Long taskId = ToolTargetResolver.taskIdOf(pending.getArguments());
        String jobType = ToolTargetResolver.jobTypeOf(pending.getName()) == null ? null
                : ToolTargetResolver.jobTypeOf(pending.getName()).name();
        if (taskId != null && this.resourceLocks != null && this.resourceLocks.isHeld(taskId, jobType)) {
            log.warn("UNKNOWN reconciliation: target task still held by a resource lock (stays UNKNOWN) runId={} toolCallId={} taskId={}", runId,
                    toolCallId, taskId);
            return unknown("目标任务上仍有作业在执行（资源锁被占用），无法判定，需人工对账；"
                    + "本次保持 UNKNOWN。");
        }

        log.warn("UNKNOWN reconciliation found no execution trace (stays UNKNOWN; manual reconciliation required) runId={} toolCallId={}", runId, toolCallId);
        return unknown("台账与认领记录里都没有该调用的执行痕迹，无法判定，需人工对账。");
    }

    private Reconciliation reconcileLedgerHit(String runId, PendingToolCall pending, Map<String, Object> ledger) {
        String toolCallId = pending.getToolCallId();
        String executedBy = ObjectUtils.toString(ledger.get("executedBy"), (String) null);
        ToolOutcome outcome = ToolOutcome.fromWire(ObjectUtils.toString(ledger.get("outcome"), (String) null));
        String resultText = ObjectUtils.toString(ledger.get("resultText"), (String) null);
        String jobStatus = ObjectUtils.toString(ledger.get(PendingToolCall.JOB_STATUS), (String) null);
        Long createdTaskId = longValueOf(ledger.get(PendingToolCall.CREATED_TASK_ID));
        Long createdJobId = longValueOf(ledger.get(PendingToolCall.CREATED_JOB_ID));
        if (outcome == null || outcome == ToolOutcome.UNKNOWN) {
            String text = StringUtils.defaultIfBlank(resultText,
                    "台账记录存在但结局为 UNKNOWN：无法判定该调用是否已执行，需人工对账。");
            log.warn("UNKNOWN reconciliation hit the ledger but the outcome is still unknown (stays UNKNOWN) runId={} toolCallId={}",
                    runId, toolCallId);
            return new Reconciliation(true, ToolOutcome.UNKNOWN, null, text, executedBy, null, null, null, null);
        }
        if (HostLaunchFinalFact.isHostLaunchTool(pending.getName()) && outcome == ToolOutcome.OK) {
            HostLaunchFinalFact finalFact = reconcileFinalFact(runId, pending, ledger, resultText, jobStatus,
                    createdTaskId, createdJobId);
            if (finalFact == null) {
                return new Reconciliation(true, ToolOutcome.UNKNOWN, null,
                        "台账记录存在但最终事实缺失或无效：无法判定该调用是否已成功，需人工对账。",
                        executedBy, jobStatus, createdTaskId, createdJobId, null);
            }
            return new Reconciliation(true, outcome, ObjectUtils.toString(ledger.get("code"), (String) null),
                    StringUtils.defaultString(resultText), executedBy, jobStatus, createdTaskId, createdJobId,
                    finalFact);
        }
        log.info("UNKNOWN reconciliation hit the ledger runId={} toolCallId={} outcome={}", runId, toolCallId,
                outcome.wire());
        return new Reconciliation(true, outcome, ObjectUtils.toString(ledger.get("code"), (String) null),
                StringUtils.defaultString(resultText), executedBy, jobStatus, createdTaskId, createdJobId, null);
    }

    private static Reconciliation unknown(String text) {
        return new Reconciliation(false, ToolOutcome.UNKNOWN, null, text, null, null, null, null, null);
    }

    private static HostLaunchFinalFact reconcileFinalFact(String runId, PendingToolCall pending,
                                                          Map<String, Object> ledger, String resultText,
                                                          String jobStatus, Long createdTaskId, Long createdJobId) {
        try {
            Object raw = ledger.get(HostLaunchFinalFact.PREFLIGHT_KEY);
            HostLaunchFinalFact fact = raw == null ? null : HostLaunchFinalFact.fromMap(raw);
            if (fact == null) {
                throw new IllegalArgumentException("Ledger finalFact is missing");
            }
            if (ObjectUtils.notEqual(fact.message(), StringUtils.defaultString(resultText))) {
                throw new IllegalArgumentException("Ledger finalFact message does not match resultText");
            }
            if (!HostLaunchFinalFact.isSuccessStatus(jobStatus)) {
                throw new IllegalArgumentException("Ledger jobStatus is missing or invalid");
            }
            Long taskId = createdTaskId != null ? createdTaskId
                    : ToolTargetResolver.taskIdOf(pending.getArguments());
            if (!HostLaunchFinalFact.isIdentityMatched(fact.target(), taskId, createdJobId)) {
                throw new IllegalArgumentException("Ledger finalFact identity does not match ledger ids");
            }
            return fact;
        } catch (RuntimeException ex) {
            log.warn("UNKNOWN reconciliation ledger finalFact is invalid; stays UNKNOWN runId={} toolCallId={}",
                    runId, pending.getToolCallId(), ex);
            return null;
        }
    }

    private static Long longValueOf(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw instanceof String text && StringUtils.isNotBlank(text)) {
            try {
                return Long.valueOf(text);
            } catch (NumberFormatException ex) {
                log.warn("Ignoring non-numeric ledger id during UNKNOWN reconciliation", ex);
                return null;
            }
        }
        return null;
    }

    /**
     * 对账结论。
     *
     * @param ledgerHit    是否命中台账（唯一可能"收敛为确定结局"的一跳）
     * @param outcome      结论结局（只有 {@code ledgerHit && outcome != UNKNOWN} 时才可写回条目）
     * @param code         结论码（取自台账，可空）
     * @param text         人读文案（台账原文，或"保持 UNKNOWN + 为什么"的如实措辞）
     * @param executedBy   台账里的执行者（未命中为空）
     * @param jobStatus    台账里的结构化作业状态（未命中为空；由 effectiveJobStatus 校验）
     * @param createdTaskId 台账里的任务号（未命中为空）
     * @param createdJobId  台账里的作业号（未命中为空）
     * @param finalFact     台账里的宿主启动最终事实（非成功启动或畸形为空）
     */
    public record Reconciliation(boolean ledgerHit, ToolOutcome outcome, String code, String text,
                                 String executedBy, String jobStatus, Long createdTaskId, Long createdJobId,
                                 HostLaunchFinalFact finalFact) {

        /**
         * 是否收敛为确定结局（只有这一种情况允许覆盖条目的 outcome）。
         */
        @JsonIgnore
        public boolean isAdopted() {
            return this.ledgerHit && this.outcome != null && this.outcome != ToolOutcome.UNKNOWN;
        }

    }

}
