package com.example.configmgr.perf.production;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.perf.redis.Manifest;
import com.example.configmgr.perf.redis.RedisSlots;

final class RunHitlDecisionScenario implements ProductionScenario {

	private record Fixture(String runId, LeaseService lease, RunStore store, CancellationRegistry cancellations,
			LeaseService.AcquireResult acquisition) {
	}

	@Override
	public String id() {
		return "run_hitl_decision_claim_complete";
	}

	@Override
	public Manifest.Dataset generate(ProductionSupport support, Manifest.Dataset dataset) {
		ProductionDomainSupport.ownConversation(support, dataset, dataset.sessionId);
		for (String kind : List.of("read", "write", "race")) {
			String runId = TestRunIds.of(dataset.sessionId, kind);
			ProductionDomainSupport.ownRun(support, dataset, runId);
			Fixture fixture = fixture(support, dataset, runId);
			support.identity(() -> {
				RunSnapshot snapshot = snapshot(support, dataset, runId);
				fixture.store.save(snapshot);
				PendingToolCall pending = pending(runId, PendingToolCall.PENDING);
				fixture.store.putPending(runId, pending);
				fixture.lease.release(fixture.acquisition.lease());
				support.own(dataset, fixture.store.sessionRunsKey(dataset.sessionId));
				support.own(dataset, fixture.store.sessionActiveKey(dataset.sessionId));
				support.own(dataset, fixture.store.sessionCurrentKey(dataset.sessionId));
			});
			support.require(dataset, "six_keys_same_slot_" + kind, RedisSlots.sameSlot(sixKeys(support, runId)),
					"pending/claim/fence/ledger/idem/cancel share one slot");
		}
		return dataset;
	}

	@Override
	public void measure(ProductionSupport support, Manifest.Dataset dataset) throws Exception {
		for (String kind : List.of("read", "write", "race")) {
			String runId = TestRunIds.of(dataset.sessionId, kind);
			Fixture fixture = fixture(support, dataset, runId);
			support.stage(dataset, kind + "_concurrent_decision_and_claim", () -> {
				try {
					concurrentApprove(support, fixture, dataset);
				}
				catch (Exception ex) {
					throw new IllegalStateException(ex);
				}
				RunStore.ClaimResult claim = support.identity(() -> fixture.store.tryClaimExecution(runId,
						"call-" + runId, fixture.lease.instanceId()));
				support.require(dataset, kind + "_single_claim_winner", claim.isWon(),
						"outcome=" + claim.outcome() + " epoch=" + claim.epoch() + " fence=" + claim.fence());
				dataset.attributes.put(kind + "ClaimEpoch", claim.epoch());
			});
			if ("read".equals(kind)) {
				readCancelDoesNotWrite(support, dataset, fixture);
			}
			else if ("write".equals(kind)) {
				nonReadKeepsResult(support, dataset, fixture, false);
			}
			else {
				raceCancelAndComplete(support, dataset, fixture);
			}
			oldEpochCannotAdvance(support, dataset, fixture);
		}
		dataset.state = "measured";
	}

	private void readCancelDoesNotWrite(ProductionSupport support, Manifest.Dataset dataset, Fixture fixture) {
		String runId = fixture.runId;
		long epoch = ((Number) dataset.attributes.get("readClaimEpoch")).longValue();
		support.stage(dataset, "read_cancel_completion_atomicity", () -> support.identity(() -> {
			PendingToolCall pending = fixture.store.pending(runId, "call-" + runId);
			String before = support.redis.opsForHash().get(fixture.store.pendingKey(runId), "call-" + runId).toString();
			fixture.cancellations.cancel(runId, "perf-read-cancel");
			PendingToolCall completed = completed(pending, epoch, fixture.lease.instanceId(), "READ-REAL-RESULT");
			boolean wrote = fixture.store.completeExecutionWithLedger(runId, completed, "READ-REAL-RESULT", epoch,
					fixture.lease.instanceId(), true);
			support.require(dataset, "read_cancel_returns_false", !wrote, "READ completion observes cancellation");
			String after = support.redis.opsForHash().get(fixture.store.pendingKey(runId), "call-" + runId).toString();
			support.require(dataset, "read_cancel_pending_unchanged", before.equals(after),
					"the entire pending value is unchanged");
			support.require(dataset, "read_cancel_no_ledger_or_idem",
					!support.redis.hasKey(fixture.store.ledgerKey(runId)) && !support.redis.hasKey(fixture.store.idemKey(runId)),
					"cancelled READ writes neither ledger nor idempotency index");
		}));
	}

	private void nonReadKeepsResult(ProductionSupport support, Manifest.Dataset dataset, Fixture fixture,
			boolean concurrent) {
		String runId = fixture.runId;
		long epoch = ((Number) dataset.attributes.get("writeClaimEpoch")).longValue();
		support.stage(dataset, "non_read_cancel_completion_atomicity", () -> support.identity(() -> {
			PendingToolCall pending = fixture.store.pending(runId, "call-" + runId);
			fixture.cancellations.cancel(runId, "perf-non-read-cancel");
			PendingToolCall completed = completed(pending, epoch, fixture.lease.instanceId(), "NON-READ-REAL-RESULT");
			boolean wrote = fixture.store.completeExecutionWithLedger(runId, completed, "NON-READ-REAL-RESULT", epoch,
					fixture.lease.instanceId(), false);
			support.require(dataset, "non_read_completion_commits", wrote,
					"non-READ completion preserves the real side-effect result even when cancelled");
			Map<String, Object> ledger = fixture.store.ledgerFor(runId, "call-" + runId);
			support.require(dataset, "non_read_real_result_in_ledger",
					!ledger.isEmpty() && "NON-READ-REAL-RESULT".equals(ledger.get("resultText")),
					"ledger contains the actual tool result, not a synthetic marker");
			PendingToolCall stored = fixture.store.pending(runId, "call-" + runId);
			support.require(dataset, "non_read_pending_result", stored != null
					&& "NON-READ-REAL-RESULT".equals(stored.getResultText()), "pending retains the real result text");
		}));
	}

	private void raceCancelAndComplete(ProductionSupport support, Manifest.Dataset dataset, Fixture fixture)
			throws Exception {
		String runId = fixture.runId;
		long epoch = ((Number) dataset.attributes.get("raceClaimEpoch")).longValue();
		support.stage(dataset, "read_cancel_complete_race", () -> support.identity(() -> {
			ExecutorService pool = Executors.newFixedThreadPool(2);
			try {
				CyclicBarrier barrier = new CyclicBarrier(2);
				Future<Boolean> completion = pool.submit(support.commandMetrics.wrap(() -> support.identity(() -> {
					PendingToolCall pending = fixture.store.pending(runId, "call-" + runId);
					PendingToolCall completed = completed(pending, epoch, fixture.lease.instanceId(), "RACE-REAL-RESULT");
					await(barrier);
					return fixture.store.completeExecutionWithLedger(runId, completed, "RACE-REAL-RESULT", epoch,
							fixture.lease.instanceId(), true);
				})));
				Future<?> cancel = pool.submit(support.commandMetrics.wrap(() -> support.identity(() -> {
					await(barrier);
					fixture.cancellations.cancel(runId, "perf-race");
					return null;
				})));
				cancel.get();
				boolean wrote = completion.get();
				Map<String, Object> ledger = fixture.store.ledgerFor(runId, "call-" + runId);
				if (wrote) {
					support.require(dataset, "race_complete_is_whole", !ledger.isEmpty()
							&& "RACE-REAL-RESULT".equals(ledger.get("resultText")),
							"when completion wins, result and idempotency evidence are complete");
				}
				else {
					support.require(dataset, "race_cancel_is_whole", ledger.isEmpty()
							&& !support.redis.hasKey(fixture.store.idemKey(runId)),
							"when cancellation wins, neither ledger nor idem is written");
				}
				dataset.attributes.put("raceCompletionWrote", wrote);
				raceComplementOutcome(support, dataset, wrote);
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
			finally {
				pool.shutdownNow();
			}
		}));
	}

	private void raceComplementOutcome(ProductionSupport support, Manifest.Dataset dataset,
			boolean concurrentCompleteWon) {
		String suffix = concurrentCompleteWon ? "race-cancel-wins" : "race-complete-wins";
		String runId = TestRunIds.of(dataset.sessionId, suffix);
		ProductionDomainSupport.ownRun(support, dataset, runId);
		Fixture fixture = fixture(support, dataset, runId);
		support.identity(() -> {
			fixture.store.save(snapshot(support, dataset, runId));
			fixture.store.putPending(runId, pending(runId, PendingToolCall.PENDING));
			ProductionDomainSupport.ownSessionIndexes(support, dataset, fixture.store, dataset.sessionId);
		});
		RunStore.ClaimResult claim = support.identity(() -> fixture.store.tryClaimExecution(runId, "call-" + runId,
				fixture.lease.instanceId()));
		support.require(dataset, suffix + "_claim_won", claim.isWon(), "fresh run claim for complementary race outcome");
		long epoch = claim.epoch();
		support.stage(dataset, suffix, () -> support.identity(() -> {
			PendingToolCall pending = fixture.store.pending(runId, "call-" + runId);
			PendingToolCall completed = completed(pending, epoch, fixture.lease.instanceId(), "RACE-REAL-RESULT");
			if (concurrentCompleteWon) {
				fixture.cancellations.cancel(runId, "perf-race-complement");
				boolean wrote = fixture.store.completeExecutionWithLedger(runId, completed, "RACE-REAL-RESULT", epoch,
						fixture.lease.instanceId(), true);
				Map<String, Object> ledger = fixture.store.ledgerFor(runId, "call-" + runId);
				support.require(dataset, "race_cancel_is_whole", !wrote && ledger.isEmpty()
						&& !support.redis.hasKey(fixture.store.idemKey(runId)),
						"when cancellation wins, neither ledger nor idem is written");
				dataset.attributes.put("raceComplementOutcome", "cancel");
			}
			else {
				boolean wrote = fixture.store.completeExecutionWithLedger(runId, completed, "RACE-REAL-RESULT", epoch,
						fixture.lease.instanceId(), true);
				Map<String, Object> ledger = fixture.store.ledgerFor(runId, "call-" + runId);
				boolean indexed = support.redis.opsForHash().hasKey(fixture.store.idemKey(runId),
						RunStore.idemField(runId, "call-" + runId));
				fixture.cancellations.cancel(runId, "perf-race-complement");
				support.require(dataset, "race_complete_is_whole", wrote && !ledger.isEmpty()
						&& "RACE-REAL-RESULT".equals(ledger.get("resultText")),
						"when completion wins, result and idempotency evidence are complete");
				support.require(dataset, "race_complete_idempotency_indexed", indexed,
						"completion records the idempotency field before a later cancellation");
				dataset.attributes.put("raceComplementOutcome", "complete");
			}
		}));
		fixture.lease.release(fixture.acquisition.lease());
	}

	private void oldEpochCannotAdvance(ProductionSupport support, Manifest.Dataset dataset, Fixture fixture) {
		String runId = TestRunIds.of(dataset.sessionId, "old-epoch-" + fixture.runId);
		ProductionDomainSupport.ownRun(support, dataset, runId);
		Fixture old = fixture(support, dataset, runId);
		support.identity(() -> {
			old.store.save(snapshot(support, dataset, runId));
			old.store.putPending(runId, pending(runId, PendingToolCall.PENDING));
		});
		LeaseService newService = lease(support, "new-owner-" + runId);
		RunStore newStore = new RunStore(support.redis, support.aiProperties, newService);
		support.stage(dataset, runId + "_old_epoch_fence", () -> support.identity(() -> {
			long oldEpoch = old.acquisition.lease().epoch();
			old.lease.release(old.acquisition.lease());
			LeaseService.AcquireResult newer = newService.acquireFenced(newStore.runLeaseKey(runId),
					newStore.fenceKey(runId), Duration.ofSeconds(30));
			support.require(dataset, runId + "_new_epoch_acquired",
					newer.isAcquired() && newer.lease().epoch() > oldEpoch, "new owner advances the epoch");
			support.require(dataset, runId + "_old_owner_marked_lost",
					!old.lease.isRenewed(old.acquisition.lease(), Duration.ofSeconds(30)),
					"the old owner observes LOST before the stale claim");
			RunStore.ClaimResult stale = old.store.tryClaimExecution(runId, "call-" + runId,
					old.lease.instanceId());
			support.require(dataset, runId + "_old_epoch_claim_rejected",
					stale.outcome() == RunStore.ClaimOutcome.STALE_FENCE,
					"old epoch cannot advance claim/fence: " + stale.outcome());
			newService.release(newer.lease());
		}));
	}

	private static void concurrentApprove(ProductionSupport support, Fixture fixture, Manifest.Dataset dataset)
			throws Exception {
		String runId = fixture.runId;
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			CyclicBarrier barrier = new CyclicBarrier(2);
			List<Future<RunStore.DecisionClaim>> futures = new ArrayList<>();
			for (int i = 0; i < 2; i++) {
				futures.add(pool.submit(support.commandMetrics.wrap(() -> {
					PendingToolCall approved = pending(runId, PendingToolCall.APPROVED);
					await(barrier);
					return support.identity(() -> fixture.store.tryApplyDecision(runId, approved));
				})));
			}
			int winners = 0;
			for (Future<RunStore.DecisionClaim> future : futures) {
				if (future.get().won()) {
					winners++;
				}
			}
			support.require(dataset, runId + "_one_approval_winner", winners == 1, "approval winners=" + winners);
		}
		finally {
			pool.shutdownNow();
		}
	}

	private static Fixture fixture(ProductionSupport support, Manifest.Dataset dataset, String runId) {
		LeaseService lease = lease(support, "owner-" + runId);
		RunStore store = new RunStore(support.redis, support.aiProperties, lease);
		CancellationRegistry cancellations = new CancellationRegistry(support.redis, support.aiProperties);
		LeaseService.AcquireResult acquisition = support.identity(() -> lease.acquireFenced(store.runLeaseKey(runId),
				store.fenceKey(runId), Duration.ofSeconds(60)));
		if (!acquisition.isAcquired()) {
			throw new IllegalStateException("unable to acquire production run lease " + runId);
		}
		return new Fixture(runId, lease, store, cancellations, acquisition);
	}

	private static LeaseService lease(ProductionSupport support, String owner) {
		return new LeaseService(support.redis, support.aiProperties, (task, interval) -> () -> { }, owner);
	}

	private static RunSnapshot snapshot(ProductionSupport support, Manifest.Dataset dataset, String runId) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(dataset.sessionId);
		snapshot.setTenantId(support.cfg.tenantId);
		snapshot.setUserId(support.cfg.userId);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setCreatedAtMs(System.currentTimeMillis());
		snapshot.setUpdatedAtMs(System.currentTimeMillis());
		snapshot.freezeParams(new RunSnapshot.FrozenParams(null, null, null, true));
		return snapshot;
	}

	private static PendingToolCall pending(String runId, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-" + runId);
		pending.setName("read_task");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{}");
		pending.setStatus(status);
		return pending;
	}

	private static PendingToolCall completed(PendingToolCall pending, long epoch, String owner, String result) {
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome("ok");
		pending.setExecuted(true);
		pending.setExecutedBy(owner);
		pending.setClaimedEpoch(epoch);
		pending.setExecutedAtMs(System.currentTimeMillis());
		pending.setResultText(result);
		return pending;
	}

	private static void await(CyclicBarrier barrier) {
		try {
			barrier.await();
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static List<String> sixKeys(ProductionSupport support, String runId) {
		return List.of(RunStore.runScopedKey("ai:pending:", runId),
				RunStore.runScopedKey("ai:claim:", runId),
				RunStore.runScopedKey("ai:fence:run:", runId),
				RunStore.runScopedKey("ai:ledger:", runId),
				RunStore.runScopedKey("ai:idem:", runId),
				RunStore.runScopedKey(CancellationRegistry.CANCEL_PREFIX, runId));
	}

}
