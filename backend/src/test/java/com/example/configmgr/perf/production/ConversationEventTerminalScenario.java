package com.example.configmgr.perf.production;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.AppendResult;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ConversationDelta;
import com.example.configmgr.ai.run.ConversationEventCandidate;
import com.example.configmgr.ai.run.ConversationFinalizingException;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.ConversationTerminalKernel;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.RecoveryViewMapper;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.ReplayPage;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TerminalCommit;
import com.example.configmgr.ai.run.TerminalCommitCommand;
import com.example.configmgr.ai.run.TerminalCommitResult;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.perf.redis.Manifest;
import com.fasterxml.jackson.databind.JsonNode;

/** B6 main-chain scenario: conversation event stream, snapshot, replay/trim, terminal attempt/receipt/commit. */
final class ConversationEventTerminalScenario implements ProductionScenario {

	private static final long RUN_EPOCH = 1L;

	private static final long CLAIM_FENCE = 11L;

	@Override
	public String id() {
		return "conversation_event_snapshot_terminal";
	}

	@Override
	public Manifest.Dataset generate(ProductionSupport support, Manifest.Dataset dataset) {
		String conversationId = dataset.sessionId;
		String runId = TestRunIds.of(conversationId, "b6-terminal");
		String finalTurnId = "b6-final-turn";
		long nowMs = System.currentTimeMillis();
		dataset.attributes.put("runId", runId);
		dataset.attributes.put("finalTurnId", finalTurnId);
		dataset.attributes.put("runEpoch", RUN_EPOCH);
		dataset.attributes.put("claimFence", CLAIM_FENCE);
		ProductionDomainSupport.ownConversation(support, dataset, conversationId);
		ProductionDomainSupport.ownRun(support, dataset, runId);
		ProductionDomainSupport.ownTurn(support, dataset, conversationId, finalTurnId);
		support.ownZSetMember(dataset, SessionDueIndex.DUE_KEY, conversationId);
		support.stage(dataset, "b6_seed_conversation_and_active_run", () -> support.identity(() -> {
			ConversationFactStore facts = new ConversationFactStore(support.redis, support.aiProperties,
					Clock.systemUTC());
			facts.create(conversationId, Instant.ofEpochMilli(nowMs));
			Map<String, String> meta = new LinkedHashMap<>();
			meta.put("eventSeq", "0");
			meta.put("runVersion", "1");
			meta.put("activeRunId", runId);
			meta.put("runStatus", RunSnapshot.RUNNING);
			support.redis.opsForHash().putAll(ConversationFactStore.metaKey(conversationId), meta);
			RunSnapshot snapshot = new RunSnapshot();
			snapshot.setRunId(runId);
			snapshot.setTurnId(runId);
			snapshot.setSessionId(conversationId);
			snapshot.setTenantId(support.cfg.tenantId);
			snapshot.setUserId(support.cfg.userId);
			snapshot.setStatus(RunSnapshot.RUNNING);
			snapshot.setRunEpoch(RUN_EPOCH);
			snapshot.setCreatedAtMs(nowMs);
			snapshot.setUpdatedAtMs(nowMs);
			try {
				support.redis.opsForValue().set(RedisConversationEventStore.runKey(conversationId, runId),
						support.mapper.writeValueAsString(snapshot), support.ttl());
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
			support.redis.opsForValue().set(RedisConversationEventStore.runStateKey(conversationId, runId),
					RunSnapshot.RUNNING, support.ttl());
			support.redis.opsForValue().set(RedisConversationEventStore.leaseKey(conversationId, runId),
					RUN_EPOCH + "|owner-" + runId, Duration.ofSeconds(60));
			support.redis.opsForValue().set(RedisConversationEventStore.fenceKey(conversationId, runId),
					String.valueOf(RUN_EPOCH), support.ttl());
			support.redis.opsForValue().set(ClaimCoordinator.claimKey(conversationId),
					CLAIM_FENCE + "|claim-owner", Duration.ofSeconds(60));
		}));
		String projectionConversationId = conversationId + "-projection";
		String projectionRunId = TestRunIds.of(projectionConversationId, "b6-terminal");
		String cardsConversationId = conversationId + "-cards";
		String cardsRunId = TestRunIds.of(cardsConversationId, "b6-terminal");
		String cardsTurnId = "b6-cards-final-turn";
		String emptyPartsConversationId = conversationId + "-empty-parts";
		String emptyPartsRunId = TestRunIds.of(emptyPartsConversationId, "b6-terminal");
		String emptyPartsTurnId = "b6-empty-parts-turn";
		String emptyMessagesConversationId = conversationId + "-empty-messages";
		String emptyMessagesRunId = TestRunIds.of(emptyMessagesConversationId, "b6-terminal");
		String emptyMessagesTurnId = "b6-empty-messages-turn";
		dataset.attributes.put("projectionConversationId", projectionConversationId);
		dataset.attributes.put("projectionRunId", projectionRunId);
		dataset.attributes.put("cardsConversationId", cardsConversationId);
		dataset.attributes.put("cardsRunId", cardsRunId);
		dataset.attributes.put("cardsTurnId", cardsTurnId);
		dataset.attributes.put("emptyPartsConversationId", emptyPartsConversationId);
		dataset.attributes.put("emptyPartsRunId", emptyPartsRunId);
		dataset.attributes.put("emptyPartsTurnId", emptyPartsTurnId);
		dataset.attributes.put("emptyMessagesConversationId", emptyMessagesConversationId);
		dataset.attributes.put("emptyMessagesRunId", emptyMessagesRunId);
		dataset.attributes.put("emptyMessagesTurnId", emptyMessagesTurnId);
		ProductionDomainSupport.ownConversation(support, dataset, projectionConversationId);
		ProductionDomainSupport.ownRun(support, dataset, projectionRunId);
		support.ownZSetMember(dataset, SessionDueIndex.DUE_KEY, projectionConversationId);
		ProductionDomainSupport.ownConversation(support, dataset, cardsConversationId);
		ProductionDomainSupport.ownRun(support, dataset, cardsRunId);
		ProductionDomainSupport.ownTurn(support, dataset, cardsConversationId, cardsTurnId);
		support.ownZSetMember(dataset, SessionDueIndex.DUE_KEY, cardsConversationId);
		ProductionDomainSupport.ownConversation(support, dataset, emptyPartsConversationId);
		ProductionDomainSupport.ownRun(support, dataset, emptyPartsRunId);
		ProductionDomainSupport.ownTurn(support, dataset, emptyPartsConversationId, emptyPartsTurnId);
		support.ownZSetMember(dataset, SessionDueIndex.DUE_KEY, emptyPartsConversationId);
		ProductionDomainSupport.ownConversation(support, dataset, emptyMessagesConversationId);
		ProductionDomainSupport.ownRun(support, dataset, emptyMessagesRunId);
		ProductionDomainSupport.ownTurn(support, dataset, emptyMessagesConversationId, emptyMessagesTurnId);
		support.ownZSetMember(dataset, SessionDueIndex.DUE_KEY, emptyMessagesConversationId);
		seedConversationRun(support, dataset, "b6_seed_projection_conversation", projectionConversationId,
				projectionRunId, nowMs);
		seedConversationRun(support, dataset, "b6_seed_cards_conversation", cardsConversationId, cardsRunId, nowMs);
		seedConversationRun(support, dataset, "b6_seed_empty_parts_conversation", emptyPartsConversationId,
				emptyPartsRunId, nowMs);
		seedConversationRun(support, dataset, "b6_seed_empty_messages_conversation", emptyMessagesConversationId,
				emptyMessagesRunId, nowMs);
		return dataset;
	}

	@Override
	public void measure(ProductionSupport support, Manifest.Dataset dataset) {
		String conversationId = dataset.sessionId;
		String runId = String.valueOf(dataset.attributes.get("runId"));
		String finalTurnId = String.valueOf(dataset.attributes.get("finalTurnId"));
		Clock clock = Clock.systemUTC();
		ConversationFactStore facts = new ConversationFactStore(support.redis, support.aiProperties, clock);
		RedisConversationEventStore events = new RedisConversationEventStore(support.redis, clock);
		TerminalCommit terminal = new TerminalCommit(support.redis, clock);
		ConversationSnapshotProjector projector = new ConversationSnapshotProjector(facts, events);
		support.stage(dataset, "b6_event_append_snapshot_replay_trim", () -> support.identity(() -> {
			ConversationViewSnapshot current = new ConversationViewSnapshot(conversationId, 1L, 0L, runId,
					"RUNNING", List.of(), List.of(), false);
			AppendResult first = null;
			ConversationEventCandidate firstCandidate = null;
			for (int index = 1; index <= 5; index++) {
				String content = "v" + index;
				ConversationDelta preview = delta(conversationId, runId, "part_delta", content, "m-live", "p-live");
				ConversationViewSnapshot snapshotBase = projector.applyCandidate(current, preview);
				ConversationEventCandidate candidate = candidate(conversationId, runId, "evt-b6-" + index,
						current.coveredSeq(), snapshotBase, "part_delta", content, "m-live", "p-live");
				AppendResult result = events.append(candidate);
				support.require(dataset, "b6_event_append_seq_" + index,
						result.eventSeq() == index && !result.duplicate() && result.conversationId().equals(conversationId),
						"real B6 append returns contiguous eventSeq=" + result.eventSeq());
				if (index == 1) {
					first = result;
					firstCandidate = candidate;
				}
				current = events.snapshot(conversationId);
			}
			AppendResult duplicate = events.append(firstCandidate);
			support.require(dataset, "b6_event_idempotent_replay",
					duplicate.duplicate() && duplicate.eventSeq() == first.eventSeq(),
					"same eventId and fingerprint replays without advancing eventSeq");
			Long streamSizeAfterReplay = support.redis.opsForStream().size(
					RedisConversationEventStore.eventsKey(conversationId));
			support.require(dataset, "b6_stream_single_entry_after_replay",
					streamSizeAfterReplay != null && streamSizeAfterReplay == 5L,
					"duplicate append does not add another stream entry");
			support.require(dataset, "b6_snapshot_materialized",
					current.coveredSeq() == 5L && current.version() == 1L && current.activeRunId().equals(runId)
							&& current.messages().stream().anyMatch(message -> "m-live".equals(message.messageId())),
					"snapshot advances coveredSeq/version and materializes the live message");

			ReplayPage page = events.replay(conversationId, 0L, 2);
			support.require(dataset, "b6_replay_page",
					page.status() == ReplayPage.ReplayStatus.OK && page.highSeq() == 5L && page.lowSeq() == 1L
							&& page.events().size() == 2 && page.events().get(0).eventSeq() == 1L
							&& page.events().get(1).eventSeq() == 2L,
					"replay returns bounded page and current low watermark");
			support.require(dataset, "b6_replay_cursor_ahead",
					events.replay(conversationId, 6L, 10).status() == ReplayPage.ReplayStatus.CURSOR_AHEAD,
					"cursor beyond highSeq is reported as CURSOR_AHEAD");
			support.require(dataset, "b6_replay_version_mismatch",
					events.replay(conversationId, 0L, 10, 99L, null).status()
							== ReplayPage.ReplayStatus.VERSION_MISMATCH,
					"wrong expectedVersion is reported as VERSION_MISMATCH");
			support.require(dataset, "b6_replay_run_switch",
					events.replay(conversationId, 0L, 10, 1L, "other-run").status()
							== ReplayPage.ReplayStatus.RUN_SWITCH,
					"wrong expectedRunId is reported as RUN_SWITCH");

			long newLow = events.trim(conversationId, 2);
			support.require(dataset, "b6_trim_advances_low_by_survivor",
					newLow == 4L && "4".equals(support.redis.opsForValue().get(
							RedisConversationEventStore.eventTrimKey(conversationId))),
					"trim keep=2 advances lowSeq to first surviving event 4");
			support.require(dataset, "b6_replay_archive_gap",
					events.replay(conversationId, 2L, 10).status() == ReplayPage.ReplayStatus.ARCHIVE_GAP,
					"cursor before low watermark reports ARCHIVE_GAP");
			ReplayPage boundary = events.replay(conversationId, 3L, 10);
			support.require(dataset, "b6_replay_after_trim_boundary",
					boundary.status() == ReplayPage.ReplayStatus.OK && boundary.events().size() == 2
							&& boundary.events().get(0).eventSeq() == 4L
							&& boundary.events().get(1).eventSeq() == 5L,
					"replay from lowSeq-1 returns surviving events only");
			dataset.attributes.put("eventSeqAfterAppends", current.coveredSeq());
			dataset.attributes.put("trimLowSeq", newLow);
		}));

		support.stage(dataset, "b6_terminal_attempt_receipt_commit_and_replay", () -> support.identity(() -> {
			ConversationViewSnapshot current = events.snapshot(conversationId);
			long factEpoch = facts.currentEpoch(conversationId);
			long factVersion = facts.currentFactVersion(conversationId);
			String terminalEventId = "terminal:" + runId + ":DONE";
			long attemptTtl = terminal.beginFinalizing(conversationId, runId, RUN_EPOCH, CLAIM_FENCE,
					"claim-owner", "owner-" + runId, terminalEventId, "DONE", current.version());
			support.require(dataset, "b6_terminal_attempt_persisted",
					attemptTtl > 0L && support.redis.hasKey(
							RedisConversationEventStore.terminalAttemptKey(conversationId, runId)),
					"beginFinalizing persists the same-slot attempt marker with positive TTL");
			boolean finalizing = false;
			try {
				events.snapshot(conversationId);
			}
			catch (ConversationFinalizingException ex) {
				finalizing = true;
			}
			support.require(dataset, "b6_snapshot_fails_closed_while_finalizing", finalizing,
					"snapshot read during FINALIZING fails closed instead of exposing stale state");

			TurnFact finalTurn = new TurnFact(finalTurnId, 0L, factEpoch, "req-b6-final", Instant.now(), "FINAL",
					List.of(new MessageFact("m-final", 0L, "assistant", "FINAL",
							List.of(new PartFact("p-final", 1, "text", "final")))));
			List<ConversationViewSnapshot.ViewMessage> messages = new ArrayList<>(current.messages());
			messages.add(new ConversationViewSnapshot.ViewMessage("m-final", "ASSISTANT", "CLOSED",
					List.of(new ConversationViewSnapshot.ViewPart("m-final:text", "text", "final", false, true)),
					Map.of()));
			ConversationViewSnapshot terminalSnapshot = new ConversationViewSnapshot(conversationId,
					current.version(), current.coveredSeq(), null, "IDLE", messages, current.pendingCards(),
					current.degraded());
			TerminalCommitCommand command = new TerminalCommitCommand(conversationId, runId, RUN_EPOCH, CLAIM_FENCE,
					"claim-owner", "owner-" + runId, "DONE", terminalEventId, current.version(), factEpoch,
					factVersion, current.coveredSeq(), finalTurn, List.of(), terminalSnapshot,
					Map.of("outcome", "DONE"));
			TerminalCommitResult committed = terminal.commit(command);
			support.require(dataset, "b6_terminal_commit_result",
					!committed.duplicate() && committed.eventSeq() == 6L && committed.coveredSeq() == 6L
							&& "DONE".equals(committed.terminalOutcome()),
					"TerminalCommit atomically writes terminal frame, final turn and snapshot");
			TerminalCommit.Receipt receipt = terminal.receipt(conversationId, runId);
			support.require(dataset, "b6_terminal_receipt",
					receipt != null && terminalEventId.equals(receipt.terminalEventId())
							&& RUN_EPOCH == receipt.runEpoch() && CLAIM_FENCE == receipt.claimFence(),
					"terminal receipt records terminalEventId/outcome and run/claim fence");
			Long streamSizeAfterCommit = support.redis.opsForStream().size(
					RedisConversationEventStore.eventsKey(conversationId));
			String snapshotRawAfterCommit = support.redis.opsForValue().get(
					RedisConversationEventStore.snapshotKey(conversationId));
			String rawFactAfterCommit = factRaw(support, conversationId, finalTurnId);
			TerminalCommitResult replay = terminal.commit(command);
			Long streamSizeAfterReplay = support.redis.opsForStream().size(
					RedisConversationEventStore.eventsKey(conversationId));
			support.require(dataset, "b6_terminal_commit_replay_idempotent",
					replay.duplicate() && replay.eventSeq() == committed.eventSeq()
							&& streamSizeAfterCommit != null && streamSizeAfterCommit.equals(streamSizeAfterReplay),
					"same terminal command replays the first receipt without adding a frame");
			support.require(dataset, "b6_terminal_replay_snapshot_fact_unchanged",
					snapshotRawAfterCommit != null && snapshotRawAfterCommit.equals(
							support.redis.opsForValue().get(RedisConversationEventStore.snapshotKey(conversationId)))
							&& rawFactAfterCommit != null
							&& rawFactAfterCommit.equals(factRaw(support, conversationId, finalTurnId)),
					"same terminal command replay keeps snapshot and raw final-turn fact unchanged");
			TerminalCommitResult receiptReplay = terminal.replay(receipt, RunSnapshot.DONE, finalTurn);
			TerminalCommit.Receipt receiptAfterReplay = terminal.receipt(conversationId, runId);
			support.require(dataset, "b6_terminal_receipt_replay_unchanged",
					receiptReplay.duplicate() && receiptReplay.eventSeq() == committed.eventSeq()
							&& receiptReplay.eventSeq() == receipt.eventSeq()
							&& streamSizeAfterCommit != null && streamSizeAfterCommit.equals(
									support.redis.opsForStream().size(
											RedisConversationEventStore.eventsKey(conversationId)))
							&& snapshotRawAfterCommit.equals(
									support.redis.opsForValue().get(
											RedisConversationEventStore.snapshotKey(conversationId)))
							&& rawFactAfterCommit.equals(factRaw(support, conversationId, finalTurnId))
							&& receiptAfterReplay != null
							&& Objects.equals(receiptAfterReplay.fingerprint(), receipt.fingerprint()),
					"receipt replay keeps eventSeq/stream/snapshot/raw fact and receipt fingerprint unchanged");
			support.require(dataset, "b6_terminal_state_visible",
					"DONE".equals(support.redis.opsForValue().get(
							RedisConversationEventStore.runStateKey(conversationId, runId)))
							&& !support.redis.opsForHash().hasKey(ConversationFactStore.metaKey(conversationId),
									"terminalAttempt")
							&& !support.redis.hasKey(
									RedisConversationEventStore.terminalAttemptKey(conversationId, runId)),
					"commit clears the FINALIZING pointer/attempt key and marks the run state DONE");
			ConversationViewSnapshot after = events.snapshot(conversationId);
			support.require(dataset, "b6_snapshot_after_terminal",
					after.coveredSeq() == 6L && "IDLE".equals(after.runStatus())
							&& after.messages().stream().anyMatch(message -> "m-final".equals(message.messageId())),
					"terminal snapshot is readable again with coveredSeq 6 and final message");
			dataset.attributes.put("terminalEventSeq", committed.eventSeq());
			dataset.attributes.put("terminalReceiptLowSeq", receipt.lowSeq());
		}));

		support.stage(dataset, "b6_projection_open_closed_reopen_status_consistency", () -> support.identity(() -> {
			String cid = String.valueOf(dataset.attributes.get("projectionConversationId"));
			String projectionRun = String.valueOf(dataset.attributes.get("projectionRunId"));
			ConversationSnapshotProjector projection = new ConversationSnapshotProjector(facts, events);
			String messageId = "m-projection-status";
			String partId = "p-projection-status";
			ConversationViewSnapshot base = new ConversationViewSnapshot(cid, 1L, 0L, projectionRun, "RUNNING",
					List.of(), List.of(), false);
			ProjectionStep open = appendProjectionEvent(events, projection, base, cid, projectionRun,
					"evt-projection-open", messageId, partId, "tool_start", toolPayload(null), true, false);
			requireProjectionStatus(support, dataset, projection, cid, messageId, open, "STREAMING",
					"b6_projection_open_status_consistent", "open");
			ProjectionStep closed = appendProjectionEvent(events, projection, open.stored(), cid, projectionRun,
					"evt-projection-closed", messageId, partId, "tool_result", toolPayload(null), false, true);
			requireProjectionStatus(support, dataset, projection, cid, messageId, closed, "CLOSED",
					"b6_projection_closed_status_consistent", "closed");
			ProjectionStep reopened = appendProjectionEvent(events, projection, closed.stored(), cid, projectionRun,
					"evt-projection-reopened", messageId, partId, "part_delta", toolPayload("again"), true, false);
			requireProjectionStatus(support, dataset, projection, cid, messageId, reopened, "STREAMING",
					"b6_projection_reopen_status_consistent", "reopened");
			dataset.attributes.put("projectionStatusEventSeq", reopened.stored().coveredSeq());
		}));

		support.stage(dataset, "b6_terminal_preclosed_cards_settlement_and_replay", () -> support.identity(() -> {
			String cid = String.valueOf(dataset.attributes.get("cardsConversationId"));
			String cardsRun = String.valueOf(dataset.attributes.get("cardsRunId"));
			String cardsTurn = String.valueOf(dataset.attributes.get("cardsTurnId"));
			ConversationSnapshotProjector cardProjector = new ConversationSnapshotProjector(facts, events);
			ConversationViewSnapshot initial = new ConversationViewSnapshot(cid, 1L, 0L, cardsRun, "RUNNING",
					List.of(), List.of(), false);
			appendProjectionEvent(events, cardProjector, initial, cid, cardsRun, "evt-cards-init", "m-cards-live",
					"p-cards-live", "part_delta", payload("cards-live"), true, false);
			ConversationViewSnapshot base = events.snapshot(cid);
			Instant cardAt = Instant.now();
			List<PendingCardFact> pendingFacts = List.of(
					new PendingCardFact("card-approved", "TOOL", cardsRun, cardsRun, 1, 1,
							PendingStatus.PENDING, null, "call-approved", cardAt.toEpochMilli()),
					new PendingCardFact("card-rejected", "TOOL", cardsRun, cardsRun, 1, 1,
							PendingStatus.PENDING, null, "call-rejected", cardAt.toEpochMilli()),
					new PendingCardFact("card-cancelled", "TOOL", cardsRun, cardsRun, 1, 1,
							PendingStatus.PENDING, null, "call-cancelled", cardAt.toEpochMilli()));
			for (PendingCardFact card : pendingFacts) {
				facts.putPending(cid, card, facts.currentEpoch(cid));
			}
			List<ConversationViewSnapshot.ViewPendingCard> pendingViews = new ArrayList<>();
			for (PendingCardFact card : facts.listPendingFacts(cid)) {
				pendingViews.add(viewCard(card));
			}
			Map<String, Object> pendingPayload = payload("cards-live");
			ConversationDelta pendingDelta = new ConversationDelta(cid, base.version(), 0L, cardsRun, "part_delta",
					pendingPayload, "m-cards-live", "p-cards-live", true, false, "delta");
			ConversationViewSnapshot applied = cardProjector.applyCandidate(base, pendingDelta);
			ConversationViewSnapshot pendingSnapshot = new ConversationViewSnapshot(cid, applied.version(),
					applied.coveredSeq(), cardsRun, "RUNNING", applied.messages(), pendingViews,
					applied.degraded());
			events.append(new ConversationEventCandidate(cid, cardsRun, RUN_EPOCH, CLAIM_FENCE, "evt-cards-pending",
					base.version(), "part_delta", pendingPayload, "delta", "m-cards-live", "p-cards-live",
					true, false, base.coveredSeq(), pendingSnapshot));
			ConversationViewSnapshot oldSnapshot = events.snapshot(cid);
			support.require(dataset, "b6_cards_old_snapshot_pending",
					oldSnapshot.pendingCards().size() == 3 && oldSnapshot.pendingCards().stream()
							.allMatch(card -> "PENDING".equals(card.status()) && card.decision() == null
									&& card.version() == 1),
					"old snapshot exposes the pre-closed cards as PENDING with version=1");
			String oldLivePayload = messagePayload(oldSnapshot, "m-cards-live");
			String projectedLivePayload = messagePayload(cardProjector.project(cid), "m-cards-live");
			support.require(dataset, "b6_cards_old_snapshot_matches_projection",
					oldLivePayload != null && oldLivePayload.equals(projectedLivePayload),
					"old snapshot message payload matches active-event projection payload=" + oldLivePayload);
			facts.closeCard(cid, "card-approved", PendingStatus.APPROVED, facts.currentEpoch(cid), 1);
			facts.closeCard(cid, "card-rejected", PendingStatus.REJECTED, facts.currentEpoch(cid), 1);
			facts.closeCard(cid, "card-cancelled", PendingStatus.CANCELLED, facts.currentEpoch(cid), 1);
			TurnFact finalTurn = new TurnFact(cardsTurn, 0L, facts.currentEpoch(cid), "req-cards-final", Instant.now(),
					"FINAL", List.of(new MessageFact("m-cards-final", 0L, "assistant", "FINAL",
							List.of(new PartFact("p-cards-final", 1, "text", "cards final")))));
			RunSnapshot run = runSnapshot(support, cid, cardsRun, System.currentTimeMillis());
			ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, Instant.now().plusSeconds(60));
			ConversationTerminalKernel kernel = new ConversationTerminalKernel(terminal, facts, events, cardProjector,
					new RecoveryViewMapper());
			ConversationTerminalKernel.Result result = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
					"owner-" + run.getRunId());
			support.require(dataset, "b6_cards_terminal_commit",
					result.attempted() && result.committed() && "COMMITTED".equals(result.reason())
							&& result.commitResult() != null && !result.commitResult().duplicate(),
					"terminal kernel commits pre-closed cards: " + result.reason());
			ConversationViewSnapshot committed = events.snapshot(cid);
			support.require(dataset, "b6_cards_terminal_snapshot_idle",
					committed.activeRunId() == null && "IDLE".equals(committed.runStatus())
							&& committed.pendingCards().size() == 3,
					"terminal snapshot is IDLE and retains all settled cards");
			requireCardSettled(support, dataset, "b6_cards_settlement_approved_exact", committed,
					"card-approved", "APPROVED");
			requireCardSettled(support, dataset, "b6_cards_settlement_rejected_exact", committed,
					"card-rejected", "REJECTED");
			requireCardSettled(support, dataset, "b6_cards_settlement_cancelled_exact", committed,
					"card-cancelled", "CANCELLED");
			List<PendingCardFact> settledFacts = facts.listPendingFacts(cid);
			support.require(dataset, "b6_cards_fact_decisions_exact",
					settledFacts.size() == 3 && settledFacts.stream().allMatch(card -> card.status().isTerminal()
							&& card.status().name().equals(card.decision()) && card.version() == 1),
					"closed card facts keep terminal decision and version=1");
			requireReceiptReplayUnchanged(support, dataset, "b6_cards_receipt_replay_unchanged", terminal, cid,
					cardsRun, cardsTurn, RunSnapshot.DONE, finalTurn, result.commitResult().eventSeq(),
					"receipt replay keeps eventSeq/stream/snapshot/raw fact unchanged for settled cards");
			dataset.attributes.put("cardsTerminalEventSeq", result.commitResult().eventSeq());
		}));

		support.stage(dataset, "b6_terminal_empty_parts_tool_pair_encoding_and_replay", () -> support.identity(() -> {
			String cid = String.valueOf(dataset.attributes.get("emptyPartsConversationId"));
			String emptyRun = String.valueOf(dataset.attributes.get("emptyPartsRunId"));
			String turnId = String.valueOf(dataset.attributes.get("emptyPartsTurnId"));
			ConversationSnapshotProjector stageProjector = new ConversationSnapshotProjector(facts, events);
			ConversationViewSnapshot initial = new ConversationViewSnapshot(cid, 1L, 0L, emptyRun, "RUNNING",
					List.of(), List.of(), false);
			appendProjectionEvent(events, stageProjector, initial, cid, emptyRun, "evt-empty-parts-init",
					"m-empty-parts-live", "p-empty-parts-live", "part_delta", payload("live"), true, false);
			TurnFact finalTurn = new TurnFact(turnId, 0L, facts.currentEpoch(cid), "req-empty-parts", Instant.now(),
					"FINAL", List.of(
							new MessageFact(turnId + ":m1", 0L, "assistant", "FINAL", List.of(),
									Map.of("stopped", true)),
							new MessageFact(turnId + ":m2", 0L, "assistant", "FINAL", List.of(
									new PartFact("call-empty-parts", 1, "tool_call", "start_export\u0000{}"),
									new PartFact("call-empty-parts", 2, "tool_result",
											"{\"ok\":true,\"outcome\":\"ok\",\"message\":\"done\"}")))));
			RunSnapshot run = runSnapshot(support, cid, emptyRun, System.currentTimeMillis());
			ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, Instant.now().plusSeconds(60));
			ConversationTerminalKernel kernel = new ConversationTerminalKernel(terminal, facts, events,
					stageProjector, new RecoveryViewMapper());
			ConversationTerminalKernel.Result result = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
					"owner-" + run.getRunId());
			support.require(dataset, "b6_empty_parts_terminal_commit",
					result.attempted() && result.committed() && result.commitResult() != null
							&& !result.commitResult().duplicate(),
					"terminal kernel commits metadata-only empty parts with tool_call/tool_result: "
							+ result.reason());
			String rawFact = factRaw(support, cid, turnId);
			JsonNode factJson = rawFact == null ? null : readJson(support, rawFact);
			boolean rawShape = rawFact != null && factJson != null
					&& factJson.path("messages").isArray() && factJson.path("messages").size() == 2
					&& factJson.path("messages").get(0).path("parts").isArray()
					&& factJson.path("messages").get(0).path("parts").size() == 0
					&& factJson.path("messages").get(1).path("parts").isArray()
					&& factJson.path("messages").get(1).path("parts").size() == 2
					&& rawFact.contains("\"parts\":[]");
			support.require(dataset, "b6_empty_parts_raw_json_array", rawShape,
					"raw stored fact keeps empty parts array and the two tool_call/tool_result parts");
			requireFactsLoadReadable(support, dataset, "b6_empty_parts_facts_load_readable", facts, cid, turnId,
					turn -> turn.messages().size() == 2 && turn.messages().get(0).parts().isEmpty()
							&& turn.messages().get(1).parts().size() == 2,
					"facts.load must read the stored final turn with empty parts");
			ConversationViewSnapshot committed = events.snapshot(cid);
			support.require(dataset, "b6_empty_parts_snapshot_idle",
					committed.activeRunId() == null && "IDLE".equals(committed.runStatus())
							&& "DONE".equals(support.redis.opsForValue().get(
									RedisConversationEventStore.runStateKey(cid, emptyRun))),
					"terminal snapshot is IDLE and run state is DONE");
			requireReceiptReplayUnchanged(support, dataset, "b6_empty_parts_receipt_replay_unchanged", terminal, cid,
					emptyRun, turnId, RunSnapshot.DONE, finalTurn, result.commitResult().eventSeq(),
					"receipt replay keeps eventSeq/stream/snapshot/raw fact unchanged for empty parts");
			dataset.attributes.put("emptyPartsTerminalEventSeq", result.commitResult().eventSeq());
		}));

		support.stage(dataset, "b6_terminal_empty_messages_encoding", () -> support.identity(() -> {
			String cid = String.valueOf(dataset.attributes.get("emptyMessagesConversationId"));
			String emptyRun = String.valueOf(dataset.attributes.get("emptyMessagesRunId"));
			String turnId = String.valueOf(dataset.attributes.get("emptyMessagesTurnId"));
			ConversationSnapshotProjector stageProjector = new ConversationSnapshotProjector(facts, events);
			ConversationViewSnapshot initial = new ConversationViewSnapshot(cid, 1L, 0L, emptyRun, "RUNNING",
					List.of(), List.of(), false);
			appendProjectionEvent(events, stageProjector, initial, cid, emptyRun, "evt-empty-messages-init",
					"m-empty-messages-live", "p-empty-messages-live", "part_delta", payload("live"), true, false);
			TurnFact finalTurn = new TurnFact(turnId, 0L, facts.currentEpoch(cid), "req-empty-messages",
					Instant.now(), "FINAL", List.of());
			RunSnapshot run = runSnapshot(support, cid, emptyRun, System.currentTimeMillis());
			ClaimToken claim = new ClaimToken("claim-owner", CLAIM_FENCE, Instant.now().plusSeconds(60));
			ConversationTerminalKernel kernel = new ConversationTerminalKernel(terminal, facts, events,
					stageProjector, new RecoveryViewMapper());
			ConversationTerminalKernel.Result result = kernel.tryCommit(run, claim, RunSnapshot.DONE, finalTurn,
					"owner-" + run.getRunId());
			support.require(dataset, "b6_empty_messages_terminal_commit",
					result.attempted() && result.committed() && result.commitResult() != null
							&& !result.commitResult().duplicate(),
					"terminal kernel commits an empty final-turn message list: " + result.reason());
			String rawFact = factRaw(support, cid, turnId);
			JsonNode factJson = rawFact == null ? null : readJson(support, rawFact);
			boolean rawShape = rawFact != null && factJson != null
					&& factJson.path("messages").isArray() && factJson.path("messages").size() == 0
					&& rawFact.contains("\"messages\":[]");
			support.require(dataset, "b6_empty_messages_raw_json_array", rawShape,
					"raw stored fact keeps the empty messages array");
			requireFactsLoadReadable(support, dataset, "b6_empty_messages_facts_load_readable", facts, cid, turnId,
					turn -> turn.messages().isEmpty(),
					"facts.load must read the stored final turn with empty messages");
			ConversationViewSnapshot committed = events.snapshot(cid);
			support.require(dataset, "b6_empty_messages_snapshot_idle",
					committed.activeRunId() == null && "IDLE".equals(committed.runStatus())
							&& "DONE".equals(support.redis.opsForValue().get(
									RedisConversationEventStore.runStateKey(cid, emptyRun))),
					"terminal snapshot is IDLE and run state is DONE for empty messages");
			requireReceiptReplayUnchanged(support, dataset, "b6_empty_messages_receipt_replay_unchanged", terminal,
					cid, emptyRun, turnId, RunSnapshot.DONE, finalTurn, result.commitResult().eventSeq(),
					"receipt replay keeps eventSeq/stream/snapshot/raw fact unchanged for empty messages");
			dataset.attributes.put("emptyMessagesTerminalEventSeq", result.commitResult().eventSeq());
		}));
		dataset.state = "measured";
	}

	private static ConversationEventCandidate candidate(String conversationId, String runId, String eventId,
			long baseCoveredSeq, ConversationViewSnapshot snapshotBase, String kind, String content,
			String messageId, String partId) {
		return new ConversationEventCandidate(conversationId, runId, RUN_EPOCH, CLAIM_FENCE, eventId,
				snapshotBase.version(), kind, payload(content), "delta", messageId, partId, true, false,
				baseCoveredSeq, snapshotBase);
	}

	private static ConversationDelta delta(String conversationId, String runId, String kind, String content,
			String messageId, String partId) {
		return new ConversationDelta(conversationId, 1L, 0L, runId, kind, payload(content), messageId, partId,
				true, false, null);
	}

	private static Map<String, Object> payload(String content) {
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("content", content);
		payload.put("role", "ASSISTANT");
		payload.put("partKind", "text");
		return payload;
	}

	private static void seedConversationRun(ProductionSupport support, Manifest.Dataset dataset, String stageName,
			String conversationId, String runId, long nowMs) {
		support.stage(dataset, stageName, () -> support.identity(() -> {
			ConversationFactStore store = new ConversationFactStore(support.redis, support.aiProperties,
					Clock.systemUTC());
			store.create(conversationId, Instant.ofEpochMilli(nowMs));
			Map<String, String> meta = new LinkedHashMap<>();
			meta.put("eventSeq", "0");
			meta.put("runVersion", "1");
			meta.put("activeRunId", runId);
			meta.put("runStatus", RunSnapshot.RUNNING);
			support.redis.opsForHash().putAll(ConversationFactStore.metaKey(conversationId), meta);
			RunSnapshot snapshot = runSnapshot(support, conversationId, runId, nowMs);
			try {
				support.redis.opsForValue().set(RedisConversationEventStore.runKey(conversationId, runId),
						support.mapper.writeValueAsString(snapshot), support.ttl());
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
			support.redis.opsForValue().set(RedisConversationEventStore.runStateKey(conversationId, runId),
					RunSnapshot.RUNNING, support.ttl());
			support.redis.opsForValue().set(RedisConversationEventStore.leaseKey(conversationId, runId),
					RUN_EPOCH + "|owner-" + runId, Duration.ofSeconds(60));
			support.redis.opsForValue().set(RedisConversationEventStore.fenceKey(conversationId, runId),
					String.valueOf(RUN_EPOCH), support.ttl());
			support.redis.opsForValue().set(ClaimCoordinator.claimKey(conversationId),
					CLAIM_FENCE + "|claim-owner", Duration.ofSeconds(60));
		}));
	}

	private static RunSnapshot runSnapshot(ProductionSupport support, String conversationId, String runId,
			long nowMs) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setTurnId(runId);
		snapshot.setSessionId(conversationId);
		snapshot.setTenantId(support.cfg.tenantId);
		snapshot.setUserId(support.cfg.userId);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setRunEpoch(RUN_EPOCH);
		snapshot.setCreatedAtMs(nowMs);
		snapshot.setUpdatedAtMs(nowMs);
		return snapshot;
	}

	private static ProjectionStep appendProjectionEvent(RedisConversationEventStore events,
			ConversationSnapshotProjector projector, ConversationViewSnapshot current, String conversationId,
			String runId, String eventId, String messageId, String partId, String kind, Map<String, Object> payload,
			boolean open, boolean closed) {
		ConversationDelta delta = new ConversationDelta(conversationId, current.version(), 0L, runId, kind, payload,
				messageId, partId, open, closed, "delta");
		ConversationViewSnapshot incremental = projector.applyCandidate(current, delta);
		events.append(new ConversationEventCandidate(conversationId, runId, RUN_EPOCH, CLAIM_FENCE, eventId,
				current.version(), kind, payload, "delta", messageId, partId, open, closed, current.coveredSeq(),
				incremental));
		return new ProjectionStep(incremental, events.snapshot(conversationId));
	}

	private static void requireProjectionStatus(ProductionSupport support, Manifest.Dataset dataset,
			ConversationSnapshotProjector projector, String conversationId, String messageId, ProjectionStep step,
			String expected, String assertionName, String label) {
		String incremental = messageStatus(step.incremental(), messageId);
		String stored = messageStatus(step.stored(), messageId);
		String projected = messageStatus(projector.project(conversationId), messageId);
		support.require(dataset, assertionName,
				expected.equals(incremental) && expected.equals(stored) && expected.equals(projected),
				"projector.project matches incremental/stored status after " + label + " incremental=" + incremental
						+ " stored=" + stored + " projected=" + projected);
	}

	private static String messageStatus(ConversationViewSnapshot snapshot, String messageId) {
		return snapshot.messages().stream().filter(message -> messageId.equals(message.messageId()))
				.map(ConversationViewSnapshot.ViewMessage::status).findFirst().orElse(null);
	}

	private static String messagePayload(ConversationViewSnapshot snapshot, String messageId) {
		return snapshot.messages().stream().filter(message -> messageId.equals(message.messageId()))
				.flatMap(message -> message.parts().stream()).map(ConversationViewSnapshot.ViewPart::payload)
				.findFirst().orElse(null);
	}

	private static Map<String, Object> toolPayload(String content) {
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("role", "ASSISTANT");
		payload.put("partKind", "tool");
		if (content != null) {
			payload.put("content", content);
		}
		return payload;
	}

	private static ConversationViewSnapshot.ViewPendingCard viewCard(PendingCardFact card) {
		return new ConversationViewSnapshot.ViewPendingCard(card.cardId(), card.type(), card.runId(), card.turnId(),
				card.schemaVersion(), card.version(), card.status().name(), card.decision(), card.toolCallId(),
				card.createdAtMs());
	}

	private static void requireCardSettled(ProductionSupport support, Manifest.Dataset dataset, String assertionName,
			ConversationViewSnapshot snapshot, String cardId, String expectedStatus) {
		boolean settled = snapshot.pendingCards().stream().anyMatch(card -> cardId.equals(card.cardId())
				&& expectedStatus.equals(card.status()) && expectedStatus.equals(card.decision())
				&& card.version() == 1);
		support.require(dataset, assertionName, settled,
				"card settlement keeps exact status/decision/version=1 for " + cardId + " expected=" + expectedStatus);
	}

	private static String factRaw(ProductionSupport support, String conversationId, String turnId) {
		Object raw = support.redis.opsForHash().get(ConversationFactStore.turnKey(conversationId, turnId), "fact");
		return raw == null ? null : raw.toString();
	}

	private static JsonNode readJson(ProductionSupport support, String raw) {
		try {
			return support.mapper.readTree(raw);
		}
		catch (Exception ex) {
			throw new IllegalStateException("failed to parse raw terminal fact json", ex);
		}
	}

	private static void requireFactsLoadReadable(ProductionSupport support, Manifest.Dataset dataset,
			String assertionName, ConversationFactStore facts, String conversationId, String turnId,
			Predicate<TurnFact> turnPredicate, String detail) {
		ConversationSnapshot loaded = null;
		RuntimeException failure = null;
		try {
			loaded = facts.load(conversationId);
		}
		catch (RuntimeException ex) {
			failure = ex;
		}
		ConversationSnapshot snapshot = loaded;
		boolean pass = failure == null && snapshot != null && snapshot.turns().stream()
				.anyMatch(turn -> turnId.equals(turn.turnId()) && turnPredicate.test(turn));
		support.require(dataset, assertionName, pass, detail + "; loadFailure=" + failure);
	}

	private static void requireReceiptReplayUnchanged(ProductionSupport support, Manifest.Dataset dataset,
			String assertionName, TerminalCommit terminal, String conversationId, String runId, String turnId,
			String outcome, TurnFact finalTurn, long expectedEventSeq, String detail) {
		TerminalCommit.Receipt receipt = terminal.receipt(conversationId, runId);
		if (receipt == null) {
			support.require(dataset, assertionName, false, "terminal receipt missing for replay");
			return;
		}
		Long streamBefore = support.redis.opsForStream().size(RedisConversationEventStore.eventsKey(conversationId));
		String snapshotBefore = support.redis.opsForValue().get(
				RedisConversationEventStore.snapshotKey(conversationId));
		String factBefore = factRaw(support, conversationId, turnId);
		TerminalCommitResult replay = terminal.replay(receipt, outcome, finalTurn);
		TerminalCommit.Receipt receiptAfter = terminal.receipt(conversationId, runId);
		Long streamAfter = support.redis.opsForStream().size(RedisConversationEventStore.eventsKey(conversationId));
		String snapshotAfter = support.redis.opsForValue().get(
				RedisConversationEventStore.snapshotKey(conversationId));
		String factAfter = factRaw(support, conversationId, turnId);
		boolean pass = replay.duplicate() && replay.eventSeq() == expectedEventSeq
				&& replay.eventSeq() == receipt.eventSeq()
				&& Objects.equals(streamBefore, streamAfter)
				&& Objects.equals(snapshotBefore, snapshotAfter)
				&& Objects.equals(factBefore, factAfter)
				&& receiptAfter != null && Objects.equals(receiptAfter.fingerprint(), receipt.fingerprint());
		support.require(dataset, assertionName, pass, detail);
	}

	private record ProjectionStep(ConversationViewSnapshot incremental, ConversationViewSnapshot stored) {
	}

}
