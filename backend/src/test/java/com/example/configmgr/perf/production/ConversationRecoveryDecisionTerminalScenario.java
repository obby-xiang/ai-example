package com.example.configmgr.perf.production;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.ConversationTerminalKernel;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RecoveryViewMapper;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeCommand;
import com.example.configmgr.ai.run.ResumeDecision;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TerminalCommit;
import com.example.configmgr.ai.run.TerminalCommitResult;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.perf.redis.Manifest;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B3a/B3d：会话恢复显式决策（APPROVE/REJECT/CANCEL）与终态提交综合场景。
 *
 * <p>真实边界：RunStore、LeaseService（真实 RENEW_SCRIPT 续租）、ClaimCoordinator、
 * ConversationFactStore、RedisConversationEventStore、TerminalCommit、ConversationTerminalKernel、
 * RecoveryCoordinator、ToolPreflightService.inspect。本场景只覆盖恢复协调、租约续租、组合写门、
 * 终态提交与幂等；不覆盖模型生成或完整工具执行主链。
 *
 * <p>受控 fixture：工具执行入口 {@code RecoveryTools} 是 {@link SpToolCallingManager} 的受控替身
 * （只调用真实 {@code ToolPreflightService.inspect} 与真实 {@code RunStore.appendLedger}），
 * 不执行生产 resolvePending/executeOnce/认领/帧/回写主链；{@code SpToolCallingManager} 仅执行父类
 * 构造器，生产 {@code resolvePending} 被 {@code RecoveryTools} 覆写未执行。
 * {@code ResilientChatService} 真实执行构造器与 {@code emitterFor}（依赖 ContextBuilder/ToolRegistry/
 * RunRegistry 为受控 mock），未执行 {@code buildProjection}/{@code driveResumed}。
 * ContextBuilder/ToolRegistry/RunRegistry 为 mock；ConfirmGate 不参与本路径，只标相关类。
 *
 * <p>barrier 释放时新 run 已被真实 kernel 提交为 DONE，drive 路径会因非 RUNNING 跳过；因此
 * 屏障后的断言仅证明 context/claim/lease 清理，不冒充真实恢复驱动执行证据。
 */
final class ConversationRecoveryDecisionTerminalScenario implements ProductionScenario {

	private static final String TOOL_NAME = "create_task";

	private static final String TOOL_ARGUMENTS = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}";

	private static final Duration LEASE_TTL = Duration.ofMillis(3_000L);

	private static final Duration RENEW_INTERVAL = Duration.ofMillis(150L);

	private static final String FAULT_STAGE = "before_first_new_run_dispatch";

	private static final String RENEWAL_STAGE = "recovery_lease_renewal";

	@Override
	public String id() {
		return "conversation_recovery_decision_terminal";
	}

	@Override
	public Manifest.Dataset generate(ProductionSupport support, Manifest.Dataset dataset) {
		dataset.attributes.put("faultInjectionPoint", FAULT_STAGE);
		dataset.attributes.put("executedProductionClasses", List.of(
				"com.example.configmgr.ai.run.RunStore",
				"com.example.configmgr.ai.run.LeaseService",
				"com.example.configmgr.ai.run.ClaimCoordinator",
				"com.example.configmgr.ai.run.RecoveryCoordinator",
				"com.example.configmgr.ai.run.ConversationTerminalKernel",
				"com.example.configmgr.ai.run.TerminalCommit",
				"com.example.configmgr.ai.run.RedisConversationEventStore",
				"com.example.configmgr.ai.run.ConversationSnapshotProjector",
				"com.example.configmgr.ai.run.RecoveryViewMapper",
				"com.example.configmgr.ai.fact.ConversationFactStore",
				"com.example.configmgr.ai.gate.ToolPreflightService"));
		dataset.attributes.put("partiallyExecutedProductionClasses", List.of(
				"com.example.configmgr.ai.run.ResilientChatService: constructor+emitterFor only;"
						+ " buildProjection/driveResumed not executed (dependencies ContextBuilder/ToolRegistry/RunRegistry are controlled mocks)",
				"com.example.configmgr.ai.gate.SpToolCallingManager: superclass constructor only;"
						+ " production resolvePending is overridden by RecoveryTools and not executed"));
		dataset.attributes.put("relatedNotExecutedClasses", List.of(
				"com.example.configmgr.ai.gate.ConfirmGate"));
		dataset.attributes.put("controlledFixtureClasses", List.of(
				"ConversationRecoveryDecisionTerminalScenario.RecoveryTools",
				"com.example.configmgr.ai.tool.ContextBuilder",
				"com.example.configmgr.ai.tool.ToolRegistry",
				"com.example.configmgr.ai.run.RunRegistry"));
		dataset.attributes.put("coverageBoundary",
				"recovery coordination/lease renewal/combined write gate/terminal commit/idempotency only;"
						+ " no model generation or full tool execution main chain;"
						+ " barrier release cleanup is cleanup evidence only, not drive execution evidence");
		for (String suffix : List.of("approve", "reject", "cancel")) {
			RecoverySpec spec = spec(dataset, suffix);
			seedFixture(support, dataset, spec);
			dataset.attributes.put(suffix + "ConversationId", spec.conversationId());
			dataset.attributes.put(suffix + "OldRunId", spec.oldRunId());
			dataset.attributes.put(suffix + "NewRunId", spec.newRunId());
			dataset.attributes.put(suffix + "TurnId", spec.turnId());
			dataset.attributes.put(suffix + "CardId", spec.cardId());
		}
		return dataset;
	}

	@Override
	public void measure(ProductionSupport support, Manifest.Dataset dataset) throws Exception {
		RecoverySpec approve = spec(dataset, "approve");
		RecoverySpec reject = spec(dataset, "reject");
		RecoverySpec cancel = spec(dataset, "cancel");
		try (ScenarioRuntime runtime = new ScenarioRuntime(support, dataset)) {
			measureApprove(support, dataset, runtime, approve);
			measureReject(support, dataset, runtime, reject);
			measureCancel(support, dataset, runtime, cancel);
			dataset.state = "measured";
		}
	}

	private void seedFixture(ProductionSupport support, Manifest.Dataset dataset, RecoverySpec spec) {
		ProductionDomainSupport.ownConversation(support, dataset, spec.conversationId());
		ProductionDomainSupport.ownRun(support, dataset, spec.oldRunId());
		ProductionDomainSupport.ownRun(support, dataset, spec.newRunId());
		ProductionDomainSupport.ownTurn(support, dataset, spec.conversationId(), spec.turnId());
		support.ownZSetMember(dataset, SessionDueIndex.DUE_KEY, spec.conversationId());
		AiProperties properties = new AiProperties();
		LeaseService seedLeases = new LeaseService(support.redis, properties,
				(task, interval) -> () -> { }, "seed-" + spec.suffix());
		support.stage(dataset, "recovery_seed_" + spec.suffix(), () -> support.identity(() -> {
			ConversationFactStore facts = new ConversationFactStore(support.redis, properties, Clock.systemUTC());
			RedisConversationEventStore events = new RedisConversationEventStore(support.redis, Clock.systemUTC());
			RunStore runs = new RunStore(support.redis, properties, seedLeases);
			ClaimCoordinator claims = new ClaimCoordinator(seedLeases, facts, System::currentTimeMillis);
			long nowMs = System.currentTimeMillis();
			facts.create(spec.conversationId(), Instant.ofEpochMilli(nowMs));
			PendingCardFact card = new PendingCardFact(spec.cardId(), "CONFIRM", spec.oldRunId(), spec.turnId(),
					1, 1, PendingStatus.PENDING, null, spec.toolCallId(), nowMs);
			facts.putPending(spec.conversationId(), card, facts.currentEpoch(spec.conversationId()));
			TurnFact turn = new TurnFact(spec.turnId(), 0L, facts.currentEpoch(spec.conversationId()),
					"creq-" + spec.oldRunId(), Instant.ofEpochMilli(nowMs), "RUNNING", List.of(
							new MessageFact("m-user-" + spec.suffix(), 1L, "user", "FINAL",
									List.of(new PartFact("p-user-" + spec.suffix(), 1, "text", "请创建导出任务"))),
							new MessageFact("m-assistant-" + spec.suffix(), 2L, "assistant", "FINAL",
									List.of(new PartFact(spec.toolCallId(), 1, "tool_call",
											TOOL_NAME + "\u0000" + TOOL_ARGUMENTS)))));
			facts.append(spec.conversationId(), turn);
			RunSnapshot oldRun = runs.createWithTurnId(spec.turnId(), spec.oldRunId(), spec.conversationId(),
					AiContext.empty(), List.of(), new MessageJsonCodec(), 1L, "deepseek-flash",
					new RunSnapshot.FrozenParams(null, null, null, true), Map.of(), "creq-" + spec.oldRunId(),
					"perf-recovery-" + spec.oldRunId(), nowMs, null, false);
			LeaseService.AcquireResult lease = seedLeases.acquireFenced(runs.runLeaseKey(spec.oldRunId()),
					runs.fenceKey(spec.oldRunId()), Duration.ofSeconds(30L));
			if (!lease.isAcquired() || lease.lease() == null) {
				throw new IllegalStateException("seed lease acquire failed suffix=" + spec.suffix());
			}
			oldRun.setStatus(RunSnapshot.SUSPENDED);
			runs.save(oldRun);
			if (oldRun.getRunEpoch() <= 0L) {
				throw new IllegalStateException("seed runEpoch not persisted suffix=" + spec.suffix());
			}
			ClaimToken seedClaim = claims.tryClaim(new ClaimRequest(spec.conversationId(), spec.oldRunId(),
					"recovery-seed", "seed-claim-" + spec.suffix()))
					.orElseThrow(() -> new IllegalStateException("seed claim unavailable suffix=" + spec.suffix()));
			try {
				events.switchActiveRun(spec.conversationId(), spec.oldRunId(), oldRun.getRunEpoch(),
						seedClaim.fence(), 0L, RunSnapshot.SUSPENDED,
						new ConversationViewSnapshot(spec.conversationId(), 0L, 0L, spec.oldRunId(),
								RunSnapshot.SUSPENDED, List.of(), List.of(), false));
				runs.putPending(spec.oldRunId(), legacyPending(spec.toolCallId(), nowMs));
				ProductionDomainSupport.ownSessionIndexes(support, dataset, runs, spec.conversationId());
			}
			finally {
				claims.release(spec.conversationId(), seedClaim);
				seedLeases.release(lease.lease());
			}
		}));
	}

	private void measureApprove(ProductionSupport support, Manifest.Dataset dataset, ScenarioRuntime runtime,
			RecoverySpec spec) {
		RecoveryTools tools = runtime.tools();
		RecoveryCoordinator coordinator = runtime.coordinator(tools);
		coordinator.setDriveExecutor(new RejectingExecutor());
		support.stage(dataset, "recovery_approve_fault_retry_barrier_terminal", () -> support.identity(() -> {
			RecoveryExecutionResult failed = coordinator.execute(spec.conversationId(), spec.oldRunId(),
					new ResumeCommand(spec.cardId(), ResumeDecision.APPROVE, 1));
			support.require(dataset, "recovery_approve_dispatch_fault_at_configured_point",
					"UNAVAILABLE".equals(failed.outcome()) && "DRIVE_EXECUTOR_UNAVAILABLE".equals(failed.code()),
					"first new-run dispatch must fail before dispatch: outcome=" + failed.outcome()
							+ " code=" + failed.code());
			RunSnapshot oldAfterFault = runtime.runs.get(spec.oldRunId());
			support.require(dataset, "recovery_approve_old_run_done_after_fault",
					oldAfterFault != null && RunSnapshot.DONE.equals(oldAfterFault.getStatus())
							&& tools.executions() == 1 && tools.preflightPassed(),
					"old run settled once before new-run dispatch fault: status="
							+ (oldAfterFault == null ? null : oldAfterFault.getStatus())
							+ " toolExecutions=" + tools.executions() + " preflightPassed=" + tools.preflightPassed());
			support.require(dataset, "recovery_approve_card_approved_after_fault",
					cardStatus(runtime, spec) == PendingStatus.APPROVED, "card must be APPROVED once");
			TerminalCommit.Receipt oldReceipt = runtime.terminal.receipt(spec.conversationId(), spec.oldRunId());
			support.require(dataset, "recovery_approve_old_receipt_committed",
					oldReceipt != null && "DONE".equals(oldReceipt.terminalOutcome()),
					"old run terminal receipt must exist with DONE");
			long toolCountBefore = tools.executions();
			int ledgerBefore = runtime.runs.ledger(spec.oldRunId()).size();
			long eventSeqBefore = runtime.events.head(spec.conversationId()).coveredSeq();
			String receiptBefore = oldReceipt.fingerprint();
			String rawFactBefore = rawTurnFact(support, spec);
			Long streamBefore = support.redis.opsForStream()
					.size(RedisConversationEventStore.eventsKey(spec.conversationId()));

			BarrierExecutor barrier = new BarrierExecutor(runtime.wrap("recovery_new_run_drive"));
			try {
				coordinator.setDriveExecutor(barrier);
				RecoveryExecutionResult retried = coordinator.execute(spec.conversationId(), spec.oldRunId(),
						new ResumeCommand(spec.cardId(), ResumeDecision.APPROVE, 1));
				support.require(dataset, "recovery_approve_retry_accepted",
						"APPROVED".equals(retried.outcome()) && spec.newRunId().equals(retried.newRunId()),
						"retry must create the deterministic new run: outcome=" + retried.outcome()
								+ " newRunId=" + retried.newRunId());
				barrier.awaitStarted(5_000L);
				support.require(dataset, "recovery_approve_retry_no_duplicate_side_effects",
						tools.executions() == toolCountBefore
								&& runtime.runs.ledger(spec.oldRunId()).size() == ledgerBefore
								&& runtime.events.head(spec.conversationId()).coveredSeq() == eventSeqBefore
								&& oldReceipt.fingerprint().equals(
										runtime.terminal.receipt(spec.conversationId(), spec.oldRunId()).fingerprint())
								&& String.valueOf(rawFactBefore).equals(rawTurnFact(support, spec))
								&& streamBefore != null && streamBefore.equals(support.redis.opsForStream()
										.size(RedisConversationEventStore.eventsKey(spec.conversationId()))),
						"retry before new-run dispatch must not repeat tool/ledger/event/receipt/fact/stream writes");
				dataset.attributes.put("retryToolExecutions", tools.executions());
				dataset.attributes.put("retryLedgerCount", runtime.runs.ledger(spec.oldRunId()).size());
				dataset.attributes.put("retryEventSeq", runtime.events.head(spec.conversationId()).coveredSeq());

				RunSnapshot newRun = runtime.runs.get(spec.newRunId());
				ClaimToken claim = runtime.runs.claimFor(spec.newRunId());
				support.require(dataset, "recovery_approve_new_run_running_with_claim",
						newRun != null && RunSnapshot.RUNNING.equals(newRun.getStatus()) && newRun.getRunEpoch() > 0L
								&& claim != null && claim.fence() > 0L,
						"new run is RUNNING with persisted runEpoch and live conversation claim");
				observeRenewal(support, dataset, runtime, spec, newRun, claim);

				ConversationViewSnapshot terminalSnapshot = runtime.events.snapshot(spec.conversationId());
				ConversationEventStoreHead head = new ConversationEventStoreHead(
						runtime.events.head(spec.conversationId()).version(),
						runtime.events.head(spec.conversationId()).activeRunId());
				support.require(dataset, "recovery_approve_old_terminal_snapshot_idle",
						terminalSnapshot.activeRunId() == null && "IDLE".equals(terminalSnapshot.runStatus())
								&& head.version() == terminalSnapshot.version(),
						"old run terminal snapshot is IDLE before switching to the approved new run");
				ConversationViewSnapshot base = new ConversationViewSnapshot(spec.conversationId(),
						head.version(), terminalSnapshot.coveredSeq(), spec.newRunId(), RunSnapshot.RUNNING,
						terminalSnapshot.messages(), terminalSnapshot.pendingCards(), terminalSnapshot.degraded());
				runtime.events.switchActiveRun(spec.conversationId(), spec.newRunId(), newRun.getRunEpoch(),
						claim.fence(), head.version(), RunSnapshot.RUNNING, base);
				support.require(dataset, "recovery_approve_switch_active_run",
						spec.newRunId().equals(runtime.events.head(spec.conversationId()).activeRunId()),
						"active run switches to the approved new run");

				TurnFact finalTurn = finalTurn(runtime, spec, "recovery approved final");
				ConversationTerminalKernel.Result committed = runtime.kernel.tryCommit(newRun, claim,
						RunSnapshot.DONE, finalTurn, runtime.leases.instanceId());
				support.require(dataset, "recovery_approve_kernel_commit",
						committed.attempted() && committed.committed() && "COMMITTED".equals(committed.reason()),
						"real ConversationTerminalKernel commits the new run: reason=" + committed.reason());
				TerminalCommit.Receipt receipt = runtime.terminal.receipt(spec.conversationId(), spec.newRunId());
				support.require(dataset, "recovery_approve_new_receipt",
						receipt != null && "DONE".equals(receipt.terminalOutcome())
								&& receipt.claimFence() == claim.fence(),
						"new run receipt records DONE and the conversation claim fence");
				Long streamAfterCommit = support.redis.opsForStream()
						.size(RedisConversationEventStore.eventsKey(spec.conversationId()));
				String rawFactAfterCommit = rawTurnFact(support, spec);
				TerminalCommitResult replay = runtime.terminal.replay(receipt, RunSnapshot.DONE, finalTurn);
				support.require(dataset, "recovery_approve_receipt_replay_unchanged",
						replay.duplicate() && replay.eventSeq() == receipt.eventSeq()
								&& streamAfterCommit != null && streamAfterCommit.equals(support.redis.opsForStream()
										.size(RedisConversationEventStore.eventsKey(spec.conversationId())))
								&& String.valueOf(rawFactAfterCommit).equals(rawTurnFact(support, spec))
								&& receipt.fingerprint().equals(runtime.terminal
										.receipt(spec.conversationId(), spec.newRunId()).fingerprint()),
						"receipt replay adds no stream/fact write and keeps the receipt fingerprint");
				RunSnapshot persistedNew = runtime.runs.get(spec.newRunId());
				RunSnapshot persistedOld = runtime.runs.get(spec.oldRunId());
				support.require(dataset, "recovery_approve_run_readback_terminal",
						persistedNew != null && RunSnapshot.DONE.equals(persistedNew.getStatus())
								&& persistedOld != null && RunSnapshot.DONE.equals(persistedOld.getStatus()),
						"RunStore read-back shows both old and new runs terminal DONE");
				ConversationViewSnapshot terminalNew = runtime.events.snapshot(spec.conversationId());
				support.require(dataset, "recovery_approve_new_terminal_snapshot",
						terminalNew.activeRunId() == null && "IDLE".equals(terminalNew.runStatus()),
						"new run terminal snapshot is IDLE");
				dataset.attributes.put("approveToolExecutions", tools.executions());
				dataset.attributes.put("approvePreflightCalls", tools.preflightCalls());
				dataset.attributes.put("approvePreflightPassed", tools.preflightPassed());
				dataset.attributes.put("approveLedgerCount", runtime.runs.ledger(spec.oldRunId()).size());
				dataset.attributes.put("approveNewTerminalEventSeq", receipt.eventSeq());
				dataset.attributes.put("approveNewReceiptFingerprint", receipt.fingerprint());
				barrier.release();
				barrier.awaitFinished(5_000L);
				barrier.throwIfFailed();
				support.require(dataset, "recovery_approve_cleanup_after_barrier_release",
						runtime.runs.contextFor(spec.newRunId()) == null
								&& !support.redis.hasKey(ClaimCoordinator.claimKey(spec.conversationId()))
								&& !support.redis.hasKey(runtime.runs.runLeaseKey(spec.newRunId())),
						"barrier release cleanup releases execution context, conversation claim and new-run lease"
								+ " (cleanup evidence only; drive is skipped because the run is already terminal)");
			}
			finally {
				barrier.close();
			}
		}));
	}

	private void observeRenewal(ProductionSupport support, Manifest.Dataset dataset, ScenarioRuntime runtime,
			RecoverySpec spec, RunSnapshot newRun, ClaimToken claim) {
		String leaseKey = runtime.runs.runLeaseKey(spec.newRunId());
		String fenceKey = runtime.runs.fenceKey(spec.newRunId());
		String leaseBefore = support.redis.opsForValue().get(leaseKey);
		String fenceBefore = support.redis.opsForValue().get(fenceKey);
		Long ttlBefore = support.redis.getExpire(leaseKey, TimeUnit.MILLISECONDS);
		support.require(dataset, "recovery_new_run_lease_held",
				leaseBefore != null && leaseBefore.equals(newRun.getRunEpoch() + "|" + runtime.leases.instanceId())
						&& fenceBefore != null && Long.parseLong(fenceBefore) == newRun.getRunEpoch()
						&& ttlBefore != null && ttlBefore > 500L,
				"new run lease/epoch/fence persisted before dispatch: lease=" + leaseBefore + " fence=" + fenceBefore
						+ " ttl=" + ttlBefore);
		ProductionDomainSupport.sleep(500L);
		String leaseAfter = support.redis.opsForValue().get(leaseKey);
		String fenceAfter = support.redis.opsForValue().get(fenceKey);
		Long ttlAfter = support.redis.getExpire(leaseKey, TimeUnit.MILLISECONDS);
		support.require(dataset, "recovery_new_run_renew_script_refreshes_ttl_not_unrenewed_decay_keeps_fence",
				leaseBefore.equals(leaseAfter) && fenceBefore.equals(fenceAfter)
						&& ttlAfter != null && ttlAfter > 1_500L && ttlAfter >= ttlBefore - 300L,
				"real RENEW_SCRIPT refreshed TTL and kept lease value/fence unchanged"
						+ " (TTL did not decay at the unrenewed 500ms rate, not a monotonic-increase claim): before="
						+ ttlBefore + " after=" + ttlAfter + " lease=" + leaseAfter + " fence=" + fenceAfter);
		dataset.attributes.put("renewLeaseBeforeMs", ttlBefore);
		dataset.attributes.put("renewLeaseAfterMs", ttlAfter);
		dataset.attributes.put("renewLeaseFenceBefore", fenceBefore);
		dataset.attributes.put("renewLeaseFenceAfter", fenceAfter);
		dataset.attributes.put("renewLeaseEpoch", newRun.getRunEpoch());
		dataset.attributes.put("renewClaimFence", claim.fence());
	}

	private void measureReject(ProductionSupport support, Manifest.Dataset dataset, ScenarioRuntime runtime,
			RecoverySpec spec) {
		RecoveryTools tools = runtime.tools();
		RecoveryCoordinator coordinator = runtime.coordinator(tools);
		support.stage(dataset, "recovery_reject_terminal", () -> support.identity(() -> {
			RecoveryExecutionResult result = coordinator.execute(spec.conversationId(), spec.oldRunId(),
					new ResumeCommand(spec.cardId(), ResumeDecision.REJECT, 1));
			support.require(dataset, "recovery_reject_outcome",
					"REJECTED".equals(result.outcome()), "REJECT outcome=" + result.outcome());
			PendingCardFact card = card(runtime, spec);
			TerminalCommit.Receipt receipt = runtime.terminal.receipt(spec.conversationId(), spec.oldRunId());
			RunSnapshot oldRun = runtime.runs.get(spec.oldRunId());
			support.require(dataset, "recovery_reject_card_and_run_state",
					card != null && card.status() == PendingStatus.REJECTED
							&& "REJECTED".equals(card.decision())
							&& oldRun != null && RunSnapshot.DONE.equals(oldRun.getStatus())
							&& receipt != null && "DONE".equals(receipt.terminalOutcome()),
					"reject closes card REJECTED and settles the run DONE with a receipt");
			support.require(dataset, "recovery_reject_no_tool_or_ledger_side_effect",
					tools.executions() == 0 && runtime.runs.ledger(spec.oldRunId()).isEmpty(),
					"reject never executes tools or writes execution ledger");
			support.require(dataset, "recovery_reject_receipt_replay_idempotent",
					runtime.terminal.replay(receipt, RunSnapshot.DONE,
							replayTurn(runtime, spec, RunSnapshot.DONE)).duplicate(),
					"reject terminal receipt replay is idempotent");
			support.require(dataset, "recovery_reject_cleanup",
					runtime.runs.contextFor(spec.oldRunId()) == null
							&& !support.redis.hasKey(ClaimCoordinator.claimKey(spec.conversationId()))
							&& !support.redis.hasKey(runtime.runs.runLeaseKey(spec.oldRunId())),
					"reject releases context/claim/run lease");
			dataset.attributes.put("rejectToolExecutions", tools.executions());
			dataset.attributes.put("rejectReceiptOutcome", receipt.terminalOutcome());
			dataset.attributes.put("rejectCardStatus", card.status().name());
		}));
	}

	private void measureCancel(ProductionSupport support, Manifest.Dataset dataset, ScenarioRuntime runtime,
			RecoverySpec spec) {
		RecoveryTools tools = runtime.tools();
		RecoveryCoordinator coordinator = runtime.coordinator(tools);
		support.stage(dataset, "recovery_cancel_terminal", () -> support.identity(() -> {
			RecoveryExecutionResult result = coordinator.execute(spec.conversationId(), spec.oldRunId(),
					new ResumeCommand(spec.cardId(), ResumeDecision.CANCEL, 1));
			support.require(dataset, "recovery_cancel_outcome",
					"CANCELLED".equals(result.outcome()), "CANCEL outcome=" + result.outcome());
			PendingCardFact card = card(runtime, spec);
			TerminalCommit.Receipt receipt = runtime.terminal.receipt(spec.conversationId(), spec.oldRunId());
			RunSnapshot oldRun = runtime.runs.get(spec.oldRunId());
			ConversationViewSnapshot snapshot = runtime.events.snapshot(spec.conversationId());
			support.require(dataset, "recovery_cancel_distinct_from_reject",
					card != null && card.status() == PendingStatus.CANCELLED
							&& "CANCELLED".equals(card.decision())
							&& oldRun != null && RunSnapshot.CANCELLED.equals(oldRun.getStatus())
							&& receipt != null && "CANCELLED".equals(receipt.terminalOutcome())
							&& !"REJECTED".equals(receipt.terminalOutcome())
							&& snapshot.activeRunId() == null && "IDLE".equals(snapshot.runStatus()),
					"cancel closes card CANCELLED and run CANCELLED, distinct from reject REJECTED/DONE");
			support.require(dataset, "recovery_cancel_no_tool_or_ledger_side_effect",
					tools.executions() == 0 && runtime.runs.ledger(spec.oldRunId()).isEmpty(),
					"cancel never executes tools or writes execution ledger");
			support.require(dataset, "recovery_cancel_receipt_replay_idempotent",
					runtime.terminal.replay(receipt, RunSnapshot.CANCELLED,
							replayTurn(runtime, spec, RunSnapshot.CANCELLED)).duplicate(),
					"cancel terminal receipt replay is idempotent");
			support.require(dataset, "recovery_cancel_cleanup",
					runtime.runs.contextFor(spec.oldRunId()) == null
							&& !support.redis.hasKey(ClaimCoordinator.claimKey(spec.conversationId()))
							&& !support.redis.hasKey(runtime.runs.runLeaseKey(spec.oldRunId())),
					"cancel releases context/claim/run lease");
			dataset.attributes.put("cancelToolExecutions", tools.executions());
			dataset.attributes.put("cancelReceiptOutcome", receipt.terminalOutcome());
			dataset.attributes.put("cancelCardStatus", card.status().name());
		}));
	}

	private static PendingCardFact card(ScenarioRuntime runtime, RecoverySpec spec) {
		return runtime.facts.listPendingFacts(spec.conversationId()).stream()
				.filter(item -> spec.cardId().equals(item.cardId())).findFirst().orElse(null);
	}

	private static PendingStatus cardStatus(ScenarioRuntime runtime, RecoverySpec spec) {
		PendingCardFact card = card(runtime, spec);
		return card == null ? null : card.status();
	}

	private static String rawTurnFact(ProductionSupport support, RecoverySpec spec) {
		Object raw = support.redis.opsForHash()
				.get(ConversationFactStore.turnKey(spec.conversationId(), spec.turnId()), "fact");
		return raw == null ? null : raw.toString();
	}

	private static TurnFact storedTurn(ProductionSupport support, RecoverySpec spec) {
		String raw = rawTurnFact(support, spec);
		if (raw == null) {
			throw new IllegalStateException("stored turn fact missing turnId=" + spec.turnId());
		}
		try {
			return ProtocolJson.READER.forType(TurnFact.class).readValue(raw);
		}
		catch (Exception ex) {
			throw new IllegalStateException("stored turn fact invalid turnId=" + spec.turnId(), ex);
		}
	}

	/**
	 * 还原 ConversationTerminalKernel 提交时的 finalTurn：turn 事实在提交脚本内 epoch/turnSeq 已更新，
	 * 原命令携带的是提交前读取的 turn（epoch = 提交前 facts epoch = 提交后 currentEpoch - 1）。
	 */
	private static TurnFact replayTurn(ScenarioRuntime runtime, RecoverySpec spec, String status) {
		TurnFact stored = storedTurn(runtime.support, spec);
		long originalEpoch = runtime.facts.currentEpoch(spec.conversationId()) - 1L;
		return new TurnFact(stored.turnId(), stored.turnSeq(), originalEpoch, stored.clientRequestId(),
				stored.startedAt(), status, stored.messages());
	}

	private static TurnFact finalTurn(ScenarioRuntime runtime, RecoverySpec spec, String finalText) {
		TurnFact current = runtime.facts.load(spec.conversationId()).turns().stream()
				.filter(turn -> spec.turnId().equals(turn.turnId())).findFirst()
				.orElseThrow(() -> new IllegalStateException("turn fact missing turnId=" + spec.turnId()));
		List<MessageFact> messages = new ArrayList<>(current.messages());
		messages.add(new MessageFact("m-final-" + spec.suffix() + "-" + Math.abs(finalText.hashCode()),
				messages.size() + 1L, "assistant", "FINAL",
				List.of(new PartFact("p-final-" + spec.suffix(), 1, "text", finalText))));
		return new TurnFact(current.turnId(), current.turnSeq(), runtime.facts.currentEpoch(spec.conversationId()),
				current.clientRequestId(), current.startedAt(), RunSnapshot.DONE, messages);
	}

	private static PendingToolCall legacyPending(String toolCallId, long nowMs) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(TOOL_NAME);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments(TOOL_ARGUMENTS);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setRequestedAtMs(nowMs);
		return pending;
	}

	private static RecoverySpec spec(Manifest.Dataset dataset, String suffix) {
		String conversationId = dataset.sessionId + "-recovery-" + suffix;
		String oldRunId = TestRunIds.of(conversationId, "old-" + suffix);
		String turnId = "turn-recovery-" + suffix;
		String cardId = "tool:call-recovery-" + suffix;
		String toolCallId = "call-recovery-" + suffix;
		String newRunId = conversationId + "." + UUID.nameUUIDFromBytes(
				("b3d-f:" + oldRunId + ":" + cardId).getBytes(StandardCharsets.UTF_8));
		return new RecoverySpec(suffix, conversationId, oldRunId, newRunId, turnId, cardId, toolCallId);
	}

	private record RecoverySpec(String suffix, String conversationId, String oldRunId, String newRunId,
			String turnId, String cardId, String toolCallId) {
	}

	private record ConversationEventStoreHead(long version, String activeRunId) {
	}

	private static final class ScenarioRuntime implements AutoCloseable {

		private final ProductionSupport support;

		private final Manifest.Dataset dataset;

		private final AiProperties properties = new AiProperties();

		private final ConversationFactStore facts;

		private final RedisConversationEventStore events;

		private final TerminalCommit terminal;

		private final ConversationTerminalKernel kernel;

		private final LeaseService leases;

		private final RunStore runs;

		private final ClaimCoordinator claims;

		private final ScheduledExecutorService renewExecutor;

		private final ExecutorService toolExecutor;

		private final ToolPreflightService preflight;

		private final RecoveryViewMapper mapper = new RecoveryViewMapper();

		private final ResilientChatService chat;

		private final SseChatEmitter emitter;

		private ScenarioRuntime(ProductionSupport support, Manifest.Dataset dataset) {
			this.support = support;
			this.dataset = dataset;
			this.properties.getLease().setTtl(LEASE_TTL);
			this.properties.getLease().setRenewInterval(RENEW_INTERVAL);
			Clock clock = Clock.systemUTC();
			this.facts = new ConversationFactStore(support.redis, this.properties, clock);
			this.events = new RedisConversationEventStore(support.redis, clock);
			this.terminal = new TerminalCommit(support.redis, clock);
			ConversationSnapshotProjector projector = new ConversationSnapshotProjector(this.facts, this.events);
			this.kernel = new ConversationTerminalKernel(this.terminal, this.facts, this.events, projector,
					this.mapper);
			this.renewExecutor = Executors.newScheduledThreadPool(2);
			this.leases = new LeaseService(support.redis, this.properties,
					scheduler(this.renewExecutor, support, dataset, RENEWAL_STAGE), "perf-recovery");
			this.runs = new RunStore(support.redis, this.properties, this.leases);
			this.claims = new ClaimCoordinator(this.leases, this.facts, System::currentTimeMillis);
			this.toolExecutor = Executors.newSingleThreadExecutor();
			this.preflight = preflight();
			RunRegistry registry = mock(RunRegistry.class);
			this.emitter = mock(SseChatEmitter.class);
			when(registry.of(anyString())).thenReturn(this.emitter);
			when(this.emitter.doneWithOutcome(anyMap(), any(), anyMap(), any()))
					.thenReturn(SseChatEmitter.TerminalEmitOutcome.APPENDED);
			ToolRegistry toolRegistry = mock(ToolRegistry.class);
			when(toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
			ContextBuilder contextBuilder = mock(ContextBuilder.class);
			when(contextBuilder.buildBoundedBusiness(any(AiContext.class), anyList())).thenReturn(null);
			when(contextBuilder.buildContextMessage(any(AiContext.class))).thenReturn("");
			this.chat = new ResilientChatService(null, new MessageJsonCodec(), this.runs, registry, toolRegistry,
					contextBuilder, null, this.properties, null, null, null, null);
			ReflectionTestUtils.setField(this.chat, "conversationFactStore", this.facts);
			ReflectionTestUtils.setField(this.chat, "projectionBuilder", new ProjectionBuilder());
		}

		private RecoveryTools tools() {
			return new RecoveryTools(this.runs, this.preflight, this.properties, this.toolExecutor);
		}

		private RecoveryCoordinator coordinator(RecoveryTools tools) {
			RecoveryCoordinator coordinator = new RecoveryCoordinator(this.facts, this.runs, this.mapper,
					RecoveryViewMapper.NO_RESULT_VIEW, this.claims, tools, this.chat);
			ReflectionTestUtils.setField(coordinator, "terminalKernel", this.kernel);
			return coordinator;
		}

		private Function<Runnable, Runnable> wrap(String stage) {
			return task -> () -> {
				CommandObservation.StageContext previous = this.support.commandMetrics.enterStage(
						this.dataset.scenario, "measure", stage);
				try {
					task.run();
				}
				finally {
					this.support.commandMetrics.restore(previous);
				}
			};
		}

		private ToolPreflightService preflight() {
			DefinitionService definitionService = mock(DefinitionService.class);
			when(definitionService.findByCode(anyString())).thenAnswer(invocation -> {
				if ("CURRENCY".equals(invocation.getArgument(0))) {
					return currencyDefinition();
				}
				throw new ResourceNotFoundException("unknown definition " + invocation.getArgument(0));
			});
			return new ToolPreflightService(mock(JobService.class), mock(TaskFileRepository.class),
					mock(ConfigStagingRowRepository.class), definitionService);
		}

		private static ConfigDefinition currencyDefinition() {
			ConfigDefinition definition = new ConfigDefinition();
			definition.setCode("CURRENCY");
			definition.setName("货币字典");
			definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
			ConfigField field = new ConfigField();
			field.setDefCode("CURRENCY");
			field.setCode("code");
			field.setLabel("货币代码");
			field.setKey(true);
			field.setFieldType(ConfigField.FieldType.STRING);
			definition.getFields().add(field);
			return definition;
		}

		@Override
		public void close() {
			this.toolExecutor.shutdownNow();
			this.renewExecutor.shutdownNow();
		}
	}

	private static LeaseService.RenewScheduler scheduler(ScheduledExecutorService executor,
			ProductionSupport support, Manifest.Dataset dataset, String stage) {
		return (task, interval) -> {
			long millis = Math.max(5L, interval.toMillis());
			ScheduledFuture<?> future = executor.scheduleAtFixedRate(() -> {
				CommandObservation.StageContext previous = support.commandMetrics.enterStage(
						dataset.scenario, "measure", stage);
				try {
					task.run();
				}
				finally {
					support.commandMetrics.restore(previous);
				}
			}, millis, millis, TimeUnit.MILLISECONDS);
			return () -> future.cancel(false);
		};
	}

	/**
	 * 受控工具结算 fixture（不是生产 SpToolCallingManager 执行主链）：只真实调用
	 * {@code ToolPreflightService.inspect} 与真实 {@code RunStore.appendLedger} 记账，
	 * 不执行生产 executeOnce、工具认领、资源锁、tool_start/tool_result 帧与 pending 回写路径。
	 */
	private static final class RecoveryTools extends SpToolCallingManager {

		private final RunStore runs;

		private final ToolPreflightService preflight;

		private final AtomicInteger executions = new AtomicInteger();

		private final AtomicInteger preflightCalls = new AtomicInteger();

		private final AtomicReference<Boolean> preflightPassed = new AtomicReference<>(false);

		private RecoveryTools(RunStore runs, ToolPreflightService preflight, AiProperties properties,
				ExecutorService toolExecutor) {
			super(runs, null, null, null, new MessageJsonCodec(), null, null, null, List.of(), preflight, null, null,
					null, properties, toolExecutor);
			this.runs = runs;
			this.preflight = preflight;
		}

		@Override
		public Prompt recoveryPrompt(String runId, String requestText) {
			return new Prompt(List.of(new UserMessage(String.valueOf(requestText))));
		}

		@Override
		public String resolvePending(String runId, Prompt prompt, PendingToolCall pending,
				com.example.configmgr.export.filter.ExportJobInput input) {
			return resolvePending(runId, prompt, pending);
		}

		@Override
		public String resolvePending(String runId, Prompt prompt, PendingToolCall pending) {
			if (!PendingToolCall.APPROVED.equals(pending.getStatus())) {
				return "用户拒绝了该操作，工具未执行。";
			}
			ToolPreflightService.PreflightReport report = this.preflight.inspect(pending.getName(),
					pending.getArguments(), AiContext.empty());
			this.preflightCalls.incrementAndGet();
			this.preflightPassed.set(report.pass());
			if (!report.pass() || report.checks().isEmpty()) {
				throw new IllegalStateException("real ToolPreflightService.inspect failed: checks="
						+ report.checks());
			}
			String result = "{\"ok\":true,\"outcome\":\"ok\",\"message\":\"perf-recovery-tool\"}";
			this.executions.incrementAndGet();
			pending.setOutcome(ToolOutcome.OK.wire());
			pending.setExecuted(true);
			pending.setExecutedBy("perf-recovery-tool");
			pending.setResultText(result);
			this.runs.appendLedger(runId, pending, result);
			return result;
		}

		private int executions() {
			return this.executions.get();
		}

		private int preflightCalls() {
			return this.preflightCalls.get();
		}

		private boolean preflightPassed() {
			return Boolean.TRUE.equals(this.preflightPassed.get());
		}
	}

	private static final class RejectingExecutor implements Executor {

		@Override
		public void execute(Runnable command) {
			throw new RejectedExecutionException("PERF_INJECTED " + FAULT_STAGE);
		}
	}

	private static final class BarrierExecutor implements Executor, AutoCloseable {

		private final ExecutorService delegate = Executors.newSingleThreadExecutor();

		private final CountDownLatch started = new CountDownLatch(1);

		private final CountDownLatch release = new CountDownLatch(1);

		private final CountDownLatch finished = new CountDownLatch(1);

		private final AtomicReference<Throwable> failure = new AtomicReference<>();

		private final Function<Runnable, Runnable> wrap;

		private BarrierExecutor(Function<Runnable, Runnable> wrap) {
			this.wrap = wrap;
		}

		@Override
		public void execute(Runnable command) {
			this.delegate.execute(() -> {
				try {
					this.started.countDown();
					awaitLatch(this.release, 30_000L, "barrier release");
					this.wrap.apply(command).run();
				}
				catch (Throwable ex) {
					this.failure.set(ex);
				}
				finally {
					this.finished.countDown();
				}
			});
		}

		private void awaitStarted(long timeoutMs) {
			awaitLatch(this.started, timeoutMs, "drive task started");
		}

		private void release() {
			this.release.countDown();
		}

		private void awaitFinished(long timeoutMs) {
			awaitLatch(this.finished, timeoutMs, "drive task finished");
		}

		private void throwIfFailed() {
			Throwable ex = this.failure.get();
			if (ex != null) {
				throw new IllegalStateException("barrier drive task failed", ex);
			}
		}

		private static void awaitLatch(CountDownLatch latch, long timeoutMs, String detail) {
			try {
				if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
					throw new IllegalStateException("timed out waiting for " + detail);
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("interrupted waiting for " + detail, ex);
			}
		}

		@Override
		public void close() {
			this.release.countDown();
			this.delegate.shutdownNow();
		}
	}
}
