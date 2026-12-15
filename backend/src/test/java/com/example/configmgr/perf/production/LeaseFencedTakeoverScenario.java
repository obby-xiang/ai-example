package com.example.configmgr.perf.production;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.perf.redis.Manifest;
import com.example.configmgr.perf.redis.RedisSlots;

final class LeaseFencedTakeoverScenario implements ProductionScenario {

	@Override
	public String id() {
		return "lease_fenced_takeover_cluster";
	}

	@Override
	public Manifest.Dataset generate(ProductionSupport support, Manifest.Dataset dataset) {
		String runId = TestRunIds.of(dataset.sessionId, "lease");
		ProductionDomainSupport.ownRun(support, dataset, runId);
		ProductionDomainSupport.ownConversation(support, dataset, dataset.sessionId);
		String lease = RunStore.runScopedKey("ai:lease:run:", runId);
		String epoch = RunStore.runScopedKey("ai:lease:epoch:", runId);
		String fence = RunStore.runScopedKey("ai:fence:run:", runId);
		support.own(dataset, lease);
		support.own(dataset, epoch);
		support.own(dataset, fence);
		dataset.attributes.put("runId", runId);
		dataset.attributes.put("leaseKey", lease);
		dataset.attributes.put("epochKey", epoch);
		dataset.attributes.put("fenceKey", fence);
		dataset.attributes.put("compactionLeaseKey", ConversationFactStore.compactionLeaseKey(dataset.sessionId));
		dataset.attributes.put("compactionLeaseFenceKey",
				ConversationFactStore.compactionLeaseFenceKey(dataset.sessionId));
		support.require(dataset, "three_keys_same_slot", RedisSlots.sameSlot(List.of(lease, epoch, fence)),
				"lease/epoch/fence must share the production run hash tag");
		String compactionLeaseKey = ConversationFactStore.compactionLeaseKey(dataset.sessionId);
		String compactionEpochKey = LeaseService.epochKeyFor(compactionLeaseKey);
		support.require(dataset, "compaction_three_keys_same_slot",
				RedisSlots.sameSlot(List.of(compactionLeaseKey,
						ConversationFactStore.compactionLeaseFenceKey(dataset.sessionId), compactionEpochKey)),
				"B7 compaction lease/fence/epoch must share the conversation slot hash tag");
		return dataset;
	}

	@Override
	public void measure(ProductionSupport support, Manifest.Dataset dataset) throws Exception {
		String runId = String.valueOf(dataset.attributes.get("runId"));
		String leaseKey = String.valueOf(dataset.attributes.get("leaseKey"));
		String epochKey = String.valueOf(dataset.attributes.get("epochKey"));
		String fenceKey = String.valueOf(dataset.attributes.get("fenceKey"));
		Duration ttl = Duration.ofMillis(Math.max(100L, support.cfg.leaseTtlMs));
		int ownerCount = support.intEnv("PERF_LEASE_CONCURRENT_OWNERS", 8);
		if (ownerCount < 2 || ownerCount > 64) {
			throw new IllegalArgumentException("PERF_LEASE_CONCURRENT_OWNERS 必须在 2..64");
		}
		dataset.attributes.put("concurrentOwners", ownerCount);
		List<LeaseService> services = new ArrayList<>();
		for (int i = 0; i < ownerCount; i++) {
			services.add(service(support, "owner-" + i));
		}
		ExecutorService pool = Executors.newFixedThreadPool(services.size());
		try {
			CyclicBarrier barrier = new CyclicBarrier(services.size());
			List<Future<LeaseService.AcquireResult>> futures = new ArrayList<>();
			for (LeaseService service : services) {
				Callable<LeaseService.AcquireResult> call = () -> {
					barrier.await();
					return service.acquireFenced(leaseKey, fenceKey, ttl);
				};
				futures.add(pool.submit(support.commandMetrics.wrap(call)));
			}
			List<LeaseService.AcquireResult> acquired = new ArrayList<>();
			for (Future<LeaseService.AcquireResult> future : futures) {
				LeaseService.AcquireResult result = future.get();
				if (result.isAcquired()) {
					acquired.add(result);
				}
			}
			support.require(dataset, "concurrent_single_creator", acquired.size() == 1,
					"acquired=" + acquired.size());
			LeaseService winner = services.get(0);
			LeaseService.AcquireResult first = acquired.get(0);
			for (int i = 0; i < services.size(); i++) {
				if (services.get(i).instanceId().equals(first.lease().owner())) {
					winner = services.get(i);
				}
			}
			long firstEpoch = first.lease().epoch();
			LeaseService.AcquireResult reentry = winner.acquireFenced(leaseKey, fenceKey, ttl,
					first.lease().owner());
			support.require(dataset, "reentry_created_false", reentry.isAcquired() && !reentry.created(),
					"created=" + reentry.created());
			support.require(dataset, "reentry_cannot_release", !winner.release(reentry.lease())
					&& support.redis.hasKey(leaseKey), "reentrant owner has no release right");

			support.require(dataset, "creator_release", winner.release(first.lease()), "creator releases its own lease");
			LeaseService secondService = service(support, "second-owner");
			LeaseService.AcquireResult second = secondService.acquireFenced(leaseKey, fenceKey, ttl, "second-owner");
			support.require(dataset, "takeover_epoch_monotonic", second.isAcquired() && second.lease().epoch() > firstEpoch,
					"first=" + firstEpoch + " second=" + second.lease().epoch());
			support.require(dataset, "old_owner_cannot_renew", !winner.isRenewed(first.lease(), ttl),
					"stale owner renew must fail");
			support.require(dataset, "old_owner_cannot_release", !winner.release(first.lease())
					&& support.redis.hasKey(leaseKey), "stale owner release must preserve the new lease");

			long beforeMissingCounter = second.lease().epoch();
			support.redis.delete(epochKey);
			LeaseService thirdService = service(support, "third-owner");
			support.require(dataset, "missing_counter_does_not_steal_live_lease",
					!thirdService.acquireFenced(leaseKey, fenceKey, ttl, "third-owner").isAcquired(),
					"counter missing must not bypass a live lease");
			secondService.release(second.lease());
			LeaseService.AcquireResult third = thirdService.acquireFenced(leaseKey, fenceKey, ttl, "third-owner");
			support.require(dataset, "missing_counter_epoch_monotonic",
					third.isAcquired() && third.lease().epoch() > beforeMissingCounter,
					"before=" + beforeMissingCounter + " third=" + third.lease().epoch());

			long beforeMissingFence = third.lease().epoch();
			thirdService.release(third.lease());
			LeaseService fourthService = service(support, "fourth-owner");
			LeaseService.AcquireResult fourth = fourthService.acquireFenced(leaseKey, fenceKey, ttl, "fourth-owner");
			// acquireFenced 成功后再删除 fence：验证 save 在 fence 缺失时按 HELD lease 单调重建。
			support.redis.delete(fenceKey);
			String fenceBeforeSave = support.redis.opsForValue().get(fenceKey);
			dataset.attributes.put("fenceBeforeSave", fenceBeforeSave);
			dataset.attributes.put("fenceMissingBeforeSave", fenceBeforeSave == null);
			RunStore fourthStore = new RunStore(support.redis, support.aiProperties, fourthService);
			LeaseService.LeaseAuthority authorityBeforeSave = support.identity(() -> fourthStore.runLeaseAuthority(runId));
			long heldEpochBeforeSave = support.identity(() -> fourthStore.heldRunEpoch(runId));
			dataset.attributes.put("fenceSaveAuthority", authorityBeforeSave.name());
			dataset.attributes.put("fenceSaveHeldEpoch", heldEpochBeforeSave);
			support.require(dataset, "missing_fence_save_uses_held_lease",
					authorityBeforeSave == LeaseService.LeaseAuthority.HELD && heldEpochBeforeSave == fourth.lease().epoch(),
					"real RunStore save must use the fourth owner's HELD lease");
			ProductionDomainSupport.ownSessionIndexes(support, dataset, fourthStore, dataset.sessionId);
			RunSnapshot fourthSnapshot = ProductionDomainSupport.snapshot(support, dataset, runId, "RUNNING");
			support.identity(() -> fourthStore.save(fourthSnapshot));
			String fenceAfterSave = support.redis.opsForValue().get(fenceKey);
			LeaseService.LeaseAuthority authorityAfterSave = support.identity(() -> fourthStore.runLeaseAuthority(runId));
			long heldEpochAfterSave = support.identity(() -> fourthStore.heldRunEpoch(runId));
			dataset.attributes.put("fenceAfterSave", fenceAfterSave);
			dataset.attributes.put("fenceSaveRunEpoch", fourthSnapshot.getRunEpoch());
			dataset.attributes.put("fenceSaveAuthorityAfterSave", authorityAfterSave.name());
			dataset.attributes.put("fenceSaveHeldEpochAfterSave", heldEpochAfterSave);
			support.require(dataset, "missing_fence_rebuilt_monotonic",
					fourth.isAcquired() && fourth.lease().epoch() > beforeMissingFence && fenceBeforeSave == null
							&& fourthSnapshot.getRunEpoch() == fourth.lease().epoch() && fenceAfterSave != null
							&& Long.parseLong(fenceAfterSave) == fourth.lease().epoch()
							&& Long.parseLong(fenceAfterSave) > beforeMissingFence,
					"before=" + beforeMissingFence + " fourth=" + fourth.lease().epoch() + " after=" + fenceAfterSave);
			support.require(dataset, "missing_fence_save_authority_preserved",
					authorityAfterSave == LeaseService.LeaseAuthority.HELD
							&& heldEpochAfterSave == fourth.lease().epoch(),
					"save under missing fence keeps HELD authority and the fourth epoch");

			fourthService.release(fourth.lease());
			LeaseService shortService = service(support, "short-owner");
			LeaseService.AcquireResult shortLease = shortService.acquireFenced(leaseKey, fenceKey,
					Duration.ofMillis(40L), "short-owner");
			Thread.sleep(80L);
			LeaseService finalService = service(support, "final-owner");
			LeaseService.AcquireResult finalLease = finalService.acquireFenced(leaseKey, fenceKey, ttl, "final-owner");
			support.require(dataset, "expired_lease_takeover", finalLease.isAcquired()
					&& finalLease.lease().epoch() > shortLease.lease().epoch(), "expired owner was replaced");
			support.require(dataset, "expired_owner_fenced", !shortService.isRenewed(shortLease.lease(), ttl)
					&& !shortService.release(shortLease.lease()), "expired owner can neither renew nor release");
			finalService.release(finalLease.lease());
			dataset.attributes.put("finalFence", support.redis.opsForValue().get(fenceKey));

			String compactionLeaseKey = String.valueOf(dataset.attributes.get("compactionLeaseKey"));
			String compactionFenceKey = String.valueOf(dataset.attributes.get("compactionLeaseFenceKey"));
			LeaseService compactionOwner = service(support, "compaction-owner");
			LeaseService.AcquireResult compactionFirst = compactionOwner.acquireFenced(compactionLeaseKey,
					compactionFenceKey, ttl, "compaction-owner");
			support.require(dataset, "compaction_lease_single_creator",
					compactionFirst.isAcquired() && compactionFirst.created(),
					"B7 compaction lease first owner is the single creator");
			LeaseService compactionOther = service(support, "compaction-other");
			LeaseService.AcquireResult compactionBlocked = compactionOther.acquireFenced(compactionLeaseKey,
					compactionFenceKey, ttl, "compaction-other");
			support.require(dataset, "compaction_lease_held_elsewhere", !compactionBlocked.isAcquired(),
					"a concurrent compaction owner cannot enter while the lease is held");
			LeaseService.AcquireResult compactionReentry = compactionOwner.acquireFenced(compactionLeaseKey,
					compactionFenceKey, ttl, "compaction-owner");
			support.require(dataset, "compaction_lease_reentry_not_creator",
					compactionReentry.isAcquired() && !compactionReentry.created(),
					"reentrant compaction owner has no release right");
			support.require(dataset, "compaction_lease_creator_release",
					compactionOwner.release(compactionFirst.lease()), "compaction creator releases its lease");
			LeaseService.AcquireResult compactionTaken = compactionOther.acquireFenced(compactionLeaseKey,
					compactionFenceKey, ttl, "compaction-other");
			support.require(dataset, "compaction_lease_takeover_epoch_monotonic",
					compactionTaken.isAcquired()
							&& compactionTaken.lease().epoch() > compactionFirst.lease().epoch(),
					"compaction takeover advances the shared fence epoch");
			support.require(dataset, "compaction_lease_old_owner_fenced",
					!compactionOwner.isRenewed(compactionFirst.lease(), ttl)
							&& !compactionOwner.release(compactionFirst.lease())
							&& support.redis.hasKey(compactionLeaseKey),
					"stale compaction owner can neither renew nor release the newer lease");
			compactionOther.release(compactionTaken.lease());
			dataset.state = "measured";
		}
		finally {
			pool.shutdownNow();
			support.faults.clear();
		}
	}

	private static LeaseService service(ProductionSupport support, String owner) {
		return new LeaseService(support.redis, support.aiProperties, (task, interval) -> () -> { }, owner);
	}

}
