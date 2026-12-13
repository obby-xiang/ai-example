package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * emitter 的边界帧物化与接管重建：快照包含当前帧与 pending 更新，delta 不物化，
 * 新写出器首次出帧前必须以权威快照为底重建，重建失败拒绝出帧。
 */
class SseChatEmitterUiSnapshotMaterializationTest {

	private static final String RUN_ID = TestRunIds.of("conv-emitter-snap", "emitter-snap");

	private RequestContextUtils.SafeCloseable identityScope;

	@BeforeEach
	void setUp() {
		this.identityScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void tearDown() {
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	@Test
	void boundaryFramePersistsSnapshotContainingCurrentFrameAndPending() {
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter emitter = emitter(new InMemoryRunStore(), frames);

		emitter.toolStart(pending("call-snap", "create_task", PendingToolCall.KIND_CONFIRM));

		String json = frames.uiSnapshot(RUN_ID);
		assertThat(json).as("tool_start 是边界帧，必须物化").isNotNull();
		assertThat(json).contains("\"coveredSeq\":\"1\"");
		assertThat(json).contains("\"toolCallId\":\"call-snap\"");
		assertThat(json).contains("\"status\":\"PENDING\"");
		assertThat(frames.uiSnapshotVersion(RUN_ID)).as("版本与快照相随").isNotNull();
	}

	@Test
	void terminalMaterialThenDoneArchiveNeverRegressesSnapshotVersion() throws Exception {
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter emitter = emitter(new InMemoryRunStore(), frames);
		emitter.start("session-terminal-version");
		emitter.delta("正文");

		SseChatEmitter.TerminalMaterial material = emitter.terminalMaterial(
				new UiRunProjector.TerminalEntryRequest(RunSnapshot.DONE, null, null, false, "问", 1L, 1L));
		long committedVersion = AiJsonUtils.OBJECT_MAPPER.readTree(material.uiSnapshotJson())
				.path("snapshotVersion").asLong();

		emitter.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		Long archivedVersion = frames.uiSnapshotVersion(RUN_ID);
		assertThat(archivedVersion).isNotNull().isGreaterThan(committedVersion);
		UiRunSnapshot archived = AiJsonUtils.OBJECT_MAPPER.readValue(frames.uiSnapshot(RUN_ID), UiRunSnapshot.class);
		assertThat(archived.status()).isEqualTo(RunSnapshot.DONE);
	}

	@Test
	void newEmitterHydratesBeforeTerminalMaterialAndKeepsTextToolAndPending() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter first = emitter(store, frames);
		first.start("session-terminal-hydrate");
		first.reasoningDelta("思考");
		first.delta("正文");
		first.toolStart(pending("call-hydrate", "create_task", PendingToolCall.KIND_CONFIRM));
		store.seedUiSnapshot(RUN_ID, frames.uiSnapshot(RUN_ID), frames.uiSnapshotVersion(RUN_ID));

		SseChatEmitter fresh = emitter(store, frames);
		SseChatEmitter.TerminalMaterial material = fresh.terminalMaterial(new UiRunProjector.TerminalEntryRequest(
				RunSnapshot.SUSPENDED, null, null, false, "问", 1L, 1L));

		assertThat(material.entries()).extracting(entry -> entry.kind())
				.contains("user", "assistant", "tool");
		assertThat(material.entries()).anySatisfy(entry -> assertThat(entry.text()).contains("正文"));
		assertThat(material.entries()).anySatisfy(entry -> assertThat(entry.toolCallId()).isEqualTo("call-hydrate"));
	}

	@Test
	void brandNewRunWithoutEventsStillProducesUserTerminalMaterial() {
		SseChatEmitter fresh = emitter(new InMemoryRunStore(), new InMemoryFrameStore(new ArrayList<>()));

		SseChatEmitter.TerminalMaterial material = fresh.terminalMaterial(new UiRunProjector.TerminalEntryRequest(
				RunSnapshot.DONE, null, null, false, "问", 1L, 1L));

		assertThat(material.entries()).extracting(entry -> entry.kind()).containsExactly("user");
		assertThat(material.snapshotVersion()).isZero();
	}

	@Test
	void newEmitterHydrateFailureRefusesTerminalMaterial() {
		InMemoryRunStore store = new InMemoryRunStore();
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		emitter(store, frames).start("session-terminal-hydrate-fail");

		SseChatEmitter fresh = emitter(store, frames);

		assertThatThrownBy(() -> fresh.terminalMaterial(new UiRunProjector.TerminalEntryRequest(
				RunSnapshot.DONE, null, null, false, "问", 1L, 1L)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("requires hydrated ui projector");
	}

	@Test
	void deltaFramesDoNotMaterializeButStayInStream() {
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter emitter = emitter(new InMemoryRunStore(), frames);

		emitter.start("session-1");
		String afterStart = frames.uiSnapshot(RUN_ID);
		Long startVersion = frames.uiSnapshotVersion(RUN_ID);

		emitter.delta("增量正文");

		assertThat(frames.lastSeq(RUN_ID)).as("delta 仍进 Stream").isEqualTo(2L);
		assertThat(frames.uiSnapshot(RUN_ID)).as("delta 不物化").isEqualTo(afterStart);
		assertThat(frames.uiSnapshotVersion(RUN_ID)).isEqualTo(startVersion);
	}

	@Test
	void newEmitterHydratesSnapshotBeforeFirstFrame() throws Exception {
		UiRunProjector base = new UiRunProjector(RUN_ID);
		base.recordFrame(frame("start", Map.of("sessionId", "session-1")), 1L);
		base.recordFrame(frame("delta", Map.of("text", "快照正文")), 2L);
		base.recordFrame(frame("message_end", Map.of("kind", "text", "chars", 4)), 3L);
		UiRunSnapshot snapshot = base.snapshot(0L, 1L, 101L);
		String snapshotJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
		InMemoryRunStore store = new InMemoryRunStore() {

			@Override
			public String readUiSnapshot(String runId) {
				return snapshotJson;
			}

			@Override
			public Long readUiSnapshotVersion(String runId) {
				return snapshot.snapshotVersion();
			}

		};
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		frames.seed(RUN_ID, withSeq(frame("delta", Map.of("text", "尾部")), 4L), withSeq(frame("message_end",
				Map.of("kind", "text", "chars", 2)), 5L));
		SseChatEmitter emitter = emitter(store, frames);

		emitter.toolStart(pending("call-new", "create_task", PendingToolCall.KIND_CONFIRM));

		UiRunSnapshot rebuilt = emitter.uiSnapshot();
		assertThat(rebuilt.parts()).extracting(UiRunSnapshot.Part::text)
			.as("快照正文 + Stream 尾部都在，且不是空投影重放").containsExactly("快照正文", "尾部", null);
		assertThat(rebuilt.pending()).extracting(UiRunSnapshot.Pending::toolCallId).containsExactly("call-new");
		assertThat(rebuilt.coveredSeq()).isEqualTo(6L);
	}

	@Test
	void hydrateFailureRejectsBusinessFrames() {
		InMemoryRunStore store = new InMemoryRunStore() {

			@Override
			public String readUiSnapshot(String runId) {
				throw new IllegalStateException("snapshot read failed");
			}

		};
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter emitter = emitter(store, frames);

		emitter.toolStart(pending("call-reject", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(frames.lastSeq(RUN_ID)).as("重建失败不得归档").isZero();
		assertThat(emitter.uiSnapshot().coveredSeq()).isZero();
	}

	/**
	 * C2：快照缺失但 Stream 已有历史 ⇒ 不是新轮，必须失败关闭（不得空投影重放/归档）。
	 */
	@Test
	void snapshotMissingWithExistingStreamFailsClosed() {
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		frames.seed(RUN_ID, withSeq(frame("start", Map.of("sessionId", "s-1")), 1L));
		SseChatEmitter emitter = emitter(new InMemoryRunStore(), frames);

		emitter.toolStart(pending("call-missing", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(frames.lastSeq(RUN_ID)).as("快照缺失 + 非空 Stream 不得新归档").isEqualTo(1L);
		assertThat(emitter.uiSnapshot().coveredSeq()).isZero();
	}

	/**
	 * C3：快照 covered=100、尾部首条已被裁到 150（truncated）⇒ hydrate 失败，拒绝出帧。
	 */
	@Test
	void hydrateRejectsTruncatedTail() throws Exception {
		UiRunSnapshot snapshot = new UiRunSnapshot(RUN_ID, "s-1", 1L, 101L, 0L, 5L, 100L,
				RunSnapshot.RUNNING, List.of(), List.of(), null, 9_000L);
		String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
		InMemoryRunStore store = new InMemoryRunStore() {

			@Override
			public String readUiSnapshot(String runId) {
				return json;
			}

			@Override
			public Long readUiSnapshotVersion(String runId) {
				return 5L;
			}

		};
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		frames.forceReadResult(new FrameStore.ReadResult(List.of(), false, true, 101L, 149L));
		SseChatEmitter emitter = emitter(store, frames);

		emitter.toolStart(pending("call-gap", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(frames.lastSeq(RUN_ID)).as("缺段不得继续物化").isZero();
		assertThat(emitter.uiSnapshot().coveredSeq()).isZero();
	}

	/**
	 * C4：hydrate 的 Redis 读不得占用 emitLock —— 读阻塞时快照读取仍可返回。
	 */
	@Test
	void slowHydrationDoesNotHoldEmitLock() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		InMemoryRunStore store = new InMemoryRunStore() {

			@Override
			public String readUiSnapshot(String runId) {
				entered.countDown();
				try {
					release.await(5, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				return null;
			}

		};
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter emitter = emitter(store, frames);
		Thread emitting = new Thread(() -> emitter.toolStart(pending("call-lock", "create_task",
				PendingToolCall.KIND_CONFIRM)));
		emitting.start();
		assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

		org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(2),
				() -> emitter.uiSnapshot());

		release.countDown();
		emitting.join(5000);
	}

	/** C4：done 帧遇到 hydrate 失败必须发 typed error 并收流，不得裸丢弃。 */
	@Test
	void doneWithHydrateFailureSendsTypedErrorAndCloses() throws Exception {
		SseChatEmitter emitter = emitter(failingHydrationStore(), new InMemoryFrameStore(new ArrayList<>()));
		SseEmitter subscriber = mock(SseEmitter.class);
		emitter.attach(subscriber);

		emitter.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		verify(subscriber, timeout(2000)).send(any(Object.class));
		verify(subscriber, timeout(2000)).complete();
	}

	/** C4：error 帧同理，必须明确失败并收流。 */
	@Test
	void errorWithHydrateFailureSendsTypedErrorAndCloses() throws Exception {
		SseChatEmitter emitter = emitter(failingHydrationStore(), new InMemoryFrameStore(new ArrayList<>()));
		SseEmitter subscriber = mock(SseEmitter.class);
		emitter.attach(subscriber);

		emitter.error("AI_RUN_FAILED", "boom");

		verify(subscriber, timeout(2000)).send(any(Object.class));
		verify(subscriber, timeout(2000)).complete();
	}

	/** I2：边界候选回调失败 = 归档前 fail-closed，不归档不交付，异常可见。 */
	@Test
	void boundaryCallbackFailureDoesNotArchive() {
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter emitter = emitter(new InMemoryRunStore(), frames);
		Map<String, Object> frame = frame("tool_start", Map.of("toolCallId", "call-cb", "name", "create_task"));

		assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(emitter, "isFrameArchivedInternal", frame,
				(java.util.function.Consumer<UiRunProjector>) projector -> {
					throw new IllegalStateException("boundary callback boom");
				}))
			.as("回调失败必须进入明确错误链").hasMessageContaining("boundary callback boom");
		assertThat(frames.lastSeq(RUN_ID)).as("失败候选不得归档").isZero();
	}

	/** I3：Lua 未接受候选（版本不高于已存）时不得 adopt，live 保持不变并触发下一帧重新 hydrate。 */
	@Test
	void staleSnapshotCandidateIsNotAdopted() {
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		frames.acceptSnapshots(false);
		SseChatEmitter emitter = emitter(new InMemoryRunStore(), frames);

		emitter.toolStart(pending("call-stale", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(frames.uiSnapshot(RUN_ID)).as("未获胜候选不得落库").isNull();
		assertThat(ReflectionTestUtils.getField(emitter, "hydrated")).as("必须触发重新 hydrate").isEqualTo(false);
		UiRunSnapshot snapshot = emitter.uiSnapshot();
		assertThat(snapshot.coveredSeq()).as("live 不得先记增量").isZero();
		assertThat(snapshot.parts()).isEmpty();
		assertThat(snapshot.pending()).as("pending 回调不得在 live 上提前生效").isEmpty();
	}

	/**
	 * C1-R：ROLLBACK_FAILED 后 emitter 必须 hydrated=false；下一帧从旧快照+完整尾部重建并吸收孤儿。
	 */
	@Test
	void rollbackFailureThenNextFrameHydratesOrphan() {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore frames = new RedisFrameStore(redis.redis, new AiProperties(), 8);
		SseChatEmitter emitter = emitter(new RedisBackedStore(redis), frames);
		emitter.start("s-1");
		assertThat(frames.lastSeq(RUN_ID)).isEqualTo(1L);

		redis.failSnapshotSet = true;
		redis.failXdel = true;
		emitter.toolStart(pending("call-orphan", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(ReflectionTestUtils.getField(emitter, "hydrated"))
			.as("快照失败必须重置 hydrate").isEqualTo(false);
		assertThat(frames.lastSeq(RUN_ID)).as("补偿失败留下孤儿 entry").isEqualTo(2L);

		redis.failSnapshotSet = false;
		redis.failXdel = false;
		emitter.delta("尾");

		UiRunSnapshot snapshot = emitter.uiSnapshot();
		assertThat(snapshot.pending()).extracting(UiRunSnapshot.Pending::toolCallId)
			.as("重建必须吸收孤儿帧").contains("call-orphan");
		assertThat(snapshot.parts()).extracting(UiRunSnapshot.Part::toolCallId).contains("call-orphan");
		assertThat(snapshot.coveredSeq()).isEqualTo(3L);
	}

	/**
	 * B1：版本 SET 失败并留下孤儿时，旧快照仍可读；下一帧必须从旧快照 + 完整尾部重建并吸收孤儿。
	 */
	@Test
	void versionSetFailureThenNextFrameHydratesPreviousSnapshotAndTail() {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore frames = new RedisFrameStore(redis.redis, new AiProperties(), 8);
		SseChatEmitter emitter = emitter(new RedisBackedStore(redis), frames);
		emitter.start("s-1");
		String snapshotKey = RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID);
		String versionKey = RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID);
		String before = redis.rawValues.get(snapshotKey);

		redis.failSnapshotVersionSet = true;
		redis.failXdel = true;
		emitter.toolStart(pending("call-version", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(ReflectionTestUtils.getField(emitter, "hydrated"))
			.as("版本 SET 失败必须重置 hydrate").isEqualTo(false);
		assertThat(frames.lastSeq(RUN_ID)).as("补偿失败留下孤儿 entry").isEqualTo(2L);
		assertThat(redis.rawValues.get(snapshotKey)).as("旧快照不得被删除").isEqualTo(before);
		assertThat(redis.counters.get(versionKey)).as("旧版本不得被删除").isEqualTo(1L);

		redis.failSnapshotVersionSet = false;
		redis.failXdel = false;
		emitter.delta("尾");

		UiRunSnapshot snapshot = emitter.uiSnapshot();
		assertThat(snapshot.pending()).extracting(UiRunSnapshot.Pending::toolCallId)
			.as("旧快照 + 完整尾部必须吸收孤儿").contains("call-version");
		assertThat(snapshot.parts()).extracting(UiRunSnapshot.Part::toolCallId).contains("call-version");
		assertThat(snapshot.coveredSeq()).isEqualTo(3L);
	}

	/** I3-R：幂等命中已有更高版本时 snapshotAccepted=false，emitter 不得采纳、live 不变。 */
	@Test
	void idempotentHigherSnapshotVersionIsNotAdopted() {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore frames = new RedisFrameStore(redis.redis, new AiProperties(), 8);
		SseChatEmitter emitter = emitter(new RedisBackedStore(redis), frames);
		redis.failAppendReplyTimes = 1;
		redis.bumpVersionOnLostReply = true;

		emitter.toolStart(pending("call-idem", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(frames.lastSeq(RUN_ID)).isEqualTo(1L);
		assertThat(ReflectionTestUtils.getField(emitter, "hydrated"))
			.as("陈旧候选必须触发重新 hydrate").isEqualTo(false);
		assertThat(emitter.uiSnapshot().coveredSeq()).as("live 不得采纳陈旧候选").isZero();
		assertThat(emitter.uiSnapshot().pending()).isEmpty();
	}

	/** I2-R：snapshotCandidate 异常归入 projectionFailure；done 必须 typed error 收流且不归档。 */
	@Test
	void snapshotCandidateFailureOnDoneSendsTypedError() throws Exception {
		InMemoryRunStore store = new InMemoryRunStore() {

			@Override
			public boolean isWritePermitted(String runId, String action) {
				return true;
			}

			@Override
			public long heldRunEpoch(String runId) {
				throw new IllegalStateException("epoch read boom");
			}

		};
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		SseChatEmitter emitter = emitter(store, frames);
		SseEmitter subscriber = mock(SseEmitter.class);
		emitter.attach(subscriber);

		assertThatThrownBy(() -> emitter.done(Map.of(), "deepseek-flash", Map.of("cancelled", false)))
			.hasMessageContaining("epoch read boom");

		assertThat(frames.lastSeq(RUN_ID)).as("候选构建失败不得归档").isZero();
		verify(subscriber, timeout(2000)).send(any(Object.class));
		verify(subscriber, timeout(2000)).complete();
	}

	/** I8-R：SNAPSHOT_WRITE_FAILED（XDEL 成功、无孤儿）也必须 emitter 级 hydrated=false。 */
	@Test
	void snapshotWriteFailedResetsHydration() {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore frames = new RedisFrameStore(redis.redis, new AiProperties(), 8);
		SseChatEmitter emitter = emitter(new RedisBackedStore(redis), frames);
		emitter.start("s-1");
		assertThat(ReflectionTestUtils.getField(emitter, "hydrated")).isEqualTo(true);

		redis.failSnapshotSet = true;
		redis.failXdel = false;
		emitter.toolStart(pending("call-writefail", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(ReflectionTestUtils.getField(emitter, "hydrated"))
			.as("WRITE_FAILED 必须重置 hydrate").isEqualTo(false);
		assertThat(frames.lastSeq(RUN_ID)).as("XDEL 成功不得留下孤儿").isEqualTo(1L);
	}

	/** I8-R：SNAPSHOT_STALE（新边界在 XADD 前被拒）也必须 hydrated=false 且 live 不变。 */
	@Test
	void staleBoundaryResetsHydrationAndKeepsLive() {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore frames = new RedisFrameStore(redis.redis, new AiProperties(), 8);
		SseChatEmitter emitter = emitter(new RedisBackedStore(redis), frames);
		emitter.start("s-1");
		redis.counters.put(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, RUN_ID), 1000L);

		emitter.toolStart(pending("call-stale-boundary", "create_task", PendingToolCall.KIND_CONFIRM));

		assertThat(ReflectionTestUtils.getField(emitter, "hydrated"))
			.as("STALE 必须重置 hydrate").isEqualTo(false);
		assertThat(frames.lastSeq(RUN_ID)).as("STALE 不得 XADD").isEqualTo(1L);
		assertThat(emitter.uiSnapshot().coveredSeq()).as("live 不得变化").isEqualTo(1L);
	}

	/**
	 * B2：hydrate 构建期间不得把半投影暴露给 {@code uiSnapshot()}；重建必须在 emitLock 内一次性采纳。
	 */
	@Test
	void hydrationDoesNotExposePartialProjectionToUiSnapshot() throws Exception {
		UiRunProjector base = new UiRunProjector(RUN_ID);
		base.recordFrame(frame("start", Map.of("sessionId", "s-1")), 1L);
		base.recordFrame(frame("delta", Map.of("text", "快照正文")), 2L);
		base.recordFrame(frame("message_end", Map.of("kind", "text")), 3L);
		UiRunSnapshot snapshot = base.snapshot(0L, 1L, 101L);
		String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
		InMemoryRunStore store = new InMemoryRunStore() {

			@Override
			public String readUiSnapshot(String runId) {
				return json;
			}

			@Override
			public Long readUiSnapshotVersion(String runId) {
				return snapshot.snapshotVersion();
			}

		};
		InMemoryFrameStore frames = new InMemoryFrameStore(new ArrayList<>());
		CountDownLatch tailRead = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Map<String, Object> tailDelta = withSeq(frame("delta", Map.of("text", "尾部")), 4L);
		Map<String, Object> tailEnd = withSeq(frame("message_end", Map.of("kind", "text")), 5L);
		List<Map<String, Object>> gatedTail = new java.util.AbstractList<>() {

			@Override
			public Map<String, Object> get(int index) {
				if (index == 0) {
					tailRead.countDown();
					try {
						release.await(5, TimeUnit.SECONDS);
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
					}
				}
				return index == 0 ? tailDelta : tailEnd;
			}

			@Override
			public int size() {
				return 2;
			}

		};
		frames.seed(RUN_ID, tailDelta, tailEnd);
		frames.forceReadResult(new FrameStore.ReadResult(gatedTail, false, false, 0L, 0L));
		SseChatEmitter emitter = emitter(store, frames);
		Thread hydrating = new Thread(() -> emitter.toolStart(pending("call-hydrate", "create_task",
				PendingToolCall.KIND_CONFIRM)));
		hydrating.start();
		assertThat(tailRead.await(5, TimeUnit.SECONDS)).isTrue();

		UiRunSnapshot during = emitter.uiSnapshot();
		assertThat(during.parts()).as("hydrate 期间不得暴露半投影").isEmpty();
		assertThat(during.pending()).isEmpty();
		assertThat(during.coveredSeq()).isZero();

		release.countDown();
		hydrating.join(5000);

		UiRunSnapshot after = emitter.uiSnapshot();
		assertThat(after.parts()).extracting(UiRunSnapshot.Part::text)
			.containsExactly("快照正文", "尾部", null);
		assertThat(after.pending()).extracting(UiRunSnapshot.Pending::toolCallId)
			.containsExactly("call-hydrate");
		assertThat(after.coveredSeq()).isEqualTo(6L);
	}

	/**
	 * B2：B 已通过 hydrate 检查并在等 emitLock 时，A 因 ROLLBACK_FAILED 重置 hydrate 并留下孤儿；
	 * B 入锁后必须复核并重建，不得用旧 live 物化越过孤儿。
	 */
	@Test
	void queuedBoundaryAfterRollbackFailureRehydratesOrphan() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		RedisFrameStore frames = new RedisFrameStore(redis.redis, new AiProperties(), 8);
		SseChatEmitter emitter = emitter(new RedisBackedStore(redis), frames);
		emitter.start("s-1");

		CountDownLatch compensationEntered = new CountDownLatch(1);
		CountDownLatch releaseCompensation = new CountDownLatch(1);
		redis.failSnapshotSet = true;
		redis.failXdel = true;
		redis.snapshotFailureGate = () -> {
			compensationEntered.countDown();
			try {
				releaseCompensation.await(5, TimeUnit.SECONDS);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			redis.failSnapshotSet = false;
			redis.failXdel = false;
		};
		Thread first = new Thread(() -> emitter.toolStart(pending("call-orphan-2", "create_task",
				PendingToolCall.KIND_CONFIRM)));
		first.start();
		assertThat(compensationEntered.await(5, TimeUnit.SECONDS)).isTrue();

		Thread second = new Thread(() -> emitter.toolStart(pending("call-queued", "create_task",
				PendingToolCall.KIND_CONFIRM)));
		second.start();
		awaitBlockedOnEmitLock(second);
		releaseCompensation.countDown();
		first.join(5000);
		second.join(5000);

		assertThat(frames.lastSeq(RUN_ID)).isEqualTo(3L);
		UiRunSnapshot snapshot = emitter.uiSnapshot();
		assertThat(snapshot.pending()).extracting(UiRunSnapshot.Pending::toolCallId)
			.as("等锁的边界帧必须重建并吸收孤儿").contains("call-orphan-2", "call-queued");
		assertThat(snapshot.parts()).extracting(UiRunSnapshot.Part::seq)
			.as("coveredSeq 不得跳过已归档内容").contains(2L, 3L);
		assertThat(snapshot.coveredSeq()).isEqualTo(3L);
		assertThat(redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, RUN_ID)))
			.as("胜利快照必须包含孤儿").contains("call-orphan-2", "call-queued");
	}

	/**
	 * B2-R：构建期间发生 reset 时，旧临时投影不得在 adopt 时覆盖 reset；
	 * 代次不一致必须丢弃重建，后续从旧快照 + 尾部吸收孤儿且不跳 coveredSeq。
	 */
	@Test
	void resetDuringHydrationIsNotOverwrittenByStaleAdopt() throws Exception {
		FakeFrameRedis redis = new FakeFrameRedis();
		redis.seedLeaseLessSnapshot(RUN_ID);
		java.util.concurrent.atomic.AtomicBoolean gateOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
		CountDownLatch tailCaptured = new CountDownLatch(1);
		CountDownLatch releaseTail = new CountDownLatch(1);
		RedisFrameStore frames = new RedisFrameStore(redis.redis, new AiProperties(), 8) {

			@Override
			public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
				ReadResult result = super.readFromWithStatus(runId, afterSeq, limit);
				if (gateOnce.compareAndSet(true, false)) {
					tailCaptured.countDown();
					try {
						releaseTail.await(5, TimeUnit.SECONDS);
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
					}
				}
				return result;
			}

		};
		SseChatEmitter emitter = emitter(new RedisBackedStore(redis), frames);
		SseChatEmitter other = emitter(new RedisBackedStore(redis), frames);
		emitter.start("s-1");
		assertThat(frames.lastSeq(RUN_ID)).isEqualTo(1L);

		redis.failSnapshotSet = true;
		redis.failXdel = true;
		emitter.toolStart(pending("call-reset", "create_task", PendingToolCall.KIND_CONFIRM));
		assertThat(ReflectionTestUtils.getField(emitter, "hydrated")).isEqualTo(false);

		Thread hydrating = new Thread(() -> emitter.delta("等待重建"));
		hydrating.start();
		assertThat(tailCaptured.await(5, TimeUnit.SECONDS)).isTrue();

		other.toolStart(pending("call-orphan-d", "create_task", PendingToolCall.KIND_CONFIRM));
		assertThat(frames.lastSeq(RUN_ID)).isEqualTo(3L);
		ReflectionTestUtils.invokeMethod(emitter, "markHydrationReset");

		releaseTail.countDown();
		hydrating.join(5000);

		UiRunSnapshot snapshot = emitter.uiSnapshot();
		assertThat(ReflectionTestUtils.getField(emitter, "hydrated")).isEqualTo(true);
		assertThat(snapshot.pending()).extracting(UiRunSnapshot.Pending::toolCallId)
			.as("陈旧临时投影不得覆盖 reset").contains("call-reset", "call-orphan-d");
		assertThat(snapshot.parts()).extracting(UiRunSnapshot.Part::seq)
			.as("coveredSeq 不得跳过已归档内容").contains(2L, 3L, 4L);
		assertThat(snapshot.coveredSeq()).isEqualTo(4L);
	}

	private static void awaitBlockedOnEmitLock(Thread thread) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		while (System.nanoTime() < deadline) {
			if (thread.getState() == Thread.State.BLOCKED) {
				return;
			}
			Thread.sleep(5);
		}
		throw new AssertionError("queued emit did not block on emitLock");
	}

	private static final class RedisBackedStore extends InMemoryRunStore {

		private final FakeFrameRedis redis;

		RedisBackedStore(FakeFrameRedis redis) {
			this.redis = redis;
		}

		@Override
		public String readUiSnapshot(String runId) {
			return this.redis.rawValues.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_PREFIX, runId));
		}

		@Override
		public Long readUiSnapshotVersion(String runId) {
			return this.redis.counters.get(RunStore.runScopedKey(RunStore.UI_SNAPSHOT_VERSION_PREFIX, runId));
		}

	}

	private static RunStore failingHydrationStore() {
		return new InMemoryRunStore() {

			@Override
			public String readUiSnapshot(String runId) {
				throw new IllegalStateException("snapshot read failed");
			}

		};
	}

	private static SseChatEmitter emitter(RunStore store, FrameStore frames) {
		return new SseChatEmitter(RUN_ID, store, frames, Runnable::run,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(),
				new FakeWakeBus(new ArrayList<>()), null, null);
	}

	private static PendingToolCall pending(String toolCallId, String name, String kind) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setKind(kind);
		pending.setArguments("{\"a\":1}");
		return pending;
	}

	private static Map<String, Object> frame(String type, Map<String, Object> payload) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("atMs", 1_000L);
		frame.putAll(payload);
		return frame;
	}

	private static Map<String, Object> withSeq(Map<String, Object> frame, long seq) {
		frame.put("seq", seq);
		return frame;
	}

}
