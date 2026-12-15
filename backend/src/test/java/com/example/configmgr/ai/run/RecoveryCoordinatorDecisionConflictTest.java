package com.example.configmgr.ai.run;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d Critical1：APPROVE/REJECT 与相反已决状态冲突时，任何副作用都不得发生。
 */
class RecoveryCoordinatorDecisionConflictTest {

	private static final String CID = "1001";

	private static final String RUN_ID = TestRunIds.of(CID, "decision-conflict");

	private static final String CARD_ID = "tool:call-1";

	private final ConversationFactStore facts = mock(ConversationFactStore.class);

	private final RunStore runs = mock(RunStore.class);

	private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

	private final SpToolCallingManager tools = mock(SpToolCallingManager.class);

	private final ResilientChatService chat = mock(ResilientChatService.class);

	private final ClaimToken token = new ClaimToken("owner", 3L, Instant.now().plusSeconds(60));

	private RecoveryCoordinator coordinator;

	private RequestContextUtils.SafeCloseable scope;

	@BeforeEach
	void setUp() {
		this.scope = RequestContextUtils.useContext(1L, 101L);
		this.coordinator = new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
				RecoveryViewMapper.NO_RESULT_VIEW, this.claims, this.tools, this.chat);
		RunSnapshot run = new RunSnapshot();
		run.setRunId(RUN_ID);
		run.setSessionId(CID);
		run.setTenantId(1L);
		run.setUserId(101L);
		run.setStatus(RunSnapshot.SUSPENDED);
		when(this.runs.get(RUN_ID)).thenReturn(run);
		PendingCardFact card = new PendingCardFact(CARD_ID, "TOOL", RUN_ID, "turn-1", 1, 3,
				PendingStatus.PENDING, null, "call-1", Instant.now().toEpochMilli());
		when(this.facts.listPendingFacts(CID)).thenReturn(List.of(card));
		when(this.claims.tryClaim(any())).thenReturn(Optional.of(this.token));
		when(this.runs.isWritePermitted(RUN_ID, this.token, "recovery execute")).thenReturn(true);
	}

	@AfterEach
	void tearDown() {
		if (this.scope != null) {
			this.scope.close();
		}
	}

	@Test
	void rejectAgainstApprovedEntryReturnsConflictWithoutSideEffects() {
		when(this.runs.pending(RUN_ID, "call-1")).thenReturn(pending(PendingToolCall.APPROVED));

		RecoveryExecutionResult result = this.coordinator.execute(CID, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.REJECT, 3));

		assertThat(result.outcome()).isEqualTo("CONFLICT");
		assertNoSideEffects();
	}

	@Test
	void approveAgainstRejectedEntryReturnsConflictWithoutSideEffects() {
		when(this.runs.pending(RUN_ID, "call-1")).thenReturn(pending(PendingToolCall.REJECTED));

		RecoveryExecutionResult result = this.coordinator.execute(CID, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.APPROVE, 3));

		assertThat(result.outcome()).isEqualTo("CONFLICT");
		assertNoSideEffects();
	}

	@Test
	void rejectRetryWithEmitterFailureReturnsUnavailableInsteadOfThrowing() {
		RunSnapshot suspended = snapshot(RunSnapshot.SUSPENDED);
		RunSnapshot done = snapshot(RunSnapshot.DONE);
		when(this.runs.get(RUN_ID)).thenReturn(suspended, done, done);
		PendingCardFact rejected = new PendingCardFact(CARD_ID, "TOOL", RUN_ID, "turn-1", 1, 3,
				PendingStatus.REJECTED, null, "call-1", Instant.now().toEpochMilli());
		when(this.facts.listPendingFacts(CID)).thenReturn(List.of(rejected));
		com.example.configmgr.ai.fact.TurnFact turn = new com.example.configmgr.ai.fact.TurnFact("turn-1", 1L, 1L,
				null, Instant.now(), "DONE", List.of(
				new com.example.configmgr.ai.fact.MessageFact("m-1", 1L, "assistant", "DONE",
						List.of(new com.example.configmgr.ai.fact.PartFact("turn-1:m1:tool:1", 1, "tool_call",
								"tool\u0000{}")),
						Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-1")),
				new com.example.configmgr.ai.fact.MessageFact("m-1:r", 1L, "tool", "DONE",
						List.of(new com.example.configmgr.ai.fact.PartFact("turn-1:m1:tool:1", 1, "tool_result",
								"{}")),
						Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-1"))));
		when(this.facts.load(CID)).thenReturn(new com.example.configmgr.ai.fact.ConversationSnapshot(CID, 1L, 101L,
				Instant.now(), Instant.now(), Instant.now().plusSeconds(60), "ACTIVE", 1, 1L, List.of(turn),
				null, List.of(), false));
		when(this.runs.pending(RUN_ID, "call-1")).thenReturn(pending(PendingToolCall.REJECTED));
		when(this.chat.emitterFor(RUN_ID)).thenThrow(new IllegalStateException("emitter unavailable"));

		RecoveryExecutionResult result = this.coordinator.execute(CID, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.REJECT, 3));

		assertThat(result.outcome()).isEqualTo("UNAVAILABLE");
		assertThat(result.code()).isEqualTo("EMITTER_UNAVAILABLE");
	}

	@Test
	void approveWithRejectedPendingAndCompletedCardReturnsConflictBeforeNewRun() {
		when(this.runs.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED), snapshot(RunSnapshot.DONE),
				snapshot(RunSnapshot.DONE));
		PendingCardFact approvedCard = new PendingCardFact(CARD_ID, "TOOL", RUN_ID, "turn-1", 1, 3,
				PendingStatus.APPROVED, null, "call-1", Instant.now().toEpochMilli());
		when(this.facts.listPendingFacts(CID)).thenReturn(List.of(approvedCard));
		when(this.facts.load(CID)).thenReturn(conversationWithToolResult());
		when(this.runs.pending(RUN_ID, "call-1")).thenReturn(pending(PendingToolCall.REJECTED));

		RecoveryExecutionResult result = this.coordinator.execute(CID, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.APPROVE, 3));

		assertThat(result.outcome()).isEqualTo("CONFLICT");
		assertThat(result.code()).isEqualTo("DECISION_CONFLICT");
		assertNoSideEffects();
	}

	@Test
	void rejectWithApprovedPendingAndCompletedCardReturnsConflictBeforeArchive() {
		when(this.runs.get(RUN_ID)).thenReturn(snapshot(RunSnapshot.SUSPENDED), snapshot(RunSnapshot.DONE),
				snapshot(RunSnapshot.DONE));
		PendingCardFact rejectedCard = new PendingCardFact(CARD_ID, "TOOL", RUN_ID, "turn-1", 1, 3,
				PendingStatus.REJECTED, null, "call-1", Instant.now().toEpochMilli());
		when(this.facts.listPendingFacts(CID)).thenReturn(List.of(rejectedCard));
		when(this.facts.load(CID)).thenReturn(conversationWithToolResult());
		when(this.runs.pending(RUN_ID, "call-1")).thenReturn(pending(PendingToolCall.APPROVED));

		RecoveryExecutionResult result = this.coordinator.execute(CID, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.REJECT, 3));

		assertThat(result.outcome()).isEqualTo("CONFLICT");
		assertThat(result.code()).isEqualTo("DECISION_CONFLICT");
		assertNoSideEffects();
	}

	private static com.example.configmgr.ai.fact.ConversationSnapshot conversationWithToolResult() {
		com.example.configmgr.ai.fact.TurnFact turn = new com.example.configmgr.ai.fact.TurnFact("turn-1", 1L, 1L,
				null, Instant.now(), "DONE", List.of(
				new com.example.configmgr.ai.fact.MessageFact("m-1", 1L, "assistant", "DONE",
						List.of(new com.example.configmgr.ai.fact.PartFact("turn-1:m1:tool:1", 1, "tool_call",
								"tool\u0000{}")),
						Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-1")),
				new com.example.configmgr.ai.fact.MessageFact("m-1:r", 1L, "tool", "DONE",
						List.of(new com.example.configmgr.ai.fact.PartFact("turn-1:m1:tool:1", 1, "tool_result",
								"{}")),
						Map.of(MessageTurnFactAdapter.TOOL_CALL_ID_KEY, "call-1"))));
		return new com.example.configmgr.ai.fact.ConversationSnapshot(CID, 1L, 101L, Instant.now(), Instant.now(),
				Instant.now().plusSeconds(60), "ACTIVE", 1, 1L, List.of(turn), null, List.of(), false);
	}

	private void assertNoSideEffects() {
		verify(this.tools, never()).resolvePending(anyString(), any(), any());
		verify(this.tools, never()).resolvePending(anyString(), any(), any(), any());
		verify(this.runs, never()).tryApplyDecision(anyString(), any(), any());
		verify(this.runs, never()).save(any());
		verify(this.runs, never()).save(any(), any());
		verify(this.runs, never()).createWithTurnId(any(), any(), any(), any(), any(), any(), any(), any(), any(),
				any(), any(), anyLong());
		verify(this.facts, never()).replaceTurn(anyString(), any(), any());
		verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyInt(), anyInt());
		verify(this.facts, never()).closeCard(anyString(), anyString(), any(), anyLong(), anyInt(), any());
		verify(this.chat, never()).emitterFor(anyString());
		verify(this.chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
		verify(this.claims).release(CID, this.token);
	}

	private static RunSnapshot snapshot(String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(CID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setTurnId("turn-1");
		snapshot.setStatus(status);
		return snapshot;
	}

	private static PendingToolCall pending(String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-1");
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(status);
		return pending;
	}
}
