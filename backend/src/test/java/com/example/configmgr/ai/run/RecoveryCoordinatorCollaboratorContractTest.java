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
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B3d 装配契约：真实执行/continuation 需要会话 claim、工具和聊天协作者。
 *
 * <p>缺任一必需协作者时必须失败关闭为 {@code UNAVAILABLE}；不得因 claim 协作者缺失
 * 折成 {@code CLAIM_HELD}，也不得在工具/聊天缺失时继续返回 {@code APPROVED}。
 */
class RecoveryCoordinatorCollaboratorContractTest {

	private static final String CONVERSATION = "1001";

	private static final String RUN_ID = "1001.0cc175b9-c0f1-36a8-b1c3-99e269772661";

	private static final String CARD_ID = "card-1";

	private static final String TOOL_CALL_ID = "call-1";

	private final ConversationFactStore facts = mock(ConversationFactStore.class);

	private final RunStore runs = mock(RunStore.class);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.runs.get(RUN_ID)).thenReturn(run());
		when(this.runs.instanceId()).thenReturn("test-instance");
		when(this.runs.isWritePermitted(anyString(), any(ClaimToken.class), anyString())).thenReturn(true);
		when(this.facts.listPendingFacts(CONVERSATION)).thenReturn(List.of(card()));
		when(this.facts.currentEpoch(CONVERSATION)).thenReturn(1L);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void executeWithoutClaimCoordinatorReturnsUnavailableInsteadOfClaimHeld() {
		RecoveryCoordinator coordinator = coordinator(null, null, null);

		RecoveryExecutionResult result = coordinator.execute(CONVERSATION, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.APPROVE, 1));

		assertThat(result.outcome()).as("缺 claim 协作者不得伪装成 CLAIM_HELD").isEqualTo("UNAVAILABLE");
	}

	@Test
	void continuationWithoutClaimCoordinatorReturnsUnavailableInsteadOfClaimHeld() {
		RecoveryCoordinator coordinator = coordinator(null, null, null);

		RecoveryExecutionResult result = coordinator.executeContinuation(CONVERSATION, RUN_ID,
				RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-contract");

		assertThat(result.outcome()).as("缺 claim 协作者不得伪装成 CLAIM_HELD").isEqualTo("UNAVAILABLE");
	}

	@Test
	void executeWithoutToolCollaboratorReturnsUnavailableInsteadOfFakeSuccess() {
		ClaimCoordinator claims = claimCoordinator();
		PendingToolCall pending = pending();
		when(this.runs.pending(RUN_ID, TOOL_CALL_ID)).thenReturn(pending);
		RecoveryCoordinator coordinator = coordinator(claims, null, mock(ResilientChatService.class));

		RecoveryExecutionResult result = coordinator.execute(CONVERSATION, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.APPROVE, 1));

		assertThat(result.outcome()).as("缺工具协作者不得继续假成功").isEqualTo("UNAVAILABLE");
	}

	@Test
	void executeWithoutChatCollaboratorReturnsUnavailableInsteadOfFakeSuccess() {
		ClaimCoordinator claims = claimCoordinator();
		PendingToolCall pending = pending();
		when(this.runs.pending(RUN_ID, TOOL_CALL_ID)).thenReturn(pending);
		SpToolCallingManager tools = mock(SpToolCallingManager.class);
		when(tools.resolvePending(anyString(), any(), any(PendingToolCall.class))).thenReturn("ok");
		RecoveryCoordinator coordinator = coordinator(claims, tools, null);

		RecoveryExecutionResult result = coordinator.execute(CONVERSATION, RUN_ID,
				new ResumeCommand(CARD_ID, ResumeDecision.APPROVE, 1));

		assertThat(result.outcome()).as("缺聊天协作者不得继续假成功").isEqualTo("UNAVAILABLE");
	}

	private RecoveryCoordinator coordinator(ClaimCoordinator claims, SpToolCallingManager tools,
											ResilientChatService chat) {
		return new RecoveryCoordinator(this.facts, this.runs, new RecoveryViewMapper(),
				RecoveryViewMapper.NO_RESULT_VIEW, claims, tools, chat);
	}

	private static ClaimCoordinator claimCoordinator() {
		ClaimCoordinator claims = mock(ClaimCoordinator.class);
		when(claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(
				new ClaimToken("owner-1", 1L, Instant.now().plusSeconds(60))));
		when(claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
		return claims;
	}

	private static RunSnapshot run() {
		RunSnapshot run = new RunSnapshot();
		run.setRunId(RUN_ID);
		run.setSessionId(CONVERSATION);
		run.setStatus(RunSnapshot.RUNNING);
		run.setTenantId(1L);
		run.setUserId(101L);
		run.setTurnId("turn-1");
		run.setRequestText("你好");
		run.setClientRequestId("client-1");
		run.setCreatedAtMs(1L);
		return run;
	}

	private static PendingCardFact card() {
		return new PendingCardFact(CARD_ID, "confirm", RUN_ID, "turn-1", 1, 1, PendingStatus.PENDING,
				null, TOOL_CALL_ID, Instant.now().toEpochMilli());
	}

	private static PendingToolCall pending() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(TOOL_CALL_ID);
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setArguments("{}");
		return pending;
	}

}
