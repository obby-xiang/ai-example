package com.example.configmgr.perf.production;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.run.AppendResult;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ConversationDelta;
import com.example.configmgr.ai.run.ConversationEventCandidate;
import com.example.configmgr.ai.run.ConversationFinalizingException;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.ReplayPage;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TerminalCommit;
import com.example.configmgr.ai.run.TerminalCommitCommand;
import com.example.configmgr.ai.run.TerminalCommitResult;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.perf.redis.Manifest;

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
					"RUNNING", List.of(), List.of());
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
					terminalEventId, "DONE", current.version());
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
					current.version(), current.coveredSeq(), null, "IDLE", messages, current.pendingCards());
			TerminalCommitCommand command = new TerminalCommitCommand(conversationId, runId, RUN_EPOCH, CLAIM_FENCE,
					"DONE", terminalEventId, current.version(), factEpoch, factVersion, current.coveredSeq(),
					finalTurn, List.of(), terminalSnapshot, Map.of("outcome", "DONE"));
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
			TerminalCommitResult replay = terminal.commit(command);
			Long streamSizeAfterReplay = support.redis.opsForStream().size(
					RedisConversationEventStore.eventsKey(conversationId));
			support.require(dataset, "b6_terminal_commit_replay_idempotent",
					replay.duplicate() && replay.eventSeq() == committed.eventSeq()
							&& streamSizeAfterCommit != null && streamSizeAfterCommit.equals(streamSizeAfterReplay),
					"same terminal command replays the first receipt without adding a frame");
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

}
