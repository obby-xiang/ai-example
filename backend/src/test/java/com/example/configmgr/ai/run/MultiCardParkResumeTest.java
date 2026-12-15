package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>多卡 park 之后的新版本化链</b>：每张卡各自走一次
 * {@link RecoveryCoordinator#execute}，每张只结算一次；未决卡保持 PENDING 且不被结算或驱动；
 * 取消只收敛目标卡与 run，不驱动模型，也不"提升"同批另一张卡。
 *
 * <p>旧 {@code ResumeService.resume} 的一次性批结算已被删除；本类按新入口重写，
 * 保留"多卡恰好一次 / 未决保持 / 取消不驱动"三个核心断言。
 */
class MultiCardParkResumeTest {

    private static final String SESSION_ID = "s-multi-card";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "multi-card");

    private static final String TURN = "turn-multi-card";

    private static final String CALL_1 = "call-1";

    private static final String CALL_2 = "call-2";

    private static final String CARD_1 = "tool:" + CALL_1;

    private static final String CARD_2 = "tool:" + CALL_2;

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final RunStore runs = mock(RunStore.class);

    private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

    private final SpToolCallingManager tools = mock(SpToolCallingManager.class);

    private final ResilientChatService chat = mock(ResilientChatService.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AtomicReference<RunSnapshot> storedRun = new AtomicReference<>();

    private final ClaimToken token = new ClaimToken("owner-multi", 5L, Instant.now());

    private final PendingToolCall pending1 = pending(CALL_1);

    private final PendingToolCall pending2 = pending(CALL_2);

    private RecoveryCoordinator coordinator;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.coordinator = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.tools, this.chat);
        this.coordinator.setDriveExecutor(Runnable::run);
        injectTerminalKernel();
        this.storedRun.set(run(RunSnapshot.SUSPENDED));
        when(this.runs.instanceId()).thenReturn("inst-multi");
        when(this.runs.get(anyString())).thenAnswer(invocation -> {
            String requested = invocation.getArgument(0);
            if (RUN_ID.equals(requested)) {
                return this.storedRun.get();
            }
            RunSnapshot existing = run(RunSnapshot.RUNNING);
            existing.setRunId(requested);
            existing.setTurnId(TURN);
            return existing;
        });
        when(this.runs.isWritePermitted(eq(RUN_ID), eq(this.token), anyString())).thenReturn(true);
        when(this.runs.save(any(RunSnapshot.class), eq(this.token))).thenAnswer(invocation -> {
            this.storedRun.set(invocation.getArgument(0));
            return true;
        });
        when(this.runs.pending(RUN_ID, CALL_1)).thenReturn(this.pending1);
        when(this.runs.pending(RUN_ID, CALL_2)).thenReturn(this.pending2);
        when(this.runs.tryApplyDecision(eq(RUN_ID), any(PendingToolCall.class), eq(this.token)))
                .thenReturn(new RunStore.DecisionClaim(true, PendingToolCall.APPROVED));
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean()))
                .thenAnswer(invocation -> {
                    String newRunId = invocation.getArgument(1);
                    RunSnapshot created = run(RunSnapshot.RUNNING);
                    created.setRunId(newRunId);
                    created.setTurnId(TURN);
                    return created;
                });
        when(this.claims.tryClaim(any())).thenReturn(Optional.of(this.token));
        when(this.claims.release(eq(SESSION_ID), eq(this.token))).thenReturn(true);
        when(this.facts.load(SESSION_ID)).thenReturn(snapshot(originalTurn()));
        when(this.facts.listPendingFacts(SESSION_ID)).thenReturn(List.of(
                card(CARD_1, CALL_1, PendingStatus.PENDING, 1),
                card(CARD_2, CALL_2, PendingStatus.PENDING, 1)));
        when(this.facts.currentEpoch(SESSION_ID)).thenReturn(3L);
        when(this.facts.closeCard(eq(SESSION_ID), anyString(), any(PendingStatus.class), eq(3L), anyInt()))
                .thenReturn(4L);
        when(this.facts.closeCard(eq(SESSION_ID), anyString(), any(PendingStatus.class), eq(3L), anyInt(),
                eq(this.token))).thenReturn(4L);
        when(this.facts.replaceTurn(eq(SESSION_ID), any())).thenReturn(4L);
        when(this.facts.replaceTurn(eq(SESSION_ID), any(), eq(this.token))).thenReturn(4L);
        when(this.tools.resolvePending(eq(RUN_ID), any(), any(PendingToolCall.class), isNull()))
                .thenReturn("已执行");
        when(this.chat.buildProjection(eq(SESSION_ID), any(), eq(true), org.mockito.ArgumentMatchers.isNull()))
                .thenReturn(new ModelProjection("", List.of(new ProjectionMessage("user", "启动两个导入")),
                        List.of()));
        when(this.chat.emitterFor(anyString())).thenReturn(this.emitter);
        when(this.emitter.doneWithOutcome(anyMap(), any(), anyMap(), any()))
                .thenReturn(SseChatEmitter.TerminalEmitOutcome.APPENDED);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private void injectTerminalKernel() {
        ConversationTerminalKernel kernel = mock(ConversationTerminalKernel.class);
        when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                anyString())).thenAnswer(invocation -> fakeCommit(invocation.getArgument(0),
                invocation.getArgument(1), invocation.getArgument(2)));
        when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                anyString(), anyMap())).thenAnswer(invocation -> fakeCommit(invocation.getArgument(0),
                invocation.getArgument(1), invocation.getArgument(2)));
        org.springframework.test.util.ReflectionTestUtils.setField(this.coordinator, "terminalKernel", kernel);
    }

    private ConversationTerminalKernel.Result fakeCommit(RunSnapshot run, ClaimToken claim, String status) {
        if (!this.runs.isWritePermitted(run.getRunId(), claim, "recovery terminal")) {
            return ConversationTerminalKernel.Result.unavailable();
        }
        run.setStatus(status);
        return this.runs.save(run, claim) ? ConversationTerminalKernel.Result.success()
                : ConversationTerminalKernel.Result.unavailable();
    }

    @Test
    void bothApprovedCardsExecuteExactlyOnceEach() {
        execute(CARD_1, ResumeDecision.APPROVE);
        execute(CARD_2, ResumeDecision.APPROVE);

        ArgumentCaptor<PendingToolCall> resolved = ArgumentCaptor.forClass(PendingToolCall.class);
        verify(this.tools, times(2)).resolvePending(eq(RUN_ID), any(), resolved.capture(), isNull());
        assertThat(resolved.getAllValues().stream().map(PendingToolCall::getToolCallId))
                .as("每张卡各执行一次（既不重复执行，也不漏掉任何一张）")
                .containsExactlyInAnyOrder(CALL_1, CALL_2);
        verify(this.chat, times(2)).driveResumed(anyString(), eq(SESSION_ID), any(), any(), any());
        assertThat(this.pending1.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.pending2.getStatus()).isEqualTo(PendingToolCall.APPROVED);
    }

    @Test
    void oneStillPendingCardIsNotSettledOrDriven() {
        execute(CARD_1, ResumeDecision.APPROVE);

        verify(this.tools, times(1)).resolvePending(eq(RUN_ID), any(),
                argThat(pending -> CALL_1.equals(pending.getToolCallId())), isNull());
        verify(this.facts, never()).closeCard(eq(SESSION_ID), eq(CARD_2), any(PendingStatus.class),
                anyLong(), anyInt());
        verify(this.chat, times(1)).driveResumed(anyString(), eq(SESSION_ID), any(), any(), any());
        assertThat(this.pending2.getStatus()).as("未决卡必须保持 PENDING，不得被顺带结算")
                .isEqualTo(PendingToolCall.PENDING);
    }

    @Test
    void rejectedStartExportDoesNotExecuteOrDrive() {
        when(this.runs.tryApplyDecision(eq(RUN_ID), any(PendingToolCall.class), eq(this.token)))
                .thenReturn(new RunStore.DecisionClaim(true, PendingToolCall.REJECTED));

        RecoveryExecutionResult result = execute(CARD_1, ResumeDecision.REJECT);

        assertThat(result.outcome()).isEqualTo("REJECTED");
        assertThat(this.pending1.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        assertThat(this.pending1.isExecuted()).as("拒绝不得执行工具").isFalse();
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.runs).save(argThat(run -> RunSnapshot.DONE.equals(run.getStatus())), eq(this.token));
    }

    @Test
    void cancellingOneCardDoesNotPromoteAnother() {
        RecoveryExecutionResult result = execute(CARD_2, ResumeDecision.CANCEL);

        assertThat(result.outcome()).isEqualTo("CANCELLED");
        assertThat(result.cardId()).isEqualTo(CARD_2);
        verify(this.facts, never()).closeCard(eq(SESSION_ID), eq(CARD_1), any(PendingStatus.class),
                anyLong(), anyInt());
        verify(this.tools, never()).resolvePending(any(), any(), any(), any());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.runs).save(argThat(run -> RunSnapshot.CANCELLED.equals(run.getStatus())), eq(this.token));
    }

    @Test
    void frontendCancelledCardIsAlreadySettledWithoutDriving() {
        when(this.facts.listPendingFacts(SESSION_ID)).thenReturn(List.of(
                card(CARD_1, CALL_1, PendingStatus.CANCELLED, 1)));

        RecoveryExecutionResult result = execute(CARD_1, ResumeDecision.CANCEL);

        assertThat(result.outcome()).isEqualTo("ALREADY_SETTLED");
        verify(this.claims, never()).tryClaim(any());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.tools, never()).resolvePending(any(), any(), any(), any());
    }

    @Test
    void selectDefinitionsCancellationIsAlreadySettledWithoutDriving() {
        when(this.facts.listPendingFacts(SESSION_ID)).thenReturn(List.of(
                new PendingCardFact(CARD_1, "TOOL", RUN_ID, TURN, 1, 1, PendingStatus.CANCELLED, null, CALL_1,
                        Instant.now().toEpochMilli())));

        RecoveryExecutionResult result = execute(CARD_1, ResumeDecision.CANCEL);

        assertThat(result.outcome()).isEqualTo("ALREADY_SETTLED");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
        verify(this.tools, never()).resolvePending(any(), any(), any(), any());
    }

    @Test
    void uploadCancellationIsAlreadySettledWithoutDriving() {
        when(this.facts.listPendingFacts(SESSION_ID)).thenReturn(List.of(
                card(CARD_1, CALL_1, PendingStatus.CANCELLED, 1)));

        RecoveryExecutionResult result = execute(CARD_1, ResumeDecision.CANCEL);

        assertThat(result.outcome()).isEqualTo("ALREADY_SETTLED");
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void timeoutContinuationDrivesSameRunWithRealEmitter() {
        ArgumentCaptor<SseChatEmitter> out = ArgumentCaptor.forClass(SseChatEmitter.class);

        RecoveryExecutionResult result = this.coordinator.executeContinuation(SESSION_ID, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT, "dispatch-timeout");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.chat).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(), any(), out.capture());
        assertThat(out.getValue()).as("FRONTEND_TIMEOUT 也必须使用真实 emitter").isNotNull();
        verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt());
        verify(this.tools, never()).resolvePending(any(), any(), any(), any());
    }

    @Test
    void frontendResultContinuationDrivesSameRunWithRealEmitter() {
        ArgumentCaptor<SseChatEmitter> out = ArgumentCaptor.forClass(SseChatEmitter.class);

        RecoveryExecutionResult result = this.coordinator.executeContinuation(SESSION_ID, RUN_ID,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-result");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.chat).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(), any(), out.capture());
        assertThat(out.getValue()).as("FRONTEND_RESULT 必须使用真实 emitter").isNotNull();
    }

    @Test
    void cancellingTheLastQueuedFormDoesNotDriveOrPromoteAnotherCard() {
        when(this.facts.listPendingFacts(SESSION_ID)).thenReturn(List.of(
                card(CARD_1, CALL_1, PendingStatus.PENDING, 1),
                new PendingCardFact(CARD_2, "TOOL", RUN_ID, TURN, 1, 1, PendingStatus.PENDING, null, CALL_2,
                        Instant.now().toEpochMilli())));

        RecoveryExecutionResult result = execute(CARD_2, ResumeDecision.CANCEL);

        assertThat(result.outcome()).isEqualTo("CANCELLED");
        assertThat(result.cardId()).isEqualTo(CARD_2);
        verify(this.facts, never()).closeCard(eq(SESSION_ID), eq(CARD_1), any(PendingStatus.class),
                anyLong(), anyInt());
        verify(this.tools, never()).resolvePending(any(), any(), any(), any());
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    private RecoveryExecutionResult execute(String cardId, ResumeDecision decision) {
        return this.coordinator.execute(SESSION_ID, RUN_ID, new ResumeCommand(cardId, decision, 1));
    }

    private static RunSnapshot run(String status) {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN_ID);
        run.setTurnId(TURN);
        run.setSessionId(SESSION_ID);
        run.setTenantId(1L);
        run.setUserId(101L);
        run.setStatus(status);
        run.setRequestText("启动两个导入");
        run.setClientRequestId("req-multi");
        run.setCreatedAtMs(1_000L);
        run.setProviderId(7L);
        run.setModelId("model-x");
        run.freezeParams(new RunSnapshot.FrozenParams(null, null, 4096, false));
        return run;
    }

    private static ConversationSnapshot snapshot(TurnFact turn) {
        Instant now = Instant.now();
        return new ConversationSnapshot(SESSION_ID, 1L, 101L, now, now, now, "ACTIVE", 1, 3L,
                List.of(turn), null, List.of(), false);
    }

    private static TurnFact originalTurn() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasoning", "reasoning-body");
        metadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, CALL_1);
        Map<String, Object> secondMetadata = new LinkedHashMap<>();
        secondMetadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, CALL_2);
        String firstPartId = TURN + ":m2:tool:1";
        String secondPartId = TURN + ":m3:tool:1";
        return new TurnFact(TURN, 1L, 3L, "req-multi", Instant.now(), RunSnapshot.DONE, List.of(
                new MessageFact("m-user", 1L, "user", "FINAL",
                        List.of(new PartFact("p-user", 1, "text", "启动两个导入"))),
                new MessageFact("m-assistant-1", 2L, "assistant", "FINAL", List.of(
                        new PartFact("p-reasoning", 1, "reasoning", "reasoning-body"),
                        new PartFact(firstPartId, 2, "tool_call", CALL_1)), metadata),
                new MessageFact("m-tool-1", 2L, "tool", "FINAL",
                        List.of(new PartFact(firstPartId, 1, "tool_result", "old-result-1")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, CALL_1)),
                new MessageFact("m-assistant-2", 3L, "assistant", "FINAL",
                        List.of(new PartFact(secondPartId, 1, "tool_call", CALL_2)), secondMetadata),
                new MessageFact("m-tool-2", 3L, "tool", "FINAL",
                        List.of(new PartFact(secondPartId, 1, "tool_result", "old-result-2")),
                        Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, CALL_2))));
    }

    private static PendingCardFact card(String cardId, String callId, PendingStatus status, int version) {
        return new PendingCardFact(cardId, "TOOL", RUN_ID, TURN, 1, version, status, null, callId,
                Instant.now().toEpochMilli());
    }

    private static PendingToolCall pending(String callId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(callId);
        pending.setName("start_import");
        pending.setType("function");
        pending.setArguments("{\"taskId\":7}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setReq(Boolean.TRUE);
        return pending;
    }
}