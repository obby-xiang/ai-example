package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.run.AppendResult;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ConversationDelta;
import com.example.configmgr.ai.run.ConversationEventCandidate;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RunIds;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * K3 Important 1：前端结果 / dismiss 的决策写不得绕过会话 claim。
 *
 * <p>真实 {@link RunStore}（{@link FakeLeaseRedis} 的 Lua 语义替身）+ 真实
 * {@link ClaimCoordinator}（{@link LeaseService} + {@link ConversationFactStore}）验证：
 * <ul>
 * <li>没有 ClaimCoordinator、claim 被其它实例持有、claim 在写前被接管 ⇒ 失败关闭，
 *     decided guard 与 pending 都不变，不发结局帧；</li>
 * <li>正常未认领结果、正常认领者交回结果、正常 dismiss ⇒ 取得真实 claim 后恰好一次释放，
 *     并在释放后才派发 continuation；</li>
 * <li>claim-aware pending 写口（{@code putPending(..., claim)}）与三参决策写口在 claim 失配时拒写。</li>
 * </ul>
 */
class ConfirmGateFrontendClaimGateTest {

	private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

	private static final long RUN_EPOCH = 5L;

	private static final String SESSION_ID = "session-frontend-claim";

	private static final String CALL_ID = "call-frontend-claim";

	private static final String RESULT = "{\"ok\":true}";

	private final FakeLeaseRedis leaseFake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final FakeRenewScheduler renewScheduler = new FakeRenewScheduler();

	private final LeaseService leases = new LeaseService(this.leaseFake.redis, this.properties,
			this.renewScheduler, "inst-claim");

	private final RunStore store = new RunStore(this.leaseFake.redis, this.properties, this.leases);

	private static final Instant FACT_NOW = Instant.parse("2026-01-01T00:00:00Z");

	private final FakeFactRedis factFake = new FakeFactRedis();

	private final ConversationFactStore facts = new ConversationFactStore(this.factFake.redis, this.properties,
			Clock.fixed(FACT_NOW, ZoneOffset.UTC));

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final RecoveryCoordinator recoveryCoordinator = mock(RecoveryCoordinator.class);

	private ClaimCoordinator claimCoordinator;

	private ConfirmGate gate;

	private String runId;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.runId = TestRunIds.of(SESSION_ID, "frontend-claim-" + UUID.randomUUID());
		this.facts.create(SESSION_ID, FACT_NOW);
		seedSuspendedRun();
		when(this.registry.of(this.runId)).thenReturn(this.emitter);
		when(this.emitter.isToolStartEmitted(any())).thenReturn(false);
		when(this.cancellations.cancelState(this.runId))
			.thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.recoveryCoordinator.executeContinuation(eq(SESSION_ID), eq(this.runId), any(), anyString()))
			.thenReturn(RecoveryExecutionResult.of("CONTINUED", null, SESSION_ID, this.runId));
		this.claimCoordinator = spy(new ClaimCoordinator(this.leases, this.facts, System::currentTimeMillis));
		this.gate = newGate(this.claimCoordinator);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void frontendResultWithoutClaimCoordinatorFailsClosed() {
		ConfirmGate unclaimedGate = newGate(null);

		assertThatThrownBy(() -> submit(unclaimedGate))
			.as("没有 ClaimCoordinator 时不得以 lease-only 写口落库")
			.isInstanceOf(AiStateUnavailableException.class);
		assertDecisionGuardAndPendingUnchanged();
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	@Test
	void frontendResultWithClaimHeldElsewhereFailsClosed() {
		holdClaimAsOtherInstance();

		assertThatThrownBy(() -> submit(this.gate))
			.as("会话 claim 被其它实例持有时必须失败关闭")
			.isInstanceOf(AiStateUnavailableException.class);
		assertDecisionGuardAndPendingUnchanged();
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	@Test
	void frontendResultWithClaimTakenOverBeforeWriteFailsClosed() {
		installTakeoverBeforeDecisionWrite();

		assertThatThrownBy(() -> submit(this.gate))
			.as("claim 在写前被接管：必须明确报不可用，不得包装成 DUPLICATE 或 ACCEPTED")
			.isInstanceOf(AiStateUnavailableException.class);
		assertDecisionGuardAndPendingUnchanged();
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	@Test
	void frontendResultWithRealDecidedGuardStillConvergesToDuplicate() {
		RunStore.DecisionClaim recorded = this.store.tryRecordDecision(this.runId, CALL_ID,
				PendingToolCall.REJECTED);
		assertThat(recorded.won()).as("fixture 前提：真实 decided guard 必须写入").isTrue();
		String guard = this.store.decisionOf(this.runId, CALL_ID);

		ConfirmGate.Submission submission = submit(this.gate);

		assertThat(submission.outcome()).as("真实 decided guard 是幂等已决，仍按 DUPLICATE 收敛")
			.isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		assertThat(this.store.pending(this.runId, CALL_ID).getStatus()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).isEqualTo(guard);
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	@Test
	void frontendResultWithClaimWritesGuardAndPendingThenReleasesBeforeContinuation() {
		ConfirmGate.Submission submission = submit(this.gate);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(submission.pending().getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		PendingToolCall stored = this.store.pending(this.runId, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(stored.getResultText()).isEqualTo(RESULT);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).startsWith(PendingToolCall.FRONTEND_RESULT + "|");
		verify(this.emitter, times(1)).frontendToolResult(any(PendingToolCall.class), eq(RESULT));
		verify(this.claimCoordinator, times(1)).tryClaim(any(ClaimRequest.class));
		verify(this.claimCoordinator, times(1)).release(eq(SESSION_ID), any(ClaimToken.class));
		assertThat(sessionClaimOf()).as("决策完成后 claim 必须释放").isNull();
		var ordered = inOrder(this.claimCoordinator, this.recoveryCoordinator);
		ordered.verify(this.claimCoordinator).release(eq(SESSION_ID), any(ClaimToken.class));
		ordered.verify(this.recoveryCoordinator).executeContinuation(eq(SESSION_ID), eq(this.runId),
				eq(RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT), anyString());
	}

	@Test
	void dismissWithoutClaimCoordinatorFailsClosed() {
		ConfirmGate unclaimedGate = newGate(null);

		assertThatThrownBy(() -> submitCancelled(unclaimedGate))
			.isInstanceOf(AiStateUnavailableException.class);
		assertDecisionGuardAndPendingUnchanged();
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	@Test
	void dismissWithClaimWritesCancelledOnceAndReleasesClaim() {
		ConfirmGate.Submission submission = submitCancelled(this.gate);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		PendingToolCall stored = this.store.pending(this.runId, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
		assertThat(this.store.decisionOf(this.runId, CALL_ID))
			.startsWith(PendingToolCall.FRONTEND_CANCELLED + "|");
		verify(this.emitter, times(1)).frontendToolResult(any(PendingToolCall.class), anyString());
		verify(this.claimCoordinator, times(1)).release(eq(SESSION_ID), any(ClaimToken.class));
		assertThat(sessionClaimOf()).isNull();
	}

	@Test
	void claimedFrontendResultStillPassesClaimGate() {
		claimFrontendExecution();

		ConfirmGate.Submission submission = this.gate.submitFrontendResult(this.runId, CALL_ID, RESULT,
				"http-post", false, "ok", null, "token-claim", "tab-a");

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		PendingToolCall stored = this.store.pending(this.runId, CALL_ID);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).startsWith(PendingToolCall.FRONTEND_RESULT + "|");
		verify(this.claimCoordinator, times(1)).release(eq(SESSION_ID), any(ClaimToken.class));
		assertThat(sessionClaimOf()).isNull();
	}

	@Test
	void staleClaimCannotWritePendingOrDecision() {
		ClaimToken stale = claimCoordinator.tryClaim(new ClaimRequest(SESSION_ID, this.runId, "stale",
				"owner-stale")).orElseThrow();
		this.claimCoordinator.release(SESSION_ID, stale);
		ClaimToken fresh = claimCoordinator.tryClaim(new ClaimRequest(SESSION_ID, this.runId, "fresh",
				"owner-fresh")).orElseThrow();

		PendingToolCall pending = pendingEntry(PendingToolCall.FRONTEND_RESULT);
		assertThatThrownBy(() -> this.store.putPending(this.runId, pending, stale))
			.as("claim 失配时挂起条目写口必须失败关闭")
			.isInstanceOf(AiStateUnavailableException.class);
		RunStore.DecisionClaim decision = this.store.tryApplyDecision(this.runId, pending, stale);
		assertThat(decision.won()).as("claim 失配时决策写口不得胜出").isFalse();
		assertDecisionGuardAndPendingUnchanged();

		this.store.putPending(this.runId, pendingEntry(PendingToolCall.FRONTEND_RESULT), fresh);
	}

	@Test
	void frontendResultAfterFirstTurnContextClearedArchivesThroughRealLeaseAndClaim() {
		assertThat(this.store.claimFor(this.runId)).as("首轮上下文已清理").isNull();
		assertThat(this.store.heldRunEpoch(this.runId)).as("首轮租约已释放").isZero();
		List<ConversationEventCandidate> archived = new ArrayList<>();
		SseChatEmitter realEmitter = realEmitter(archived);
		when(this.registry.of(this.runId)).thenReturn(realEmitter);
		AtomicBoolean continuationSawCleanAuthority = new AtomicBoolean();
		when(this.recoveryCoordinator.executeContinuation(eq(SESSION_ID), eq(this.runId), any(), anyString()))
			.thenAnswer(invocation -> {
				continuationSawCleanAuthority.set(this.store.claimFor(this.runId) == null
						&& this.store.heldRunEpoch(this.runId) == 0L
						&& sessionClaimOf() == null);
				return RecoveryExecutionResult.of("CONTINUED", null, SESSION_ID, this.runId);
			});

		ConfirmGate.Submission submission = submit(this.gate);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(archived).extracting(ConversationEventCandidate::kind).contains("frontend_tool_result");
		assertThat(archived).filteredOn(candidate -> "frontend_tool_result".equals(candidate.kind())).hasSize(1);
		assertThat(this.store.claimFor(this.runId)).as("执行上下文已清理").isNull();
		assertThat(this.store.heldRunEpoch(this.runId)).as("本次创建租约已释放").isZero();
		assertThat(sessionClaimOf()).isNull();
		assertThat(continuationSawCleanAuthority).as("continuation 只能在上下文/租约/claim 清理后触发").isTrue();
		verify(this.claimCoordinator, times(1)).release(eq(SESSION_ID), any(ClaimToken.class));
	}

	@Test
	void frontendResultWithRunLeaseHeldElsewhereFailsClosed() {
		LeaseService other = new LeaseService(this.leaseFake.redis, this.properties, new FakeRenewScheduler(),
				"other-instance");
		LeaseService.AcquireResult held = other.acquireFenced(this.store.runLeaseKey(this.runId),
				this.store.fenceKey(this.runId), this.properties.getLease().getTtl());
		assertThat(held.outcome()).isEqualTo(LeaseService.AcquireOutcome.ACQUIRED);

		assertThatThrownBy(() -> submit(this.gate))
			.isInstanceOf(AiStateUnavailableException.class);
		assertDecisionGuardAndPendingUnchanged();
		verify(this.claimCoordinator, never()).tryClaim(any(ClaimRequest.class));
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	@Test
	void createdFalseLeaseScopeDoesNotReleaseOrStopOriginalRenewal() {
		LeaseService.Lease existing = this.leases.acquireFenced(this.store.runLeaseKey(this.runId),
				this.store.fenceKey(this.runId), this.properties.getLease().getTtl()).lease();
		assertThat(existing).isNotNull();
		AtomicBoolean originalAlive = new AtomicBoolean(true);
		this.leases.markDriving(existing, originalAlive::get, new TenantUser(1L, 101L));
		long epoch = existing.epoch();
		assertThat(this.renewScheduler.activeCount()).isEqualTo(1);

		ConfirmGate.Submission submission = submit(this.gate);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(this.renewScheduler.activeCount()).as("created=false 不得停掉原所有者的续租").isEqualTo(1);
		assertThat(this.store.heldRunEpoch(this.runId)).as("created=false 不得释放既有租约").isEqualTo(epoch);
		verify(this.claimCoordinator, times(1)).release(eq(SESSION_ID), any(ClaimToken.class));
		originalAlive.set(false);
		this.leases.stopDriving(existing);
		this.leases.release(existing);
	}

	@Test
	void dismissAfterFirstTurnContextClearedArchivesThroughRealLeaseAndClaim() {
		assertThat(this.store.claimFor(this.runId)).isNull();
		assertThat(this.store.heldRunEpoch(this.runId)).isZero();
		List<ConversationEventCandidate> archived = new ArrayList<>();
		SseChatEmitter realEmitter = realEmitter(archived);
		when(this.registry.of(this.runId)).thenReturn(realEmitter);

		ConfirmGate.Submission submission = submitCancelled(this.gate);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(archived).extracting(ConversationEventCandidate::kind).contains("frontend_tool_result");
		assertThat(this.store.claimFor(this.runId)).isNull();
		assertThat(this.store.heldRunEpoch(this.runId)).isZero();
		assertThat(sessionClaimOf()).isNull();
		verify(this.claimCoordinator, times(1)).release(eq(SESSION_ID), any(ClaimToken.class));
	}

	private SseChatEmitter realEmitter(List<ConversationEventCandidate> archived) {
		ConversationEventStore events = mock(ConversationEventStore.class);
		ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
		ConversationViewSnapshot base = new ConversationViewSnapshot(SESSION_ID, 1L, 0L, this.runId,
				RunSnapshot.SUSPENDED, List.of(), List.of(), false);
		when(projector.project(SESSION_ID)).thenReturn(base);
		when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
			.thenAnswer(invocation -> invocation.getArgument(0));
		when(events.activeRunEvents(eq(SESSION_ID), eq(this.runId), anyInt())).thenReturn(List.of());
		when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
			ConversationEventCandidate candidate = invocation.getArgument(0);
			ClaimToken claimAtAppend = this.store.claimFor(this.runId);
			long epochAtAppend = this.store.heldRunEpoch(this.runId);
			assertThat(claimAtAppend).as("归档时必须已有真实执行上下文 claim").isNotNull();
			assertThat(epochAtAppend).as("归档时必须持有真实 run lease").isPositive();
			assertThat(candidate.runEpoch()).isEqualTo(epochAtAppend);
			assertThat(candidate.claimFence()).isEqualTo(claimAtAppend.fence());
			archived.add(candidate);
			return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
					100L + archived.size(), candidate.version(), archived.size(), 0L, false, "{}");
		});
		return new SseChatEmitter(this.runId, this.store, events, projector, null);
	}

	private ConfirmGate newGate(ClaimCoordinator claims) {
		ConfirmGate created = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
				this.beacon, List.of(), null, this.leases, (task, delay) -> () -> {
				});
		if (claims != null) {
			created.setClaimCoordinator(claims);
		}
		ReflectionTestUtils.setField(created, "recoveryCoordinator", this.recoveryCoordinator);
		return created;
	}

	private ConfirmGate.Submission submit(ConfirmGate target) {
		return target.submitFrontendResult(this.runId, CALL_ID, RESULT, "http-post", false, "ok", null);
	}

	private ConfirmGate.Submission submitCancelled(ConfirmGate target) {
		return target.submitFrontendResult(this.runId, CALL_ID, RESULT, "http-post", true, null, null);
	}

	private void assertDecisionGuardAndPendingUnchanged() {
		assertThat(this.store.decisionOf(this.runId, CALL_ID)).as("decided guard 不得写入").isNull();
		PendingToolCall stored = this.store.pending(this.runId, CALL_ID);
		assertThat(stored.getStatus()).as("pending 不得被改写").isEqualTo(PendingToolCall.PENDING);
		assertThat(stored.getResultText()).isNull();
	}

	private void holdClaimAsOtherInstance() {
		this.leases.acquireFenced(ClaimCoordinator.claimKey(SESSION_ID), ClaimCoordinator.claimFenceKey(SESSION_ID),
				Duration.ofSeconds(60), "other-instance");
	}

	/**
	 * 在"claim 已取得、决策脚本尚未执行"的缝里接管会话 claim：{@link FakeLeaseRedis#beforeScript(Runnable)}
	 * 只消费一次，因此第一次（claim 取得脚本）重新武装，第二次（决策脚本）真正接管。
	 */
	private void installTakeoverBeforeDecisionWrite() {
		Runnable[] hook = new Runnable[1];
		hook[0] = () -> {
			String key = ClaimCoordinator.claimKey(SESSION_ID);
			String current = this.leaseFake.redis.opsForValue().get(key);
			if (current == null) {
				// 之前可能还有 run lease 取得脚本；会话 claim 尚未建立时继续等到 claim 取得的下一拍。
				this.leaseFake.beforeScript(hook[0]);
				return;
			}
			int separator = current == null ? -1 : current.indexOf('|');
			assertThat(separator).as("接管前提：claim 现值必须是 <fence>|<owner>").isPositive();
			this.leases.release(new LeaseService.Lease(key, Long.parseLong(current.substring(0, separator)),
					current.substring(separator + 1)));
			this.leases.acquireFenced(key, ClaimCoordinator.claimFenceKey(SESSION_ID), Duration.ofSeconds(60),
					"takeover-instance");
		};
		this.leaseFake.beforeScript(hook[0]);
	}

	private void claimFrontendExecution() {
		markPendingExecutionToken();
		RunStore.FrontendClaim claim = this.store.claimFrontendExecution(this.runId, RUN_EPOCH, CALL_ID, "tab-a",
				"token-claim");
		assertThat(claim.isWon()).as("fixture 前提：前端执行认领必须 WON（%s）", claim.outcome()).isTrue();
	}

	private void markPendingExecutionToken() {
		Object raw = this.leaseFake.redis.opsForHash().get(this.store.pendingKey(this.runId), CALL_ID);
		try {
			ObjectNode pending = (ObjectNode) MAPPER.readTree(String.valueOf(raw));
			pending.put("executionToken", "token-claim");
			this.leaseFake.redis.opsForHash().put(this.store.pendingKey(this.runId), CALL_ID, pending.toString());
		} catch (Exception ex) {
			throw new IllegalStateException("failed to seed execution token", ex);
		}
	}

	private String sessionClaimOf() {
		return this.leaseFake.redis.opsForValue().get(ClaimCoordinator.claimKey(SESSION_ID));
	}

	private PendingToolCall pendingEntry(String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("navigate_to");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(status);
		pending.setExecuted(false);
		return pending;
	}

	private void seedSuspendedRun() {
		ObjectNode run = MAPPER.createObjectNode();
		run.put("runId", this.runId);
		run.put("sessionId", SESSION_ID);
		run.put("tenantId", 1L);
		run.put("userId", 101L);
		run.put("status", RunSnapshot.SUSPENDED);
		run.put("runEpoch", String.valueOf(RUN_EPOCH));
		this.leaseFake.redis.opsForValue().set(this.store.runKey(this.runId), run.toString(), Duration.ofMinutes(30));

		ObjectNode pending = MAPPER.createObjectNode();
		pending.put("toolCallId", CALL_ID);
		pending.put("name", "navigate_to");
		pending.put("kind", PendingToolCall.KIND_FRONTEND);
		pending.put("status", PendingToolCall.PENDING);
		pending.put("arguments", "{\"page\":\"tasks\"}");
		pending.put("hitl", false);
		pending.put("req", false);
		pending.put("claimedAtMs", 0L);
		pending.put("claimedEpoch", 0L);
		pending.put("executed", false);
		this.leaseFake.redis.opsForHash().put(this.store.pendingKey(this.runId), CALL_ID, pending.toString());
	}

}
