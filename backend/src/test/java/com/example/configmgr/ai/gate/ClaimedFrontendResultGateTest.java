package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B1 的入口级集成：<b>真实 {@link RunStore}</b>（隔离 Redis 替身，不连 6379）+ 真实
 * {@link ConfirmGate} + 测试替身写出器。
 *
 * <p>锁三件事：认领者交回结果 {@code ACCEPTED} 且<b>恰好一条</b> {@code frontend_tool_result}；
 * 重复回灌仍是 {@code DUPLICATE} 且零新增帧；错误认领者在入口即 {@code TOKEN_MISMATCH}、零写入零帧。
 */
class ClaimedFrontendResultGateTest {

	private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

	private static final long RUN_EPOCH = 5L;

	private static final String SESSION_ID = "session-claim-gate";

	private static final String CALL_ID = "call-claim-gate";

	private static final String TOKEN = "token-gate";

	private static final String CLAIMANT = "tab-a";

	private static final String RESULT = "{\"ok\":true}";

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final LeaseService leases = new LeaseService(this.fake.redis, this.properties,
			new FakeRenewScheduler(), "inst-claimed");

	private final RunStore store = new RunStore(this.fake.redis, this.properties, this.leases);

	private final FakeFactRedis factFake = new FakeFactRedis();

	private final ConversationFactStore facts = new ConversationFactStore(this.factFake.redis, this.properties,
			Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));

	private final ClaimCoordinator claimCoordinator = new ClaimCoordinator(this.leases, this.facts,
			System::currentTimeMillis);

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final RecoveryCoordinator recoveryCoordinator = mock(RecoveryCoordinator.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ConfirmGate gate;

	private String runId;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.facts.create(SESSION_ID, Instant.parse("2026-01-01T00:00:00Z"));
		this.runId = TestRunIds.of(SESSION_ID, "claim-gate-" + UUID.randomUUID());
		seedSuspendedRun();
		when(this.registry.of(this.runId)).thenReturn(this.emitter);
		when(this.emitter.isToolStartEmitted(any())).thenReturn(false);
		when(this.cancellations.cancelState(this.runId))
			.thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.recoveryCoordinator.executeContinuation(anyString(), anyString(), any(), anyString()))
			.thenReturn(com.example.configmgr.ai.run.RecoveryExecutionResult.of("CONTINUED", null, SESSION_ID,
					this.runId));
		this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(), null, this.leases, (task, delay) -> () -> {
				});
		this.gate.setClaimCoordinator(this.claimCoordinator);
		ReflectionTestUtils.setField(this.gate, "recoveryCoordinator", this.recoveryCoordinator);
	}

	@Test
	void acceptedResultTriggersRecoveryContinuationOnce() {
		claimWon();
		ConfirmGate.Submission submission = submitResult(CLAIMANT, TOKEN);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		verify(this.recoveryCoordinator, times(1)).executeContinuation(eq(SESSION_ID), eq(this.runId),
				eq(RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT), anyString());
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void claimedResultIsAcceptedWithExactlyOneResultFrame() {
		claimWon();

		ConfirmGate.Submission submission = submitResult(CLAIMANT, TOKEN);

		assertThat(submission.outcome()).as("认领者交回结果必须是 ACCEPTED（旧实现是 DUPLICATE）")
			.isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(submission.pending().getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		verify(this.emitter, times(1)).frontendToolResult(any(PendingToolCall.class), eq(RESULT));
		PendingToolCall stored = this.store.pending(this.runId, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(stored.getResultText()).isEqualTo(RESULT);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).startsWith(PendingToolCall.FRONTEND_RESULT + "|");
		assertThat(claimValueOf()).isEqualTo(RUN_EPOCH + "|" + CLAIMANT + "|" + TOKEN);
		// B3d：用户/前端决策不再在写路径自动派发续跑；continuation 由 confirmed 前端结果/超时单独触发。
		assertThat(submission.resumeTrigger()).isNotNull();
		assertThat(submission.resumeTrigger().triggered()).isFalse();
		assertThat(submission.resumeTrigger().outcome()).isEqualTo("NOT_APPLICABLE");
	}

	@Test
	void duplicateClaimedResultIsRejectedWithoutAdditionalFrame() {
		claimWon();
		assertThat(submitResult(CLAIMANT, TOKEN).outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		String decided = this.store.decisionOf(this.runId, CALL_ID);

		ConfirmGate.Submission duplicate = submitResult(CLAIMANT, TOKEN);

		assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		verify(this.emitter, times(1)).frontendToolResult(any(PendingToolCall.class), eq(RESULT));
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).isEqualTo(decided);
	}

	@Test
	void wrongClaimantIsRejectedAtEntryWithoutWritesOrFrames() {
		claimWon();
		String before = rawPending();

		ConfirmGate.Submission submission = submitResult("tab-b", TOKEN);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.TOKEN_MISMATCH);
		verify(this.emitter, times(0)).frontendToolResult(any(PendingToolCall.class), anyString());
		assertThat(rawPending()).as("错误认领者零写入").isEqualTo(before);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).isNull();
	}

	private void claimWon() {
		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, CALL_ID, CLAIMANT,
				TOKEN);
		assertThat(claim.isWon()).as("fixture 前提：认领必须 WON（%s）", claim.outcome()).isTrue();
	}

	private ConfirmGate.Submission submitResult(String claimantId, String token) {
		return this.gate.submitFrontendResult(this.runId, CALL_ID, RESULT, "http-post", false, "ok", null, token,
				claimantId);
	}

	private void seedSuspendedRun() {
		ObjectNode run = MAPPER.createObjectNode();
		run.put("runId", this.runId);
		run.put("sessionId", SESSION_ID);
		run.put("tenantId", 1L);
		run.put("userId", 101L);
		run.put("status", RunSnapshot.SUSPENDED);
		run.put("runEpoch", String.valueOf(RUN_EPOCH));
		this.fake.redis.opsForValue().set(this.store.runKey(this.runId), run.toString(), Duration.ofMinutes(30));

		ObjectNode pending = MAPPER.createObjectNode();
		pending.put("toolCallId", CALL_ID);
		pending.put("name", "navigate_to");
		pending.put("kind", PendingToolCall.KIND_FRONTEND);
		pending.put("status", PendingToolCall.PENDING);
		pending.put("arguments", "{\"page\":\"tasks\"}");
		pending.put("hitl", false);
		pending.put("req", false);
		pending.put("executionToken", TOKEN);
		pending.put("claimedAtMs", 0L);
		pending.put("claimedEpoch", 0L);
		pending.put("executed", false);
		this.fake.redis.opsForHash().put(this.store.pendingKey(this.runId), CALL_ID, pending.toString());
	}

	private String rawPending() {
		Object raw = this.fake.redis.opsForHash().get(this.store.pendingKey(this.runId), CALL_ID);
		return String.valueOf(raw);
	}

	private String claimValueOf() {
		Object raw = this.fake.redis.opsForHash().get(this.store.claimKey(this.runId), CALL_ID);
		return raw == null ? null : String.valueOf(raw);
	}

}
