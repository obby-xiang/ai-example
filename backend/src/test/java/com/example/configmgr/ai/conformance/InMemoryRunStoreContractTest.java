package com.example.configmgr.ai.conformance;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunExecutionContext;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link InMemoryRunStore#isExecutionCompletedWithLedger} 的契约锚定：对齐生产
 * {@code COMPLETE_EXECUTION_WITH_LEDGER} Lua 的取消分支与原子落账。
 *
 * <p>为什么需要：续跑接管执行（Read 工具）会以 {@code respectCancel=true} 调结算。若替身不建模取消，
 * "取消后仍落 ledger/幂等索引"会静默失真，其它用例的 GREEN 就失去意义。
 */
class InMemoryRunStoreContractTest {

	private static final String SETTLE_SESSION = "s-settle";

	private static final String RUN_ID = TestRunIds.of(SETTLE_SESSION, "atomic-settlement");

	private static final String CALL_ID = "call-settle";

	private static final String INSTANCE = "inst-test";

	private final InMemoryRunStore store = new InMemoryRunStore(true);

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, "s-settle");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		this.store.save(snapshot);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		this.store.putPending(RUN_ID, pending);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void cancelledReadOnlySettlementIsRefusedWithoutWritingResultLedgerOrIndex() {
		RunStore.ClaimResult claim = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE);
		assertThat(claim.isWon()).as("前置：认领成功，claim 位与 epoch 合法").isTrue();
		this.store.markCancelledForTest(RUN_ID);

		PendingToolCall settlement = this.store.pendingRaw(RUN_ID, CALL_ID);
		settlement.setStatus(PendingToolCall.EXECUTED);
		settlement.setResultText("已执行");

		boolean written = this.store.isExecutionCompletedWithLedger(RUN_ID, settlement, "已执行",
				claim.epoch(), INSTANCE, true);

		assertThat(written).as("取消键存在 ⇒ 只读结果不得结算").isFalse();
		assertThat(this.store.pendingRaw(RUN_ID, CALL_ID).getStatus())
			.as("取消分支不得把完成态写进 pending").isNotEqualTo(PendingToolCall.EXECUTED);
		assertThat(this.store.ledger(RUN_ID)).as("取消分支不得写台账").isEmpty();
		assertThat(this.store.idemFor(RUN_ID, CALL_ID)).as("取消分支不得写幂等索引").isNull();
	}

	@Test
	void legalClaimSettlesPendingLedgerAndIndexAtomically() {
		RunStore.ClaimResult claim = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE);
		assertThat(claim.isWon()).isTrue();

		PendingToolCall settlement = this.store.pendingRaw(RUN_ID, CALL_ID);
		settlement.setStatus(PendingToolCall.EXECUTED);
		settlement.setResultText("已执行");

		boolean written = this.store.isExecutionCompletedWithLedger(RUN_ID, settlement, "已执行",
				claim.epoch(), INSTANCE, true);

		assertThat(written).as("未取消且 claim 合法 ⇒ 原子落账成功").isTrue();
		assertThat(this.store.pendingRaw(RUN_ID, CALL_ID).getStatus())
			.isEqualTo(PendingToolCall.EXECUTED);
		assertThat(this.store.ledger(RUN_ID)).as("台账恰一条").hasSize(1);
		assertThat(this.store.idemFor(RUN_ID, CALL_ID)).as("幂等索引指向该条台账")
			.isNotNull()
			.containsEntry("toolCallId", CALL_ID);
	}

	@Test
	void fourArgClaimRejectsUnheldTokenWithoutWritingClaimTableOrPending() {
		ClaimToken unheld = new ClaimToken("owner-unheld", 1L, Instant.now().plusSeconds(60));
		PendingToolCall before = this.store.pendingRaw(RUN_ID, CALL_ID);

		RunStore.ClaimResult result = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE, unheld);

		assertThat(result.outcome()).isEqualTo(RunStore.ClaimOutcome.STALE_FENCE);
		assertThat(result.isWon()).isFalse();
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).as("claim 表零写入").isNull();
		PendingToolCall after = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(after.getStatus()).isEqualTo(before.getStatus()).isEqualTo(PendingToolCall.APPROVED);
		assertThat(after.isExecuted()).isFalse();
		assertThat(after.getClaimedAtMs()).isZero();
		assertThat(after.getClaimedEpoch()).isZero();
		assertThat(after.getExecutedBy()).isNull();
	}

	@Test
	void fourArgClaimRejectsStaleNeverHeldAndContextTokensWithoutAnyWrite() {
		LeaseService facility = mock(LeaseService.class);
		String claimKey = ClaimCoordinator.claimKey(SETTLE_SESSION);
		ClaimToken stale = new ClaimToken("owner-stale", 1L, Instant.now().plusSeconds(60));
		when(facility.authority(eq(claimKey), eq("owner-stale")))
			.thenReturn(LeaseService.LeaseAuthority.HELD);
		when(facility.heldLease(eq(claimKey), eq("owner-stale")))
			.thenReturn(Optional.of(new LeaseService.Lease(claimKey, 2L, "owner-stale", true)));
		when(facility.authority(eq(claimKey), eq("owner-never")))
			.thenReturn(LeaseService.LeaseAuthority.NEVER_HELD);
		this.store.useLeaseFacility(facility);

		RunStore.ClaimResult explicitStale = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE, stale);
		assertThat(explicitStale.outcome()).isEqualTo(RunStore.ClaimOutcome.STALE_FENCE);
		assertClaimTableAndPendingUntouched();

		ClaimToken neverHeld = new ClaimToken("owner-never", 1L, Instant.now().plusSeconds(60));
		RunStore.ClaimResult explicitNever = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE, neverHeld);
		assertThat(explicitNever.outcome()).isEqualTo(RunStore.ClaimOutcome.STALE_FENCE);
		assertClaimTableAndPendingUntouched();

		this.store.registerExecutionContext(new RunExecutionContext(SETTLE_SESSION, RUN_ID, "turn-context", stale));
		RunStore.ClaimResult viaContext = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE, null);
		assertThat(viaContext.outcome()).isEqualTo(RunStore.ClaimOutcome.STALE_FENCE);
		assertThat(viaContext.isWon()).isFalse();
		assertClaimTableAndPendingUntouched();
	}

	@Test
	void fourArgClaimWithHeldTokenWinsOnceAndThenLosesWithoutDoubleWrite() {
		LeaseService facility = mock(LeaseService.class);
		String claimKey = ClaimCoordinator.claimKey(SETTLE_SESSION);
		ClaimToken valid = new ClaimToken("owner-valid", 3L, Instant.now().plusSeconds(60));
		when(facility.authority(eq(claimKey), eq("owner-valid")))
			.thenReturn(LeaseService.LeaseAuthority.HELD);
		when(facility.heldLease(eq(claimKey), eq("owner-valid")))
			.thenReturn(Optional.of(new LeaseService.Lease(claimKey, 3L, "owner-valid", true)));
		this.store.useLeaseFacility(facility);

		RunStore.ClaimResult won = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE, valid);
		assertThat(won.isWon()).isTrue();
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isEqualTo(INSTANCE);
		PendingToolCall claimed = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(claimed.isExecuted()).isTrue();
		assertThat(claimed.getExecutedBy()).isEqualTo(INSTANCE);
		assertThat(claimed.getClaimedAtMs()).isPositive();

		RunStore.ClaimResult lost = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE, valid);
		assertThat(lost.outcome()).isEqualTo(RunStore.ClaimOutcome.LOST);
		assertThat(lost.isWon()).isFalse();
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isEqualTo(INSTANCE);
		assertThat(this.store.pendingRaw(RUN_ID, CALL_ID).getExecutedBy()).isEqualTo(INSTANCE);
	}

	@Test
	void fourArgClaimWithoutTokenMatchesThreeArgForWinDuplicateAndStaleFence() {
		String threeRun = TestRunIds.of(SETTLE_SESSION, "claim-parity-three");
		String fourRun = TestRunIds.of(SETTLE_SESSION, "claim-parity-four");
		seedApprovedPending(threeRun, CALL_ID);
		seedApprovedPending(fourRun, CALL_ID);

		RunStore.ClaimResult threeWin = this.store.tryClaimExecution(threeRun, CALL_ID, INSTANCE);
		RunStore.ClaimResult fourWin = this.store.tryClaimExecution(fourRun, CALL_ID, INSTANCE, null);
		assertThat(fourWin).isEqualTo(threeWin);
		assertThat(fourWin.isWon()).isTrue();
		assertThat(this.store.claimedBy(fourRun, CALL_ID)).isEqualTo(this.store.claimedBy(threeRun, CALL_ID))
			.isEqualTo(INSTANCE);
		PendingToolCall threePending = this.store.pendingRaw(threeRun, CALL_ID);
		PendingToolCall fourPending = this.store.pendingRaw(fourRun, CALL_ID);
		assertThat(fourPending.getStatus()).isEqualTo(threePending.getStatus()).isEqualTo(PendingToolCall.APPROVED);
		assertThat(fourPending.isExecuted()).isEqualTo(threePending.isExecuted()).isTrue();
		assertThat(fourPending.getExecutedBy()).isEqualTo(threePending.getExecutedBy()).isEqualTo(INSTANCE);
		assertThat(fourPending.getClaimedEpoch()).isEqualTo(threePending.getClaimedEpoch()).isZero();

		RunStore.ClaimResult threeLost = this.store.tryClaimExecution(threeRun, CALL_ID, INSTANCE);
		RunStore.ClaimResult fourLost = this.store.tryClaimExecution(fourRun, CALL_ID, INSTANCE, null);
		assertThat(fourLost).isEqualTo(threeLost);
		assertThat(fourLost.outcome()).isEqualTo(RunStore.ClaimOutcome.LOST);

		String threeStale = TestRunIds.of(SETTLE_SESSION, "claim-parity-three-stale");
		String fourStale = TestRunIds.of(SETTLE_SESSION, "claim-parity-four-stale");
		seedApprovedPending(threeStale, CALL_ID);
		seedApprovedPending(fourStale, CALL_ID);
		this.store.seedHeldRunEpoch(threeStale, 1L);
		this.store.seedFence(threeStale, 2L);
		this.store.seedHeldRunEpoch(fourStale, 1L);
		this.store.seedFence(fourStale, 2L);
		RunStore.ClaimResult threeStaleResult = this.store.tryClaimExecution(threeStale, CALL_ID, INSTANCE);
		RunStore.ClaimResult fourStaleResult = this.store.tryClaimExecution(fourStale, CALL_ID, INSTANCE, null);
		assertThat(fourStaleResult).isEqualTo(threeStaleResult);
		assertThat(fourStaleResult.outcome()).isEqualTo(RunStore.ClaimOutcome.STALE_FENCE);
		assertThat(this.store.claimedBy(fourStale, CALL_ID)).isNull();
		assertThat(this.store.pendingRaw(fourStale, CALL_ID).isExecuted()).isFalse();
	}

	@Test
	void claimMismatchIsRefusedAsTypedInfrastructureError() {
		PendingToolCall settlement = this.store.pendingRaw(RUN_ID, CALL_ID);
		settlement.setStatus(PendingToolCall.EXECUTED);
		settlement.setResultText("已执行");

		assertThatThrownBy(() -> this.store.isExecutionCompletedWithLedger(RUN_ID, settlement, "已执行",
				0L, INSTANCE, false))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("CONFLICT_CLAIMED");
		assertThat(this.store.ledger(RUN_ID)).isEmpty();
		assertThat(this.store.idemFor(RUN_ID, CALL_ID)).isNull();
	}

	@Test
	void createWithRequestExtraBodyBuildsOnceAndSavesOnce() {
		AtomicInteger saves = new AtomicInteger();
		InMemoryRunStore counting = new InMemoryRunStore(true) {
			@Override
			public void save(RunSnapshot snapshot) {
				saves.incrementAndGet();
				super.save(snapshot);
			}
		};

		String createOnceRun = TestRunIds.of("s-create-once", "create-once");
		RunSnapshot snapshot = counting.createWithRequestExtraBody(createOnceRun, "s-create-once",
				AiContext.empty(), List.of(), new MessageJsonCodec(), 7L, "test-model",
				new RunSnapshot.FrozenParams(null, null, 1024, false), Map.of("k", "v"), "cid-1", "hi", 1_000L);

		assertThat(saves).as("一次性构造后只 save 一次（updatedAt 只刷一次）").hasValue(1);
		assertThat(snapshot.getUpdatedAtMs()).isPositive();
		assertThat(counting.get(createOnceRun)).as("单次 save 后快照可见").isNotNull();
	}

	@Test
	void recoveryCursorOnlyContinuesSameDueScoreAndGreaterMember() {
		long zombieAgeMs = new AiProperties().getResume().getZombieAge().toMillis();
		long dueA = 1_000_000L;
		long dueC = 2_000_000L;
		String dueRunA = TestRunIds.of("s-due", "due-0");
		String dueRunB = TestRunIds.of("s-due", "due-1");
		String dueRunC = TestRunIds.of("s-due", "due-2");
		seedDue(dueRunA, dueA - zombieAgeMs);
		seedDue(dueRunB, dueA - zombieAgeMs);
		seedDue(dueRunC, dueC - zombieAgeMs);

		long now = 10_000_000L;
		String memberA = RunKeyScope.indexMember(1L, 101L, dueRunA);
		List<RunStore.RecoveryCandidate> page = this.store.recoveryDueRecordsAfter(now, dueA, memberA, 10);

		assertThat(page).as("游标模式不得把更高 score 的候选提前带出")
			.extracting(candidate -> candidate.ref().runId())
			.containsExactly(dueRunB);
		assertThat(this.store.recoveryDueRecords(now, 10))
			.extracting(candidate -> candidate.ref().runId())
			.contains(dueRunA, dueRunB, dueRunC);
	}

	@Test
	void settlementAndDecisionShareTheSamePerRunLock() throws Exception {
		RunStore.ClaimResult claim = this.store.tryClaimExecution(RUN_ID, CALL_ID, INSTANCE);
		assertThat(claim.isWon()).isTrue();
		PendingToolCall settlement = this.store.pendingRaw(RUN_ID, CALL_ID);
		settlement.setStatus(PendingToolCall.EXECUTED);
		settlement.setResultText("已执行");

		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Object settleLock = this.store.runLockForTest(RUN_ID);
			Future<Boolean> settle;
			synchronized (settleLock) {
				settle = executor.submit(() -> this.store.isExecutionCompletedWithLedger(RUN_ID, settlement,
						"已执行", claim.epoch(), INSTANCE, false));
				assertThatThrownBy(() -> settle.get(150, TimeUnit.MILLISECONDS))
					.as("结算必须在 per-run 锁内，锁被持有时不得先行写入")
					.isInstanceOf(TimeoutException.class);
			}
			assertThat(settle.get(2, TimeUnit.SECONDS)).isTrue();

			String decisionRun = TestRunIds.of("s-atomic-decision", "atomic-decision");
			RunSnapshot snapshot = this.store.seedRun(decisionRun, "s-atomic-decision");
			snapshot.setTenantId(1L);
			snapshot.setUserId(101L);
			this.store.save(snapshot);
			PendingToolCall decisionPending = new PendingToolCall();
			decisionPending.setToolCallId("call-atomic-decision");
			decisionPending.setName("start_import");
			decisionPending.setKind(PendingToolCall.KIND_CONFIRM);
			decisionPending.setStatus(PendingToolCall.PENDING);
			this.store.putPending(decisionRun, decisionPending);

			Object decisionLock = this.store.runLockForTest(decisionRun);
			Future<RunStore.DecisionClaim> decision;
			synchronized (decisionLock) {
				decision = executor.submit(() -> this.store.tryApplyDecision(decisionRun, decisionPending));
				assertThatThrownBy(() -> decision.get(150, TimeUnit.MILLISECONDS))
					.as("决策的 pending+decided 多键写也必须在同一把 per-run 锁内")
					.isInstanceOf(TimeoutException.class);
			}
			assertThat(decision.get(2, TimeUnit.SECONDS).won()).isTrue();
		}
		finally {
			executor.shutdownNow();
		}
	}

	private void assertClaimTableAndPendingUntouched() {
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).as("claim 表零写入").isNull();
		PendingToolCall pending = this.store.pendingRaw(RUN_ID, CALL_ID);
		assertThat(pending.getStatus()).as("pending 状态不得改写").isEqualTo(PendingToolCall.APPROVED);
		assertThat(pending.isExecuted()).isFalse();
		assertThat(pending.getClaimedAtMs()).isZero();
		assertThat(pending.getClaimedEpoch()).isZero();
		assertThat(pending.getExecutedBy()).isNull();
	}

	private void seedApprovedPending(String runId, String callId) {
		RunSnapshot snapshot = this.store.seedRun(runId, SETTLE_SESSION);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		this.store.save(snapshot);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(callId);
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		this.store.putPending(runId, pending);
	}

	private void seedDue(String runId, long updatedAtMs) {
		RunSnapshot snapshot = this.store.seedRun(runId, "s-due");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		this.store.save(snapshot);
		// seedRun/save 会刷新 updatedAt；直接改同一快照对象（runs 表持有引用）以固定 due 分数。
		snapshot.setUpdatedAtMs(updatedAtMs);
	}

}
