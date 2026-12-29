package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.common.sse.SseWriteBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TerminalFrameRecoveryTest {

	private static final String RUN_ID = "run-terminal-recovery";

	private static final String SESSION_ID = "1001";

	private static final String CURRENT_ANCHOR =
			"{\"sessionId\":\"" + SESSION_ID + "\",\"conversationVersion\":1}";

	private static final long TENANT = 1L;

	private static final long USER = 101L;

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void snapshotTerminalMissingFrameIsBackfilledFromPersistedFacts() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "deepseek-flash", Map.of("taskId", "t-1"), 2);

		SseChatEmitter out = emitter(store, frames, Runnable::run);
		assertThat(out.reconcileTerminalFrame("test-done")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		List<Map<String, Object>> archived = frames.readFrom(RUN_ID, 0L, 0);
		assertThat(archived).hasSize(1);
		assertThat(archived.getFirst()).containsEntry("type", "done").containsEntry("cancelled", false)
			.containsEntry("model", "deepseek-flash").containsEntry("attempts", 2)
			.containsEntry("context", Map.of("taskId", "t-1"));
		long seq = JsonValues.longValue(archived.getFirst().get("seq"));
		assertThat(out.reconcileTerminalFrame("again")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_ARCHIVED);
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).hasSize(1);
		assertThat(frames.lastSeq(RUN_ID)).isEqualTo(seq);
	}

	@Test
	void failedAndCancelledSnapshotsBackfillWithOriginalFacts() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore();
		seedSnapshot(store, RunSnapshot.FAILED, "AI_PROVIDER_GONE：原样保留的消息", "m1", Map.of(), 1);
		SseChatEmitter failed = emitter(store, frames, Runnable::run);
		assertThat(failed.reconcileTerminalFrame("test-failed")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		Map<String, Object> error = frames.readFrom(RUN_ID, 0L, 0).getFirst();
		assertThat(error).containsEntry("type", "error").containsEntry("code", "AI_PROVIDER_GONE")
			.containsEntry("message", "原样保留的消息");

		InMemoryRunStore cancelStore = new InMemoryRunStore();
		InMemoryFrameStore cancelFrames = new InMemoryFrameStore();
		seedSnapshot(cancelStore, RunSnapshot.CANCELLED, null, "m2", Map.of(), 1);
		SseChatEmitter cancelled = emitter(cancelStore, cancelFrames, Runnable::run);
		assertThat(cancelled.reconcileTerminalFrame("test-cancelled")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		assertThat(cancelFrames.readFrom(RUN_ID, 0L, 0).getFirst()).containsEntry("type", "done").containsEntry("cancelled", true);
	}

	@Test
	void cancelledSnapshotBackfillCarriesCancelTerminalMetadata() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore();
		RunSnapshot snapshot = cancelledSnapshot(store, true);
		store.save(snapshot);

		SseChatEmitter cancelled = emitter(store, frames, Runnable::run);
		assertThat(cancelled.reconcileTerminalFrame("test-cancelled-metadata"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		Map<String, Object> done = frames.readFrom(RUN_ID, 0L, 0).getFirst();
		assertThat(done).containsEntry("type", "done").containsEntry("cancelled", true)
			.containsEntry("userStopped", true).containsEntry("attempts", 0)
			.containsEntry("upstreamEvents", 7).containsEntry("partialChars", 42)
			.containsEntry("paramsLocked", true).containsEntry("model", "m-cancel");

		InMemoryRunStore decisionStore = new InMemoryRunStore();
		InMemoryFrameStore decisionFrames = new InMemoryFrameStore();
		decisionStore.save(cancelledSnapshot(decisionStore, false));
		SseChatEmitter decisionCancelled = emitter(decisionStore, decisionFrames, Runnable::run);
		assertThat(decisionCancelled.reconcileTerminalFrame("test-decision-cancel"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		assertThat(decisionFrames.readFrom(RUN_ID, 0L, 0).getFirst())
			.containsEntry("cancelled", true).containsEntry("userStopped", false)
			.containsEntry("attempts", 0);
	}

	private RunSnapshot cancelledSnapshot(InMemoryRunStore store, boolean userStopped) {
		RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setModelId("m-cancel");
		snapshot.setContext(Map.of("taskId", "t-9"));
		snapshot.setAttempts(0);
		snapshot.setStatus(RunSnapshot.CANCELLED);
		snapshot.setCancelled(true);
		snapshot.setUserStopped(userStopped);
		snapshot.setUpstreamEvents(7);
		snapshot.setPartialChars(42);
		snapshot.setParamsLocked(true);
		return snapshot;
	}

	@Test
	void writeGateRefusalNotifiesSubscriberAndCurrentOwnerBackfillsWithoutDuplicate() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		LeaseService leaseA = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-a");
		LeaseService leaseB = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-b");
		RunStore storeA = new RunStore(redis.redis, this.properties, leaseA);
		RunStore storeB = new RunStore(redis.redis, this.properties, leaseB);
		InMemoryFrameStore frames = new InMemoryFrameStore();
		seedRedisSnapshot(redis, RunSnapshot.DONE);
		LeaseService.Lease oldLease = storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		redis.dropKey(storeA.runLeaseKey(RUN_ID));
		storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(leaseA.renewState(oldLease, Duration.ofSeconds(30))).isEqualTo(LeaseService.RenewOutcome.LOST);

		SseChatEmitter oldOwner = new SseChatEmitter(RUN_ID, storeA, frames, Runnable::run, 256,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
		FrameWire wire = FrameWire.attachTo(oldOwner);
		oldOwner.done(Map.of(), "old", Map.of());
		List<Map<String, Object>> delivered = FrameWire.normalize(wire.frames());
		assertThat(delivered).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("retryable", true).containsEntry("degraded", true)
			.containsEntry("unarchivedTerminal", true)
			.doesNotContainKeys("writeGateRefused", "reconcileReason", "reconcileDegraded", "tailProbeUnknown",
					"archiveFailed", "wakeDegraded"));
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

		SseChatEmitter currentOwner = new SseChatEmitter(RUN_ID, storeB, frames, Runnable::run, 256,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
		assertThat(currentOwner.reconcileTerminalFrame("owner-backfill")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		List<Map<String, Object>> archived = frames.readFrom(RUN_ID, 0L, 0);
		assertThat(archived).hasSize(1);
		assertThat(archived.getFirst()).containsEntry("type", "done");
		assertThat(storeB.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
	}

	@Test
	void sameEmitterAfterCompleteStillBackfillsOnReattachIncludingPagination() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "model-x", Map.of("task", "p"), 0);
		InMemoryFrameStore frames = new InMemoryFrameStore();
		for (int i = 0; i < 300; i++) {
			Map<String, Object> frame = new LinkedHashMap<>();
			frame.put("type", "delta");
			frame.put("seq", (long) (i + 1));
			frame.put("atMs", 1_700_000_000_000L);
			frame.put("text", "t" + i);
			seedRaw(frames, frame);
		}
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		out.complete();
		FrameWire wire = new FrameWire();
		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), null, true);
		assertThat(result.degraded()).isFalse();
		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).hasSize(301);
		assertThat(received.getLast()).containsEntry("type", "done").containsEntry("model", "model-x");
		assertThat(received).noneMatch(frame -> "error".equals(frame.get("type")));
		assertThat(received.stream().filter(frame -> "done".equals(frame.get("type"))).count()).isEqualTo(1);
		assertThat(received.stream().map(frame -> JsonValues.longValue(frame.get("seq"))).distinct().count()).isEqualTo(301);
	}

	@Test
	void emptyDeltaAtDoneSeqStaysNonDegradedAndCompletes() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "model", Map.of(), 0);
		InMemoryFrameStore frames = new InMemoryFrameStore();
		Map<String, Object> done = new LinkedHashMap<>();
		done.put("type", "done");
		done.put("seq", 3L);
		done.put("atMs", 1_700_000_000_000L);
		frames.seed(RUN_ID, done);
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = new FrameWire();
		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), 3L, true);
		assertThat(result.degraded()).isFalse();
		assertThat(FrameWire.normalize(wire.frames())).isEmpty();
		verify(wire.emitter()).complete();
	}

	@Test
	void wakeCorruptTerminalFrameClosesDegradedWithoutAdvancingOrWriting() throws Exception {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.SUSPENDED, null, "model", Map.of(), 0);
		AtomicReference<FrameStore.RawReadResult> raw = new AtomicReference<>(new FrameStore.RawReadResult(List.of(), false));
		FrameStore frames = mock(FrameStore.class);
		when(frames.readRawFromWithStatus(eq(RUN_ID), anyLong(), anyInt())).thenAnswer(invocation -> raw.get());
		when(frames.replayMeta(eq(RUN_ID), anyLong())).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.lastSeqIfKnown(eq(RUN_ID))).thenReturn(OptionalLong.of(0L));
		when(frames.readFromWithStatus(eq(RUN_ID), anyLong(), anyInt())).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = new FrameWire();
		out.replayAndAttachWithStatus(wire.emitter(), null, false);
		assertThat(out.subscriberCount()).isEqualTo(1);

		raw.set(new FrameStore.RawReadResult(List.of(new FrameStore.RawFrame(1L, "{\"type\":\"done\",\"seq\":1")), false));
		out.onWake(RUN_ID, 1L);

		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).anySatisfy(frame -> assertThat(frame).containsEntry("type", "error")
			.containsEntry("retryable", true).containsEntry("degraded", true));
		assertThat(out.subscriberCount()).isZero();
		verify(frames, never()).appendAndAllocateSeq(anyString(), any(), any(), anyLong());
	}

	@Test
	void unresolvedEndingDoesNotBlockSameEmitterReattachBackfill() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "model-u", Map.of(), 0);
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire first = FrameWire.attachTo(out);
		out.unresolvedEnding("AI_REDIS_UNAVAILABLE", "unconfirmed", Map.of("retryable", true, "degraded", true));
		assertThat(FrameWire.normalize(first.frames())).singleElement()
			.satisfies(frame -> assertThat(frame).containsEntry("type", "error"));
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

		FrameWire second = new FrameWire();
		out.replayAndAttachWithStatus(second.emitter(), null, true);
		List<Map<String, Object>> received = FrameWire.normalize(second.frames());
		assertThat(received).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "done").containsEntry("model", "model-u"));
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).hasSize(1);
	}

	@Test
	void recoverableUnknownEndingLeavesResumeFramesAndSingleDoneArchivable() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore();
		seedSnapshot(store, RunSnapshot.RUNNING, null, "model-u", Map.of(), 0);
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire first = FrameWire.attachTo(out);
		out.unresolvedEnding("AI_REDIS_UNAVAILABLE", "unconfirmed", Map.of("unconfirmed", true));
		assertThat(FrameWire.normalize(first.frames())).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("unconfirmed", true));
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

		out.delta("恢复后的回答");
		out.done(Map.of(), "model-u", Map.of("attempts", 1));
		List<Map<String, Object>> archived = frames.readFrom(RUN_ID, 0L, 0);
		assertThat(archived).anyMatch(frame -> "delta".equals(frame.get("type")));
		assertThat(archived).noneMatch(frame -> "error".equals(frame.get("type")));
		assertThat(archived.stream().filter(frame -> "done".equals(frame.get("type"))).count()).isEqualTo(1);
		FrameWire replay = new FrameWire();
		out.replayAndAttachWithStatus(replay.emitter(), null, true);
		List<Map<String, Object>> received = FrameWire.normalize(replay.frames());
		assertThat(received).noneMatch(frame -> "error".equals(frame.get("type")));
		assertThat(received.stream().filter(frame -> "done".equals(frame.get("type"))).count()).isEqualTo(1);
	}

	@Test
	void unresolvedEndingRequiresCurrentSubscriberAndDoesNotRepeatForLaterSubscriber() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore();
		seedSnapshot(store, RunSnapshot.SUSPENDED, null, "model-u", Map.of(), 0);
		SseChatEmitter out = emitter(store, frames, Runnable::run);

		assertThat(out.unresolvedEnding("AI_REDIS_UNAVAILABLE", "unconfirmed", Map.of("unconfirmed", true)))
			.as("无当前订阅不产生错误事实").isZero();
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

		FrameWire first = FrameWire.attachTo(out);
		assertThat(out.unresolvedEnding("AI_REDIS_UNAVAILABLE", "unconfirmed", Map.of("unconfirmed", true)))
			.isEqualTo(1);
		assertThat(FrameWire.normalize(first.frames())).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("unconfirmed", true));
		assertThat(out.subscriberCount()).isZero();
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();

		FrameWire second = FrameWire.attachTo(out);
		assertThat(out.unresolvedEnding("AI_REDIS_UNAVAILABLE", "unconfirmed", Map.of("unconfirmed", true)))
			.as("首轮已投递 unconfirmed 后不得向新订阅重复发帧").isZero();
		assertThat(second.size()).isZero();
	}

	@Test
	void archiveUnreadableBudgetExhaustionDeliversExplicitDegradedError() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "model", Map.of(), 0);
		FrameStore frames = mock(FrameStore.class);
		when(frames.readRawAfterEntry(eq(RUN_ID), any(), anyInt()))
			.thenReturn(new FrameStore.RawEntryPage(List.of(), true));
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = FrameWire.attachTo(out);
		for (int i = 0; i < 3; i++) {
			out.reconcileTerminalFrame("unknown");
		}
		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("retryable", true).containsEntry("degraded", true)
			.containsEntry("unarchivedTerminal", true)
			.doesNotContainKeys("reconcileReason", "reconcileDegraded", "tailProbeUnknown", "writeGateRefused",
					"archiveFailed", "wakeDegraded"));
		verify(frames, never()).appendAndAllocateSeq(anyString(), any(), any(), anyLong());
	}

	@Test
	void paginationEndMissingTerminalBackfillsAndDeliversToWaitingSubscriber() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.RUNNING, null, "model-page", Map.of(), 0);
		RunSnapshot snapshot = store.get(RUN_ID);
		InMemoryFrameStore archive = new InMemoryFrameStore();
		for (int i = 0; i < 300; i++) {
			Map<String, Object> frame = new LinkedHashMap<>();
			frame.put("type", "delta");
			frame.put("seq", (long) (i + 1));
			frame.put("atMs", 1_700_000_000_000L);
			frame.put("text", "p" + i);
			archive.seed(RUN_ID, frame);
		}
		FlipSnapshotFrameStore frames = new FlipSnapshotFrameStore(archive, store, snapshot);
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = new FrameWire();
		out.replayAndAttachWithStatus(wire.emitter(), null, false);
		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).hasSize(301);
		assertThat(received.getLast()).containsEntry("type", "done").containsEntry("model", "model-page");
		assertThat(received.stream().filter(frame -> "done".equals(frame.get("type"))).count()).isEqualTo(1);
		assertThat(out.subscriberCount()).isZero();
		assertThat(archive.readFrom(RUN_ID, 0L, 0)).hasSize(301);
	}

	private static final class FlipSnapshotFrameStore implements FrameStore {

		private final InMemoryFrameStore delegate;

		private final InMemoryRunStore store;

		private final RunSnapshot snapshot;

		private boolean flipped;

		private FlipSnapshotFrameStore(InMemoryFrameStore delegate, InMemoryRunStore store, RunSnapshot snapshot) {
			this.delegate = delegate;
			this.store = store;
			this.snapshot = snapshot;
		}

		@Override
		public long nextSeq(String runId) {
			return this.delegate.nextSeq(runId);
		}

		@Override
		public void append(String runId, Map<String, Object> frame) {
			this.delegate.append(runId, frame);
		}

		@Override
		public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
				long expectedEpoch) {
			return this.delegate.appendAndAllocateSeq(runId, frame, payloadFactory, expectedEpoch);
		}

		@Override
		public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readFrom(runId, afterSeq, limit);
		}

		@Override
		public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			return this.delegate.readFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public ReadResult replayMeta(String runId, long afterSeq) {
			return this.delegate.replayMeta(runId, afterSeq);
		}

		@Override
		public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readRawFrom(runId, afterSeq, limit);
		}

		@Override
		public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			if (afterSeq > 0L && !this.flipped) {
				this.flipped = true;
				this.snapshot.setStatus(RunSnapshot.DONE);
				this.store.save(this.snapshot);
			}
			return this.delegate.readRawFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return this.delegate.readRawAfterEntry(runId, afterEntryId, limit);
		}

		@Override
		public OptionalLong lastSeqIfKnown(String runId) {
			return this.delegate.lastSeqIfKnown(runId);
		}

		@Override
		public long lastSeq(String runId) {
			return this.delegate.lastSeq(runId);
		}

		@Override
		public void forget(String runId) {
			this.delegate.forget(runId);
		}
	}

	@Test
	void unavailableTailProbeIsNotTreatedAsNormalEmptyDelta() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.SUSPENDED, null, "model", Map.of(), 0);
		FrameStore frames = mock(FrameStore.class);
		when(frames.replayMeta(eq(RUN_ID), anyLong())).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.lastSeqIfKnown(eq(RUN_ID))).thenReturn(OptionalLong.of(1L));
		when(frames.readFromWithStatus(eq(RUN_ID), anyLong(), anyInt())).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt()))
			.thenReturn(new FrameStore.RawReadResult(List.of(), true));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(1L), anyInt()))
			.thenReturn(new FrameStore.RawReadResult(List.of(), false));
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = new FrameWire();
		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), 1L, false);
		assertThat(result.degraded()).isTrue();
		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("retryable", true).containsEntry("degraded", true));
		verify(wire.emitter()).complete();
	}

	@Test
	void terminalRecoveryCandidateIsRetainedUntilBackfillThenCleaned() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		RunStore store = new RunStore(redis.redis, this.properties);
		seedRedisSnapshot(redis, RunSnapshot.RUNNING);
		RunSnapshot loaded = store.get(RUN_ID);
		loaded.setStatus(RunSnapshot.DONE);
		store.save(loaded);
		String member = com.example.configmgr.ai.tenant.RunKeyScope.indexMember(TENANT, USER, RUN_ID);
		assertThat(redis.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX)).containsKey(member);

		RecordingFrameStore frames = new RecordingFrameStore();
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		assertThat(out.reconcileTerminalFrame("candidate-cleanup")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		assertThat(redis.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of())).doesNotContainKey(member);
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).hasSize(1);
	}

	@Test
	void unarchivedTerminalFailureKeepsRecoveryCandidateForLaterBackfill() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		RunStore store = new RunStore(redis.redis, this.properties);
		seedRedisSnapshot(redis, RunSnapshot.RUNNING);
		RunSnapshot loaded = store.get(RUN_ID);
		loaded.setStatus(RunSnapshot.DONE);
		store.save(loaded);
		String member = com.example.configmgr.ai.tenant.RunKeyScope.indexMember(TENANT, USER, RUN_ID);
		String identityKey = RunStore.RECOVERY_DUE_IDENTITY_PREFIX + TENANT + ":" + USER;
		assertThat(redis.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX)).containsKey(member);
		assertThat(redis.zsetsByKey.get(identityKey)).containsKey(RUN_ID);

		RecordingFrameStore frames = new RecordingFrameStore();
		frames.rejectTerminalFrames = true;
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = FrameWire.attachTo(out);
		out.done(Map.of(), "model", Map.of());

		assertThat(FrameWire.normalize(wire.frames())).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("retryable", true).containsEntry("degraded", true)
			.containsEntry("unarchivedTerminal", true)
			.doesNotContainKeys("archiveFailed", "reconcileReason", "reconcileDegraded", "tailProbeUnknown",
					"writeGateRefused", "wakeDegraded"));
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();
		assertThat(redis.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
			.as("归档失败时不得提前清理全局恢复候选").containsKey(member);
		assertThat(redis.zsetsByKey.getOrDefault(identityKey, Map.of()))
			.as("归档失败时不得提前清理身份恢复候选").containsKey(RUN_ID);

		frames.rejectTerminalFrames = false;
		assertThat(out.reconcileTerminalFrame("after-archive-recovers"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).hasSize(1);
		assertThat(redis.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of())).doesNotContainKey(member);
		assertThat(redis.zsetsByKey.getOrDefault(identityKey, Map.of())).doesNotContainKey(RUN_ID);
	}

	@Test
	void terminalRecoveryCandidateCleanupUsesScoreCasPerIndex() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		RunStore store = new RunStore(redis.redis, this.properties);
		seedRedisSnapshot(redis, RunSnapshot.RUNNING);
		RunSnapshot loaded = store.get(RUN_ID);
		loaded.setStatus(RunSnapshot.DONE);
		store.save(loaded);
		String member = com.example.configmgr.ai.tenant.RunKeyScope.indexMember(TENANT, USER, RUN_ID);
		String identityKey = RunStore.RECOVERY_DUE_IDENTITY_PREFIX + TENANT + ":" + USER;
		Double globalActual = redis.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(member);
		Double identityActual = redis.zsetsByKey.get(identityKey).get(RUN_ID);
		assertThat(globalActual).isNotNull();
		assertThat(identityActual).isNotNull();

		ZSetOperations<String, String> zsets = redis.redis.opsForZSet();
		when(zsets.score(eq(RunStore.RECOVERY_DUE_INDEX), eq(member))).thenReturn(1.0);
		when(zsets.score(eq(identityKey), eq(RUN_ID))).thenReturn(identityActual);
		store.removeTerminalRecoveryCandidateBestEffort(RUN_ID, TENANT, USER);
		assertThat(redis.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
			.as("全局索引 score 已刷新 ⇒ CAS 失败，保留新候选").containsKey(member);
		assertThat(redis.zsetsByKey.getOrDefault(identityKey, Map.of()))
			.as("身份索引按当前 score CAS 成功清理").doesNotContainKey(RUN_ID);

		when(zsets.score(eq(RunStore.RECOVERY_DUE_INDEX), eq(member))).thenReturn(globalActual);
		store.removeTerminalRecoveryCandidateBestEffort(RUN_ID, TENANT, USER);
		assertThat(redis.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of())).doesNotContainKey(member);
	}

	@Test
	void concurrentTwoInstanceBackfillAndLateConflictingTerminalPreserveWinner() throws Exception {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		RunStore storeA = new RunStore(redis.redis, this.properties);
		RunStore storeB = new RunStore(redis.redis, this.properties);
		seedTerminalRedisSnapshot(redis, RunSnapshot.DONE);
		FencedTerminalFrameStore frames = new FencedTerminalFrameStore(redis);
		SseChatEmitter instanceA = emitter(storeA, frames, Runnable::run);
		SseChatEmitter instanceB = emitter(storeB, frames, Runnable::run);
		FrameWire wireA = FrameWire.attachTo(instanceA);
		FrameWire wireB = FrameWire.attachTo(instanceB);
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<SseChatEmitter.TerminalReconcileResult> left = pool.submit(() -> {
				start.await();
				return instanceA.reconcileTerminalFrame("race-a");
			});
			Future<SseChatEmitter.TerminalReconcileResult> right = pool.submit(() -> {
				start.await();
				return instanceB.reconcileTerminalFrame("race-b");
			});
			start.countDown();
			SseChatEmitter.TerminalReconcileResult resultA = left.get(20, TimeUnit.SECONDS);
			SseChatEmitter.TerminalReconcileResult resultB = right.get(20, TimeUnit.SECONDS);
			assertThat(List.of(resultA, resultB)).contains(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
			assertThat(List.of(resultA, resultB)).allMatch(result -> result == SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED
					|| result == SseChatEmitter.TerminalReconcileResult.TERMINAL_ARCHIVED);
		} finally {
			pool.shutdownNow();
		}

		List<Map<String, Object>> archived = frames.readFrom(RUN_ID, 0L, 0);
		List<Map<String, Object>> terminals = archived.stream()
			.filter(frame -> "done".equals(frame.get("type")) || "error".equals(frame.get("type"))).toList();
		assertThat(terminals).hasSize(1);
		long winnerSeq = JsonValues.longValue(terminals.getFirst().get("seq"));
		assertThat(terminals.getFirst()).containsEntry("type", "done").containsEntry("cancelled", false);
		assertThat(FrameWire.normalize(wireA.frames())).filteredOn(frame -> "done".equals(frame.get("type"))
				|| "error".equals(frame.get("type"))).singleElement()
			.satisfies(frame -> assertThat(JsonValues.longValue(frame.get("seq"))).isEqualTo(winnerSeq));
		assertThat(FrameWire.normalize(wireB.frames())).filteredOn(frame -> "done".equals(frame.get("type"))
				|| "error".equals(frame.get("type"))).singleElement()
			.satisfies(frame -> assertThat(JsonValues.longValue(frame.get("seq"))).isEqualTo(winnerSeq));
		assertThat(storeB.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);

		int settledA = wireA.size();
		int settledB = wireB.size();
		instanceA.error("LATE_CONFLICT_CODE", "late-a");
		instanceB.error("LATE_CONFLICT_CODE", "late-b");

		List<Map<String, Object>> afterLate = frames.readFrom(RUN_ID, 0L, 0);
		assertThat(afterLate).hasSize(1);
		assertThat(JsonValues.longValue(afterLate.getFirst().get("seq"))).isEqualTo(winnerSeq);
		assertThat(afterLate.getFirst()).containsEntry("type", "done").containsEntry("cancelled", false);
		assertThat(storeA.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(storeA.get(RUN_ID).getModelId()).isEqualTo("matrix-model");
		List<Map<String, Object>> wireAFrames = FrameWire.normalize(wireA.frames());
		List<Map<String, Object>> wireBFrames = FrameWire.normalize(wireB.frames());
		assertThat(wireAFrames).filteredOn(frame -> "done".equals(frame.get("type")) || "error".equals(frame.get("type")))
			.hasSize(1);
		assertThat(wireBFrames).filteredOn(frame -> "done".equals(frame.get("type")) || "error".equals(frame.get("type")))
			.hasSize(1);
		assertThat(wireAFrames.stream().map(frame -> JsonValues.longValue(frame.get("seq"))).distinct().count())
			.isEqualTo(wireAFrames.size());
		assertThat(wireBFrames.stream().map(frame -> JsonValues.longValue(frame.get("seq"))).distinct().count())
			.isEqualTo(wireBFrames.size());
		assertThat(wireA.size()).isEqualTo(settledA);
		assertThat(wireB.size()).isEqualTo(settledB);
	}

	@ParameterizedTest
	@ValueSource(strings = { RunSnapshot.DONE, RunSnapshot.FAILED, RunSnapshot.CANCELLED })
	void terminalMatrixBackfillsAcrossInstancesWithLeaseFenceAndNoDuplicates(String status) {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		LeaseService leaseA = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-a");
		LeaseService leaseB = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-b");
		RunStore storeA = new RunStore(redis.redis, this.properties, leaseA);
		RunStore storeB = new RunStore(redis.redis, this.properties, leaseB);
		seedTerminalRedisSnapshot(redis, status);
		FencedTerminalFrameStore frames = new FencedTerminalFrameStore(redis);

		LeaseService.Lease oldLease = storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		redis.dropKey(storeA.runLeaseKey(RUN_ID));
		LeaseService.Lease currentLease = storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(currentLease.epoch()).isGreaterThan(oldLease.epoch());
		assertThat(storeA.isWritePermitted(RUN_ID, "stale-owner-probe")).isFalse();

		SseChatEmitter oldOwner = emitter(storeA, frames, Runnable::run);
		SseChatEmitter currentOwner = emitter(storeB, frames, Runnable::run);
		FrameWire oldWire = FrameWire.attachTo(oldOwner);
		FrameWire currentWire = FrameWire.attachTo(currentOwner);

		assertThat(oldOwner.reconcileTerminalFrame("stale-old-owner"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_PENDING);
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();
		assertThat(currentOwner.reconcileTerminalFrame("current-owner"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);

		List<Map<String, Object>> archived = frames.readFrom(RUN_ID, 0L, 0);
		List<Map<String, Object>> terminals = archived.stream()
			.filter(frame -> "done".equals(frame.get("type")) || "error".equals(frame.get("type"))).toList();
		assertThat(terminals).hasSize(1);
		long terminalSeq = JsonValues.longValue(terminals.getFirst().get("seq"));
		assertThat(frames.expectedEpochs).contains(currentLease.epoch());
		assertTerminalContent(status, terminals.getFirst());
		RunSnapshot snapshotAfter = storeB.get(RUN_ID);
		assertThat(snapshotAfter.getStatus()).isEqualTo(status);
		assertThat(snapshotAfter.getError()).isEqualTo(expectedMatrixError(status));

		assertThat(oldOwner.reconcileTerminalFrame("stale-after-winner"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_ARCHIVED);
		int oldSettled = oldWire.size();
		int currentSettled = currentWire.size();
		for (int round = 0; round < 3; round++) {
			assertThat(oldOwner.reconcileTerminalFrame("round-old-" + round))
				.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_ARCHIVED);
			assertThat(currentOwner.reconcileTerminalFrame("round-current-" + round))
				.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_ARCHIVED);
		}
		oldOwner.error("LATE_CODE", "late-error");
		List<Map<String, Object>> afterRounds = frames.readFrom(RUN_ID, 0L, 0);
		assertThat(afterRounds).hasSize(1);
		assertThat(JsonValues.longValue(afterRounds.getFirst().get("seq"))).isEqualTo(terminalSeq);
		assertTerminalContent(status, afterRounds.getFirst());
		List<Map<String, Object>> oldTerminals = terminalFrames(oldWire.frames());
		List<Map<String, Object>> currentTerminals = terminalFrames(currentWire.frames());
		assertThat(oldTerminals).singleElement()
			.satisfies(frame -> assertThat(JsonValues.longValue(frame.get("seq"))).isEqualTo(terminalSeq));
		assertThat(currentTerminals).singleElement()
			.satisfies(frame -> assertThat(JsonValues.longValue(frame.get("seq"))).isEqualTo(terminalSeq));
		assertThat(oldWire.size()).isEqualTo(oldSettled);
		assertThat(currentWire.size()).isEqualTo(currentSettled);
		assertThat(storeA.get(RUN_ID).getStatus()).isEqualTo(status);
	}

	private static List<Map<String, Object>> terminalFrames(List<Map<String, Object>> frames) {
		return frames.stream()
			.filter(frame -> "done".equals(frame.get("type")) || "error".equals(frame.get("type"))).toList();
	}

	private void assertTerminalContent(String status, Map<String, Object> terminal) {
		if (RunSnapshot.FAILED.equals(status)) {
			assertThat(terminal).containsEntry("type", "error")
				.containsEntry("code", "MATRIX_FAIL_CODE")
				.containsEntry("message", "矩阵原始失败")
				.containsEntry("model", "matrix-model")
				.containsEntry("attempts", 2);
		} else if (RunSnapshot.CANCELLED.equals(status)) {
			assertThat(terminal).containsEntry("type", "done")
				.containsEntry("cancelled", true)
				.containsEntry("model", "matrix-model")
				.containsEntry("attempts", 2);
		} else {
			assertThat(terminal).containsEntry("type", "done")
				.containsEntry("cancelled", false)
				.containsEntry("model", "matrix-model")
				.containsEntry("attempts", 2)
				.containsEntry("context", Map.of("taskId", "matrix-task"));
		}
	}

	private static String expectedMatrixError(String status) {
		return RunSnapshot.FAILED.equals(status) ? "MATRIX_FAIL_CODE：矩阵原始失败" : null;
	}

	@Test
	void configuredLeaseNeverHeldMustAcquireBeforeBackfillInsteadOfPlainWrite() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		LeaseService lease = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-a");
		RunStore store = new RunStore(redis.redis, this.properties, lease);
		seedRedisSnapshot(redis, RunSnapshot.DONE);
		RecordingFrameStore frames = new RecordingFrameStore();
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		assertThat(out.reconcileTerminalFrame("never-held")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		assertThat(frames.expectedEpochs).containsExactly(1L);
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).hasSize(1);
	}

	@Test
	void lostLeaseWithNoOtherOwnerReacquiresAndBackfills() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		LeaseService leases = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-a");
		RunStore store = new RunStore(redis.redis, this.properties, leases);
		seedRedisSnapshot(redis, RunSnapshot.DONE);
		LeaseService.Lease oldLease = store.tryAcquireRunLease(RUN_ID).orElseThrow();
		redis.dropKey(store.runLeaseKey(RUN_ID));
		assertThat(leases.renewState(oldLease, Duration.ofSeconds(30))).isEqualTo(LeaseService.RenewOutcome.LOST);
		assertThat(leases.verifyHeld(store.runLeaseKey(RUN_ID), oldLease.epoch())).isEqualTo(LeaseService.Hold.LOST);
		assertThat(store.runLeaseAuthority(RUN_ID)).isEqualTo(LeaseService.LeaseAuthority.LOST);

		RecordingFrameStore frames = new RecordingFrameStore();
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		int scriptCallsBefore = redis.scriptCalls.get();
		assertThat(out.reconcileTerminalFrame("lost-reacquire"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		assertThat(redis.scriptCalls.get()).as("LOST 必须实际尝试 acquireFenced").isGreaterThan(scriptCallsBefore);
		assertThat(frames.expectedEpochs).containsExactly(oldLease.epoch() + 1L);
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).singleElement()
			.satisfies(frame -> assertThat(frame).containsEntry("type", "done"));
	}

	@Test
	void lostLeaseWithAnotherOwnerStillHeldDoesNotWrite() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		LeaseService leaseA = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-a");
		LeaseService leaseB = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-b");
		RunStore storeA = new RunStore(redis.redis, this.properties, leaseA);
		RunStore storeB = new RunStore(redis.redis, this.properties, leaseB);
		seedRedisSnapshot(redis, RunSnapshot.DONE);
		LeaseService.Lease oldLeaseA = storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		redis.dropKey(storeA.runLeaseKey(RUN_ID));
		assertThat(leaseA.renewState(oldLeaseA, Duration.ofSeconds(30))).isEqualTo(LeaseService.RenewOutcome.LOST);
		assertThat(leaseA.verifyHeld(storeA.runLeaseKey(RUN_ID), oldLeaseA.epoch())).isEqualTo(LeaseService.Hold.LOST);
		LeaseService.Lease leaseBNow = storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(leaseBNow.epoch()).isGreaterThan(oldLeaseA.epoch());

		RecordingFrameStore frames = new RecordingFrameStore();
		SseChatEmitter oldOwner = emitter(storeA, frames, Runnable::run);
		int scriptCallsBefore = redis.scriptCalls.get();
		assertThat(oldOwner.reconcileTerminalFrame("lost-other-owner"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_PENDING);
		assertThat(redis.scriptCalls.get()).as("LOST 必须尝试 acquire 而不是直接返回 PENDING")
			.isGreaterThan(scriptCallsBefore);
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();
		assertThat(frames.expectedEpochs).isEmpty();

		SseChatEmitter currentOwner = emitter(storeB, frames, Runnable::run);
		assertThat(currentOwner.reconcileTerminalFrame("current-owner"))
			.isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		assertThat(frames.expectedEpochs).containsExactly(leaseBNow.epoch());
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).hasSize(1);
	}

	@Test
	void reconcileAcquireUnavailableExhaustsContinuousBudgetWithDegradedError() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "model", Map.of(), 0);
		LeaseService leases = mock(LeaseService.class);
		when(leases.authority(anyString())).thenReturn(LeaseService.LeaseAuthority.UNAVAILABLE);
		store.useLeaseFacility(leases);
		InMemoryFrameStore frames = new InMemoryFrameStore();
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = FrameWire.attachTo(out);

		assertThat(out.reconcileTerminalFrame("unavailable-1")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_UNKNOWN);
		assertThat(out.reconcileTerminalFrame("unavailable-2")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_UNKNOWN);
		assertThat(out.reconcileTerminalFrame("unavailable-3")).isEqualTo(SseChatEmitter.TerminalReconcileResult.DEGRADED);

		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("retryable", true).containsEntry("degraded", true)
			.containsEntry("unarchivedTerminal", true).containsEntry("terminalUnconfirmed", true)
			.doesNotContainKeys("reconcileReason", "reconcileDegraded", "tailProbeUnknown", "writeGateRefused",
					"archiveFailed", "wakeDegraded"));
		verify(wire.emitter()).complete();
		verify(leases, never()).acquireFenced(anyString(), anyString(), any());
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();
	}

	@Test
	void reconcileAppendThrowsExhaustsContinuousBudgetWithDegradedError() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "model", Map.of(), 0);
		FrameStore frames = mock(FrameStore.class);
		when(frames.readRawFromWithStatus(eq(RUN_ID), anyLong(), anyInt()))
			.thenReturn(new FrameStore.RawReadResult(List.of(), false));
		when(frames.readFromWithStatus(eq(RUN_ID), anyLong(), anyInt()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.replayMeta(eq(RUN_ID), anyLong()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.lastSeqIfKnown(eq(RUN_ID))).thenReturn(OptionalLong.of(0L));
		when(frames.readRawAfterEntry(eq(RUN_ID), any(), anyInt())).thenReturn(null);
		when(frames.appendAndAllocateSeq(eq(RUN_ID), any(), any(), anyLong()))
			.thenThrow(new IllegalStateException("append failed"));

		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = FrameWire.attachTo(out);
		assertThat(out.reconcileTerminalFrame("append-1")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_UNKNOWN);
		assertThat(out.reconcileTerminalFrame("append-2")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_UNKNOWN);
		assertThat(out.reconcileTerminalFrame("append-3")).isEqualTo(SseChatEmitter.TerminalReconcileResult.DEGRADED);

		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("retryable", true).containsEntry("degraded", true)
			.containsEntry("unarchivedTerminal", true).containsEntry("terminalUnconfirmed", true)
			.doesNotContainKeys("reconcileReason", "reconcileDegraded", "tailProbeUnknown", "writeGateRefused",
					"archiveFailed", "wakeDegraded"));
		verify(wire.emitter()).complete();
		verify(frames, times(3)).appendAndAllocateSeq(eq(RUN_ID), any(), any(), eq(0L));
	}

	@Test
	void reconcileAlternatingUnknownAndPendingExhaustsUnifiedBudget() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.DONE, null, "model", Map.of(), 0);
		LeaseService leases = mock(LeaseService.class);
		when(leases.authority(anyString())).thenReturn(LeaseService.LeaseAuthority.UNAVAILABLE,
			LeaseService.LeaseAuthority.LOST, LeaseService.LeaseAuthority.UNAVAILABLE);
		when(leases.acquireFenced(anyString(), anyString(), any()))
			.thenReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.HELD_ELSEWHERE, null));
		store.useLeaseFacility(leases);
		InMemoryFrameStore frames = new InMemoryFrameStore();
		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = FrameWire.attachTo(out);

		assertThat(out.reconcileTerminalFrame("alternating-1")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_UNKNOWN);
		assertThat(out.reconcileTerminalFrame("alternating-2")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_PENDING);
		assertThat(out.reconcileTerminalFrame("alternating-3")).isEqualTo(SseChatEmitter.TerminalReconcileResult.DEGRADED);

		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("retryable", true).containsEntry("degraded", true)
			.containsEntry("unarchivedTerminal", true).containsEntry("terminalUnconfirmed", true)
			.doesNotContainKeys("reconcileReason", "reconcileDegraded", "tailProbeUnknown", "writeGateRefused",
					"archiveFailed", "wakeDegraded"));
		verify(wire.emitter()).complete();
		verify(leases, times(1)).acquireFenced(anyString(), anyString(), any());
		assertThat(frames.readFrom(RUN_ID, 0L, 0)).isEmpty();
	}

	@Test
	void nullRawReadStatusIsTreatedAsDegradedNotAsNormalFallback() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.SUSPENDED, null, "model", Map.of(), 0);
		FrameStore frames = mock(FrameStore.class);
		when(frames.replayMeta(eq(RUN_ID), anyLong()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.readFromWithStatus(eq(RUN_ID), anyLong(), anyInt()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.readRawFromWithStatus(eq(RUN_ID), anyLong(), anyInt())).thenReturn(null);
		when(frames.readRawFrom(eq(RUN_ID), anyLong(), anyInt())).thenReturn(List.of(
			new FrameStore.RawFrame(1L, "{\"type\":\"delta\",\"seq\":\"1\",\"text\":\"fallback\"}")));
		when(frames.lastSeqIfKnown(eq(RUN_ID))).thenReturn(OptionalLong.of(1L));

		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = new FrameWire();
		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), null, false);

		assertThat(result.degraded()).isTrue();
		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).anySatisfy(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("retryable", true).containsEntry("degraded", true));
		assertThat(received).noneMatch(frame -> "delta".equals(frame.get("type")));
		verify(wire.emitter()).complete();
	}

	@Test
	void nullTypedReadStatusIsTreatedAsDegradedNotAsNormalFallback() {
		InMemoryRunStore store = new InMemoryRunStore();
		seedSnapshot(store, RunSnapshot.RUNNING, null, "model", Map.of(), 0);
		FrameStore frames = mock(FrameStore.class);
		when(frames.replayMeta(eq(RUN_ID), anyLong()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.readRawFromWithStatus(eq(RUN_ID), anyLong(), anyInt()))
			.thenReturn(new FrameStore.RawReadResult(List.of(), false));
		when(frames.readFromWithStatus(eq(RUN_ID), anyLong(), anyInt())).thenReturn(null);
		when(frames.readFrom(eq(RUN_ID), anyLong(), anyInt())).thenReturn(List.of(
			Map.of("type", "delta", "seq", "2", "text", "fallback")));
		when(frames.lastSeqIfKnown(eq(RUN_ID))).thenReturn(OptionalLong.of(1L));

		SseChatEmitter out = emitter(store, frames, Runnable::run);
		FrameWire wire = new FrameWire();
		out.replayAndAttachWithStatus(wire.emitter(), 1L, false);
		out.onWake(RUN_ID, 2L);

		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).anySatisfy(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("retryable", true).containsEntry("degraded", true));
		assertThat(received).noneMatch(frame -> "delta".equals(frame.get("type")));
	}

	@Test
	void staleEpochLateAppendHitsFenceBranchAndPreservesWinner() {
		FakeLeaseRedis redis = new FakeLeaseRedis();
		LeaseService leaseA = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-a");
		LeaseService leaseB = new LeaseService(redis.redis, this.properties, new FakeRenewScheduler(), "inst-b");
		RunStore storeA = new RunStore(redis.redis, this.properties, leaseA);
		RunStore storeB = new RunStore(redis.redis, this.properties, leaseB);
		seedRedisSnapshot(redis, RunSnapshot.DONE);
		FencedTerminalFrameStore frames = new FencedTerminalFrameStore(redis);
		LeaseService.Lease oldLease = storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		redis.dropKey(storeA.runLeaseKey(RUN_ID));
		LeaseService.Lease newLease = storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		assertThat(newLease.epoch()).isGreaterThan(oldLease.epoch());

		SseChatEmitter currentOwner = emitter(storeB, frames, Runnable::run);
		FrameWire wireB = FrameWire.attachTo(currentOwner);
		assertThat(currentOwner.reconcileTerminalFrame("winner")).isEqualTo(SseChatEmitter.TerminalReconcileResult.TERMINAL_BACKFILLED);
		List<Map<String, Object>> winnerArchive = frames.readFrom(RUN_ID, 0L, 0);
		assertThat(winnerArchive).singleElement().satisfies(frame -> assertThat(frame).containsEntry("type", "done"));
		long winnerSeq = JsonValues.longValue(winnerArchive.getFirst().get("seq"));
		int wireBSize = wireB.size();

		Map<String, Object> lateError = new LinkedHashMap<>();
		lateError.put("type", "error");
		lateError.put("code", "LATE_STALE_CODE");
		lateError.put("message", "late stale");
		FrameStore.AppendResult late = frames.appendAndAllocateSeq(RUN_ID, lateError, frame -> new byte[0],
			oldLease.epoch());

		assertThat(late.outcome()).isEqualTo(FrameStore.AppendOutcome.SKIPPED);
		assertThat(late.seq()).isZero();
		assertThat(frames.staleFenceRejections).as("旧 epoch 迟到写必须真正命中 fence 拒绝分支").isEqualTo(1);
		List<Map<String, Object>> after = frames.readFrom(RUN_ID, 0L, 0);
		assertThat(after).hasSize(1);
		assertThat(JsonValues.longValue(after.getFirst().get("seq"))).isEqualTo(winnerSeq);
		assertThat(after.getFirst()).containsEntry("type", "done");
		assertThat(wireB.size()).isEqualTo(wireBSize);
		assertThat(storeB.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
	}

	private static final class RecordingFrameStore implements FrameStore {

		private final InMemoryFrameStore delegate = new InMemoryFrameStore();

		private final List<Long> expectedEpochs = new ArrayList<>();

		private boolean rejectTerminalFrames;

		@Override
		public long nextSeq(String runId) {
			return this.delegate.nextSeq(runId);
		}

		@Override
		public void append(String runId, Map<String, Object> frame) {
			this.delegate.append(runId, frame);
		}

		@Override
		public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
				long expectedEpoch) {
			String type = String.valueOf(frame.get("type"));
			if (this.rejectTerminalFrames && ("done".equals(type) || "error".equals(type))) {
				return AppendResult.skipped();
			}
			this.expectedEpochs.add(expectedEpoch);
			return this.delegate.appendAndAllocateSeq(runId, frame, payloadFactory, expectedEpoch);
		}

		@Override
		public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readFrom(runId, afterSeq, limit);
		}

		@Override
		public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readRawFrom(runId, afterSeq, limit);
		}

		@Override
		public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			return this.delegate.readRawFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return this.delegate.readRawAfterEntry(runId, afterEntryId, limit);
		}

		@Override
		public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			return this.delegate.readFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public ReadResult replayMeta(String runId, long afterSeq) {
			return this.delegate.replayMeta(runId, afterSeq);
		}

		@Override
		public OptionalLong lastSeqIfKnown(String runId) {
			return this.delegate.lastSeqIfKnown(runId);
		}

		@Override
		public long lastSeq(String runId) {
			return this.delegate.lastSeq(runId);
		}

		@Override
		public void forget(String runId) {
			this.delegate.forget(runId);
		}
	}

	private static final class FencedTerminalFrameStore implements FrameStore {

		private final InMemoryFrameStore delegate = new InMemoryFrameStore();

		private final FakeLeaseRedis leaseRedis;

		private final String fenceKey;

		private final List<Long> expectedEpochs = new CopyOnWriteArrayList<>();

		private Long lastTerminalSeq;

		private byte[] lastTerminalPayload;

		private String lastTerminalIdentity;

		private int staleFenceRejections;

		private FencedTerminalFrameStore(FakeLeaseRedis leaseRedis) {
			this.leaseRedis = leaseRedis;
			this.fenceKey = RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, RUN_ID);
		}

		@Override
		public synchronized long nextSeq(String runId) {
			return this.delegate.nextSeq(runId);
		}

		@Override
		public synchronized void append(String runId, Map<String, Object> frame) {
			this.delegate.append(runId, frame);
			rememberTerminal(frame, this.delegate.lastSeq(runId), null);
		}

		@Override
		public synchronized AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame,
				PayloadFactory payloadFactory, long expectedEpoch) {
			if (expectedEpoch > 0L && this.leaseRedis != null) {
				String fenceText = this.leaseRedis.string(this.fenceKey);
				long fence = fenceText == null ? 0L : Long.parseLong(fenceText);
				if (fence > expectedEpoch) {
					this.staleFenceRejections++;
					return AppendResult.skipped();
				}
			}
			String identity = terminalIdentity(frame);
			if (this.lastTerminalIdentity != null) {
				if (!identity.isEmpty()) {
					FrameStore.AppendOutcome outcome = identity.equals(this.lastTerminalIdentity)
							? FrameStore.AppendOutcome.TERMINAL_IDEMPOTENT
							: FrameStore.AppendOutcome.TERMINAL_CONFLICT;
					return new AppendResult(this.lastTerminalSeq, this.lastTerminalPayload, outcome);
				}
				return new AppendResult(this.lastTerminalSeq, this.lastTerminalPayload,
						FrameStore.AppendOutcome.TERMINAL_AFTER);
			}
			this.expectedEpochs.add(expectedEpoch);
			AppendResult result = this.delegate.appendAndAllocateSeq(runId, frame, payloadFactory, expectedEpoch);
			rememberTerminal(frame, result.seq(), result.payload());
			return result;
		}

		private void rememberTerminal(Map<String, Object> frame, long seq, byte[] payload) {
			String identity = terminalIdentity(frame);
			if (!identity.isEmpty()) {
				this.lastTerminalIdentity = identity;
				this.lastTerminalSeq = seq;
				this.lastTerminalPayload = payload;
			}
		}

		private static String terminalIdentity(Map<String, Object> frame) {
			String type = String.valueOf(frame.get("type"));
			if ("done".equals(type)) {
				return Boolean.TRUE.equals(frame.get("cancelled")) ? "done:1" : "done:0";
			}
			if ("error".equals(type)) {
				Object code = frame.get("code");
				return "error:" + (code == null ? "" : String.valueOf(code))
						+ (Boolean.TRUE.equals(frame.get("unconfirmed")) ? ":u1" : ":u0");
			}
			return "";
		}

		@Override
		public synchronized List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readFrom(runId, afterSeq, limit);
		}

		@Override
		public synchronized List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readRawFrom(runId, afterSeq, limit);
		}

		@Override
		public synchronized RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			return this.delegate.readRawFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public synchronized RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return this.delegate.readRawAfterEntry(runId, afterEntryId, limit);
		}

		@Override
		public synchronized ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			return this.delegate.readFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public synchronized ReadResult replayMeta(String runId, long afterSeq) {
			return this.delegate.replayMeta(runId, afterSeq);
		}

		@Override
		public synchronized OptionalLong lastSeqIfKnown(String runId) {
			return this.delegate.lastSeqIfKnown(runId);
		}

		@Override
		public synchronized long lastSeq(String runId) {
			return this.delegate.lastSeq(runId);
		}

		@Override
		public synchronized void forget(String runId) {
			this.delegate.forget(runId);
		}
	}

	private SseChatEmitter emitter(RunStore store, FrameStore frames, java.util.concurrent.Executor delivery) {
		return new SseChatEmitter(RUN_ID, store, frames, delivery, 256,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
	}

	private void seedSnapshot(InMemoryRunStore store, String status, String error, String model, Map<String, Object> context,
			int attempts) {
		RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setModelId(model);
		snapshot.setContext(context);
		snapshot.setAttempts(attempts);
		snapshot.setStatus(status);
		snapshot.setError(error);
		store.save(snapshot);
	}

	private void seedRedisSnapshot(FakeLeaseRedis redis, String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setLanguage("ZH");
		snapshot.setModelId("model");
		snapshot.setStatus(status);
		writeRedisSnapshot(redis, snapshot);
	}

	private void seedTerminalRedisSnapshot(FakeLeaseRedis redis, String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setLanguage("ZH");
		snapshot.setModelId("matrix-model");
		snapshot.setContext(Map.of("taskId", "matrix-task"));
		snapshot.setAttempts(2);
		snapshot.setStatus(status);
		if (RunSnapshot.FAILED.equals(status)) {
			snapshot.setError("MATRIX_FAIL_CODE：矩阵原始失败");
		}
		if (RunSnapshot.CANCELLED.equals(status)) {
			snapshot.setCancelled(true);
		}
		writeRedisSnapshot(redis, snapshot);
	}

	private void writeRedisSnapshot(FakeLeaseRedis redis, RunSnapshot snapshot) {
		try {
			redis.strings.put(RunStore.runScopedKey(RunStore.RUN_PREFIX, TENANT, USER, RUN_ID),
					this.mapper.writeValueAsString(snapshot));
			redis.strings.put(AiSessionService.keyFor(SESSION_ID, TENANT, USER), CURRENT_ANCHOR);
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private void seedRaw(InMemoryFrameStore frames, Map<String, Object> frame) {
		frames.seed(RUN_ID, frame);
	}

}
