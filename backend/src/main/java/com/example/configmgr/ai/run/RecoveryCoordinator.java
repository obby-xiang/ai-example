package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.AiStateUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.Message;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * 恢复协调器：{@code resume} 只读重建消息、现场与待决卡；{@code execute} 处理 APPROVE/REJECT/CANCEL，
 * {@code executeContinuation} 处理前端结果/超时，{@code recoverRunning} 接管僵尸 RUNNING 轮，
 * {@code stop}/{@code expire} 收敛终态与卡。所有写入先取会话 claim，并按卡、原 turn、旧 run 与
 * （APPROVE）新 run 的完整事实收口。
 */
@Slf4j
public class RecoveryCoordinator {

    static final String CODE_SCENE_CHANGED = "SCENE_CHANGED";

    static final String CODE_CARD_REASK_REQUIRED = "CARD_REASK_REQUIRED";

    private final ConversationFactStore facts;

    private final RunStore runs;

    private final RecoveryViewMapper mapper;

    private final RecoveryViewMapper.ResultViewResolver resultViewResolver;

    private final ClaimCoordinator claims;

    private final SpToolCallingManager tools;

    private final ResilientChatService chat;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ConversationTerminalKernel terminalKernel;

    /**
     * 实际驱动使用的有界执行器（生产注入 {@code aiRunExecutor}；未注入时同步回退，供单测）。
     */
    private Executor driveExecutor;

    private volatile DriveCompletionListener driveCompletionListener;

    public void setDriveCompletionListener(DriveCompletionListener listener) {
        this.driveCompletionListener = listener;
    }

    /**
     * 异步完成后的订阅清理（可选）。
     */
    private RunRegistry runRegistry;

    private static final int DRIVE_MAX_ATTEMPTS = 2;

    private static final long DEFAULT_ZOMBIE_AGE_MS = 180_000L;

    /**
     * continuation 只允许两个来源；其它刷新/重连/历史路径不得调用。
     */
    public enum ContinuationCause {
        FRONTEND_RESULT,
        FRONTEND_TIMEOUT
    }

    /**
     * 异步驱动真实完成回调（在 cleanupDrive 且 claim 释放后调用）；由 ConfirmGate 注册。
     */
    public interface DriveCompletionListener {
        void onDriveCompleted(String conversationId, String runId, Long tenantId, Long userId,
                              ContinuationCause cause, String dispatchId, String outcome);
    }

    public RecoveryCoordinator(ConversationFactStore facts, RunStore runs, RecoveryViewMapper mapper,
                               RecoveryViewMapper.ResultViewResolver resultViewResolver) {
        this(facts, runs, mapper, resultViewResolver, null, null, null);
    }

    public RecoveryCoordinator(ConversationFactStore facts, RunStore runs, RecoveryViewMapper mapper,
                               RecoveryViewMapper.ResultViewResolver resultViewResolver,
                               ClaimCoordinator claims, SpToolCallingManager tools, ResilientChatService chat) {
        this.facts = facts;
        this.runs = runs;
        this.mapper = mapper;
        this.resultViewResolver = resultViewResolver == null
                ? RecoveryViewMapper.NO_RESULT_VIEW : resultViewResolver;
        this.claims = claims;
        this.tools = tools;
        this.chat = chat;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDriveExecutor(
            @org.springframework.beans.factory.annotation.Qualifier("aiRunExecutor") Executor driveExecutor) {
        this.driveExecutor = driveExecutor;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRunRegistry(RunRegistry runRegistry) {
        this.runRegistry = runRegistry;
    }

    /**
     * 只读恢复：先校验 run，再读 B1 事实；{@code cmd == null} 为纯展示，非 null 只校验版本与陈旧卡，不执行。
     */
    public RecoveryView resume(String conversationId, String runId, @Nullable ResumeCommand cmd) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(runId)) {
            return notFound(conversationId, runId);
        }
        RunSnapshot run;
        try {
            run = this.runs.get(runId);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            return unavailableAndWarn(conversationId, runId, "run", ex);
        }
        if (run == null || !Objects.equals(conversationId, run.getSessionId()) || !isOwnedByCurrentIdentity(run)) {
            return notFound(conversationId, runId);
        }
        ConversationSnapshot factsSnapshot;
        try {
            factsSnapshot = this.facts.load(conversationId);
        } catch (FactAccessException ex) {
            if (ex.reason() == FactAccessException.Reason.NOT_FOUND) {
                return isTerminal(run) ? unavailable(conversationId, runId)
                        : readyWithoutFacts(conversationId, runId, run);
            }
            return accessFailure(conversationId, runId, ex);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            return unavailableAndWarn(conversationId, runId, "load", ex);
        }
        if (!factsSnapshot.exists() || factsSnapshot.turns().isEmpty()) {
            return isTerminal(run) ? unavailable(conversationId, runId)
                    : readyWithoutFacts(conversationId, runId, run);
        }
        List<PendingCardFact> cardFacts;
        try {
            cardFacts = this.facts.listPendingFacts(conversationId);
        } catch (FactAccessException ex) {
            return accessFailure(conversationId, runId, ex);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            return unavailableAndWarn(conversationId, runId, "listPendingFacts", ex);
        }
        return render(conversationId, runId, cmd, factsSnapshot, run, cardFacts);
    }

    private RecoveryView readyWithoutFacts(String conversationId, String runId, RunSnapshot run) {
        return new RecoveryView(RecoveryOutcome.READY, null, conversationId, runId, 0L,
                List.of(), sceneOf(run, null), List.of());
    }

    /**
     * 执行一张卡的显式决策（B3d-f 核心）：先做卡/版本/run 归属校验并取会话 claim，
     * 再在组合写门（run lease + claim）下结算；无论成功失败 finally 释放 claim。
     */
    public RecoveryExecutionResult execute(String conversationId, String runId, ResumeCommand cmd) {
        ExecutePreflight preflight = preflightExecute(conversationId, runId, cmd);
        if (preflight.failure() != null) {
            return preflight.failure();
        }
        RunSnapshot run = preflight.run();
        PendingCardFact card = preflight.card();
        ContinuationLeaseAcquisition leaseAcquisition = acquireContinuationLease(conversationId, runId);
        if (leaseAcquisition.failure() != null) {
            return leaseAcquisition.failure();
        }
        RunningLeaseState leaseState = leaseAcquisition.state();
        if (leaseState != null && leaseState.lease != null) {
            run.setRunEpoch(leaseState.lease.epoch());
        }
        ClaimToken claim = null;
        boolean asyncOwned = false;
        try {
            Optional<ClaimToken> acquired;
            try {
                acquired = acquireClaim(conversationId, runId);
            } catch (AiStateUnavailableException ex) {
                log.warn("recovery claim unavailable conversationId={} runId={}", conversationId, runId, ex);
                return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
            }
            if (acquired.isEmpty()) {
                return RecoveryExecutionResult.of("CLAIM_HELD", null, conversationId, runId);
            }
            claim = acquired.get();
            this.runs.registerExecutionContext(
                    new RunExecutionContext(conversationId, runId, run.getTurnId(), claim));
            try {
                startDriveRenewal(leaseState, run);
            } catch (RuntimeException ex) {
                log.warn("recovery execute drive renewal registration failed conversationId={} runId={}",
                        conversationId, runId, ex);
                return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
            }
            ClaimedResult claimed = executeWithClaim(conversationId, runId, run, card, cmd, claim);
            asyncOwned = claimed.asyncOwned();
            return claimed.result();
        } finally {
            if (claim != null) {
                clearExecutionContext(runId, claim);
            }
            cleanupLeaseState(leaseState);
            if (claim != null && !asyncOwned) {
                releaseClaim(conversationId, claim);
            }
        }
    }

    private ExecutePreflight preflightExecute(String conversationId, String runId, ResumeCommand cmd) {
        if (!hasRequiredCollaborators()) {
            return new ExecutePreflight(null, null,
                    RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId));
        }
        if (StringUtils.isAnyBlank(conversationId, runId) || cmd == null) {
            return new ExecutePreflight(null, null,
                    RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId));
        }
        RunLoad loaded = loadOwnedRun(conversationId, runId);
        if (loaded.failure() != null) {
            return new ExecutePreflight(null, null, loaded.failure());
        }
        RunSnapshot run = loaded.run();
        if (run == null) {
            return new ExecutePreflight(null, null,
                    RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId));
        }
        CardLookup lookup = lookupCard(conversationId, runId, cmd);
        if (lookup.failure() != null) {
            return new ExecutePreflight(run, null, lookup.failure());
        }
        PendingCardFact card = lookup.card();
        if (card == null || !Objects.equals(runId, card.runId())) {
            return new ExecutePreflight(run, null,
                    RecoveryExecutionResult.of("STALE_CARD", CODE_CARD_REASK_REQUIRED, conversationId, runId));
        }
        if (card.status() != PendingStatus.PENDING && cmd.decision() == ResumeDecision.CANCEL) {
            return new ExecutePreflight(run, card, alreadySettled(conversationId, runId, cmd, card));
        }
        if (card.version() != cmd.expectedVersion()) {
            return new ExecutePreflight(run, card,
                    RecoveryExecutionResult.of("VERSION_MISMATCH", CODE_SCENE_CHANGED, conversationId, runId));
        }
        return new ExecutePreflight(run, card, null);
    }

    private record ExecutePreflight(RunSnapshot run, PendingCardFact card, RecoveryExecutionResult failure) {
    }

    private record ClaimedResult(RecoveryExecutionResult result, boolean asyncOwned) {
    }

    private CardLookup lookupCard(String conversationId, String runId, ResumeCommand cmd) {
        try {
            PendingCardFact card = this.facts.listPendingFacts(conversationId).stream()
                    .filter(item -> Objects.equals(cmd.cardId(), item.cardId()))
                    .findFirst().orElse(null);
            return new CardLookup(card, null);
        } catch (FactAccessException ex) {
            return new CardLookup(null, accessExecutionFailure(conversationId, runId, ex));
        } catch (DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery execute card list failed conversationId={} runId={}", conversationId, runId, ex);
            return new CardLookup(null, RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId));
        }
    }

    private ClaimedResult executeWithClaim(String conversationId, String runId, RunSnapshot run,
                                           PendingCardFact card, ResumeCommand cmd, ClaimToken claim) {
        try {
            if (!this.runs.isWritePermitted(runId, claim, "recovery execute")) {
                return new ClaimedResult(
                        RecoveryExecutionResult.of("UNAVAILABLE", "WRITE_GATE_REJECTED", conversationId, runId),
                        false);
            }
            return switch (cmd.decision()) {
                case APPROVE -> approve(conversationId, runId, run, card, cmd, claim);
                case REJECT -> new ClaimedResult(reject(conversationId, runId, run, card, cmd, claim), false);
                case CANCEL -> new ClaimedResult(cancel(conversationId, runId, run, card, claim), false);
            };
        } catch (FactAccessException ex) {
            return new ClaimedResult(accessExecutionFailure(conversationId, runId, ex), false);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery execute failed conversationId={} runId={}", conversationId, runId, ex);
            return new ClaimedResult(RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId), false);
        }
    }

    private record CardLookup(PendingCardFact card, RecoveryExecutionResult failure) {
    }

    /**
     * 严格读取待决条目：读失败（Redis/状态不可用）→ UNAVAILABLE；只有返回 null 才是"确定缺失"，
     * 由调用方映射 NOT_FOUND。APPROVE/REJECT 共用同一口径。
     */
    private PendingRead loadPending(String conversationId, String runId, String toolCallId, String action) {
        try {
            return new PendingRead(this.runs.pending(runId, toolCallId), null);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery {} pending read failed conversationId={} runId={}", action, conversationId, runId, ex);
            return new PendingRead(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId));
        }
    }

    private record PendingRead(@Nullable PendingToolCall pending, @Nullable RecoveryExecutionResult failure) {
    }

    /**
     * 决策前统一校验：APPROVE 仅接受 PENDING/APPROVED，REJECT 仅接受 PENDING/REJECTED。
     * 必须在任何 completeness 早退与落定写之前调用，冲突时不产生任何读写。
     */
    private RecoveryExecutionResult pendingDecisionConflict(String conversationId, String runId,
                                                            PendingToolCall pending, String action,
                                                            String sameOutcome) {
        String status = pending.getStatus();
        if (Objects.equals(PendingToolCall.PENDING, status) || Objects.equals(sameOutcome, status)) {
            return null;
        }
        log.warn("recovery {} rejected: pending status conflicts runId={} status={}", action, runId, status);
        return RecoveryExecutionResult.of("CONFLICT", "DECISION_CONFLICT", conversationId, runId);
    }

    /**
     * 输入校验未能确认（SpTool 把异常收敛成 {@code blocked/PRECHECK_UNAVAILABLE}）时，批准不得推进：
     * 卡保持 PENDING、旧 run 保持原状、不创建也不驱动新 run，结果按不可用返回。
     */
    private static boolean isInputVerificationUnavailable(PendingToolCall pending) {
        return Objects.equals(ToolOutcome.CODE_PRECHECK_UNAVAILABLE, pending.effectiveCode());
    }

    /**
     * 非 HTTP continuation：仅前端结果/超时两个来源；同步只做持久化受理与有界派发并返回
     * {@code DISPATCHED}；真实 {@code CONTINUED/PARKED/CONSUME_UNAVAILABLE/UNAVAILABLE} 由异步 drive
     * 完成后经 {@link DriveCompletionListener} 回调（携带完整身份与本次 dispatchId）；claim 由本方法自己的
     * finally（未转异步）或异步 {@code cleanupDrive} 释放。repair 资格仅由 pending 持久事实
     * （started == driven 且未 consumed）派生，同一 dispatch 补写 consumed 是唯一恢复动作。
     */
    public RecoveryExecutionResult executeContinuation(String conversationId, String runId,
                                                       ContinuationCause cause, String dispatchId) {
        RunLoad loaded = continuationPreflight(conversationId, runId, cause, dispatchId);
        if (loaded.failure() != null) {
            return loaded.failure();
        }
        RunSnapshot run = loaded.run();
        ContinuationLeaseAcquisition leaseAcquisition = acquireContinuationLease(conversationId, runId);
        if (leaseAcquisition.failure() != null) {
            return leaseAcquisition.failure();
        }
        return dispatchContinuationWithLease(conversationId, runId, run, cause, dispatchId,
                leaseAcquisition.state());
    }

    private ContinuationLeaseAcquisition acquireContinuationLease(String conversationId, String runId) {
        LeaseService.AcquireResult acquired;
        try {
            acquired = this.runs.acquireRunLease(runId);
        } catch (RuntimeException ex) {
            log.warn("recovery continuation lease acquire failed conversationId={} runId={}", conversationId, runId,
                    ex);
            return new ContinuationLeaseAcquisition(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId));
        }
        LeaseService facility = this.runs.leaseService();
        if (acquired == null) {
            if (facility == null) {
                return new ContinuationLeaseAcquisition(null, null);
            }
            log.warn("recovery continuation lease result unavailable conversationId={} runId={}", conversationId,
                    runId);
            return new ContinuationLeaseAcquisition(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", "LEASE_UNAVAILABLE", conversationId, runId));
        }
        if (acquired.outcome() == LeaseService.AcquireOutcome.HELD_ELSEWHERE) {
            log.warn("recovery continuation lease held elsewhere conversationId={} runId={}", conversationId, runId);
            return new ContinuationLeaseAcquisition(null,
                    RecoveryExecutionResult.of("CLAIM_HELD", null, conversationId, runId));
        }
        if (acquired.outcome() != LeaseService.AcquireOutcome.ACQUIRED || acquired.lease() == null) {
            log.warn("recovery continuation lease unavailable conversationId={} runId={} outcome={}", conversationId,
                    runId, acquired.outcome());
            return new ContinuationLeaseAcquisition(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", "LEASE_UNAVAILABLE", conversationId, runId));
        }
        RunningLeaseState leaseState = new RunningLeaseState(runId, facility, acquired.lease(), acquired.created(),
                new AtomicBoolean(true));
        return new ContinuationLeaseAcquisition(leaseState, null);
    }

    private RecoveryExecutionResult dispatchContinuationWithLease(String conversationId, String runId,
                                                                  RunSnapshot run, ContinuationCause cause,
                                                                  String dispatchId,
                                                                  @Nullable RunningLeaseState leaseState) {
        RunExecutionContext context = null;
        ClaimToken claim = null;
        boolean asyncOwned = false;
        try {
            Optional<ClaimToken> acquired;
            try {
                acquired = acquireClaim(conversationId, runId);
            } catch (AiStateUnavailableException ex) {
                log.warn("recovery claim unavailable conversationId={} runId={} cause={}", conversationId, runId,
                        cause, ex);
                return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
            }
            if (acquired.isEmpty()) {
                return RecoveryExecutionResult.of("CLAIM_HELD", null, conversationId, runId);
            }
            claim = acquired.get();
            if (!this.runs.isWritePermitted(runId, claim, "recovery continuation")) {
                return RecoveryExecutionResult.of("UNAVAILABLE", "WRITE_GATE_REJECTED", conversationId, runId);
            }
            context = new RunExecutionContext(conversationId, runId, run.getTurnId(), claim);
            this.runs.registerExecutionContext(context);
            startDriveRenewal(leaseState, run);
            boolean dispatched = dispatchContinuationDriveAsync(context, conversationId, run, cause, dispatchId,
                    leaseState);
            if (!dispatched) {
                return RecoveryExecutionResult.of("UNAVAILABLE", "DRIVE_EXECUTOR_UNAVAILABLE", conversationId, runId);
            }
            asyncOwned = true;
            return new RecoveryExecutionResult("DISPATCHED", null, conversationId, runId, null, null, null);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery continuation failed conversationId={} runId={} cause={}",
                    conversationId, runId, cause, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        } catch (RuntimeException ex) {
            log.warn("recovery continuation failed conversationId={} runId={} cause={}", conversationId, runId,
                    cause, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        } finally {
            if (!asyncOwned) {
                cleanupContinuationPermissions(conversationId, context, claim, leaseState);
            }
        }
    }

    private record ContinuationLeaseAcquisition(@Nullable RunningLeaseState state,
                                                @Nullable RecoveryExecutionResult failure) {
    }

    /**
     * RUNNING 僵尸轮窄接管：严格归属/状态校验 → 同实例驱动复核 → zombie-age 复核 → 仅一次
     * {@link RunStore#acquireRunLease} → 取得租约后复核 → 会话 claim/写门 → 续租绑定异步任务 →
     * 复用 {@code dispatchDriveAsync(requireSuspended=false)}；不接受外部 lease/fence/dispatchId，
     * 不处理 SUSPENDED。
     */
    public RecoveryExecutionResult recoverRunning(String conversationId, String runId) {
        if (this.chat == null) {
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        RunningCandidate initial = checkRunningCandidate(conversationId, runId);
        if (initial.failure() != null) {
            return initial.failure();
        }
        LeaseService.AcquireResult acquired;
        try {
            acquired = this.runs.acquireRunLease(runId);
        } catch (RuntimeException ex) {
            log.warn("recovery running lease acquire failed conversationId={} runId={}", conversationId, runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        RecoveryExecutionResult leaseFailure = runningLeaseFailure(acquired, conversationId, runId);
        if (leaseFailure != null) {
            return leaseFailure;
        }
        RunningLeaseState leaseState = new RunningLeaseState(runId, this.runs.leaseService(), acquired.lease(),
                acquired.created(), new AtomicBoolean(true));
        return dispatchRunningTakeover(conversationId, runId, leaseState);
    }

    private RecoveryExecutionResult dispatchRunningTakeover(String conversationId, String runId,
                                                            RunningLeaseState leaseState) {
        RunExecutionContext context = null;
        ClaimToken claim = null;
        boolean asyncOwned = false;
        try {
            RunningCandidate rechecked = checkRunningCandidate(conversationId, runId);
            if (rechecked.failure() != null) {
                return rechecked.failure();
            }
            Optional<ClaimToken> acquiredClaim = acquireRunningClaim(conversationId, runId);
            if (acquiredClaim.isEmpty()) {
                return RecoveryExecutionResult.of("UNAVAILABLE", "CLAIM_HELD", conversationId, runId);
            }
            claim = acquiredClaim.get();
            RunSnapshot run = rechecked.run();
            if (!this.runs.isWritePermitted(runId, claim, "recovery running")) {
                return RecoveryExecutionResult.of("UNAVAILABLE", "WRITE_GATE_REJECTED", conversationId, runId);
            }
            context = new RunExecutionContext(conversationId, runId, run.getTurnId(), claim);
            this.runs.registerExecutionContext(context);
            startDriveRenewal(leaseState, run);
            if (!dispatchDriveAsync(context, conversationId, run, false, leaseState)) {
                return RecoveryExecutionResult.of("UNAVAILABLE", "DRIVE_EXECUTOR_UNAVAILABLE", conversationId, runId);
            }
            asyncOwned = true;
            return new RecoveryExecutionResult("DISPATCHED", null, conversationId, runId, null, null, null);
        } catch (RuntimeException ex) {
            log.warn("recovery running takeover failed conversationId={} runId={}", conversationId, runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        } finally {
            if (!asyncOwned) {
                cleanupRunningTakeover(conversationId, context, claim, leaseState);
            }
        }
    }

    private RunningCandidate checkRunningCandidate(String conversationId, String runId) {
        RunLoad loaded = loadOwnedRun(conversationId, runId);
        if (loaded.failure() != null) {
            return new RunningCandidate(null, loaded.failure());
        }
        RunSnapshot run = loaded.run();
        if (run == null) {
            return new RunningCandidate(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId));
        }
        if (RunSnapshot.isTerminal(run.getStatus())) {
            return new RunningCandidate(null, RecoveryExecutionResult.of("ALREADY_TERMINAL", run.getStatus(),
                    conversationId, runId));
        }
        if (!Objects.equals(RunSnapshot.RUNNING, run.getStatus())) {
            return new RunningCandidate(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", "NOT_RUNNING", conversationId, runId));
        }
        RecoveryExecutionResult driver = runningDriverActive(conversationId, runId);
        if (driver != null) {
            return new RunningCandidate(null, driver);
        }
        return runningStaleness(conversationId, runId, run);
    }

    @Nullable
    private RecoveryExecutionResult runningDriverActive(String conversationId, String runId) {
        try {
            if (this.chat.isDriving(runId)) {
                return RecoveryExecutionResult.of("DRIVER_ACTIVE", null, conversationId, runId);
            }
            return null;
        } catch (RuntimeException ex) {
            log.warn("recovery running driver check failed conversationId={} runId={}", conversationId, runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
    }

    private RunningCandidate runningStaleness(String conversationId, String runId, RunSnapshot run) {
        long activity;
        try {
            activity = Math.max(this.runs.lastActivityAtMs(runId), run.getUpdatedAtMs());
        } catch (RuntimeException ex) {
            log.warn("recovery running activity read failed conversationId={} runId={}", conversationId, runId, ex);
            return new RunningCandidate(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId));
        }
        long zombieAgeMs = this.runs.resumeZombieAgeMs();
        if (zombieAgeMs <= 0L) {
            zombieAgeMs = DEFAULT_ZOMBIE_AGE_MS;
        }
        if (System.currentTimeMillis() < activity + zombieAgeMs) {
            return new RunningCandidate(null,
                    RecoveryExecutionResult.of("NOT_STALE", null, conversationId, runId));
        }
        return new RunningCandidate(run, null);
    }

    @Nullable
    private static RecoveryExecutionResult runningLeaseFailure(LeaseService.AcquireResult acquired,
                                                               String conversationId, String runId) {
        if (acquired == null || acquired.outcome() == null
                || acquired.outcome() == LeaseService.AcquireOutcome.UNAVAILABLE) {
            return RecoveryExecutionResult.of("UNAVAILABLE", "LEASE_UNAVAILABLE", conversationId, runId);
        }
        if (acquired.outcome() == LeaseService.AcquireOutcome.HELD_ELSEWHERE) {
            return RecoveryExecutionResult.of("LEASE_HELD", null, conversationId, runId);
        }
        if (acquired.lease() == null) {
            return RecoveryExecutionResult.of("UNAVAILABLE", "LEASE_MISSING", conversationId, runId);
        }
        return null;
    }

    private Optional<ClaimToken> acquireRunningClaim(String conversationId, String runId) {
        if (this.claims == null) {
            return Optional.empty();
        }
        try {
            return acquireClaim(conversationId, runId);
        } catch (AiStateUnavailableException ex) {
            log.warn("recovery running claim unavailable conversationId={} runId={}", conversationId, runId, ex);
            return Optional.empty();
        }
    }

    private void startDriveRenewal(@Nullable RunningLeaseState leaseState, RunSnapshot run) {
        if (leaseState == null || leaseState.leases == null || leaseState.lease == null || !leaseState.created) {
            return;
        }
        TenantUser identity = new TenantUser(run.getTenantId(), run.getUserId());
        leaseState.leases.markDriving(leaseState.lease, leaseState.alive::get, identity);
    }

    private void cleanupRunningTakeover(String conversationId, @Nullable RunExecutionContext context,
                                        @Nullable ClaimToken claim, RunningLeaseState leaseState) {
        leaseState.stopAliveAndRenewal();
        if (context != null) {
            cleanupDrive(conversationId, context);
        } else if (claim != null) {
            releaseClaim(conversationId, claim);
        }
        leaseState.releaseCreated();
    }

    private void cleanupLeaseState(@Nullable RunningLeaseState leaseState) {
        if (leaseState == null) {
            return;
        }
        leaseState.stopAliveAndRenewal();
        leaseState.releaseCreated();
    }

    private final class RunningLeaseState {

        private final String runId;

        private final LeaseService leases;

        private final LeaseService.Lease lease;

        private final boolean created;

        private final AtomicBoolean alive;

        private RunningLeaseState(String runId, @Nullable LeaseService leases,
                                  @Nullable LeaseService.Lease lease, boolean created, AtomicBoolean alive) {
            this.runId = runId;
            this.leases = leases;
            this.lease = lease;
            this.created = created;
            this.alive = alive;
        }

        private void stopAliveAndRenewal() {
            this.alive.set(false);
            if (this.lease == null || this.leases == null || !this.created) {
                return;
            }
            try {
                this.leases.stopDriving(this.lease);
            } catch (RuntimeException ex) {
                log.warn("recovery running stop renewal failed runId={} epoch={}", this.runId,
                        this.lease.epoch(), ex);
            }
        }

        private void releaseCreated() {
            if (this.lease == null || !this.created) {
                return;
            }
            try {
                if (this.leases != null) {
                    if (!this.leases.release(this.lease)) {
                        log.debug("recovery running lease already released runId={} epoch={}", this.runId,
                                this.lease.epoch());
                    }
                    return;
                }
                runs.releaseRunLease(this.runId);
            } catch (RuntimeException ex) {
                log.warn("recovery running lease release failed runId={} epoch={}", this.runId,
                        this.lease.epoch(), ex);
            }
        }
    }

    private record RunningCandidate(@Nullable RunSnapshot run, @Nullable RecoveryExecutionResult failure) {
    }

    /**
     * continuation 的只读前置：协作者、入参、归属读取与终态判定；返回的 failure 直接作为结果出口。
     */
    private RunLoad continuationPreflight(String conversationId, String runId, ContinuationCause cause,
                                          String dispatchId) {
        if (!hasRequiredCollaborators()) {
            return new RunLoad(null, RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId));
        }
        if (StringUtils.isAnyBlank(conversationId, runId, dispatchId) || cause == null) {
            return new RunLoad(null, RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId));
        }
        RunLoad loaded = loadOwnedRun(conversationId, runId);
        if (loaded.failure() != null) {
            return loaded;
        }
        RunSnapshot run = loaded.run();
        if (run == null) {
            return new RunLoad(null, RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId));
        }
        if (RunSnapshot.isTerminal(run.getStatus())) {
            return new RunLoad(null,
                    RecoveryExecutionResult.of("ALREADY_TERMINAL", run.getStatus(), conversationId, runId));
        }
        if (!Objects.equals(RunSnapshot.SUSPENDED, run.getStatus())) {
            return new RunLoad(null,
                    RecoveryExecutionResult.of("NOT_SUSPENDED", run.getStatus(), conversationId, runId));
        }
        return loaded;
    }

    private ClaimedResult approve(String conversationId, String runId, RunSnapshot run,
                                  PendingCardFact card, ResumeCommand cmd, ClaimToken claim) {
        PendingRead read = loadPending(conversationId, runId, card.toolCallId(), "approve");
        if (read.failure() != null) {
            return new ClaimedResult(read.failure(), false);
        }
        PendingToolCall pending = read.pending();
        if (pending == null) {
            return new ClaimedResult(RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId), false);
        }
        RecoveryExecutionResult conflict = pendingDecisionConflict(conversationId, runId, pending, "approve",
                PendingToolCall.APPROVED);
        if (conflict != null) {
            return new ClaimedResult(conflict, false);
        }
        String newRunId = newRunIdFor(conversationId, runId, card.cardId());
        boolean oldSettled = isOldSettlementComplete(conversationId, runId, run, card);
        if (oldSettled && isApproveComplete(conversationId, runId, run, card)) {
            return new ClaimedResult(alreadySettled(conversationId, runId, null, card), false);
        }
        if (!oldSettled) {
            RecoveryExecutionResult failure = settleApprove(conversationId, runId, run, pending, cmd, card, claim);
            if (failure != null) {
                return new ClaimedResult(failure, false);
            }
        }
        return dispatchApprovedNewRun(conversationId, runId, run, card, newRunId, claim);
    }

    /**
     * 批准的一次性结算：决策 guard → 工具解析（输入校验）→ 旧 turn/卡/旧 run 落定。
     * 返回非 null 即失败出口，调用方不得再创建或驱动新 run。
     */
    private RecoveryExecutionResult settleApprove(String conversationId, String runId, RunSnapshot run,
                                                  PendingToolCall pending, ResumeCommand cmd,
                                                  PendingCardFact card, ClaimToken claim) {
        RecoveryExecutionResult failure = applyApproveDecision(conversationId, runId, pending, claim);
        if (failure != null) {
            return failure;
        }
        String result;
        try {
            result = this.tools.resolvePending(runId, this.tools.recoveryPrompt(runId, run.getRequestText()), pending,
                    cmd.input());
        } catch (RunParkedException | StreamViolationException ex) {
            // 挂起/流违规是控制信号，不是输入校验失败：原样上抛，不得折叠成 UNAVAILABLE。
            throw ex;
        } catch (RuntimeException ex) {
            log.warn("recovery approve tool resolution failed conversationId={} runId={}",
                    conversationId, runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        if (isInputVerificationUnavailable(pending)) {
            log.warn("recovery approve input verification unavailable conversationId={} runId={} code={}",
                    conversationId, runId, pending.effectiveCode());
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        return persistApprove(conversationId, runId, run, pending, result, card, claim);
    }

    /**
     * 批准后的同 turn 新 run：先注册上下文再创建；事实不完整或派发失败一律清理上下文并 UNAVAILABLE。
     */
    private ClaimedResult dispatchApprovedNewRun(String conversationId, String runId, RunSnapshot run,
                                                 PendingCardFact card, String newRunId, ClaimToken claim) {
        RunExecutionContext newContext = new RunExecutionContext(conversationId, newRunId,
                run.getTurnId(), claim);
        RunningLeaseState newLeaseState = null;
        try {
            this.runs.registerExecutionContext(newContext);
            RunSnapshot newRun = createOrLoadSameTurnRun(run, newRunId);
            if (!newRunFactsComplete(conversationId, newRunId, run.getTurnId(), newRun)) {
                log.warn("recovery approved new run facts incomplete conversationId={} runId={} newRunId={}",
                        conversationId, runId, newRunId);
                clearExecutionContext(newRunId, claim);
                return new ClaimedResult(
                        RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId), false);
            }
            ContinuationLeaseAcquisition leaseAcquisition = acquireContinuationLease(conversationId, newRunId);
            if (leaseAcquisition.failure() != null) {
                clearExecutionContext(newRunId, claim);
                RecoveryExecutionResult failure = leaseAcquisition.failure();
                return new ClaimedResult(new RecoveryExecutionResult(failure.outcome(), failure.code(),
                        failure.conversationId(), runId, newRunId, failure.cardId(), failure.cardStatus()), false);
            }
            newLeaseState = leaseAcquisition.state();
            persistNewRunEpoch(conversationId, newRunId, newRun, claim, newLeaseState);
            startDriveRenewal(newLeaseState, newRun);
            boolean dispatched = dispatchDriveAsync(newContext, conversationId, newRun, false, newLeaseState);
            if (!dispatched) {
                clearExecutionContext(newRunId, claim);
                cleanupLeaseState(newLeaseState);
                return new ClaimedResult(
                        RecoveryExecutionResult.of("UNAVAILABLE", "DRIVE_EXECUTOR_UNAVAILABLE", conversationId, runId),
                        false);
            }
            return new ClaimedResult(new RecoveryExecutionResult("APPROVED", null, conversationId, runId, newRunId,
                    card.cardId(), PendingStatus.APPROVED), true);
        } catch (RuntimeException ex) {
            // 新上下文注册后任一步失败都要清掉它；旧上下文与 claim 由 execute 的 finally 收口（只释放一次）。
            log.warn("recovery approved new run dispatch failed conversationId={} runId={} newRunId={}",
                    conversationId, runId, newRunId, ex);
            clearExecutionContext(newRunId, claim);
            cleanupLeaseState(newLeaseState);
            return new ClaimedResult(
                    RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId), false);
        }
    }

    /**
     * 新 run 必须在取得租约后把持久化快照的 {@code runEpoch} 对齐到租约 epoch：
     * 终态提交的 {@code beginFinalizing} 与 {@code finishSuccess} 重读快照都依赖这个持久值。
     */
    private void persistNewRunEpoch(String conversationId, String newRunId, RunSnapshot newRun,
                                    ClaimToken claim, @Nullable RunningLeaseState newLeaseState) {
        if (newLeaseState == null || newLeaseState.lease == null) {
            return;
        }
        if (!this.runs.save(newRun, claim)) {
            throw new AiStateUnavailableException("recovery approved new run snapshot rejected by write gate "
                    + "conversationId=" + conversationId + " runId=" + newRunId);
        }
        long expectedEpoch = newLeaseState.lease.epoch();
        RunSnapshot persisted = this.runs.get(newRunId);
        if (persisted == null || persisted.getRunEpoch() != expectedEpoch) {
            throw new AiStateUnavailableException("recovery approved new run runEpoch not persisted "
                    + "conversationId=" + conversationId + " runId=" + newRunId + " expectedEpoch=" + expectedEpoch
                    + " persistedEpoch=" + (persisted == null ? -1L : persisted.getRunEpoch()));
        }
    }

    private boolean isOldSettlementComplete(String conversationId, String runId, RunSnapshot run,
                                            PendingCardFact card) {
        try {
            RunSnapshot old = this.runs.get(runId);
            return card.status() == PendingStatus.APPROVED && old != null
                    && Objects.equals(RunSnapshot.DONE, old.getStatus())
                    && hasTargetToolResult(conversationId, run.getTurnId(), card.toolCallId());
        } catch (RuntimeException ex) {
            log.warn("recovery old settlement completeness check failed conversationId={} runId={}",
                    conversationId, runId, ex);
            return false;
        }
    }

    /**
     * 触发线程只做持久化结算与有界派发；实际 drive 交到注入的有界执行器，claim/上下文/订阅
     * 清理在异步完成时做。未注入执行器或执行器饱和时返回 false（fail-closed）。
     */
    private boolean dispatchDriveAsync(RunExecutionContext context, String conversationId, RunSnapshot run) {
        return dispatchDriveAsync(context, conversationId, run, false);
    }

    private boolean dispatchDriveAsync(RunExecutionContext context, String conversationId, RunSnapshot run,
                                       boolean requireSuspended) {
        return dispatchDriveAsync(context, conversationId, run, requireSuspended, null);
    }

    private boolean dispatchDriveAsync(RunExecutionContext context, String conversationId, RunSnapshot run,
                                       boolean requireSuspended,
                                       @Nullable RunningLeaseState runningLeaseState) {
        Executor executor = this.driveExecutor;
        if (executor == null) {
            log.warn("recovery drive executor unavailable conversationId={} runId={}", conversationId,
                    context.runId());
            return false;
        }
        Runnable task = () -> {
            if (runningLeaseState == null) {
                try {
                    driveWithRetry(conversationId, context, run, requireSuspended);
                } finally {
                    cleanupDrive(conversationId, context);
                }
                return;
            }
            try (RunIdentityScope.Scope ignored = RunIdentityScope.open(run.getTenantId(), run.getUserId())) {
                try {
                    driveWithRetry(conversationId, context, run, requireSuspended, true);
                } finally {
                    cleanupRunningTakeover(conversationId, context, context.claimToken(), runningLeaseState);
                }
            }
        };
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException ex) {
            log.warn("recovery drive executor saturated conversationId={} runId={}", conversationId,
                    context.runId(), ex);
            if (runningLeaseState == null) {
                clearExecutionContext(context.runId(), context.claimToken());
            }
            return false;
        }
    }

    private boolean dispatchContinuationDriveAsync(RunExecutionContext context, String conversationId,
                                                   RunSnapshot run, ContinuationCause cause, String dispatchId,
                                                   @Nullable RunningLeaseState leaseState) {
        Executor executor = this.driveExecutor;
        if (executor == null) {
            log.warn("recovery drive executor unavailable conversationId={} runId={}", conversationId,
                    context.runId());
            return false;
        }
        Runnable task = () -> {
            String outcome;
            try {
                outcome = claimAndDriveContinuation(context, conversationId, run, dispatchId);
            } catch (RuntimeException ex) {
                log.warn("recovery continuation drive crashed conversationId={} runId={}", conversationId,
                        context.runId(), ex);
                outcome = "UNAVAILABLE";
            } finally {
                cleanupContinuationPermissions(conversationId, context, context.claimToken(), leaseState);
            }
            notifyDriveCompleted(conversationId, context, run, cause, dispatchId, outcome);
        };
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException ex) {
            log.warn("recovery drive executor saturated conversationId={} runId={}", conversationId,
                    context.runId(), ex);
            return false;
        }
    }

    /**
     * 首次实际续跑前认领所有待消费的前端结局/TIMEOUT；只记录本 dispatch 实际赢得的条目、
     * 可补写条目、UNKNOWN 异常态、外来 fresh 活跃认领与已消费条目。只有外来活跃认领
     * （或全部已消费）且本 dispatch 零新消费权时不驱动；旧 consumed 与新未消费并存时仍续跑新条目。
     * drive 成功后先按 dispatchId 整批写 driven，再写 consumed；失败（UNAVAILABLE/NOT_SUSPENDED）
     * 只释放本 dispatch 的活跃认领。
     */
    private String claimAndDriveContinuation(RunExecutionContext context, String conversationId,
                                             RunSnapshot run, String dispatchId) {
        ContinuationClaimScan scan = claimContinuationEntries(context.runId(), dispatchId, context.claimToken());
        if (scan.failure() != null) {
            releaseContinuationEntries(context.runId(), dispatchId);
            return scan.failure();
        }
        String gate = preDriveRepairOrSkip(context.runId(), dispatchId, scan);
        if (gate != null) {
            return gate;
        }
        if (scan.won() > 0 && !startDriveGate(context, dispatchId, scan.wonToolCallIds())) {
            return "UNAVAILABLE";
        }
        return driveAndConsume(context, conversationId, run, dispatchId, scan.wonToolCallIds());
    }

    /**
     * 驱动前判定：UNKNOWN（started 无 driven/driven 异主/无 started 有 driven）保持不可消费、
     * 不可补写、不可驱动；repairable（started == driven 且未 consumed）只按原 dispatch 补写 consumed。
     * 补写失败同样返回 CONSUME_UNAVAILABLE 以保留下一次补写资格；再处理零新权出口。
     */
    private String preDriveRepairOrSkip(String runId, String dispatchId, ContinuationClaimScan scan) {
        if (!scan.unknownToolCallIds().isEmpty()) {
            log.warn("recovery continuation unknown state runId={} dispatchId={} toolCallIds={} "
                            + "(keeping entries non-claimable without consume or redrive)", runId, dispatchId,
                    scan.unknownToolCallIds());
            return "UNAVAILABLE";
        }
        boolean repaired = false;
        if (!scan.repairableToolCallIds().isEmpty()) {
            if (!consumeContinuationEntries(runId, scan.repairableToolCallIds(), dispatchId)) {
                log.warn("recovery continuation repair incomplete runId={} dispatchId={} (reporting "
                        + "CONSUME_UNAVAILABLE; started gate keeps entries non-claimable)", runId, dispatchId);
                return "CONSUME_UNAVAILABLE";
            }
            repaired = true;
        }
        if (scan.won() > 0) {
            return null;
        }
        if (repaired) {
            log.info("recovery continuation repaired previously started entries runId={} dispatchId={}",
                    runId, dispatchId);
            return "REPAIRED";
        }
        if (scan.foreignActive() > 0 || scan.consumed() > 0) {
            log.warn("recovery continuation claim skipped: no new consumption right runId={} dispatchId={} "
                            + "foreignActive={} consumed={}", runId, dispatchId, scan.foreignActive(),
                    scan.consumed());
            return "ALREADY_CLAIMED";
        }
        return null;
    }

    private boolean startDriveGate(RunExecutionContext context, String dispatchId, List<String> wonToolCallIds) {
        RunStore.ContinuationStart start = this.runs.startContinuation(context.runId(), wonToolCallIds,
                dispatchId, System.currentTimeMillis(), context.claimToken());
        if (start.isStarted()) {
            return true;
        }
        log.warn("recovery continuation start gate refused runId={} dispatchId={} outcome={}",
                context.runId(), dispatchId, start.outcome());
        releaseContinuationEntries(context.runId(), dispatchId);
        return false;
    }

    private String driveAndConsume(RunExecutionContext context, String conversationId, RunSnapshot run,
                                   String dispatchId, List<String> wonToolCallIds) {
        String outcome;
        try {
            outcome = driveWithRetry(conversationId, context, run, true);
        } catch (RuntimeException ex) {
            log.warn("recovery continuation drive failed conversationId={} runId={}", conversationId,
                    context.runId(), ex);
            outcome = "UNAVAILABLE";
        }
        if (isConsumedContinuationOutcome(outcome)) {
            if (!isContinuationDrivenMarked(context, dispatchId, wonToolCallIds)) {
                log.warn("recovery continuation driven incomplete runId={} dispatchId={} (reporting "
                                + "CONSUME_UNAVAILABLE; started gate keeps entries non-claimable)", context.runId(),
                        dispatchId);
                return "CONSUME_UNAVAILABLE";
            }
            if (!consumeContinuationEntries(context.runId(), wonToolCallIds, dispatchId)) {
                log.warn("recovery continuation consume incomplete runId={} dispatchId={} (reporting "
                                + "CONSUME_UNAVAILABLE; started gate keeps entries non-claimable)", context.runId(),
                        dispatchId);
                return "CONSUME_UNAVAILABLE";
            }
        } else if (isUnconsumedContinuationOutcome(outcome)) {
            releaseContinuationEntries(context.runId(), dispatchId);
        }
        return outcome;
    }

    private boolean isContinuationDrivenMarked(RunExecutionContext context, String dispatchId,
                                               List<String> wonToolCallIds) {
        if (CollectionUtils.isEmpty(wonToolCallIds)) {
            return true;
        }
        try {
            RunStore.ContinuationDriven driven = this.runs.markContinuationDriven(context.runId(), wonToolCallIds,
                    dispatchId, System.currentTimeMillis(), context.claimToken());
            if (driven != null && driven.isDriven()) {
                return true;
            }
            log.warn("recovery continuation driven refused runId={} dispatchId={} outcome={} detail={}",
                    context.runId(), dispatchId, driven == null ? null : driven.outcome(),
                    driven == null ? null : driven.detail());
            return false;
        } catch (RuntimeException ex) {
            log.warn("recovery continuation driven failed runId={} dispatchId={}", context.runId(), dispatchId, ex);
            return false;
        }
    }

    private record ContinuationClaimScan(int won, int foreignActive, int consumed, List<String> wonToolCallIds,
                                         List<String> repairableToolCallIds, List<String> unknownToolCallIds,
                                         String failure) {
    }

    /**
     * 对 FRONTEND_RESULT/FRONTEND_CANCELLED/TIMEOUT 条目分类：已消费、本 dispatch 可补写
     * （started == driven）、UNKNOWN 异常态、外来 started/活跃认领、可认领；可认领的逐一原子认领，
     * 任一脚本失败即失败出口（调用方释放本 dispatch 已取得的认领）。
     */
    private ContinuationClaimScan claimContinuationEntries(String runId, String dispatchId, ClaimToken claim) {
        List<PendingToolCall> entries;
        try {
            entries = this.runs.pendings(runId);
        } catch (RuntimeException ex) {
            log.warn("recovery continuation pending read failed runId={}", runId, ex);
            return new ContinuationClaimScan(0, 0, 0, List.of(), List.of(), List.of(), "UNAVAILABLE");
        }
        long now = System.currentTimeMillis();
        ScanAccumulator acc = new ScanAccumulator();
        for (PendingToolCall pending : entries) {
            if (!isDecisionFrontendStatus(pending.getStatus())) {
                continue;
            }
            String failure = classifyOrClaimEntry(runId, dispatchId, now, claim, pending, acc);
            if (failure != null) {
                return acc.scan(failure);
            }
        }
        return acc.scan(null);
    }

    private static boolean isDecisionFrontendStatus(String status) {
        return Objects.equals(PendingToolCall.FRONTEND_RESULT, status)
                || Objects.equals(PendingToolCall.FRONTEND_CANCELLED, status)
                || Objects.equals(PendingToolCall.TIMEOUT, status);
    }

    private static final class ScanAccumulator {

        private int foreignActive;

        private int consumed;

        private final List<String> wonIds = new ArrayList<>();

        private final List<String> repairableIds = new ArrayList<>();

        private final List<String> unknownIds = new ArrayList<>();

        private ContinuationClaimScan scan(String failure) {
            return new ContinuationClaimScan(this.wonIds.size(), this.foreignActive, this.consumed,
                    List.copyOf(this.wonIds), List.copyOf(this.repairableIds), List.copyOf(this.unknownIds),
                    failure);
        }
    }

    private String classifyOrClaimEntry(String runId, String dispatchId, long now, ClaimToken claim,
                                        PendingToolCall pending, ScanAccumulator acc) {
        if (pending.isContinuationConsumed()) {
            acc.consumed++;
            return null;
        }
        if (pending.hasContinuationStarted()) {
            if (!Objects.equals(dispatchId, pending.getContinuationStartedId())) {
                acc.foreignActive++;
                return null;
            }
            if (pending.isContinuationRepairable(dispatchId)) {
                acc.repairableIds.add(pending.getToolCallId());
            } else {
                acc.unknownIds.add(pending.getToolCallId());
            }
            return null;
        }
        if (pending.hasContinuationDriven()) {
            acc.unknownIds.add(pending.getToolCallId());
            return null;
        }
        if (Objects.equals(dispatchId, pending.getContinuationId())) {
            // 本 dispatch 之前已取得的活跃认领（同一 dispatch 重试/补写）：直接视为本批赢得条目。
            acc.wonIds.add(pending.getToolCallId());
            return null;
        }
        if (!pending.isContinuationClaimable(now, RunStore.CONTINUATION_STALE_MS)) {
            acc.foreignActive++;
            return null;
        }
        RunStore.ContinuationClaim claimed = this.runs.claimContinuation(runId, pending.getToolCallId(),
                dispatchId, now, claim);
        switch (claimed.outcome()) {
            case WON -> acc.wonIds.add(pending.getToolCallId());
            case CONSUMED -> acc.consumed++;
            case STARTED, ALREADY_CLAIMED -> acc.foreignActive++;
            default -> {
                log.warn("recovery continuation claim refused runId={} toolCallId={} dispatchId={} outcome={}",
                        runId, pending.getToolCallId(), dispatchId, claimed.outcome());
                return "UNAVAILABLE";
            }
        }
        return null;
    }

    private boolean consumeContinuationEntries(String runId, List<String> toolCallIds, String dispatchId) {
        long now = System.currentTimeMillis();
        boolean allConsumed = true;
        for (String toolCallId : toolCallIds) {
            try {
                if (!this.runs.consumeContinuation(runId, toolCallId, dispatchId, now)) {
                    allConsumed = false;
                    log.warn("recovery continuation consume refused runId={} toolCallId={} dispatchId={}", runId,
                            toolCallId, dispatchId);
                }
            } catch (RuntimeException ex) {
                allConsumed = false;
                log.warn("recovery continuation consume failed runId={} toolCallId={} dispatchId={}", runId,
                        toolCallId, dispatchId, ex);
            }
        }
        return allConsumed;
    }

    private void releaseContinuationEntries(String runId, String dispatchId) {
        try {
            for (PendingToolCall pending : this.runs.pendings(runId)) {
                if (Objects.equals(dispatchId, pending.getContinuationId())
                        && !this.runs.releaseContinuation(runId, pending.getToolCallId(), dispatchId)) {
                    log.warn("recovery continuation claim release refused runId={} toolCallId={} dispatchId={}",
                            runId, pending.getToolCallId(), dispatchId);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("recovery continuation claim release read failed runId={} dispatchId={}", runId,
                    dispatchId, ex);
        }
    }

    private static boolean isConsumedContinuationOutcome(String outcome) {
        return Strings.CS.equals("CONTINUED", outcome) || Strings.CS.equals("PARKED", outcome);
    }

    private static boolean isUnconsumedContinuationOutcome(String outcome) {
        return Strings.CS.equals("UNAVAILABLE", outcome) || Strings.CS.equals("NOT_SUSPENDED", outcome);
    }

    private void notifyDriveCompleted(String conversationId, RunExecutionContext context, RunSnapshot run,
                                      ContinuationCause cause, String dispatchId, String outcome) {
        DriveCompletionListener listener = this.driveCompletionListener;
        String runId = context.runId();
        if (listener == null) {
            log.warn("recovery drive completed without listener conversationId={} runId={} cause={} outcome={}",
                    conversationId, runId, cause, outcome);
            return;
        }
        try {
            listener.onDriveCompleted(conversationId, runId, run.getTenantId(), run.getUserId(), cause,
                    dispatchId, outcome);
        } catch (RuntimeException ex) {
            log.warn("recovery drive completion listener failed conversationId={} runId={} cause={} outcome={}",
                    conversationId, runId, cause, outcome, ex);
        }
    }

    /**
     * 有界重试：续跑来源（{@code requireSuspended}）在每次尝试前都复核权威快照仍为 SUSPENDED；
     * 人工等待（{@link RunParkedException}）是正常控制信号，直接返回不重试不告警；
     * 其它失败最多 {@value #DRIVE_MAX_ATTEMPTS} 次并在末次告警。
     *
     * @return 真实结局：CONTINUED / PARKED / NOT_SUSPENDED / UNAVAILABLE
     */
    private String driveWithRetry(String conversationId, RunExecutionContext context, RunSnapshot run,
                                  boolean requireSuspended) {
        return driveWithRetry(conversationId, context, run, requireSuspended, false);
    }

    private String driveWithRetry(String conversationId, RunExecutionContext context, RunSnapshot run,
                                  boolean requireSuspended, boolean requireRunningWritable) {
        for (int attempt = 1; attempt <= DRIVE_MAX_ATTEMPTS; attempt++) {
            if (requireSuspended) {
                if (!isSuspendedForDrive(conversationId, context.runId())) {
                    return "NOT_SUSPENDED";
                }
                if (!isContinuationWritableForDrive(conversationId, context)) {
                    return "UNAVAILABLE";
                }
            }
            if (requireRunningWritable && !isRunningWritableForDrive(conversationId, context)) {
                return "UNAVAILABLE";
            }
            try {
                driveRun(conversationId, context.runId(), run);
                return "CONTINUED";
            } catch (RunParkedException parked) {
                if (log.isDebugEnabled()) {
                    log.debug("recovery drive parked conversationId={} runId={} toolCallId={} kind={}",
                            conversationId, context.runId(), parked.toolCallId(), parked.kind());
                }
                return "PARKED";
            } catch (RuntimeException ex) {
                if (attempt >= DRIVE_MAX_ATTEMPTS) {
                    log.warn("recovery drive failed after {} bounded attempts conversationId={} runId={}",
                            DRIVE_MAX_ATTEMPTS, conversationId, context.runId(), ex);
                    return "UNAVAILABLE";
                }
                log.warn("recovery drive failed; retrying within bounded executor conversationId={} runId={}",
                        conversationId, context.runId(), ex);
            }
        }
        return "UNAVAILABLE";
    }

    /**
     * RUNNING 接管每次真实尝试前复核：权威快照仍为 RUNNING 且组合写门（run lease/fence + 会话 claim）
     * 仍允许写入；旧 epoch/异 fence 或写门丢失一律停止驱动。
     */
    private boolean isRunningWritableForDrive(String conversationId, RunExecutionContext context) {
        RunSnapshot current;
        try {
            current = this.runs.get(context.runId());
        } catch (RuntimeException ex) {
            log.warn("recovery running drive status read failed conversationId={} runId={}", conversationId,
                    context.runId(), ex);
            return false;
        }
        if (current == null || !Objects.equals(RunSnapshot.RUNNING, current.getStatus())) {
            log.warn("recovery running drive skipped: run is not running conversationId={} runId={} status={}",
                    conversationId, context.runId(), current == null ? null : current.getStatus());
            return false;
        }
        try {
            if (!this.runs.isWritePermitted(context.runId(), context.claimToken(), "recovery running drive")) {
                log.warn("recovery running drive skipped: write gate rejected conversationId={} runId={}",
                        conversationId, context.runId());
                return false;
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("recovery running drive write gate failed conversationId={} runId={}", conversationId,
                    context.runId(), ex);
            return false;
        }
    }

    /**
     * continuation 每次真实尝试前复核组合写门：run lease/fence + 会话 claim 仍有效；丢租、fence
     * 前进或 claim 失效一律停止进入模型、工具与归档。
     */
    private boolean isContinuationWritableForDrive(String conversationId, RunExecutionContext context) {
        try {
            if (!this.runs.isWritePermitted(context.runId(), context.claimToken(), "recovery continuation drive")) {
                log.warn("recovery continuation drive skipped: write gate rejected conversationId={} runId={}",
                        conversationId, context.runId());
                return false;
            }
            return true;
        } catch (RuntimeException ex) {
            log.warn("recovery continuation drive write gate failed conversationId={} runId={}", conversationId,
                    context.runId(), ex);
            return false;
        }
    }

    /**
     * 续跑驱动的状态前置：只接受权威快照仍为 SUSPENDED。读不出或已被推进为其它状态一律不驱动
     * （不可重试；SUSPENDED 前置由 ConfirmGate 的另一组检查先行保障）。
     */
    private boolean isSuspendedForDrive(String conversationId, String runId) {
        RunSnapshot current;
        try {
            current = this.runs.get(runId);
        } catch (RuntimeException ex) {
            log.warn("recovery drive status read failed conversationId={} runId={}", conversationId, runId, ex);
            return false;
        }
        if (current != null && Objects.equals(RunSnapshot.SUSPENDED, current.getStatus())) {
            return true;
        }
        log.warn("recovery drive skipped: run is not suspended conversationId={} runId={} status={}",
                conversationId, runId, current == null ? null : current.getStatus());
        return false;
    }

    /**
     * 异步任务收口：执行上下文、订阅、claim 逐项清理，各自失败只 WARN 不阻断后续。
     */
    private void cleanupDrive(String conversationId, RunExecutionContext context) {
        try {
            this.runs.clearExecutionContext(context.runId(), context.claimToken());
        } catch (RuntimeException ex) {
            log.warn("recovery execution context cleanup failed runId={}", context.runId(), ex);
        }
        try {
            if (this.runRegistry != null) {
                this.runRegistry.close(context.runId());
            }
        } catch (RuntimeException ex) {
            log.warn("recovery registry cleanup failed runId={}", context.runId(), ex);
        }
        releaseClaim(conversationId, context.claimToken());
    }

    private void cleanupContinuationPermissions(String conversationId, @Nullable RunExecutionContext context,
                                                @Nullable ClaimToken claim, @Nullable RunningLeaseState leaseState) {
        if (context != null) {
            clearExecutionContext(context.runId(), context.claimToken());
            if (this.runRegistry != null) {
                try {
                    this.runRegistry.close(context.runId());
                } catch (RuntimeException ex) {
                    log.warn("recovery registry cleanup failed runId={}", context.runId(), ex);
                }
            }
        }
        if (leaseState != null) {
            leaseState.stopAliveAndRenewal();
            leaseState.releaseCreated();
        }
        if (claim != null) {
            releaseClaim(conversationId, claim);
        }
    }

    private void clearExecutionContext(String runId, ClaimToken claim) {
        try {
            this.runs.clearExecutionContext(runId, claim);
        } catch (RuntimeException ex) {
            log.warn("recovery execution context cleanup failed runId={}", runId, ex);
        }
    }

    private void releaseClaim(String conversationId, ClaimToken claim) {
        if (this.claims == null) {
            return;
        }
        try {
            this.claims.release(conversationId, claim);
        } catch (RuntimeException ex) {
            log.warn("recovery claim release failed conversationId={}", conversationId, ex);
        }
    }

    private RecoveryExecutionResult applyApproveDecision(String conversationId, String runId,
                                                         PendingToolCall pending, ClaimToken claim) {
        pending.setStatus(PendingToolCall.APPROVED);
        pending.setResolvedAtMs(System.currentTimeMillis());
        try {
            RunStore.DecisionClaim decision = this.runs.tryApplyDecision(runId, pending, claim);
            if (decision == null) {
                log.warn("recovery approve decision result unavailable runId={}", runId);
                return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
            }
            if (!decision.won() && !Strings.CS.startsWith(
                    StringUtils.defaultString(decision.recorded()), PendingToolCall.APPROVED)) {
                log.warn("recovery approve decision guard holds another outcome runId={} recorded={}",
                        runId, decision.recorded());
                return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
            }
            return null;
        } catch (RuntimeException ex) {
            log.warn("recovery approve decision write failed runId={}", runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
    }

    private RecoveryExecutionResult persistApprove(String conversationId, String runId, RunSnapshot run,
                                                   PendingToolCall pending, String result,
                                                   PendingCardFact card, ClaimToken claim) {
        try {
            persistSettledTurn(run, pending, result, claim);
            if (card.status() != PendingStatus.APPROVED) {
                closeCard(conversationId, card.cardId(), PendingStatus.APPROVED, card.version(), claim);
            }
            return persistTerminal(run, claim, conversationId, runId, RunSnapshot.DONE);
        } catch (FactAccessException | DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery approve persistence failed conversationId={} runId={}", conversationId, runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
    }

    private RecoveryExecutionResult reject(String conversationId, String runId, RunSnapshot run,
                                           PendingCardFact card, ResumeCommand cmd, ClaimToken claim) {
        PendingRead read = loadPending(conversationId, runId, card.toolCallId(), "reject");
        if (read.failure() != null) {
            return read.failure();
        }
        PendingToolCall pending = read.pending();
        if (pending == null) {
            return RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId);
        }
        RecoveryExecutionResult conflict = pendingDecisionConflict(conversationId, runId, pending, "reject",
                PendingToolCall.REJECTED);
        if (conflict != null) {
            return conflict;
        }
        if (isRejectComplete(conversationId, runId, card)) {
            RecoveryExecutionResult frameFailure = archiveRejectDone(runId, run, conversationId);
            if (frameFailure != null) {
                return frameFailure;
            }
            return alreadySettled(conversationId, runId, null, card);
        }
        RecoveryExecutionResult decisionFailure = applyRejectDecision(conversationId, runId, pending, cmd, claim);
        if (decisionFailure != null) {
            return decisionFailure;
        }
        String result = this.tools.resolvePending(runId, this.tools.recoveryPrompt(runId, run.getRequestText()), pending);
        try {
            persistSettledTurn(run, pending, result, claim);
            if (card.status() != PendingStatus.REJECTED) {
                closeCard(conversationId, card.cardId(), PendingStatus.REJECTED, card.version(), claim);
            }
            RecoveryExecutionResult persisted = persistTerminal(run, claim, conversationId, runId,
                    RunSnapshot.DONE);
            if (persisted != null) {
                return persisted;
            }
            RecoveryExecutionResult frameFailure = archiveRejectDone(runId, run, conversationId);
            if (frameFailure != null) {
                return frameFailure;
            }
        } catch (FactAccessException | DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery reject persistence failed conversationId={} runId={}", conversationId, runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        return new RecoveryExecutionResult("REJECTED", null, conversationId, runId, null,
                card.cardId(), PendingStatus.REJECTED);
    }

    /**
     * REJECT 的 done 终帧补齐：extra 至少 userStopped=false/cancelled=false；只接受
     * APPENDED/TERMINAL_IDEMPOTENT。emitter 缺失或获取异常返回 EMITTER_UNAVAILABLE；
     * 终帧未归档或发射异常返回 TERMINAL_NOT_ARCHIVED；两者都是 UNAVAILABLE 且不外抛。
     */
    private RecoveryExecutionResult archiveRejectDone(String runId, RunSnapshot run, String conversationId) {
        if (this.chat == null) {
            return RecoveryExecutionResult.of("UNAVAILABLE", "EMITTER_UNAVAILABLE", conversationId, runId);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("userStopped", false);
        extra.put("cancelled", false);
        SseChatEmitter out;
        try {
            out = this.chat.emitterFor(runId);
        } catch (RuntimeException ex) {
            log.warn("recovery reject emitter unavailable runId={}", runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", "EMITTER_UNAVAILABLE", conversationId, runId);
        }
        if (out == null) {
            return RecoveryExecutionResult.of("UNAVAILABLE", "EMITTER_UNAVAILABLE", conversationId, runId);
        }
        try {
            SseChatEmitter.TerminalEmitOutcome emitted = out.doneWithOutcome(Map.of(), run.getModelId(), extra, null);
            if (emitted != SseChatEmitter.TerminalEmitOutcome.APPENDED
                    && emitted != SseChatEmitter.TerminalEmitOutcome.TERMINAL_IDEMPOTENT) {
                log.warn("recovery reject terminal frame not archived runId={} outcome={}", runId, emitted);
                return RecoveryExecutionResult.of("UNAVAILABLE", "TERMINAL_NOT_ARCHIVED", conversationId, runId);
            }
            return null;
        } catch (RuntimeException ex) {
            log.warn("recovery reject terminal frame failed runId={}", runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", "TERMINAL_NOT_ARCHIVED", conversationId, runId);
        }
    }

    /**
     * 拒绝决策：PENDING 写入 REJECTED 与 decided guard，REJECTED 为同结局幂等重试；
     * 其它状态已在 {@link #reject} 入口判为 CONFLICT。返回非 null 即失败出口。
     */
    private RecoveryExecutionResult applyRejectDecision(String conversationId, String runId,
                                                        PendingToolCall pending, ResumeCommand cmd,
                                                        ClaimToken claim) {
        pending.setStatus(PendingToolCall.REJECTED);
        pending.setReason(StringUtils.defaultIfBlank(cmd.reason(), "用户在恢复视图拒绝"));
        pending.setOutcome(ToolOutcome.REJECTED.wire());
        pending.setCode(ToolOutcome.CODE_REJECTED);
        pending.setResultText("用户拒绝了该操作，工具未执行。");
        pending.setExecuted(false);
        pending.setResolvedAtMs(System.currentTimeMillis());
        try {
            RunStore.DecisionClaim decision = this.runs.tryApplyDecision(runId, pending, claim);
            if (decision == null || (!decision.won() && !Strings.CS.startsWith(
                    StringUtils.defaultString(decision.recorded()), PendingToolCall.REJECTED))) {
                log.warn("recovery reject decision guard holds another outcome runId={} recorded={}",
                        runId, decision == null ? null : decision.recorded());
                return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
            }
            return null;
        } catch (RuntimeException ex) {
            log.warn("recovery reject decision write failed runId={}", runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
    }

    private RecoveryExecutionResult cancel(String conversationId, String runId, RunSnapshot run,
                                           PendingCardFact card, ClaimToken claim) {
        try {
            if (card.status() == PendingStatus.PENDING) {
                closeCard(conversationId, card.cardId(), PendingStatus.CANCELLED, card.version(), claim);
            }
            RecoveryExecutionResult persisted = persistTerminal(run, claim, conversationId, runId,
                    RunSnapshot.CANCELLED);
            if (persisted != null) {
                return persisted;
            }
        } catch (FactAccessException | DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery cancel persistence failed conversationId={} runId={}", conversationId, runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        return new RecoveryExecutionResult("CANCELLED", null, conversationId, runId, null,
                card.cardId(), PendingStatus.CANCELLED);
    }

    private void closeCard(String conversationId, String cardId, PendingStatus status, int version,
                           @Nullable ClaimToken claim) {
        long epoch = this.facts.currentEpoch(conversationId);
        long closed = claim == null
                ? this.facts.closeCard(conversationId, cardId, status, epoch, version)
                : this.facts.closeCard(conversationId, cardId, status, epoch, version, claim);
        if (closed <= 0L) {
            throw new AiStateUnavailableException("recovery card close returned no epoch conversationId="
                    + conversationId + " cardId=" + cardId);
        }
    }

    private RecoveryExecutionResult persistTerminal(RunSnapshot run, ClaimToken claim, String conversationId,
                                                    String runId, String status) {
        ConversationTerminalKernel kernel = this.terminalKernel;
        if (kernel == null || claim == null) {
            log.warn("recovery terminal kernel unavailable conversationId={} runId={} status={}",
                    conversationId, runId, status);
            return RecoveryExecutionResult.of("UNAVAILABLE", "UNAVAILABLE", conversationId, runId);
        }
        TurnFact finalTurn = kernelFinalTurn(run, status);
        ConversationTerminalKernel.Result result = kernel.tryCommit(run, claim, status, finalTurn);
        if (!result.committed()) {
            log.warn("recovery terminal kernel commit not confirmed conversationId={} runId={} status={} reason={}",
                    conversationId, runId, status, result.reason());
            return RecoveryExecutionResult.of("UNAVAILABLE", result.reason(), conversationId, runId);
        }
        try {
            RunSnapshot persisted = this.runs.get(runId);
            if (persisted == null || !Objects.equals(status, persisted.getStatus())) {
                log.warn("recovery terminal commit persisted state mismatch conversationId={} runId={} "
                                + "expectedStatus={} actualStatus={}", conversationId, runId, status,
                        persisted == null ? null : persisted.getStatus());
                return RecoveryExecutionResult.of("UNAVAILABLE", "TERMINAL_NOT_PERSISTED", conversationId, runId);
            }
        } catch (RuntimeException ex) {
            log.warn("recovery terminal commit read-back failed conversationId={} runId={} status={}",
                    conversationId, runId, status, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", "TERMINAL_NOT_PERSISTED", conversationId, runId);
        }
        return null;
    }

    private TurnFact kernelFinalTurn(RunSnapshot run, String status) {
        try {
            TurnFact original = loadOriginalTurn(run.getSessionId(), run.getTurnId());
            long epoch = this.facts.currentEpoch(run.getSessionId());
            return new TurnFact(original.turnId(), original.turnSeq(), epoch, original.clientRequestId(),
                    original.startedAt(), status, original.messages());
        } catch (RuntimeException ex) {
            log.warn("recovery terminal kernel turn unavailable runId={} status={}", run.getRunId(), status, ex);
            return new TurnFact(StringUtils.defaultIfBlank(run.getTurnId(), run.getRunId()), 0L, 1L,
                    StringUtils.defaultIfBlank(run.getClientRequestId(), run.getRunId()),
                    java.time.Instant.ofEpochMilli(run.getCreatedAtMs()), status, List.of());
        }
    }

    private void persistSettledTurn(RunSnapshot run, PendingToolCall pending, String resultText, ClaimToken claim) {
        TurnFact original = loadOriginalTurn(run.getSessionId(), run.getTurnId());
        long epoch = this.facts.currentEpoch(run.getSessionId());
        List<MessageFact> messages = updateToolResult(original.messages(), pending.getToolCallId(), resultText);
        TurnFact updated = new TurnFact(original.turnId(), original.turnSeq(), epoch,
                original.clientRequestId(), original.startedAt(), RunSnapshot.DONE, messages);
        long replaced = this.facts.replaceTurn(run.getSessionId(), updated, claim);
        if (replaced <= 0L) {
            throw new AiStateUnavailableException("recovery settled turn write returned no epoch conversationId="
                    + run.getSessionId() + " turnId=" + run.getTurnId());
        }
    }

    private TurnFact loadOriginalTurn(String conversationId, String turnId) {
        ConversationSnapshot snapshot = this.facts.load(conversationId);
        if (snapshot == null || snapshot.turns().isEmpty()) {
            throw new AiStateUnavailableException("recovery original turn facts unavailable conversationId="
                    + conversationId);
        }
        for (TurnFact turn : snapshot.turns()) {
            if (Objects.equals(turnId, turn.turnId())) {
                return turn;
            }
        }
        throw new AiStateUnavailableException("recovery original turn not found conversationId="
                + conversationId + " turnId=" + turnId);
    }

    private static List<MessageFact> updateToolResult(List<MessageFact> messages, String modelToolCallId,
                                                      String resultText) {
        String targetModelId = requireModelToolCallId(modelToolCallId, "target toolCallId");
        ToolPairing pairing = validateToolPairing(messages);
        ToolCallRef call = pairing.calls().get(targetModelId);
        if (call == null) {
            throw new AiStateUnavailableException("recovery target tool call not found toolCallId=" + targetModelId);
        }
        ToolResultRef existing = pairing.results().get(targetModelId);
        if (existing != null) {
            return replaceToolResult(messages, existing, call, resultText);
        }
        return insertToolResult(messages, call, targetModelId, resultText);
    }

    private static List<MessageFact> replaceToolResult(List<MessageFact> messages, ToolResultRef existing,
                                                       ToolCallRef call, String resultText) {
        MessageFact message = existing.message();
        List<PartFact> parts = new ArrayList<>(message.parts());
        for (int index = 0; index < parts.size(); index++) {
            PartFact part = parts.get(index);
            if (("tool_result".equals(part.kind()) || "artifact_ref".equals(part.kind()))
                    && Objects.equals(part.partId(), call.part().partId())) {
                parts.set(index, new PartFact(part.partId(), part.partSeq(), "tool_result",
                        StringUtils.defaultString(resultText)));
            }
        }
        List<MessageFact> updated = new ArrayList<>(messages);
        updated.set(existing.messageIndex(), new MessageFact(message.messageId(), message.messageSeq(),
                message.role(), message.status(), parts, message.metadata()));
        return updated;
    }

    private static List<MessageFact> insertToolResult(List<MessageFact> messages, ToolCallRef call,
                                                      String modelToolCallId, String resultText) {
        String callMessageId = call.message().messageId();
        if (StringUtils.isBlank(callMessageId)) {
            throw new AiStateUnavailableException(
                    "canonical tool_call message missing messageId toolCallId=" + modelToolCallId);
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, modelToolCallId);
        MessageFact toolMessage = new MessageFact(MessageTurnFactAdapter.resultMessageId(callMessageId),
                call.message().messageSeq(), "tool", "FINAL",
                List.of(new PartFact(call.part().partId(), 1, "tool_result",
                        StringUtils.defaultString(resultText))), metadata);
        List<MessageFact> updated = new ArrayList<>(messages.size() + 1);
        updated.addAll(messages.subList(0, call.messageIndex() + 1));
        updated.add(toolMessage);
        updated.addAll(messages.subList(call.messageIndex() + 1, messages.size()));
        return updated;
    }

    private static String requireModelToolCallId(String value, String context) {
        if (StringUtils.isBlank(value)) {
            throw new AiStateUnavailableException("canonical " + context + " missing model toolCallId");
        }
        return value;
    }

    private static String messageModelToolCallId(MessageFact message, String context) {
        Object value = message.metadata() == null ? null
                : message.metadata().get(MessageTurnFactAdapter.TOOL_CALL_ID_KEY);
        if (value instanceof String text && StringUtils.isNotBlank(text)) {
            return text;
        }
        throw new AiStateUnavailableException("canonical " + context + " missing model toolCallId messageId="
                + message.messageId());
    }

    private static ToolPairing validateToolPairing(List<MessageFact> messages) {
        Map<String, ToolCallRef> calls = new LinkedHashMap<>();
        Map<String, ToolResultRef> results = new LinkedHashMap<>();
        for (int index = 0; index < messages.size(); index++) {
            MessageFact message = messages.get(index);
            collectToolCalls(calls, index, message);
            collectToolResults(results, calls, index, message);
        }
        for (Map.Entry<String, ToolResultRef> entry : results.entrySet()) {
            ToolCallRef call = calls.get(entry.getKey());
            ToolResultRef result = entry.getValue();
            String resultModelId = messageModelToolCallId(result.message(), "tool_result");
            if (!Objects.equals(callModelId(call), resultModelId)) {
                throw new AiStateUnavailableException("canonical tool_call/tool_result toolCallId mismatch call="
                        + callModelId(call) + " result=" + resultModelId);
            }
            if (!Objects.equals(call.part().partId(), result.part().partId())) {
                throw new AiStateUnavailableException(
                        "canonical tool_call/tool_result partId mismatch toolCallId=" + entry.getKey());
            }
        }
        return new ToolPairing(calls, results);
    }

    private static void collectToolCalls(Map<String, ToolCallRef> calls, int index, MessageFact message) {
        long callCount = message.parts().stream().filter(part -> "tool_call".equals(part.kind())).count();
        if (callCount > 1L) {
            throw new AiStateUnavailableException(
                    "canonical tool_call message must contain exactly one tool_call messageId="
                            + message.messageId());
        }
        for (PartFact part : message.parts()) {
            if (!"tool_call".equals(part.kind())) {
                continue;
            }
            if (!"assistant".equalsIgnoreCase(StringUtils.defaultString(message.role()))) {
                throw new AiStateUnavailableException(
                        "canonical tool_call must be on assistant message messageId=" + message.messageId());
            }
            String modelId = messageModelToolCallId(message, "tool_call");
            if (calls.putIfAbsent(modelId, new ToolCallRef(index, message, part)) != null) {
                throw new AiStateUnavailableException(
                        "canonical duplicate toolCallId=" + modelId);
            }
        }
    }

    private static void collectToolResults(Map<String, ToolResultRef> results, Map<String, ToolCallRef> calls,
                                           int index, MessageFact message) {
        long resultCount = message.parts().stream()
                .filter(part -> "tool_result".equals(part.kind()) || "artifact_ref".equals(part.kind())).count();
        if (resultCount == 0L) {
            return;
        }
        if (resultCount > 1L) {
            throw new AiStateUnavailableException(
                    "canonical tool message must contain exactly one tool_result messageId=" + message.messageId());
        }
        if (!"tool".equalsIgnoreCase(StringUtils.defaultString(message.role()))) {
            throw new AiStateUnavailableException(
                    "canonical tool_result must be an independent tool message messageId=" + message.messageId());
        }
        for (PartFact part : message.parts()) {
            if (!"tool_result".equals(part.kind()) && !"artifact_ref".equals(part.kind())) {
                continue;
            }
            String modelId = messageModelToolCallId(message, "tool_result");
            ToolCallRef call = findCallByPartId(calls, part.partId());
            if (call == null) {
                throw new AiStateUnavailableException(
                        "canonical tool_result missing paired tool_call partId=" + part.partId());
            }
            if (!Objects.equals(callModelId(call), modelId)) {
                throw new AiStateUnavailableException("canonical tool_call/tool_result toolCallId mismatch call="
                        + callModelId(call) + " result=" + modelId);
            }
            if (results.putIfAbsent(modelId, new ToolResultRef(index, message, part)) != null) {
                throw new AiStateUnavailableException(
                        "canonical duplicate tool_result toolCallId=" + modelId);
            }
        }
    }

    private static ToolCallRef findCallByPartId(Map<String, ToolCallRef> calls, String partId) {
        for (ToolCallRef call : calls.values()) {
            if (Objects.equals(call.part().partId(), partId)) {
                return call;
            }
        }
        return null;
    }

    private static String callModelId(ToolCallRef call) {
        return messageModelToolCallId(call.message(), "tool_call");
    }

    private record ToolCallRef(int messageIndex, MessageFact message, PartFact part) {
    }

    private record ToolResultRef(int messageIndex, MessageFact message, PartFact part) {
    }

    private record ToolPairing(Map<String, ToolCallRef> calls, Map<String, ToolResultRef> results) {
    }

    private RunSnapshot createSameTurnRun(RunSnapshot old, String newRunId) {
        AiContext context = AiContext.fromMap(old.getContext());
        List<Message> history = projectionHistory(old.getSessionId(), context);
        return this.runs.createWithTurnId(old.getTurnId(), newRunId, old.getSessionId(), context, history,
                new MessageJsonCodec(), old.getProviderId(), old.getModelId(), frozenOf(old),
                old.getRequestExtraBody(), StringUtils.defaultIfBlank(old.getClientRequestId(), old.getRunId()),
                old.getRequestText(), System.currentTimeMillis(), old.getReasoningEffort(),
                old.isReasoningReplayEnabled());
    }

    private RunSnapshot createOrLoadSameTurnRun(RunSnapshot old, String newRunId) {
        try {
            return createSameTurnRun(old, newRunId);
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (IllegalStateException ex) {
            log.warn("recovery new run may already exist; reading back before treating as idempotent newRunId={}",
                    newRunId, ex);
            try {
                RunSnapshot loaded = this.runs.get(newRunId);
                if (loaded == null) {
                    log.warn("recovery existing new run could not be confirmed newRunId={}", newRunId);
                }
                return loaded;
            } catch (RuntimeException getFailure) {
                log.warn("recovery existing new run read failed newRunId={}", newRunId, getFailure);
                return null;
            }
        }
    }

    private boolean newRunFactsComplete(String conversationId, String newRunId, String turnId,
                                        @Nullable RunSnapshot newRun) {
        if (newRun == null || !Objects.equals(newRunId, newRun.getRunId())
                || !Objects.equals(conversationId, newRun.getSessionId())
                || !Objects.equals(turnId, newRun.getTurnId())) {
            return false;
        }
        try {
            ConversationSnapshot snapshot = this.facts.load(conversationId);
            if (snapshot == null) {
                return false;
            }
            for (TurnFact turn : snapshot.turns()) {
                if (Objects.equals(turnId, turn.turnId())) {
                    return true;
                }
            }
            return false;
        } catch (RuntimeException ex) {
            log.warn("recovery new run facts read failed conversationId={} newRunId={}", conversationId,
                    newRunId, ex);
            return false;
        }
    }

    private boolean isApproveComplete(String conversationId, String runId, RunSnapshot run,
                                      PendingCardFact card) {
        if (card.status() != PendingStatus.APPROVED) {
            return false;
        }
        try {
            RunSnapshot old = this.runs.get(runId);
            if (old == null || !Objects.equals(RunSnapshot.DONE, old.getStatus())
                    || !hasTargetToolResult(conversationId, run.getTurnId(), card.toolCallId())) {
                return false;
            }
            String newRunId = newRunIdFor(conversationId, runId, card.cardId());
            RunSnapshot newRun = this.runs.get(newRunId);
            if (!newRunFactsComplete(conversationId, newRunId, run.getTurnId(), newRun)) {
                return false;
            }
            // 已创建但未驱动（无执行上下文、仍 RUNNING）不算完成；否则重试会把新 run 静默判成已结算。
            boolean accepted = this.runs.contextFor(newRunId) != null;
            boolean completed = RunSnapshot.isTerminal(newRun.getStatus());
            return accepted || completed;
        } catch (RuntimeException ex) {
            log.warn("recovery approve completeness check failed conversationId={} runId={}", conversationId,
                    runId, ex);
            return false;
        }
    }

    private boolean isRejectComplete(String conversationId, String runId, PendingCardFact card) {
        if (card.status() != PendingStatus.REJECTED) {
            return false;
        }
        try {
            RunSnapshot old = this.runs.get(runId);
            return old != null && Objects.equals(RunSnapshot.DONE, old.getStatus())
                    && hasTargetToolResult(conversationId, card.turnId(), card.toolCallId());
        } catch (RuntimeException ex) {
            log.warn("recovery reject completeness check failed conversationId={} runId={}", conversationId,
                    runId, ex);
            return false;
        }
    }

    private boolean hasTargetToolResult(String conversationId, String turnId, String toolCallId) {
        if (StringUtils.isAnyBlank(turnId, toolCallId)) {
            return false;
        }
        try {
            TurnFact original = loadOriginalTurn(conversationId, turnId);
            ToolPairing pairing = validateToolPairing(original.messages());
            return pairing.results().containsKey(toolCallId);
        } catch (RuntimeException ex) {
            log.warn("recovery target tool result check failed conversationId={} turnId={}", conversationId,
                    turnId, ex);
            return false;
        }
    }

    private void driveRun(String conversationId, String runId, RunSnapshot run) {
        AiContext context = AiContext.fromMap(run.getContext());
        List<Message> history = projectionHistory(conversationId, context);
        SseChatEmitter out = this.chat.emitterFor(runId);
        if (out == null) {
            throw new AiStateUnavailableException("recovery emitter unavailable runId=" + runId);
        }
        this.chat.driveResumed(runId, conversationId, context, history, out);
    }

    private List<Message> projectionHistory(String conversationId, AiContext context) {
        if (this.chat == null) {
            throw new AiStateUnavailableException("recovery projection requires chat collaborator");
        }
        try {
            ModelProjection projection = this.chat.buildProjection(conversationId, context, true, null);
            if (projection == null) {
                throw new AiStateUnavailableException("recovery projection returned no result conversationId="
                        + conversationId);
            }
            return ResilientChatService.toSpringMessages(projection.messages());
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("recovery projection failed conversationId=" + conversationId, ex);
        }
    }

    private static RunSnapshot.FrozenParams frozenOf(RunSnapshot run) {
        return new RunSnapshot.FrozenParams(run.getTemperature(), run.getTopP(), run.getMaxTokens(),
                BooleanUtils.isTrue(run.getParamsLocked()));
    }

    private boolean hasRequiredCollaborators() {
        return this.claims != null && this.tools != null && this.chat != null;
    }

    private Optional<ClaimToken> acquireClaim(String conversationId, String runId) {
        String owner = StringUtils.defaultIfBlank(this.runs.instanceId(), "recovery")
                + "-recovery-" + UUID.randomUUID();
        return this.claims.tryClaim(new ClaimRequest(conversationId, runId, "recovery", owner));
    }

    private static RecoveryExecutionResult alreadySettled(String conversationId, String runId,
                                                          @Nullable ResumeCommand cmd, PendingCardFact card) {
        String newRunId = cmd != null && cmd.decision() == ResumeDecision.APPROVE
                ? newRunIdFor(conversationId, runId, card.cardId()) : null;
        return new RecoveryExecutionResult("ALREADY_SETTLED", null, conversationId, runId, newRunId,
                card.cardId(), card.status());
    }

    private static String newRunIdFor(String conversationId, String oldRunId, String cardId) {
        return conversationId + "." + UUID.nameUUIDFromBytes(
                ("b3d-f:" + oldRunId + ":" + cardId).getBytes(StandardCharsets.UTF_8));
    }

    private static RecoveryExecutionResult accessExecutionFailure(String conversationId, String runId,
                                                                  FactAccessException ex) {
        return switch (ex.reason()) {
            case NOT_FOUND, UNAUTHORIZED -> RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId);
            case VERSION_MISMATCH -> RecoveryExecutionResult.of("VERSION_MISMATCH", CODE_SCENE_CHANGED,
                    conversationId, runId);
            case STALE_CARD -> RecoveryExecutionResult.of("STALE_CARD", CODE_CARD_REASK_REQUIRED,
                    conversationId, runId);
            case EXPIRED, PURGING, SCHEMA_UNSUPPORTED, STALE_EPOCH, CONFLICT ->
                    RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        };
    }

    /**
     * 用户停止：run 写 CANCELLED，并把该 run 的 PENDING 卡收敛为 CANCELLED；保留正文/产物。
     * 已 CANCELLED 幂等；DONE/FAILED 等其它终态绝不改写。
     */
    public RecoveryExecutionResult stop(String runId) {
        RunSnapshot run;
        try {
            run = this.runs.get(runId);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery stop run read failed runId={}", runId, ex);
            return RecoveryExecutionResult.of("UNAVAILABLE", "RUN_READ_FAILED", null, runId);
        }
        if (run == null) {
            return RecoveryExecutionResult.of("NOT_FOUND", null, null, runId);
        }
        return stop(run.getSessionId(), runId);
    }

    /**
     * 用户停止（显式会话）：只写取消终态与卡，不删除任何正文/产物。
     */
    public RecoveryExecutionResult stop(String conversationId, String runId) {
        RunLoad loaded = loadOwnedRun(conversationId, runId);
        if (loaded.failure() != null) {
            return loaded.failure();
        }
        RunSnapshot run = loaded.run();
        if (run == null) {
            return RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId);
        }
        String status = run.getStatus();
        if (RunSnapshot.isTerminal(status)) {
            if (Objects.equals(RunSnapshot.CANCELLED, status)) {
                CardCloseResult cards = closePendingCards(conversationId, runId, PendingStatus.CANCELLED,
                        ignored -> true);
                if (cards.unavailable()) {
                    return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
                }
                return cardResult("CANCELLED", conversationId, runId, cards.card());
            }
            return RecoveryExecutionResult.of("ALREADY_TERMINAL", status, conversationId, runId);
        }
        run.setStatus(RunSnapshot.CANCELLED);
        run.setCancelled(true);
        if (!this.runs.isStatusSavedUnlessCancelled(run)) {
            return RecoveryExecutionResult.of("UNAVAILABLE", "RUN_WRITE_REFUSED", conversationId, runId);
        }
        CardCloseResult cards = closePendingCards(conversationId, runId, PendingStatus.CANCELLED,
                ignored -> true);
        if (cards.unavailable()) {
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        return cardResult("CANCELLED", conversationId, runId, cards.card());
    }

    /**
     * 系统到期：只把该 run 的 PENDING 卡写 EXPIRED，不改 run 状态、不碰 REJECTED/CANCELLED 卡。
     */
    public RecoveryExecutionResult expire(String conversationId, String runId) {
        RunLoad loaded = loadOwnedRun(conversationId, runId);
        if (loaded.failure() != null) {
            return loaded.failure();
        }
        RunSnapshot run = loaded.run();
        if (run == null) {
            return RecoveryExecutionResult.of("NOT_FOUND", null, conversationId, runId);
        }
        CardCloseResult cards = closePendingCards(conversationId, runId, PendingStatus.EXPIRED,
                candidate -> isExpiredCard(runId, candidate));
        if (cards.unavailable()) {
            return RecoveryExecutionResult.of("UNAVAILABLE", null, conversationId, runId);
        }
        return cardResult("EXPIRED", conversationId, runId, cards.card());
    }

    /**
     * 归属校验后的 run 读取：读取失败是 {@code UNAVAILABLE}，不属于本次调用方（或不存在）才交给
     * 调用方按 {@code NOT_FOUND} 处理 —— 两种结局不得折叠。
     */
    private RunLoad loadOwnedRun(String conversationId, String runId) {
        if (StringUtils.isBlank(conversationId) || StringUtils.isBlank(runId)) {
            return new RunLoad(null, null);
        }
        RunSnapshot run;
        try {
            run = this.runs.get(runId);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery execution run read failed conversationId={} runId={}", conversationId, runId, ex);
            return new RunLoad(null,
                    RecoveryExecutionResult.of("UNAVAILABLE", "RUN_READ_FAILED", conversationId, runId));
        }
        if (run == null || !Objects.equals(conversationId, run.getSessionId()) || !isOwnedByCurrentIdentity(run)) {
            return new RunLoad(null, null);
        }
        return new RunLoad(run, null);
    }

    private record RunLoad(@Nullable RunSnapshot run, @Nullable RecoveryExecutionResult failure) {
    }

    /**
     * 关闭匹配卡：无匹配卡 = 幂等成功（card=null）；读卡或任一匹配卡关闭失败 = unavailable。
     */
    private CardCloseResult closePendingCards(String conversationId, String runId, PendingStatus target,
                                              Predicate<PendingCardFact> filter) {
        List<PendingCardFact> cards;
        try {
            // 先探测事实存储的读/写基线：连 epoch 都读不出 = 不可用，不能按“无匹配卡”幂等成功。
            this.facts.currentEpoch(conversationId);
            cards = this.facts.listPendingFacts(conversationId);
        } catch (FactAccessException ex) {
            if (ex.reason() != FactAccessException.Reason.NOT_FOUND) {
                log.warn("recovery card list failed conversationId={} runId={} reason={}",
                        conversationId, runId, ex.reason(), ex);
            }
            return new CardCloseResult(true, null);
        } catch (DataAccessException | AiStateUnavailableException ex) {
            log.warn("recovery card list unavailable conversationId={} runId={}", conversationId, runId, ex);
            return new CardCloseResult(true, null);
        }
        PendingCardFact closed = null;
        for (PendingCardFact card : cards) {
            if (!Objects.equals(runId, card.runId()) || card.status() != PendingStatus.PENDING) {
                continue;
            }
            boolean matches;
            try {
                matches = filter.test(card);
            } catch (RuntimeException ex) {
                log.warn("recovery card filter unavailable conversationId={} runId={} cardId={}",
                        conversationId, runId, card.cardId(), ex);
                return new CardCloseResult(true, null);
            }
            if (!matches) {
                continue;
            }
            closed = closeCardWithEpochRetry(conversationId, card, target);
            if (closed == null) {
                log.warn("recovery card close unavailable conversationId={} runId={} cardId={} target={}",
                        conversationId, runId, card.cardId(), target);
                return new CardCloseResult(true, null);
            }
        }
        return new CardCloseResult(false, closed);
    }

    private record CardCloseResult(boolean unavailable, @Nullable PendingCardFact card) {
    }

    /**
     * 到期判据：严格读取待决条目（{@link RunStore#pending}），读失败必须抛给
     * {@link #closePendingCards} 折算为 UNAVAILABLE —— 只有“确定读到条目且已到期”才关闭，
     * 只有“确定没有匹配条目”才是幂等成功。
     */
    private boolean isExpiredCard(String runId, PendingCardFact card) {
        if (StringUtils.isBlank(card.toolCallId())) {
            return false;
        }
        PendingToolCall pending = this.runs.pending(runId, card.toolCallId());
        Long expiresAt = pending == null ? null : pending.getExpiresAt();
        return expiresAt != null && expiresAt <= System.currentTimeMillis();
    }

    private PendingCardFact closeCardWithEpochRetry(String conversationId, PendingCardFact card, PendingStatus target) {
        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                long epoch = this.facts.currentEpoch(conversationId);
                this.facts.closeCard(conversationId, card.cardId(), target, epoch, card.version());
                return card.withStatus(target, null);
            } catch (FactAccessException ex) {
                if (ex.reason() == FactAccessException.Reason.STALE_EPOCH && attempt < 5) {
                    continue;
                }
                if (ex.reason() != FactAccessException.Reason.STALE_CARD
                        && ex.reason() != FactAccessException.Reason.CONFLICT) {
                    log.warn("recovery card close failed conversationId={} cardId={} target={} reason={}",
                            conversationId, card.cardId(), target, ex.reason(), ex);
                }
                return null;
            }
        }
        return null;
    }

    private static RecoveryExecutionResult cardResult(String outcome, String conversationId, String runId,
                                                      PendingCardFact card) {
        return new RecoveryExecutionResult(outcome, null, conversationId, runId, null,
                card == null ? null : card.cardId(), card == null ? null : card.status());
    }

    private static boolean isTerminal(RunSnapshot run) {
        return RunSnapshot.isTerminal(run.getStatus());
    }

    private RecoveryView render(String conversationId, String runId, @Nullable ResumeCommand cmd,
                                ConversationSnapshot factsSnapshot, RunSnapshot run,
                                List<PendingCardFact> cardFacts) {
        List<RecoveryCardView> cards = cardFacts.stream()
                .map(fact -> new RecoveryCardView(fact.cardId(), fact.type(), fact.status(),
                        fact.runId(), fact.version()))
                .toList();
        List<Map<String, Object>> messages = this.mapper.mapTurns(factsSnapshot.turns(), this.resultViewResolver);
        Map<String, Object> scene = sceneOf(run, factsSnapshot);
        long epoch = factsSnapshot.epoch();
        if (cmd == null) {
            return new RecoveryView(RecoveryOutcome.READY, null, conversationId, runId, epoch,
                    messages, scene, cards);
        }
        PendingCardFact card = cardFacts.stream()
                .filter(fact -> Objects.equals(cmd.cardId(), fact.cardId()))
                .findFirst()
                .orElse(null);
        if (card == null || card.status() != PendingStatus.PENDING
                || !Objects.equals(runId, card.runId())) {
            return new RecoveryView(RecoveryOutcome.STALE_CARD, CODE_CARD_REASK_REQUIRED,
                    conversationId, runId, epoch, messages, scene, cards);
        }
        if (card.version() != cmd.expectedVersion()) {
            return new RecoveryView(RecoveryOutcome.VERSION_MISMATCH, CODE_SCENE_CHANGED,
                    conversationId, runId, epoch, messages, scene, cards);
        }
        return new RecoveryView(RecoveryOutcome.READY, null, conversationId, runId, epoch,
                messages, scene, cards);
    }

    private static Map<String, Object> sceneOf(RunSnapshot run, @Nullable ConversationSnapshot facts) {
        Map<String, Object> scene = new java.util.LinkedHashMap<>();
        putIfNotBlank(scene, "turnId", run.getTurnId());
        putIfNotBlank(scene, "status", run.getStatus());
        scene.put("attempt", run.getAttempts());
        if (facts != null && facts.exists()) {
            scene.put("epoch", facts.epoch());
        }
        putIfNotBlank(scene, "errorCode", errorCodeOf(facts));
        Map<String, Object> context = org.apache.commons.collections4.MapUtils.emptyIfNull(run.getContext());
        putIfNotBlank(scene, "runDeadline", context.get("runDeadline"));
        Object pageKey = context.containsKey("pageKey") ? context.get("pageKey") : context.get("page");
        putIfNotBlank(scene, "pageKey", pageKey);
        putIfNotBlank(scene, "taskId", context.get("taskId"));
        putIfNotBlank(scene, "step", context.get("step"));
        return scene;
    }

    private static String errorCodeOf(@Nullable ConversationSnapshot facts) {
        if (facts == null || facts.turns().isEmpty()) {
            return null;
        }
        var messages = facts.turns().getLast().messages();
        for (int index = messages.size() - 1; index >= 0; index--) {
            Object code = messages.get(index).metadata().get("errorCode");
            if (code instanceof String text && StringUtils.isNotBlank(text)) {
                return text;
            }
        }
        return null;
    }

    private static void putIfNotBlank(Map<String, Object> scene, String key, Object value) {
        if (value instanceof CharSequence text) {
            if (StringUtils.isNotBlank(text)) {
                scene.put(key, text.toString());
            }
            return;
        }
        if (value != null) {
            scene.put(key, value);
        }
    }

    private static boolean isOwnedByCurrentIdentity(RunSnapshot run) {
        TenantUser current = RequestContextUtils.currentOrNull();
        return current != null && current.tenantId() == run.getTenantId()
                && current.userId() == run.getUserId();
    }

    private static RecoveryView accessFailure(String conversationId, String runId, FactAccessException ex) {
        return switch (ex.reason()) {
            case NOT_FOUND, UNAUTHORIZED -> notFound(conversationId, runId);
            case EXPIRED -> new RecoveryView(RecoveryOutcome.EXPIRED, null, conversationId, runId, 0L,
                    List.of(), Map.of(), List.of());
            case PURGING -> new RecoveryView(RecoveryOutcome.PURGING, null, conversationId, runId, 0L,
                    List.of(), Map.of(), List.of());
            case SCHEMA_UNSUPPORTED, STALE_EPOCH, CONFLICT, VERSION_MISMATCH, STALE_CARD -> {
                log.warn("recovery fact access failed conversationId={} runId={} reason={}",
                        conversationId, runId, ex.reason(), ex);
                yield unavailable(conversationId, runId);
            }
        };
    }

    private static RecoveryView unavailableAndWarn(String conversationId, String runId, String operation,
                                                   RuntimeException ex) {
        log.warn("recovery read failed conversationId={} runId={} operation={}",
                conversationId, runId, operation, ex);
        return unavailable(conversationId, runId);
    }

    private static RecoveryView unavailable(String conversationId, String runId) {
        return new RecoveryView(RecoveryOutcome.UNAVAILABLE, null, conversationId, runId, 0L,
                List.of(), Map.of(), List.of());
    }

    private static RecoveryView notFound(String conversationId, String runId) {
        return new RecoveryView(RecoveryOutcome.NOT_FOUND, null, conversationId, runId, 0L,
                List.of(), Map.of(), List.of());
    }
}
