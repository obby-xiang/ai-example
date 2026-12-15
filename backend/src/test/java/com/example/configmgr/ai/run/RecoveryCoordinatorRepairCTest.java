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
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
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
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d 修复 C 的独立失败测试：只钉住最终行为，不迎合当前错误实现。
 *
 * <p>当前实现会在保存失败后继续建新 run、把已写决策的重试报成 ALREADY_SETTLED、
 * 用三条合成消息覆盖原 turn、吞投影异常与任意 IllegalStateException、continuation
 * 传 null emitter/超时直接返回、expire 关闭同 run 全部卡、以及新 run 丢失冻结协议参数。
 * 这些测试预期在当前代码上为 RED。
 */
class RecoveryCoordinatorRepairCTest {

    private static final String CID = "conv-b3d-repair-c";

    private static final String OLD_RUN = TestRunIds.of(CID, "old-run");

    private static final String TURN = "turn-b3d-repair-c";

    private static final String CARD = "tool:call-1";

    private static final String CALL_ID = "call-1";

    private static final String NEW_RUN = CID + "." + java.util.UUID.nameUUIDFromBytes(
            ("b3d-f:" + OLD_RUN + ":" + CARD).getBytes(java.nio.charset.StandardCharsets.UTF_8));

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final RunStore runs = mock(RunStore.class);

    private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

    private final SpToolCallingManager tools = mock(SpToolCallingManager.class);

    private final ResilientChatService chat = mock(ResilientChatService.class);

    private final ClaimToken token = new ClaimToken("owner-c", 5L, Instant.now());

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AtomicReference<RunSnapshot> storedRun = new AtomicReference<>();

    private RecoveryCoordinator coordinator;

    private ConversationTerminalKernel terminalKernel;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.coordinator = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
                RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.tools, this.chat);
        this.coordinator.setDriveExecutor(Runnable::run);
        injectTerminalKernel();

        this.storedRun.set(run(OLD_RUN, RunSnapshot.SUSPENDED));
        when(this.runs.instanceId()).thenReturn("inst-c");
        when(this.runs.get(OLD_RUN)).thenAnswer(invocation -> this.storedRun.get());
        when(this.runs.isWritePermitted(eq(OLD_RUN), eq(this.token), anyString())).thenReturn(true);
        when(this.runs.isStatusSavedUnlessCancelled(any(RunSnapshot.class))).thenReturn(true);
        when(this.runs.save(any(RunSnapshot.class), eq(this.token))).thenAnswer(invocation -> {
            this.storedRun.set(invocation.getArgument(0));
            return true;
        });
        when(this.runs.pending(OLD_RUN, CALL_ID)).thenReturn(pending(CALL_ID, null));
        when(this.runs.tryApplyDecision(eq(OLD_RUN), any(PendingToolCall.class), eq(this.token)))
                .thenReturn(new RunStore.DecisionClaim(true, "APPROVED"));
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyString(), anyString(), anyLong())).thenAnswer(invocation ->
                run(invocation.getArgument(1), RunSnapshot.RUNNING));
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), anyString(), anyBoolean()))
                .thenAnswer(invocation -> run(invocation.getArgument(1), RunSnapshot.RUNNING));

        when(this.claims.tryClaim(any())).thenReturn(Optional.of(this.token));
        when(this.claims.release(eq(CID), eq(this.token))).thenReturn(true);
        stubTerminalLease(OLD_RUN);

        when(this.facts.load(CID)).thenReturn(snapshot(originalTurn()));
        when(this.facts.loadTail(eq(CID), anyInt())).thenReturn(snapshot(originalTurn()));
        when(this.facts.loadTail(eq(CID), anyInt(), anySet())).thenReturn(snapshot(originalTurn()));
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card(CARD, CALL_ID, PendingStatus.PENDING, 3)));
        when(this.facts.currentEpoch(CID)).thenReturn(3L);
        when(this.facts.closeCard(eq(CID), anyString(), any(PendingStatus.class), eq(3L), anyInt()))
                .thenReturn(4L);
        when(this.facts.closeCard(eq(CID), anyString(), any(PendingStatus.class), eq(3L), anyInt(), eq(this.token)))
                .thenReturn(4L);
        when(this.facts.replaceTurn(eq(CID), any())).thenReturn(4L);
        when(this.facts.replaceTurn(eq(CID), any(), eq(this.token))).thenReturn(4L);

        when(this.tools.recoveryPrompt(anyString(), anyString())).thenReturn(new Prompt("recovery"));
        when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class), isNull()))
                .thenReturn("tool-result");
        when(this.chat.buildProjection(eq(CID), any(AiContext.class), eq(true), isNull()))
                .thenReturn(new ModelProjection("", List.of(new ProjectionMessage("user", "original user")),
                        List.of()));
        when(this.chat.emitterFor(anyString())).thenReturn(this.emitter);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private void stubTerminalLease(String runId) {
        LeaseService.Lease lease = new LeaseService.Lease("lease-" + runId, 1L, "owner-lease", true);
        when(this.runs.acquireRunLease(runId)).thenReturn(
                new LeaseService.AcquireResult(LeaseService.AcquireOutcome.ACQUIRED, lease, true));
    }

    private void injectTerminalKernel() {
        ConversationTerminalKernel kernel = mock(ConversationTerminalKernel.class);
        when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                anyString())).thenAnswer(invocation -> fakeCommit(invocation.getArgument(0),
                invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)));
        when(kernel.tryCommit(any(RunSnapshot.class), any(ClaimToken.class), anyString(), any(TurnFact.class),
                anyString(), anyMap())).thenAnswer(invocation -> fakeCommit(invocation.getArgument(0),
                invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)));
        this.terminalKernel = kernel;
        org.springframework.test.util.ReflectionTestUtils.setField(this.coordinator, "terminalKernel", kernel);
    }

    private ConversationTerminalKernel.Result fakeCommit(RunSnapshot run, ClaimToken claim, String status,
                                                         TurnFact finalTurn) {
        if (!this.runs.isWritePermitted(run.getRunId(), claim, "recovery terminal")) {
            return ConversationTerminalKernel.Result.unavailable();
        }
        run.setStatus(status);
        if (!this.runs.save(run, claim)) {
            return ConversationTerminalKernel.Result.unavailable();
        }
        when(this.facts.load(CID)).thenReturn(snapshot(finalTurn));
        return ConversationTerminalKernel.Result.success();
    }

    @Test
    void saveFalseReturnsUnavailableAndDoesNotCreateRun() {
        when(this.runs.save(any(RunSnapshot.class), eq(this.token))).thenReturn(false);

        RecoveryExecutionResult result = executeApprove();

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(createdRun()).as("旧 run 保存失败后不得创建新 run").isFalse();
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void resolvePendingFailureAfterDecisionCanRetry() {
        when(this.runs.tryApplyDecision(eq(OLD_RUN), any(PendingToolCall.class), eq(this.token)))
                .thenReturn(new RunStore.DecisionClaim(true, "APPROVED"),
                        new RunStore.DecisionClaim(false, "APPROVED"));
        when(this.tools.resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class), isNull()))
                .thenThrow(new AiStateUnavailableException("tool settlement unavailable"))
                .thenReturn("tool-result");

        RecoveryExecutionResult first = executeApprove();
        RecoveryExecutionResult retry = executeApprove();

        assertThat(first.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(retry.outcome()).as("决策 guard 已写但卡仍 PENDING 时必须重试，不得 ALREADY_SETTLED")
                .isNotEqualTo("ALREADY_SETTLED");
        verify(this.tools, times(2)).resolvePending(eq(OLD_RUN), any(Prompt.class), any(PendingToolCall.class), isNull());
    }

    @Test
    void oldRunNotDoneDoesNotCreateNewRunOrApprove() {
        when(this.runs.get(OLD_RUN)).thenReturn(run(OLD_RUN, RunSnapshot.SUSPENDED), run(OLD_RUN, RunSnapshot.RUNNING));

        RecoveryExecutionResult result = executeApprove();

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(createdRun()).as("旧 run 未落定 DONE 时不得创建新 run").isFalse();
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void existingNewRunWithCompleteFactsIsIdempotentSuccess() {
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyString(), anyString(), anyLong()))
                .thenThrow(new IllegalStateException("already exists"));
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("already exists"));
        when(this.runs.get(anyString())).thenAnswer(invocation ->
                OLD_RUN.equals(invocation.getArgument(0))
                        ? this.storedRun.get() : run(NEW_RUN, RunSnapshot.RUNNING));

        RecoveryExecutionResult result = executeApprove();

        assertThat(result.outcome()).isEqualTo("APPROVED");
        verify(this.chat).driveResumed(anyString(), eq(CID), any(), any(), any());
    }

    @Test
    void existingNewRunWithIncompleteFactsIsNotIdempotentSuccess() {
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyString(), anyString(), anyLong()))
                .thenThrow(new IllegalStateException("already exists"));
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("already exists"));
        when(this.runs.get(anyString())).thenAnswer(invocation ->
                OLD_RUN.equals(invocation.getArgument(0))
                        ? this.storedRun.get() : run(NEW_RUN, RunSnapshot.RUNNING));
        when(this.facts.load(CID)).thenReturn(snapshotWithoutTurns());
        when(this.facts.loadTail(eq(CID), anyInt())).thenReturn(snapshotWithoutTurns());
        when(this.facts.loadTail(eq(CID), anyInt(), anySet())).thenReturn(snapshotWithoutTurns());

        RecoveryExecutionResult result = executeApprove();

        assertThat(result.outcome()).as("新 run 已存在但事实不完整不得幂等成功").isEqualTo("UNAVAILABLE");
    }

    @Test
    void arbitraryIllegalStateExceptionIsNotSwallowed() {
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyString(), anyString(), anyLong()))
                .thenThrow(new IllegalStateException("boom"));
        when(this.runs.createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
                anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("boom"));
        when(this.runs.get(anyString())).thenAnswer(invocation ->
                OLD_RUN.equals(invocation.getArgument(0))
                        ? this.storedRun.get() : null);

        RecoveryExecutionResult result = executeApprove();

        assertThat(result.outcome()).as("没有已存在事实时任意 IllegalStateException 不得被吞成成功")
                .isEqualTo("UNAVAILABLE");
    }

    @Test
    void preservesOriginalTurnBodyReasoningAndOtherToolFacts() {
        ArgumentCaptor<TurnFact> captor = ArgumentCaptor.forClass(TurnFact.class);

        executeApprove();

        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.DONE),
                captor.capture(), anyString());
        TurnFact saved = captor.getValue();
        assertThat(saved.turnId()).isEqualTo(TURN);
        assertThat(saved.messages()).anySatisfy(message ->
                assertThat(message.metadata()).containsEntry("reasoning", "reasoning-body"));
        List<PartFact> parts = saved.messages().stream().flatMap(message -> message.parts().stream()).toList();
        assertThat(parts).filteredOn(part -> "tool_call".equals(part.kind())).hasSize(2);
        assertThat(parts).filteredOn(part -> "tool_result".equals(part.kind()))
                .extracting(PartFact::payload)
                .anySatisfy(payload -> assertThat(payload).contains("tool-result"))
                .anySatisfy(payload -> assertThat(payload).contains("old-result-2"));
        verify(this.facts, never()).replaceTurn(eq(CID), any(), eq(this.token));
    }

    @Test
    void insertsMissingToolResultAfterItsCallWithoutReplacingTheTurn() {
        String callPartId = TURN + ":m2:tool:1";
        Map<String, Object> assistantMetadata = new LinkedHashMap<>();
        assistantMetadata.put("reasoning", "reasoning-body");
        assistantMetadata.put(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, CALL_ID);
        TurnFact pendingTurn = new TurnFact(TURN, 1L, 3L, "req-old", Instant.now(), RunSnapshot.SUSPENDED,
                List.of(new MessageFact("m-user", 1L, "user", "FINAL",
                                List.of(new PartFact("p-user", 1, "text", "original user"))),
                        new MessageFact("m-assistant", 2L, "assistant", "FINAL", List.of(
                                new PartFact("p-reasoning", 1, "reasoning", "reasoning-body"),
                                new PartFact(callPartId, 2, "tool_call", CALL_ID)),
                                assistantMetadata)));
        when(this.facts.load(CID)).thenReturn(snapshot(pendingTurn));
        ArgumentCaptor<TurnFact> captor = ArgumentCaptor.forClass(TurnFact.class);

        RecoveryExecutionResult result = executeApprove();

        assertThat(result.outcome()).isEqualTo("APPROVED");
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq(RunSnapshot.DONE),
                captor.capture(), anyString());
        TurnFact saved = captor.getValue();
        assertThat(saved.messages()).extracting(MessageFact::role).containsExactly("user", "assistant", "tool");
        assertThat(saved.messages()).extracting(MessageFact::messageId)
                .containsExactly("m-user", "m-assistant", "m-assistant:r");
        MessageFact toolMessage = saved.messages().getLast();
        assertThat(toolMessage.metadata())
                .containsEntry(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, CALL_ID);
        assertThat(toolMessage.parts()).singleElement().satisfies(part -> {
            assertThat(part.kind()).isEqualTo("tool_result");
            assertThat(part.partId()).isEqualTo(callPartId);
            assertThat(part.payload()).isEqualTo("tool-result");
        });
        assertThat(saved.messages().get(1).parts()).filteredOn(part -> "tool_result".equals(part.kind()))
                .isEmpty();
        List<PartFact> parts = saved.messages().stream()
                .flatMap(message -> message.parts().stream()).toList();
        assertThat(parts).filteredOn(part -> "tool_call".equals(part.kind())).hasSize(1);
        assertThat(parts).filteredOn(part -> "reasoning".equals(part.kind())).hasSize(1);
        verify(this.facts, never()).replaceTurn(eq(CID), any(), eq(this.token));
    }

    @Test
    void projectionFailureDoesNotCreateOrDrive() {
        when(this.chat.buildProjection(eq(CID), any(AiContext.class), eq(true), isNull()))
                .thenThrow(new IllegalStateException("projection down"));

        RecoveryExecutionResult result = executeApprove();

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(createdRun()).as("投影失败不得创建新 run").isFalse();
        verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
    }

    @Test
    void frontendResultDrivesSameRunTurnWithRealEmitter() {
        ArgumentCaptor<SseChatEmitter> out = ArgumentCaptor.forClass(SseChatEmitter.class);

        RecoveryExecutionResult result = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-result");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.chat).driveResumed(eq(OLD_RUN), eq(CID), any(), any(), out.capture());
        assertThat(out.getValue()).as("FRONTEND_RESULT continuation 必须使用真实 emitter").isNotNull();
    }

    @Test
    void frontendTimeoutDrivesSameRunTurnDispatched() {
        ArgumentCaptor<SseChatEmitter> out = ArgumentCaptor.forClass(SseChatEmitter.class);

        RecoveryExecutionResult result = this.coordinator.executeContinuation(CID, OLD_RUN,
                RecoveryCoordinator.ContinuationCause.FRONTEND_TIMEOUT, "dispatch-timeout");

        assertThat(result.outcome()).isEqualTo("DISPATCHED");
        verify(this.chat).driveResumed(eq(OLD_RUN), eq(CID), any(), any(), out.capture());
        assertThat(out.getValue()).as("FRONTEND_TIMEOUT 也必须使用真实 emitter").isNotNull();
    }

    @Test
    void mixedCardsExpireThroughUnifiedTerminalCommitWithoutUnclaimedCardWrites() {
        PendingCardFact expired = card("card-expired", "call-expired", PendingStatus.PENDING, 1);
        PendingCardFact live = card("card-live", "call-live", PendingStatus.PENDING, 1);
        when(this.facts.listPendingFacts(CID)).thenReturn(List.of(expired, live));

        RecoveryExecutionResult result = this.coordinator.expire(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("EXPIRED");
        verify(this.terminalKernel).tryCommit(any(RunSnapshot.class), eq(this.token), eq("EXPIRED"),
                any(TurnFact.class), anyString());
        verify(this.facts, never())
                .closeCard(anyString(), anyString(), any(PendingStatus.class), anyLong(), anyInt());
        verify(this.facts, never())
                .closeCard(anyString(), anyString(), any(PendingStatus.class), anyLong(), anyInt(), any());
    }

    @Test
    void newRunInheritsRequestExtraBodyReasoningEffortAndReplay() {
        RunSnapshot old = run(OLD_RUN, RunSnapshot.SUSPENDED);
        old.freezeRequestExtraBody(Map.of("top_k", 42));
        old.freezeReasoningPolicies("high", true);
        when(this.runs.get(OLD_RUN)).thenReturn(old);

        executeApprove();

        verify(this.runs).createWithTurnId(eq(TURN), anyString(), eq(CID), any(), any(), any(), any(),
                anyString(), any(), eq(Map.of("top_k", 42)), anyString(), anyString(), anyLong(),
                eq("high"), eq(true));
    }

    private RecoveryExecutionResult executeApprove() {
        return this.coordinator.execute(CID, OLD_RUN, new ResumeCommand(CARD, ResumeDecision.APPROVE, 3));
    }

    private boolean createdRun() {
        return mockingDetails(this.runs).getInvocations().stream()
                .anyMatch(invocation -> "createWithTurnId".equals(invocation.getMethod().getName()));
    }

    private static RunSnapshot run(String runId, String status) {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(runId);
        run.setTurnId(TURN);
        run.setSessionId(CID);
        run.setTenantId(1L);
        run.setUserId(101L);
        run.setStatus(status);
        run.setRequestText("original request");
        run.setClientRequestId("req-old");
        run.setCreatedAtMs(1_000L);
        run.setProviderId(7L);
        run.setModelId("model-x");
        run.freezeParams(new RunSnapshot.FrozenParams(null, null, 4096, false));
        run.freezeReasoningPolicies("medium", false);
        return run;
    }

    private static ConversationSnapshot snapshot(TurnFact turn) {
        Instant now = Instant.now();
        return new ConversationSnapshot(CID, 1L, 101L, now, now, now, "ACTIVE", 1, 3L,
                List.of(turn), null, List.of(), false);
    }

    private static ConversationSnapshot snapshotWithoutTurns() {
        Instant now = Instant.now();
        return new ConversationSnapshot(CID, 1L, 101L, now, now, now, "ACTIVE", 1, 3L,
                List.of(), null, List.of(), false);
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
                        List.of(new PartFact("p-user", 1, "text", "original user"))),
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

    @Test
    void expireReturnsUnavailableWhenTerminalCommitFails() {
        when(this.runs.save(any(RunSnapshot.class), eq(this.token))).thenReturn(false);

        RecoveryExecutionResult result = this.coordinator.expire(CID, OLD_RUN);

        assertThat(result.outcome()).as("终态提交未确认不得伪装成 EXPIRED").isEqualTo("UNAVAILABLE");
    }

    @Test
    void expireReturnsUnavailableWhenPersistedStatusDoesNotMatch() {
        when(this.runs.get(OLD_RUN)).thenAnswer(invocation -> run(OLD_RUN, RunSnapshot.RUNNING));

        RecoveryExecutionResult result = this.coordinator.expire(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("TERMINAL_NOT_PERSISTED");
    }

    @Test
    void stopReturnsUnavailableWhenTerminalCommitFails() {
        this.storedRun.set(run(OLD_RUN, RunSnapshot.SUSPENDED));
        when(this.runs.save(any(RunSnapshot.class), eq(this.token))).thenReturn(false);

        RecoveryExecutionResult result = this.coordinator.stop(CID, OLD_RUN);

        assertThat(result.outcome()).as("终态提交未确认不得伪装成 CANCELLED").isEqualTo("UNAVAILABLE");
    }

    @Test
    void stopReturnsUnavailableWhenPersistedStatusDoesNotMatch() {
        this.storedRun.set(run(OLD_RUN, RunSnapshot.SUSPENDED));
        when(this.runs.get(OLD_RUN)).thenAnswer(invocation -> run(OLD_RUN, RunSnapshot.SUSPENDED));

        RecoveryExecutionResult result = this.coordinator.stop(CID, OLD_RUN);

        assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
        assertThat(result.code()).isEqualTo("TERMINAL_NOT_PERSISTED");
    }

    private static PendingCardFact card(String cardId, String toolCallId, PendingStatus status, int version) {
        return new PendingCardFact(cardId, "TOOL", OLD_RUN, TURN, 1, version, status, null, toolCallId,
                Instant.now().toEpochMilli());
    }

    private static PendingToolCall pending(String toolCallId, Long expiresAt) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("tool-" + toolCallId);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setKind(PendingToolCall.KIND_BACKEND);
        pending.setArguments("{}");
        pending.setExpiresAt(expiresAt);
        return pending;
    }
}