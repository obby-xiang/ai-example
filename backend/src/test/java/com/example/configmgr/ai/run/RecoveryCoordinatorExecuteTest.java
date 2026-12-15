package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d-f：RecoveryCoordinator.execute / executeContinuation 的编排契约。
 *
 * <p>覆盖 APPROVE/REJECT/CANCEL 三态、版本/陈旧卡、claim 占用、业务幂等、同 turn 新建与驱动、
 * 以及 continuation 只允许前端结果/超时且不得被普通读路径触发。
 */
class RecoveryCoordinatorExecuteTest {

    private static final String CID = "conv-b3d-f";

    private static final String OLD_RUN = TestRunIds.of(CID, "old-run");

    private static final String TURN = "turn-b3d-f";

    private static final String CARD = "tool:call-1";

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final RunStore runs = mock(RunStore.class);

    private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

    private final com.example.configmgr.ai.gate.SpToolCallingManager tools =
            mock(com.example.configmgr.ai.gate.SpToolCallingManager.class);

    private final ResilientChatService chat = mock(ResilientChatService.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AtomicReference<RunSnapshot> storedRun = new AtomicReference<>();

    private final ClaimToken token = new ClaimToken("owner-1", 5L, Instant.now());

    private RecoveryCoordinator coordinator;

    private ConversationTerminalKernel terminalKernel;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.coordinator = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.tools, this.chat);
        this.coordinator.setDriveExecutor(Runnable::run);
        injectTerminalKernel(this.coordinator);
        this.storedRun.set(run(RunSnapshot.SUSPENDED));
        when(this.runs.instanceId()).thenReturn("inst-f");
        when(this.runs.get(anyString())).thenAnswer(invocation -> {
            String requested = invocation.getArgument(0);
            if (OLD_RUN.equals(requested)) {
                return this.storedRun.get();
            }
            RunSnapshot existing = run(RunSnapshot.RUNNING);
            existing.setRunId(requested);
            existing.setTurnId(TURN);
            return existing;
        });
        when(this.runs.isWritePermitted(eq(OLD_RUN), eq(this.token), anyString())).thenReturn(true);
        when(this.runs.save(any(RunSnapshot.class), any(ClaimToken.class))).thenAnswer(invocation -> {
            this.storedRun.set(invocation.getArgument(0));
            return true;
        });
        when(this.claims.tryClaim(any())).thenReturn(Optional.of(this.token));
        when(this.claims.release(eq(CID), eq(this.token))).thenReturn(true);
        when(this.facts.load(CID)).thenReturn(snapshot(originalTurn()));
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card(PendingStatus.PENDING, 3)));
        when(this.facts.currentEpoch(CID)).thenReturn(3L);
        when(this.facts.closeCard(eq(CID), eq(CARD), any(PendingStatus.class), eq(3L), eq(3)))
                .thenReturn(4L);
        when(this.facts.closeCard(eq(CID), eq(CARD), any(PendingStatus.class), eq(3L), eq(3), eq(this.token)))
                .thenReturn(4L);
        when(this.facts.replaceTurn(eq(CID), any())).thenReturn(4L);
        when(this.facts.replaceTurn(eq(CID), any(), eq(this.token))).thenReturn(4L);
        when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class),
                org.mockito.ArgumentMatchers.nullable(com.example.configmgr.export.filter.ExportJobInput.class)))
                .thenReturn("tool-result");
        PendingToolCall pending = pending();
        when(this.runs.pending(OLD_RUN, "call-1")).thenReturn(pending);
        when(this.runs.tryApplyDecision(eq(OLD_RUN), any(PendingToolCall.class), eq(this.token)))
                .thenReturn(new RunStore.DecisionClaim(true, "APPROVED"));
        when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class)))
                .thenReturn("tool-result");
        when(this.tools.recoveryPrompt(anyString(), anyString())).thenReturn(new Prompt("recovery"));
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean()))
                .thenAnswer(invocation -> {
                    String newRunId = invocation.getArgument(1);
                    RunSnapshot created = run(RunSnapshot.RUNNING);
                    created.setRunId(newRunId);
                    created.setTurnId(TURN);
                    return created;
                });
        when(this.chat.buildProjection(eq(CID), any(), eq(true), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(new ModelProjection("", List.of(new ProjectionMessage("user", "original user")),
                        List.of()));
        when(this.chat.emitterFor(anyString())).thenReturn(this.emitter);
        // REJECT 的 done 归档默认成功；需要其它结局的用例单独覆盖。
        when(this.emitter.doneWithOutcome(anyMap(), any(), anyMap(), any()))
                .thenReturn(SseChatEmitter.TerminalEmitOutcome.APPENDED);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private void injectTerminalKernel(RecoveryCoordinator target) {
        ConversationTerminalKernel kernel = mock(ConversationTerminalKernel.class);
        when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                anyString())).thenAnswer(invocation -> {
                    RunSnapshot run = invocation.getArgument(0);
                    ClaimToken claim = invocation.getArgument(1);
                    String status = invocation.getArgument(2);
                    if (!this.runs.isWritePermitted(run.getRunId(), claim, "recovery terminal")) {
                        return ConversationTerminalKernel.Result.unavailable();
                    }
                    run.setStatus(status);
                    return this.runs.save(run, claim) ? ConversationTerminalKernel.Result.success()
                            : ConversationTerminalKernel.Result.unavailable();
                });
        when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                anyString(), anyMap())).thenAnswer(invocation -> {
                    RunSnapshot run = invocation.getArgument(0);
                    ClaimToken claim = invocation.getArgument(1);
                    String status = invocation.getArgument(2);
                    if (!this.runs.isWritePermitted(run.getRunId(), claim, "recovery terminal")) {
                        return ConversationTerminalKernel.Result.unavailable();
                    }
                    run.setStatus(status);
                    return this.runs.save(run, claim) ? ConversationTerminalKernel.Result.success()
                            : ConversationTerminalKernel.Result.unavailable();
                });
        this.terminalKernel = kernel;
        org.springframework.test.util.ReflectionTestUtils.setField(target, "terminalKernel", kernel);
    }

    private void stubTerminalLease(String runId) {
        LeaseService.Lease lease = new LeaseService.Lease("lease-" + runId, 1L, "owner-lease", true);
        when(this.runs.acquireRunLease(runId)).thenReturn(
                new LeaseService.AcquireResult(LeaseService.AcquireOutcome.ACQUIRED, lease, true));
    }

    @Test
    void executeApproveClosesOldRunDoneAndCreatesSameTurnNewRun() {
        org.mockito.ArgumentCaptor<SseChatEmitter> out = org.mockito.ArgumentCaptor.forClass(SseChatEmitter.class);

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("APPROVED");
        assertThat(result.newRunId()).isNotBlank().isNotEqualTo(OLD_RUN);
        verify(this.runs).save(org.mockito.ArgumentMatchers.argThat(run -> RunSnapshot.DONE.equals(run.getStatus())),
                eq(this.token));
        verify(this.runs).createWithTurnId(eq(TURN), eq(result.newRunId()), eq(CID), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
        verify(this.chat).driveResumed(eq(result.newRunId()), eq(CID), any(), any(), out.capture());
        assertThat(out.getValue()).as("APPROVED 驱动必须使用真实 emitter").isNotNull();
        verify(this.claims).release(CID, this.token);
    }

    @Test
    void executeApproveSettlesToolOnceAndDoesNotReplayIt() {
        RecoveryExecutionResult first = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card(PendingStatus.APPROVED, 3)));
        RunSnapshot settledNewRun = run(RunSnapshot.DONE);
        settledNewRun.setRunId(first.newRunId());
        when(this.runs.get(first.newRunId())).thenReturn(settledNewRun);

        RecoveryExecutionResult retry = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(retry.outcome()).isEqualTo("ALREADY_SETTLED");
        verify(this.tools, org.mockito.Mockito.times(1)).resolvePending(eq(OLD_RUN), any(Prompt.class),
                any(PendingToolCall.class), any());
        verify(this.chat, org.mockito.Mockito.times(1)).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void executeApproveRetryUsesBusinessIdempotency() {
        RecoveryExecutionResult first = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card(PendingStatus.APPROVED, 3)));
        RunSnapshot settledNewRun = run(RunSnapshot.DONE);
        settledNewRun.setRunId(first.newRunId());
        when(this.runs.get(first.newRunId())).thenReturn(settledNewRun);
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean()))
                .thenThrow(new IllegalStateException("already exists"));

        RecoveryExecutionResult retry = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(retry.outcome()).isEqualTo("ALREADY_SETTLED");
        verify(this.tools, org.mockito.Mockito.times(1)).resolvePending(eq(OLD_RUN), any(Prompt.class),
                any(PendingToolCall.class), any());
    }

    @Test
    void approveDriveFailureThenRetryContinuesNewRunWithoutAlreadySettled() {
        java.util.concurrent.atomic.AtomicInteger drives = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            if (drives.incrementAndGet() <= 2) {
                throw new AiStateUnavailableException("drive down");
            }
            return null;
        }).when(this.chat).driveResumed(anyString(), anyString(), any(), any(), any());

        RecoveryExecutionResult first = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        assertThat(first.outcome()).isEqualTo("APPROVED");
        assertThat(drives.get()).as("首次派发失败后有界重试一次").isEqualTo(2);

        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card(PendingStatus.APPROVED, 3)));
        when(this.runs.get(first.newRunId())).thenReturn(run(RunSnapshot.RUNNING));
        RecoveryExecutionResult second = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(second.outcome()).as("首次 drive 失败后重试必须继续驱动，不得判 ALREADY_SETTLED")
                .isEqualTo("APPROVED");
        assertThat(drives.get()).as("第二次 execute 再驱动一次").isEqualTo(3);
        verify(this.tools, org.mockito.Mockito.times(1)).resolvePending(eq(OLD_RUN), any(Prompt.class),
                any(PendingToolCall.class), any());
    }

    @Test
    void approveForwardsInputAndUsesSameClaimForTerminalCommit() {
        com.example.configmgr.export.filter.ExportJobInput input =
                mock(com.example.configmgr.export.filter.ExportJobInput.class);
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3, null, null, input));

        verify(this.tools).resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class), eq(input));
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.DONE),
                captor.capture(), anyString());
        assertThat(captor.getValue().messages().stream().flatMap(message -> message.parts().stream())
                .filter(part -> "tool_result".equals(part.kind()))
                .map(PartFact::payload))
                .contains("tool-result");
        verify(this.facts, never()).replaceTurn(anyString(), any(), any());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
    }

    @Test
    void newRunContextIsRegisteredBeforeCreate() {
        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(this.runs);
        inOrder.verify(this.runs).registerExecutionContext(org.mockito.ArgumentMatchers.argThat(
                context -> result.newRunId().equals(context.runId())));
        inOrder.verify(this.runs).createWithTurnId(eq(TURN), eq(result.newRunId()), eq(CID), any(), any(), any(),
                any(), anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
    }

    @Test
    void rejectForwardsUserReason() {
        this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.REJECT, 3, "不要执行", null, null));

        org.mockito.ArgumentCaptor<PendingToolCall> captor =
                org.mockito.ArgumentCaptor.forClass(PendingToolCall.class);
        verify(this.runs).tryApplyDecision(eq(OLD_RUN), captor.capture(), eq(this.token));
        assertThat(captor.getValue().getReason()).isEqualTo("不要执行");
        assertThat(captor.getValue().getCode()).isEqualTo(ToolOutcome.CODE_REJECTED);
    }

    @Test
    void executeRejectWritesModelResultWithoutToolOrNewRun() {
        when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class)))
                .thenReturn("用户拒绝");
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.REJECT, 3));

        assertThat(result.outcome()).isEqualTo("REJECTED");
        verify(this.tools).resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class));
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.DONE),
                captor.capture(), anyString(), eq(Map.of(CARD, PendingStatus.REJECTED)));
        assertThat(captor.getValue().messages().stream().flatMap(message -> message.parts().stream())
                .filter(part -> "tool_result".equals(part.kind()))
                .map(PartFact::payload))
                .contains("用户拒绝");
        verify(this.emitter).doneWithOutcome(
                org.mockito.ArgumentMatchers.argThat(usage -> usage.isEmpty()),
                eq("model-x"),
                org.mockito.ArgumentMatchers.argThat(extra -> Boolean.FALSE.equals(extra.get("userStopped"))
                        && Boolean.FALSE.equals(extra.get("cancelled"))),
                org.mockito.ArgumentMatchers.isNull());
        verify(this.runs, never()).createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.runs).save(org.mockito.ArgumentMatchers.argThat(run -> RunSnapshot.DONE.equals(run.getStatus())),
                eq(this.token));
    }

    @Test
    void executeRejectLeavesOldRunDone() {
        this.coordinator.execute(CID, OLD_RUN, new ResumeCommand(CARD, ResumeDecision.REJECT, 3));

        verify(this.runs).save(org.mockito.ArgumentMatchers.argThat(run ->
                RunSnapshot.DONE.equals(run.getStatus()) && !RunSnapshot.CANCELLED.equals(run.getStatus())),
                eq(this.token));
    }

    /**
     * DONE 且卡已 REJECTED 的重试是幂等 ALREADY_SETTLED：终态与终帧已由同一 TerminalCommit 落定，
     * 不再补写任何业务数据或重复发射终帧。
     */
    @Test
    void retryRejectAlreadySettledReturnsAlreadySettledWithoutWritesOrEmitter() {
        stubRetryRejectAlreadySettled();

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.REJECT, 3));

        assertThat(result.outcome()).isEqualTo("ALREADY_SETTLED");
        assertThat(result.cardStatus()).isEqualTo(PendingStatus.REJECTED);
        verify(this.emitter, never()).doneWithOutcome(anyMap(), any(), anyMap(), any());
        verifyRejectRetryHasNoSettlementWrites();
    }

    private void stubRetryRejectAlreadySettled() {
        this.storedRun.set(run(RunSnapshot.DONE));
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card(PendingStatus.REJECTED, 3)));
    }

    private void verifyRejectRetryHasNoSettlementWrites() {
        verify(this.tools, never()).resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class));
        verify(this.tools, never()).resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class), any());
        verify(this.facts, never()).replaceTurn(anyString(), any());
        verify(this.facts, never()).replaceTurn(anyString(), any(), any());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
        verify(this.runs, never()).save(any());
        verify(this.runs, never()).save(any(), any());
        verify(this.runs, never()).tryApplyDecision(anyString(), any(PendingToolCall.class), any());
        verify(this.runs, never()).createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.claims).release(CID, this.token);
    }

    @Test
    void executeCancelIsDistinctFromReject() {
        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.CANCEL, 3));

        assertThat(result.outcome()).isEqualTo("CANCELLED");
        verify(this.tools, never()).resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class));
        verify(this.runs, never()).createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
        verify(this.runs).save(org.mockito.ArgumentMatchers.argThat(run ->
                RunSnapshot.CANCELLED.equals(run.getStatus())), eq(this.token));
    }

    @Test
    void approveCommitsSettledFinalTurnInlineWithoutReplaceTurnOrCloseCardPrewrite() {
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("APPROVED");
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.DONE),
                captor.capture(), eq("inst-f"));
        TurnFact finalTurn = captor.getValue();
        assertThat(finalTurn.turnId()).isEqualTo(TURN);
        List<PartFact> parts = finalTurn.messages().stream().flatMap(message -> message.parts().stream()).toList();
        assertThat(parts).filteredOn(part -> "tool_result".equals(part.kind()))
                .extracting(PartFact::payload)
                .anySatisfy(payload -> assertThat(payload).isEqualTo("tool-result"))
                .anySatisfy(payload -> assertThat(payload).isEqualTo("old-result-2"));
        verify(this.facts, never()).replaceTurn(anyString(), any());
        verify(this.facts, never()).replaceTurn(anyString(), any(), any());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
    }

    @Test
    void rejectCommitsSettledFinalTurnInlineWithoutReplaceTurnOrCloseCardPrewrite() {
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.REJECT, 3));

        assertThat(result.outcome()).isEqualTo("REJECTED");
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.DONE),
                captor.capture(), anyString(), anyMap());
        TurnFact finalTurn = captor.getValue();
        List<PartFact> parts = finalTurn.messages().stream().flatMap(message -> message.parts().stream()).toList();
        assertThat(parts).filteredOn(part -> "tool_result".equals(part.kind()))
                .extracting(PartFact::payload)
                .anySatisfy(payload -> assertThat(payload).isEqualTo("tool-result"));
        verify(this.facts, never()).replaceTurn(anyString(), any());
        verify(this.facts, never()).replaceTurn(anyString(), any(), any());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
    }

    @Test
    void cancelCommitsThroughTerminalKernelWithoutCardPrewrite() {
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.CANCEL, 3));

        assertThat(result.outcome()).isEqualTo("CANCELLED");
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.CANCELLED),
                captor.capture(), eq("inst-f"));
        assertThat(captor.getValue().status()).isEqualTo(RunSnapshot.CANCELLED);
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
        verify(this.facts, never()).replaceTurn(anyString(), any());
        verify(this.facts, never()).replaceTurn(anyString(), any(), any());
    }

    @Test
    void stopRequiresLeaseAndClaimAndCommitsCancelledThroughTerminalKernel() {
        this.storedRun.set(run(RunSnapshot.SUSPENDED));
        stubTerminalLease(OLD_RUN);
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        RecoveryExecutionResult result = this.coordinator.stop(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("CANCELLED");
        verify(this.runs).acquireRunLease(OLD_RUN);
        verify(this.claims).tryClaim(any());
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.CANCELLED),
                captor.capture(), eq("owner-lease"));
        assertThat(captor.getValue().status()).isEqualTo(RunSnapshot.CANCELLED);
        verify(this.runs).registerExecutionContext(any(RunExecutionContext.class));
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
        assertThat(this.storedRun.get().getStatus()).isEqualTo(RunSnapshot.CANCELLED);
    }

    @Test
    void stopClaimHeldReturnsClaimHeldWithoutTerminalCommit() {
        this.storedRun.set(run(RunSnapshot.SUSPENDED));
        stubTerminalLease(OLD_RUN);
        when(this.claims.tryClaim(any())).thenReturn(Optional.empty());

        RecoveryExecutionResult result = this.coordinator.stop(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("CLAIM_HELD");
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString());
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString(), anyMap());
        verify(this.runs, never()).save(any(), any());
    }

    @Test
    void stopLeaseHeldElsewhereReturnsClaimHeldWithoutClaimOrCommit() {
        this.storedRun.set(run(RunSnapshot.SUSPENDED));
        when(this.runs.acquireRunLease(OLD_RUN)).thenReturn(new LeaseService.AcquireResult(
                LeaseService.AcquireOutcome.HELD_ELSEWHERE, null));

        RecoveryExecutionResult result = this.coordinator.stop(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("CLAIM_HELD");
        verify(this.claims, never()).tryClaim(any());
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString());
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString(), anyMap());
    }

    @Test
    void expireCommitsExpiredThroughTerminalKernelWithLeaseAndClaim() {
        this.storedRun.set(run(RunSnapshot.RUNNING));
        stubTerminalLease(OLD_RUN);
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        RecoveryExecutionResult result = this.coordinator.expire(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("EXPIRED");
        verify(this.runs).acquireRunLease(OLD_RUN);
        verify(this.claims).tryClaim(any());
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq("EXPIRED"),
                captor.capture(), eq("owner-lease"));
        assertThat(captor.getValue().status()).isEqualTo("EXPIRED");
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
        assertThat(this.storedRun.get().getStatus()).isEqualTo("EXPIRED");
    }

    @Test
    void expireClaimHeldReturnsClaimHeldWithoutTerminalCommit() {
        this.storedRun.set(run(RunSnapshot.RUNNING));
        stubTerminalLease(OLD_RUN);
        when(this.claims.tryClaim(any())).thenReturn(Optional.empty());

        RecoveryExecutionResult result = this.coordinator.expire(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("CLAIM_HELD");
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString());
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString(), anyMap());
        verify(this.runs, never()).save(any(), any());
    }

    @Test
    void newRunAppendDoesNotDuplicateUserOrToolCall() {
        org.mockito.ArgumentCaptor<TurnFact> captor = org.mockito.ArgumentCaptor.forClass(TurnFact.class);

        this.coordinator.execute(CID, OLD_RUN, new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.DONE),
                captor.capture(), anyString());
        TurnFact turn = captor.getValue();
        assertThat(turn.turnId()).isEqualTo(TURN);
        assertThat(turn.messages().stream().filter(message -> "user".equals(message.role())).count())
                .as("原 turn 的 user 消息不得被合成追加").isEqualTo(1);
        List<PartFact> parts = turn.messages().stream().flatMap(message -> message.parts().stream()).toList();
        assertThat(parts).filteredOn(part -> "tool_call".equals(part.kind())).hasSize(2);
        assertThat(turn.messages()).anySatisfy(message ->
                assertThat(message.metadata()).containsEntry("reasoning", "reasoning-body"));
        assertThat(parts).filteredOn(part -> "tool_result".equals(part.kind()))
                .extracting(PartFact::payload)
                .anySatisfy(payload -> assertThat(payload).isEqualTo("tool-result"))
                .anySatisfy(payload -> assertThat(payload).isEqualTo("old-result-2"));
    }

    @Test
    void executeVersionMismatchAndStaleMapBusinessOutcomes() {
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card(PendingStatus.PENDING, 9)));
        RecoveryExecutionResult mismatch = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        assertThat(mismatch.outcome()).isEqualTo("VERSION_MISMATCH");

        when(this.facts.listPendingFacts(CID)).thenReturn(List.of());
        RecoveryExecutionResult stale = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        assertThat(stale.outcome()).isEqualTo("STALE_CARD");
        verify(this.claims, never()).tryClaim(any());
    }

    @Test
    void executeClaimHeldHasNoSideEffects() {
        when(this.claims.tryClaim(any())).thenReturn(Optional.empty());

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("CLAIM_HELD");
        verify(this.runs, never()).save(any(), any());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.tools, never()).resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class));
    }

    @Test
    void executeContinuationAfterFrontendResultKeepsSameRun() {
        org.mockito.ArgumentCaptor<SseChatEmitter> out = org.mockito.ArgumentCaptor.forClass(SseChatEmitter.class);

        RecoveryExecutionResult result = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-result-1");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.chat).driveResumed(eq(OLD_RUN), eq(CID), any(), any(), out.capture());
        assertThat(out.getValue()).as("FRONTEND_RESULT continuation 必须使用真实 emitter").isNotNull();
        verify(this.runs, never()).createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
        verify(this.claims).release(CID, this.token);
    }

    @Test
    void executeContinuationAfterFrontendTimeoutKeepsUnknown() {
        org.mockito.ArgumentCaptor<SseChatEmitter> out = org.mockito.ArgumentCaptor.forClass(SseChatEmitter.class);

        RecoveryExecutionResult result = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT, "dispatch-timeout-1");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.chat).driveResumed(eq(OLD_RUN), eq(CID), any(), any(), out.capture());
        assertThat(out.getValue()).as("FRONTEND_TIMEOUT 也必须使用真实 emitter").isNotNull();
        verify(this.claims).release(CID, this.token);
    }

    @Test
    void driveExecutorMissingOrSaturatedReturnsUnavailableWithoutSyncDrive() {
        RecoveryCoordinator noExecutor = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.tools, this.chat);
        injectTerminalKernel(noExecutor);
        RecoveryExecutionResult missing = noExecutor.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(missing.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(missing.code()).isEqualTo("DRIVE_EXECUTOR_UNAVAILABLE");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.claims, org.mockito.Mockito.atLeastOnce()).release(CID, this.token);
        // executor 缺失：旧 run 上下文 + 新 run 上下文各清理一次。
        verify(this.runs, org.mockito.Mockito.times(2)).clearExecutionContext(anyString(), eq(this.token));
        org.mockito.Mockito.clearInvocations(this.runs, this.claims);

        this.coordinator.setDriveExecutor(task -> {
            throw new java.util.concurrent.RejectedExecutionException("saturated");
        });
        RecoveryExecutionResult saturated = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(saturated.outcome()).isEqualTo("UNAVAILABLE");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        // 饱和：旧 run 一次；新 run 由 dispatch 拒绝与 approve 失败分支各清一次（幂等），共 3 次。
        verify(this.runs, org.mockito.Mockito.times(3)).clearExecutionContext(anyString(), eq(this.token));
        verify(this.claims, org.mockito.Mockito.atLeastOnce()).release(CID, this.token);
    }

    @Test
    void refreshReconnectAndHistoryNeverExecuteContinuation() {
        this.coordinator.resume(CID, OLD_RUN, null);
        this.coordinator.stop(CID, OLD_RUN);
        this.coordinator.expire(CID, OLD_RUN);

        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    /**
     * SpTool 的输入校验失败（抛异常或落成 blocked/PRECHECK_UNAVAILABLE）必须返回 UNAVAILABLE：
     * 卡不得关成 APPROVED、旧 run 不得 DONE、不得创建并驱动新 run。
     */
    @Test
    void approveInputValidationFailureStaysUnavailableWithoutClosingCardDoneOrNewRun() {
        when(this.runs.pending(OLD_RUN, "call-1")).thenAnswer(invocation -> pending());
        com.example.configmgr.export.filter.ExportJobInput input =
                mock(com.example.configmgr.export.filter.ExportJobInput.class);

        when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class), eq(input)))
                .thenThrow(new IllegalStateException("edited export input invalid"));
        RecoveryExecutionResult thrown = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3, null, null, input));

        assertThat(thrown.outcome()).as("校验异常必须映射为 UNAVAILABLE").isEqualTo("UNAVAILABLE");
        assertNoApprovalSideEffects();

        when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class), eq(input)))
                .thenAnswer(invocation -> {
                    PendingToolCall blocked = invocation.getArgument(2);
                    blocked.setStatus(PendingToolCall.BLOCKED);
                    blocked.setOutcome(ToolOutcome.BLOCKED.wire());
                    blocked.setCode(ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
                    blocked.setExecuted(false);
                    return "precheck unavailable";
                });
        RecoveryExecutionResult blocked = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3, null, null, input));

        assertThat(blocked.outcome()).as("校验失败落成 blocked 时不得转成 APPROVED")
                .isEqualTo("UNAVAILABLE");
        assertNoApprovalSideEffects();
    }

    /**
     * 人工等待（{@link RunParkedException}）是正常控制信号：异步 drive 不得重试、不得 WARN，
     * 但 finally 仍要清理执行上下文与 claim。
     */
    @Test
    void parkSignalFromDriveIsNotRetriedAndStillCleansContextAndClaim() {
        org.mockito.Mockito.doThrow(new RunParkedException(OLD_RUN, "call-1", "CONFIRM"))
                .when(this.chat).driveResumed(anyString(), anyString(), any(), any(), any());

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("APPROVED");
        assertThat(result.newRunId()).isNotBlank();
        verify(this.chat, org.mockito.Mockito.times(1))
                .driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.runs).clearExecutionContext(eq(result.newRunId()), eq(this.token));
        verify(this.claims).release(CID, this.token);
    }

    /**
     * 权威快照已是终态时，continuation（结果/超时两种来源）必须返回 ALREADY_TERMINAL 且不派发。
     */
    @Test
    void continuationOnTerminalRunIsAlreadyTerminalAndNeverDrives() {
        this.storedRun.set(run(RunSnapshot.DONE));

        RecoveryExecutionResult result = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-terminal-result");
        RecoveryExecutionResult timeout = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT, "dispatch-terminal-timeout");

        assertThat(result.outcome()).isEqualTo("ALREADY_TERMINAL");
        assertThat(result.code()).isEqualTo(RunSnapshot.DONE);
        assertThat(timeout.outcome()).isEqualTo("ALREADY_TERMINAL");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.claims, never()).tryClaim(any());
    }

    /**
     * run 读取失败是 UNAVAILABLE，不得折叠成 NOT_FOUND（继续/停止/到期共用同一加载口）。
     */
    @Test
    void runReadFailureIsUnavailableNotNotFound() {
        when(this.runs.get(OLD_RUN)).thenThrow(new AiStateUnavailableException("redis read down"));

        RecoveryExecutionResult continuation = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-read-failure");
        RecoveryExecutionResult stopped = this.coordinator.stop(CID, OLD_RUN);
        RecoveryExecutionResult expired = this.coordinator.expire(CID, OLD_RUN);

        assertThat(continuation.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(stopped.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(expired.outcome()).isEqualTo("UNAVAILABLE");
        verify(this.claims, never()).tryClaim(any());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    /**
     * 到期收敛必须先取得 run lease：租约不可用是 UNAVAILABLE，不得取 claim、提交终态或预写卡。
     */
    @Test
    void expireWithoutLeaseIsUnavailableAndNeverCommits() {
        this.storedRun.set(run(RunSnapshot.RUNNING));
        when(this.runs.acquireRunLease(OLD_RUN)).thenReturn(new LeaseService.AcquireResult(
                LeaseService.AcquireOutcome.UNAVAILABLE, null));

        RecoveryExecutionResult result = this.coordinator.expire(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("LEASE_UNAVAILABLE");
        verify(this.claims, never()).tryClaim(any());
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString());
        verify(this.terminalKernel, never()).tryCommit(any(), any(), anyString(), any(), anyString(), anyMap());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
    }

    /**
     * 旧 run 注册失败也必须归还 claim（注册纳入 try/finally 所有权）：release 恰好一次，不驱动。
     */
    @Test
    void executeRegistrationFailureReleasesClaimOnce() {
        org.mockito.Mockito.doThrow(new AiStateUnavailableException("register down"))
                .when(this.runs).registerExecutionContext(any());

        assertThatThrownBy(() -> this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3)))
                .isInstanceOf(AiStateUnavailableException.class);

        verify(this.claims, org.mockito.Mockito.times(1)).release(CID, this.token);
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    /**
     * 新 run 注册后创建失败：新旧上下文都必须清理，claim 只释放一次，不驱动。
     */
    @Test
    void newRunCreateFailureClearsOldAndNewContextAndReleasesOnce() {
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean()))
                .thenThrow(new AiStateUnavailableException("create down"));

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        verify(this.runs).clearExecutionContext(eq(OLD_RUN), eq(this.token));
        verify(this.runs).clearExecutionContext(
                org.mockito.ArgumentMatchers.argThat(id -> !OLD_RUN.equals(id)), eq(this.token));
        verify(this.claims, org.mockito.Mockito.times(1)).release(CID, this.token);
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    /**
     * continuation 只接受 SUSPENDED：RUNNING 返回不可重试 NOT_SUSPENDED，且不取 claim、不驱动。
     */
    @Test
    void continuationOnRunningRunIsNotSuspendedWithoutClaimOrDrive() {
        this.storedRun.set(run(RunSnapshot.RUNNING));

        RecoveryExecutionResult result = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-running");

        assertThat(result.outcome()).isEqualTo("NOT_SUSPENDED");
        assertThat(result.code()).isEqualTo(RunSnapshot.RUNNING);
        verify(this.claims, never()).tryClaim(any());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    /**
     * 每次重试都复核权威快照：已被别的实例推进为 RUNNING 时不再驱动。
     */
    @Test
    void continuationRetryOnlyDrivesSuspendedRun() {
        when(this.runs.get(OLD_RUN)).thenReturn(run(RunSnapshot.SUSPENDED), run(RunSnapshot.RUNNING));

        RecoveryExecutionResult result = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-retry");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.claims).release(CID, this.token);
    }

    /**
     * APPROVE 的严格 pending 读取失败是 UNAVAILABLE，不得继续批准。
     */
    @Test
    void approvePendingReadFailureIsUnavailable() {
        when(this.runs.pending(OLD_RUN, "call-1"))
                .thenThrow(new AiStateUnavailableException("pending read down"));

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertNoApprovalSideEffects();
    }

    /**
     * REJECT 的严格 pending 读取失败是 UNAVAILABLE，不得继续拒绝结算。
     */
    @Test
    void rejectPendingReadFailureIsUnavailable() {
        when(this.runs.pending(OLD_RUN, "call-1"))
                .thenThrow(new AiStateUnavailableException("pending read down"));

        RecoveryExecutionResult result = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.REJECT, 3));

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        verify(this.tools, never()).resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class));
        verify(this.runs, never()).save(any(), any());
    }

    /**
     * 严格读取确定缺失才是 NOT_FOUND（APPROVE/REJECT 同口径）。
     */
    @Test
    void missingPendingIsNotFoundForApproveAndReject() {
        when(this.runs.pending(OLD_RUN, "call-1")).thenReturn(null);

        RecoveryExecutionResult approve = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
        RecoveryExecutionResult reject = this.coordinator.execute(CID, OLD_RUN,
                new ResumeCommand(CARD, ResumeDecision.REJECT, 3));

        assertThat(approve.outcome()).isEqualTo("NOT_FOUND");
        assertThat(reject.outcome()).isEqualTo("NOT_FOUND");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    private void assertNoApprovalSideEffects() {
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
        verify(this.runs, never()).save(
                org.mockito.ArgumentMatchers.argThat(run -> RunSnapshot.DONE.equals(run.getStatus())), any());
        verify(this.runs, never()).createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    private static ConversationSnapshot snapshot(TurnFact turn) {
        Instant now = Instant.now();
        return new ConversationSnapshot(CID, 1L, 101L, now, now, now, "ACTIVE", 1, 3L,
                List.of(turn), null, List.of(), false);
    }

    private static TurnFact originalTurn() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoning", "reasoning-body");
        metadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-1");
        Map<String, Object> secondMetadata = new LinkedHashMap<>();
        secondMetadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-2");
        String firstPartId = TURN + ":m2:tool:1";
        String secondPartId = TURN + ":m3:tool:1";
        return new TurnFact(TURN, 1L, 3L, "req-old", Instant.now(), RunSnapshot.DONE, List.of(
                new MessageFact("m-user", 1L, "user", "FINAL",
                        List.of(new PartFact("p-user", 1, "text", "原始请求"))),
                new MessageFact("m-assistant-1", 2L, "assistant", "FINAL", List.of(
                        new PartFact("p-reasoning", 1, "reasoning", "reasoning-body"),
                        new PartFact(firstPartId, 2, "tool_call", "call-1")), metadata),
                new MessageFact("m-tool-1", 2L, "tool", "FINAL",
                        List.of(new PartFact(firstPartId, 1, "tool_result", "old-result-1")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-1")),
                new MessageFact("m-assistant-2", 3L, "assistant", "FINAL",
                        List.of(new PartFact(secondPartId, 1, "tool_call", "call-2")), secondMetadata),
                new MessageFact("m-tool-2", 3L, "tool", "FINAL",
                        List.of(new PartFact(secondPartId, 1, "tool_result", "old-result-2")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-2"))));
    }

    private RunSnapshot run(String status) {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(OLD_RUN);
        run.setTurnId(TURN);
        run.setSessionId(CID);
        run.setTenantId(1L);
        run.setUserId(101L);
        run.setStatus(status);
        run.setRequestText("请求");
        run.setClientRequestId("req-old");
        run.setCreatedAtMs(1_000L);
        run.setProviderId(7L);
        run.setModelId("model-x");
        run.freezeParams(new RunSnapshot.FrozenParams(null, null, 4096, false));
        return run;
    }

    private static PendingCardFact card(PendingStatus status, int version) {
        return new PendingCardFact(CARD, "TOOL", OLD_RUN, TURN, 1, version, status, null, "call-1",
                Instant.now().toEpochMilli());
    }

    private static PendingToolCall pending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-1");
        pending.setName("tool-x");
        pending.setStatus(PendingToolCall.PENDING);
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("{}");
        return pending;
    }
}
