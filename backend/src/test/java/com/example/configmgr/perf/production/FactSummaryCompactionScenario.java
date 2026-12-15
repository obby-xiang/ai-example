package com.example.configmgr.perf.production;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.context.BudgetPolicy;
import com.example.configmgr.ai.context.CompactionPlanner;
import com.example.configmgr.ai.context.ContextSummaryClient;
import com.example.configmgr.ai.context.SummaryRequest;
import com.example.configmgr.ai.context.ToolSchemaSnapshot;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.SummaryView;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.projection.ProjectionInput;
import com.example.configmgr.ai.projection.ProjectionSummary;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.perf.redis.Manifest;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** B7 main-chain scenario: summary publish CAS/coveredHash, compaction lease, dry-run/worth, bounded summary pool. */
final class FactSummaryCompactionScenario implements ProductionScenario {

	private static final int TURN_COUNT = 8;

	private static final int TURN_PAYLOAD_CHARS = 4_800;

	private static final int WINDOW_TOKENS = 30_000;

	private static final int OUTPUT_RESERVE = 8_192;

	private static final String FIVE_SECTIONS = "目标与约束：A\n已完成动作：B\n未完成与 pending：C\n关键事实与数字：D\n下一步建议：E";

	@Override
	public String id() {
		return "fact_summary_compaction_lease_cas";
	}

	@Override
	public Manifest.Dataset generate(ProductionSupport support, Manifest.Dataset dataset) {
		String conversationId = dataset.sessionId;
		List<String> turnIds = new ArrayList<>();
		ProductionDomainSupport.ownConversation(support, dataset, conversationId);
		support.ownZSetMember(dataset, SessionDueIndex.DUE_KEY, conversationId);
		for (int index = 1; index <= TURN_COUNT; index++) {
			String turnId = "b7-turn-" + index;
			turnIds.add(turnId);
			ProductionDomainSupport.ownTurn(support, dataset, conversationId, turnId);
		}
		dataset.attributes.put("turnIds", turnIds);
		dataset.attributes.put("turnCount", TURN_COUNT);
		dataset.attributes.put("turnPayloadChars", TURN_PAYLOAD_CHARS);
		support.stage(dataset, "b7_seed_conversation_and_turns", () -> support.identity(() -> {
			ConversationFactStore facts = new ConversationFactStore(support.redis, support.aiProperties,
					Clock.systemUTC());
			Instant now = Instant.now();
			facts.create(conversationId, now);
			for (int index = 1; index <= TURN_COUNT; index++) {
				String text = "b7-turn-" + index + "-" + "x".repeat(TURN_PAYLOAD_CHARS);
				TurnFact turn = new TurnFact(turnIds.get(index - 1), 0L, facts.currentEpoch(conversationId),
						"b7-req-" + index, now, "DONE",
						List.of(new MessageFact("b7-m-" + index, 0L, "user", "FINAL",
								List.of(new PartFact("b7-p-" + index, 1, "text", text)))));
				facts.append(conversationId, turn);
			}
		}));
		return dataset;
	}

	@Override
	public void measure(ProductionSupport support, Manifest.Dataset dataset) {
		String conversationId = dataset.sessionId;
		ConversationFactStore facts = new ConversationFactStore(support.redis, support.aiProperties,
				Clock.systemUTC());
		ConversationSnapshot snapshot = support.identity(() -> facts.load(conversationId));
		List<TurnFact> turns = snapshot.turns();
		support.require(dataset, "b7_turns_seeded", turns.size() == TURN_COUNT,
				"real B1 facts contain all seeded turns, count=" + turns.size());
		support.stage(dataset, "b7_compaction_lease_summary_cas_and_takeover",
				() -> support.identity(() -> measureLeaseAndSummary(support, dataset, facts, turns)));
		ProjectionInput input = input(turns, null);
		support.stage(dataset, "b7_compaction_planner_dry_run_and_worth", () -> {
			CompactionPlanner planner = new CompactionPlanner();
			CompactionPlanner.DryRun dry = planner.dryRun(input, WINDOW_TOKENS, OUTPUT_RESERVE, false);
			support.require(dataset, "b7_dry_run_planned",
					dry.hasPlan() && CompactionPlanner.REASON_PLANNED.equals(dry.reason())
							&& dry.fromSeq() == 1L && dry.toSeq() == 4L && dry.summaryCoveredSeq() == 4L
							&& dry.summaryRequest() != null,
					"dry-run plans covering turns 1..4 with no model call and no summary write");
			support.require(dataset, "b7_dry_run_leaves_active_summary_unchanged",
					"s2".equals(String.valueOf(support.redis.opsForHash().get(
							ConversationFactStore.summaryKey(conversationId), "activeId"))),
					"dry-run and worth planning do not mutate the active summary");

			BudgetPolicy.Cost templateCost = new BudgetPolicy.Cost(0L, 0L, 0L, 0L, 0.1d, 1.0d, 4.0d, 0.0d);
			BudgetPolicy.BudgetConfig template = new BudgetPolicy.BudgetConfig(WINDOW_TOKENS, OUTPUT_RESERVE,
					100, 0, 100, 0, 8_192, 0, 1.0d, 0.0d, 10, templateCost);
			CompactionPlanner.PlanAttempt worth = planner.attemptPlan(new BudgetPolicy.UsageAnchor(25_000L),
					template, input, WINDOW_TOKENS, OUTPUT_RESERVE, false);
			support.require(dataset, "b7_worth_plan_planned",
					worth.plan().isPresent() && CompactionPlanner.REASON_PLANNED.equals(worth.reason())
							&& worth.worthCompacting(),
					"positive worth produces a plan with complete real cost inputs");
			BudgetPolicy.BudgetConfig expensive = new BudgetPolicy.BudgetConfig(WINDOW_TOKENS, OUTPUT_RESERVE,
					100, 0, 100, 0, 8_192, 0, 1.0d, 0.0d, 10,
					new BudgetPolicy.Cost(0L, 0L, 0L, 0L, 0.1d, 1.0d, 4.0d, 999_999_999d));
			CompactionPlanner.PlanAttempt notWorth = planner.attemptPlan(new BudgetPolicy.UsageAnchor(25_000L),
					expensive, input, WINDOW_TOKENS, OUTPUT_RESERVE, false);
			support.require(dataset, "b7_not_worth_rejected",
					notWorth.plan().isEmpty() && CompactionPlanner.REASON_NOT_WORTH.equals(notWorth.reason()),
					"cost above benefit yields NOT_WORTH without a plan");
			CompactionPlanner.PlanAttempt missingAnchor = planner.attemptPlan(
					new BudgetPolicy.UsageAnchor((Long) null), template, input, WINDOW_TOKENS, OUTPUT_RESERVE,
					false);
			support.require(dataset, "b7_missing_usage_requires_recalibration",
					missingAnchor.plan().isEmpty()
							&& CompactionPlanner.REASON_RECALIBRATION_REQUIRED.equals(missingAnchor.reason())
							&& missingAnchor.needsRecalibration(),
					"missing usage anchor requires recalibration instead of guessing");
			CompactionPlanner.PlanAttempt below = planner.attemptPlan(new BudgetPolicy.UsageAnchor(1_000L),
					template, input, WINDOW_TOKENS, OUTPUT_RESERVE, false);
			support.require(dataset, "b7_below_threshold_no_plan",
					below.plan().isEmpty() && CompactionPlanner.REASON_BELOW_THRESHOLD.equals(below.reason()),
					"prompt below threshold does not compact");
		});
		support.stage(dataset, "b7_bounded_summary_executor_saturation_and_close",
				() -> measureBoundedExecutor(support, dataset));
		support.stage(dataset, "b7_summary_timeout_contract", () -> measureSummaryTimeout(support, dataset));
		dataset.state = "measured";
	}

	private static void measureLeaseAndSummary(ProductionSupport support, Manifest.Dataset dataset,
			ConversationFactStore facts, List<TurnFact> turns) {
		String conversationId = dataset.sessionId;
		String leaseKey = ConversationFactStore.compactionLeaseKey(conversationId);
		String fenceKey = ConversationFactStore.compactionLeaseFenceKey(conversationId);
		Duration ttl = ConversationFactStore.COMPACTION_LEASE_TTL;
		LeaseService ownerA = ProductionDomainSupport.lease(support, "compaction-owner-a");
		LeaseService ownerB = ProductionDomainSupport.lease(support, "compaction-owner-b");

		LeaseService.AcquireResult first = ownerA.acquireFenced(leaseKey, fenceKey, ttl, "compaction-owner-a");
		support.require(dataset, "b7_compaction_lease_single_creator",
				first.isAcquired() && first.created(), "first compaction owner is the single creator");
		LeaseService.AcquireResult blocked = ownerB.acquireFenced(leaseKey, fenceKey, ttl, "compaction-owner-b");
		support.require(dataset, "b7_compaction_lease_single_flight", !blocked.isAcquired(),
				"concurrent compaction owner cannot acquire while lease is held");
		LeaseService.AcquireResult reentry = ownerA.acquireFenced(leaseKey, fenceKey, ttl, "compaction-owner-a");
		support.require(dataset, "b7_compaction_lease_reentry_not_creator",
				reentry.isAcquired() && !reentry.created(), "reentrant compaction owner has no release right");
		support.require(dataset, "b7_compaction_lease_reentry_cannot_release",
				!ownerA.release(reentry.lease()) && support.redis.hasKey(leaseKey),
				"reentrant release must preserve the creator lease");
		support.require(dataset, "b7_compaction_lease_creator_release",
				ownerA.release(first.lease()), "compaction creator releases its lease");

		LeaseService.AcquireResult acquired = ownerA.acquireFenced(leaseKey, fenceKey, ttl, "compaction-owner-a");
		support.require(dataset, "b7_compaction_lease_publish_acquired",
				acquired.isAcquired() && acquired.created(), "publish lease acquired with fresh epoch");
		LeaseService.Lease lease = acquired.lease();
		ClaimToken token = new ClaimToken("compaction-owner-a", lease.epoch(), Instant.now().plusSeconds(60));
		ProjectionInput input = input(turns, null);
		long coveredSeq1 = 4L;
		String hash1 = CompactionPlanner.coveredHash(input, coveredSeq1);
		support.require(dataset, "b7_covered_hash_deterministic",
				hash1 != null && !hash1.isBlank()
						&& hash1.equals(CompactionPlanner.coveredHash(input, coveredSeq1)),
				"coveredHash is deterministic over covered non-reasoning parts");

		long epochBeforeV1 = facts.currentEpoch(conversationId);
		SummaryView v1 = summary("s1", 1L, coveredSeq1, hash1, "summary-1");
		ConversationFactStore.SummaryPublishResult published1 = facts.publishSummary(conversationId, v1, 0L,
				epochBeforeV1, token);
		support.require(dataset, "b7_summary_publish_v1_cas",
				!published1.replayed() && published1.nextVersion() == 1L
						&& published1.nextEpoch() == epochBeforeV1 + 1L,
				"summary v1 publishes with expectedVersion/epoch CAS and advances epoch");
		ConversationSnapshot loaded1 = facts.load(conversationId);
		support.require(dataset, "b7_summary_active_and_covered_hash",
				loaded1.summaryView() != null && "s1".equals(loaded1.summaryView().summaryId())
						&& hash1.equals(loaded1.summaryView().coveredHash())
						&& loaded1.summaryView().version() == 1L,
				"active summary persists summaryId/version/coveredHash");
		support.require(dataset, "b7_active_summary_validates",
				plannerValidates(withSummary(input, loaded1)),
				"CompactionPlanner validates active summary coveredHash against canonical parts");
		support.require(dataset, "b7_tampered_summary_hash_rejected",
				!plannerValidates(withTamperedHash(input, loaded1)),
				"a mismatched coveredHash fails active-summary validation");
		ConversationFactStore.SummaryPublishResult replay1 = facts.publishSummary(conversationId, v1, 0L,
				epochBeforeV1, token);
		support.require(dataset, "b7_summary_publish_replay_idempotent",
				replay1.replayed() && replay1.nextVersion() == 1L,
				"same summary immutable fields replay without a new version");

		SummaryView v2 = summary("s2", 2L, 8L, CompactionPlanner.coveredHash(input, 8L), "summary-2");
		FactAccessException versionFailure = factFailure(() -> facts.publishSummary(conversationId,
				summary("s2", 2L, 8L, CompactionPlanner.coveredHash(input, 8L), "summary-2"), 99L,
				facts.currentEpoch(conversationId), token));
		support.require(dataset, "b7_summary_version_mismatch_rejected",
				versionFailure != null && versionFailure.reason() == FactAccessException.Reason.VERSION_MISMATCH,
				"wrong expectedVersion is rejected as VERSION_MISMATCH");
		FactAccessException immutableConflict = factFailure(() -> facts.publishSummary(conversationId,
				summary("s1", 1L, coveredSeq1, hash1, "different-content"), 0L, epochBeforeV1, token));
		support.require(dataset, "b7_summary_immutable_conflict",
				immutableConflict != null && immutableConflict.reason() == FactAccessException.Reason.CONFLICT,
				"same summaryId with changed immutable content conflicts");
		FactAccessException coveredSeqConflict = factFailure(() -> facts.publishSummary(conversationId,
				summary("s2", 2L, coveredSeq1, hash1, "summary-2"), 1L,
				facts.currentEpoch(conversationId), token));
		support.require(dataset, "b7_summary_covered_seq_must_advance",
				coveredSeqConflict != null && coveredSeqConflict.reason() == FactAccessException.Reason.CONFLICT,
				"summaryCoveredSeq must strictly advance");
		support.require(dataset, "b7_failed_publish_keeps_active",
				"s1".equals(String.valueOf(support.redis.opsForHash().get(
						ConversationFactStore.summaryKey(conversationId), "activeId")))
						&& !support.redis.opsForHash().hasKey(ConversationFactStore.summaryKey(conversationId),
								"v:s2"),
				"CAS conflicts never expose a partial summary or new version");

		long epochAfterV1 = facts.currentEpoch(conversationId);
		ConversationFactStore.SummaryPublishResult published2 = facts.publishSummary(conversationId, v2, 1L,
				epochAfterV1, token);
		Map<Object, Object> summaryHash = support.redis.opsForHash().entries(
				ConversationFactStore.summaryKey(conversationId));
		support.require(dataset, "b7_summary_publish_v2_supersedes",
				!published2.replayed() && published2.nextVersion() == 2L
						&& "s2".equals(String.valueOf(summaryHash.get("activeId")))
						&& String.valueOf(summaryHash.get("v:s1")).contains("SUPERSEDED"),
				"v2 atomically supersedes v1 and advances version");
		ConversationFactStore.SummaryPublishResult oldReplay = facts.publishSummary(conversationId, v1, 0L,
				epochBeforeV1, token);
		support.require(dataset, "b7_superseded_replay_never_reactivates",
				oldReplay.replayed()
						&& "s2".equals(String.valueOf(support.redis.opsForHash().get(
								ConversationFactStore.summaryKey(conversationId), "activeId"))),
				"replaying superseded v1 returns replayed without reactivating it");

		if (support.faultEnabled("eval")) {
			support.faults.failNext("eval", ConversationFactStore.summaryKey(conversationId));
			boolean failed = false;
			try {
				facts.publishSummary(conversationId, summary("s3", 3L, 9L, hash1, "summary-3"), 2L,
						facts.currentEpoch(conversationId), token);
			}
			catch (RuntimeException ex) {
				failed = true;
			}
			List<String> pendingRules = support.faults.pendingRules();
			support.faults.clear();
			support.require(dataset, "b7_summary_publish_fault_consumed", pendingRules.isEmpty(),
					"injected eval failure was consumed at the production summary publish Lua boundary");
			support.require(dataset, "b7_summary_publish_fault_preserves_active",
					failed && "s2".equals(String.valueOf(support.redis.opsForHash().get(
							ConversationFactStore.summaryKey(conversationId), "activeId")))
							&& !support.redis.opsForHash().hasKey(
									ConversationFactStore.summaryKey(conversationId), "v:s3"),
					"injected publish failure preserves active summary and adds no partial version");
		}
		else {
			support.faultSkipped(dataset, "eval");
		}

		support.require(dataset, "b7_compaction_lease_publish_owner_release",
				ownerA.release(lease), "publish owner releases compaction lease");
		LeaseService.AcquireResult takeover = ownerB.acquireFenced(leaseKey, fenceKey, ttl, "compaction-owner-b");
		support.require(dataset, "b7_compaction_lease_takeover_fence",
				takeover.isAcquired() && takeover.lease().epoch() > lease.epoch(),
				"takeover after release advances compaction fence epoch");
		FactAccessException staleFailure = factFailure(() -> facts.publishSummary(conversationId,
				summary("s3", 3L, 9L, hash1, "summary-3"), 2L, facts.currentEpoch(conversationId), token));
		support.require(dataset, "b7_stale_compaction_token_rejected",
				staleFailure != null && staleFailure.reason() == FactAccessException.Reason.STALE_EPOCH,
				"stale compaction lease token is rejected as STALE_EPOCH");
		support.require(dataset, "b7_old_compaction_owner_fenced",
				!ownerA.isRenewed(lease, ttl) && !ownerA.release(lease) && support.redis.hasKey(leaseKey)
						&& "s2".equals(String.valueOf(support.redis.opsForHash().get(
								ConversationFactStore.summaryKey(conversationId), "activeId"))),
				"old compaction owner can neither renew nor release the newer lease");
		support.require(dataset, "b7_takeover_owner_release", ownerB.release(takeover.lease()),
				"takeover owner releases compaction lease");
		dataset.attributes.put("summaryV1Version", published1.nextVersion());
		dataset.attributes.put("summaryV2Version", published2.nextVersion());
		dataset.attributes.put("compactionLeaseEpoch", takeover.lease().epoch());
	}

	private static void measureBoundedExecutor(ProductionSupport support, Manifest.Dataset dataset) {
		AiProperties properties = new AiProperties();
		properties.getContext().setSummaryTimeout(Duration.ofSeconds(5));
		CountDownLatch started = new CountDownLatch(4);
		CountDownLatch release = new CountDownLatch(1);
		ChatModel model = mock(ChatModel.class);
		when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
			started.countDown();
			if (!release.await(5L, TimeUnit.SECONDS)) {
				throw new IllegalStateException("summary barrier timed out");
			}
			return fiveSectionResponse();
		});
		java.util.concurrent.ThreadPoolExecutor shared = new java.util.concurrent.ThreadPoolExecutor(4, 4, 30L,
				TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(8),
				new ThreadPoolExecutor.AbortPolicy());
		ContextSummaryClient client = new ContextSummaryClient(properties, shared);
		ProviderRuntime runtime = runtime(model);
		SummaryRequest request = summaryRequest();
		ExecutorService callers = Executors.newFixedThreadPool(14);
		try {
			ThreadPoolExecutor pool = summaryExecutor(client);
			support.require(dataset, "b7_summary_executor_bounded",
					pool != null && pool.getCorePoolSize() == 4 && pool.getMaximumPoolSize() == 4
							&& pool.getQueue().remainingCapacity() == 8
							&& pool.getRejectedExecutionHandler() instanceof ThreadPoolExecutor.AbortPolicy,
					"production summary client uses 4 bounded platform threads, queue 8 and AbortPolicy");
			List<Future<?>> accepted = new ArrayList<>();
			for (int index = 0; index < 12; index++) {
				accepted.add(callers.submit(support.commandMetrics.wrap(() -> client.summarize(request, runtime))));
			}
			boolean fourStarted = started.await(5L, TimeUnit.SECONDS);
			support.require(dataset, "b7_summary_pool_four_running", fourStarted,
					"four summary tasks occupy the bounded pool threads");
			Future<?> rejected = callers.submit(support.commandMetrics.wrap(() -> client.summarize(request, runtime)));
			Throwable rejection = null;
			try {
				rejected.get(5L, TimeUnit.SECONDS);
			}
			catch (ExecutionException ex) {
				rejection = ex.getCause();
			}
			catch (TimeoutException ex) {
				throw new IllegalStateException("13th summary call unexpectedly queued", ex);
			}
			support.require(dataset, "b7_summary_pool_rejects_13th",
					rejection instanceof CodedIllegalStateException coded
							&& ErrorCodes.AI_SUMMARY_UNAVAILABLE.equals(coded.getCode())
							&& String.valueOf(coded.getMessage()).contains("saturated or closed"),
					"13th concurrent summary call is rejected by bounded executor");
			release.countDown();
			for (Future<?> future : accepted) {
				future.get(10L, TimeUnit.SECONDS);
			}
			client.close();
			Throwable closedFailure = null;
			try {
				client.summarize(request, runtime);
			}
			catch (CodedIllegalStateException ex) {
				closedFailure = ex;
			}
			support.require(dataset, "b7_summary_client_close_rejects_new_calls",
					closedFailure instanceof CodedIllegalStateException coded
							&& ErrorCodes.AI_SUMMARY_UNAVAILABLE.equals(coded.getCode())
							&& pool != null && pool == shared && !shared.isShutdown(),
					"close() rejects further summaries without shutting down the shared bounded executor");
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
		catch (ExecutionException ex) {
			throw new IllegalStateException("accepted summary task failed", ex.getCause());
		}
		catch (TimeoutException ex) {
			throw new IllegalStateException("accepted summary task timed out", ex);
		}
		finally {
			release.countDown();
			callers.shutdownNow();
			client.close();
			shared.shutdownNow();
		}
	}

	private static void measureSummaryTimeout(ProductionSupport support, Manifest.Dataset dataset) {
		AiProperties properties = new AiProperties();
		properties.getContext().setSummaryTimeout(Duration.ofMillis(80));
		AtomicBoolean interrupted = new AtomicBoolean(false);
		ChatModel model = mock(ChatModel.class);
		when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
			try {
				Thread.sleep(2_000L);
			}
			catch (InterruptedException ex) {
				interrupted.set(true);
				throw ex;
			}
			return fiveSectionResponse();
		});
		ExecutorService sharedExecutor = Executors.newFixedThreadPool(2);
		ContextSummaryClient client = new ContextSummaryClient(properties, sharedExecutor);
		try {
			Throwable timeoutFailure = null;
			try {
				client.summarize(summaryRequest(), runtime(model));
			}
			catch (RuntimeException ex) {
				timeoutFailure = ex;
			}
			support.require(dataset, "b7_summary_timeout_maps_unavailable",
					timeoutFailure instanceof CodedIllegalStateException coded
							&& ErrorCodes.AI_SUMMARY_UNAVAILABLE.equals(coded.getCode())
							&& String.valueOf(coded.getMessage()).contains("timed out"),
					"summary timeout maps to AI_SUMMARY_UNAVAILABLE and cancels the task");
			long deadline = System.currentTimeMillis() + 2_000L;
			while (!interrupted.get() && System.currentTimeMillis() < deadline) {
				Thread.onSpinWait();
			}
			support.require(dataset, "b7_summary_timeout_interrupts_worker", interrupted.get(),
					"timed-out summary task is interrupted and does not keep running");
		}
		finally {
			client.close();
			sharedExecutor.shutdownNow();
		}
	}

	private static ProjectionInput input(List<TurnFact> turns, ProjectionSummary summary) {
		return new ProjectionInput("B7-SYSTEM", "B7-TASK", List.of(), turns, List.of(), Set.of(),
				ToolSchemaSnapshot.empty(), summary, turns);
	}

	private static ProjectionInput withSummary(ProjectionInput base, ConversationSnapshot snapshot) {
		SummaryView active = snapshot.summaryView();
		ProjectionSummary summary = new ProjectionSummary(active.summaryId(), active.version(),
				active.summaryCoveredSeq(), active.coveredHash(), active.promptVersion(), active.status(),
				active.content());
		return input(base.turns(), summary);
	}

	private static ProjectionInput withTamperedHash(ProjectionInput base, ConversationSnapshot snapshot) {
		SummaryView active = snapshot.summaryView();
		ProjectionSummary summary = new ProjectionSummary(active.summaryId(), active.version(),
				active.summaryCoveredSeq(), "tampered-covered-hash", active.promptVersion(), active.status(),
				active.content());
		return input(base.turns(), summary);
	}

	private static boolean plannerValidates(ProjectionInput input) {
		try {
			CompactionPlanner.validateActiveSummary(input);
			return true;
		}
		catch (IllegalStateException ex) {
			return false;
		}
	}

	private static SummaryView summary(String summaryId, long version, long coveredSeq, String coveredHash,
			String content) {
		return new SummaryView(summaryId, version, coveredSeq, coveredHash, "perf-model", "v1",
				SummaryView.ACTIVE, 10L, 20L, Instant.now(), "AUTO", content);
	}

	private static FactAccessException factFailure(Runnable body) {
		try {
			body.run();
			return null;
		}
		catch (FactAccessException ex) {
			return ex;
		}
	}

	private static ThreadPoolExecutor summaryExecutor(ContextSummaryClient client) {
		try {
			Field field = ContextSummaryClient.class.getDeclaredField("executor");
			field.setAccessible(true);
			Object value = field.get(client);
			return value instanceof ThreadPoolExecutor pool ? pool : null;
		}
		catch (ReflectiveOperationException ex) {
			throw new IllegalStateException("unable to inspect production summary executor", ex);
		}
	}

	private static ProviderRuntime runtime(ChatModel model) {
		return new ProviderRuntime(1L, "perf", "perf-model", "https://models.invalid", "/chat/completions",
				"perf-runtime", null, null, model, null);
	}

	private static SummaryRequest summaryRequest() {
		return new SummaryRequest("B7-SYSTEM", List.of("tool-a"), "B7-TASK", null, List.of("delta"),
				"请输出五段摘要");
	}

	private static ChatResponse fiveSectionResponse() {
		AssistantMessage message = AssistantMessage.builder().content(FIVE_SECTIONS).build();
		Generation generation = new Generation(message,
				ChatGenerationMetadata.builder().finishReason("stop").build());
		return new ChatResponse(List.of(generation), ChatResponseMetadata.builder().model("perf-model").build());
	}

}
