package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.sse.SseWriteBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B23L1 批① · 出帧链路（M6/M7）：<b>取号 → 落档 → 唤醒发布 → 本地扇出</b>。
 *
 * <p>
 * 断言的是流水顺序与可观测结果（journal 记 next/append/publish/send），
 * 不是"某个方法被调用过"——顺序错了 SSE 的语义就错了（订阅者先看到帧、日志后落档 ⇒ 唤醒者读不到）。
 */
class SseChatEmitterFrameStoreTest {

	private static final String RUN_ID = "run-emit";

	private final List<String> journal = new CopyOnWriteArrayList<>();

	private final InMemoryFrameStore frames = rawReadableStore(new InMemoryFrameStore(this.journal));

	private final FakeWakeBus bus = new FakeWakeBus(this.journal);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	/** 投递身份作用域：写出器按身份解析后才能归档/取号。 */
	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void emitAppendsThenFansOutThenPublishes() {
		InMemoryRunStore store = new InMemoryRunStore();
		SseChatEmitter out = emitter(store);
		FrameWire wire = new FrameWire(payload -> this.journal.add("send"));
		out.attach(wire.emitter());
		this.journal.clear();

		out.delta("正文");

		assertThat(this.journal)
				.as("顺序固定：取号 → 落档 → 本地扇出 → 发布唤醒。"
						+ "资源修复批：发布挪到 emitLock 之外（锁内只累计上界），因此它排在本地扇出之后 —— "
						+ "落档仍早于发布（否则被唤醒者读不到该帧），而 PUBLISH 的网络往返不再占着出帧锁")
				.containsExactly("next:" + RUN_ID, "append:" + RUN_ID, "send", "publish:" + RUN_ID);
		assertThat(this.bus.published).as("唤醒载荷只带上界 seq，不传帧体").containsExactly(RUN_ID + "@1");
		assertThat(seqs(wire.frames())).containsExactly(1L);
		assertThat(this.frames.readFrom(RUN_ID, 0L, 0)).as("帧已落进事件日志").hasSize(1);
	}

	@Test
	void subscriberSeesContinuousSeqAcrossManyFrames() {
		SseChatEmitter out = emitter(new InMemoryRunStore());
		FrameWire wire = FrameWire.attachTo(out);

		out.start("s-1");
		out.delta("一");
		out.delta("二");
		out.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		assertThat(seqs(wire.frames())).containsExactly(1L, 2L, 3L, 4L);
		assertThat(seqs(this.frames.readFrom(RUN_ID, 0L, 0))).as("日志与实时流同号同序").containsExactly(1L, 2L, 3L, 4L);
		assertThat(this.bus.published).containsExactly(RUN_ID + "@1", RUN_ID + "@2", RUN_ID + "@3",
				RUN_ID + "@4:terminal");
	}

	/**
	 * M7：心跳<b>不进事件日志、不取业务号、不发唤醒</b>，但仍实时投递且带独立 {@code heartbeatSeq}。
	 *
	 * <p>
	 * kill：把心跳分支并回业务分支（或让 append 收心跳）⇒ "日志为空 / 无 next / 无 publish"变红。
	 */
	@Test
	void heartbeatNeverEntersTheEventLog() {
		InMemoryRunStore store = new InMemoryRunStore();
		SseChatEmitter out = emitter(store);
		FrameWire wire = FrameWire.attachTo(out);

		out.delta("正文");
		this.journal.clear();
		this.bus.published.clear();
		out.heartbeat(Map.of("phase", "suspended"));

		assertThat(this.frames.readFrom(RUN_ID, 0L, 0)).as("心跳不落事件日志").hasSize(1);
		assertThat(this.journal).as("心跳既不取号也不落档").isEmpty();
		assertThat(this.bus.published).as("心跳不触发唤醒（没有新帧可补）").isEmpty();

		List<Map<String, Object>> received = FrameWire.normalize(wire.frames());
		assertThat(received).hasSize(2);
		assertThat(received.get(1)).containsEntry("type", "heartbeat")
				.containsEntry("heartbeatSeq", 1L)
				.doesNotContainKey("seq");
	}

	@Test
	void businessSeqIsUnaffectedByInterleavedHeartbeats() {
		SseChatEmitter out = emitter(new InMemoryRunStore());
		FrameWire wire = FrameWire.attachTo(out);

		out.delta("一");
		out.heartbeat(Map.of("phase", "streaming"));
		out.delta("二");

		assertThat(seqs(FrameWire.normalize(wire.frames()))).containsExactly(1L, 2L);
		assertThat(this.frames.lastSeq(RUN_ID)).isEqualTo(2L);
	}


	@Test
	void terminalDegradedReplaySendsTypedErrorThenCompletes() {
		InMemoryRunStore store = new InMemoryRunStore();
		FrameStore frames = mock(FrameStore.class);
		when(frames.readFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.ReadResult(List.of(), true, false, 0L, 0L));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = new FrameWire();

		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), null, true);

		assertThat(result.degraded()).isTrue();
		assertThat(result.staged()).isZero();
		List<Map<String, Object>> sent = FrameWire.normalize(wire.frames());
		assertThat(sent).hasSize(1);
		assertThat(sent.get(0)).containsEntry("type", "error")
			.containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("retryable", true)
			.containsEntry("degraded", true);
		verify(wire.emitter()).complete();
	}

	@Test
	void nonTerminalDegradedReplayAlsoCompletesWithTypedError() {
		InMemoryRunStore store = new InMemoryRunStore();
		FrameStore frames = mock(FrameStore.class);
		when(frames.readFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.ReadResult(List.of(), true, false, 0L, 0L));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = new FrameWire();

		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), null, false);

		assertThat(result.degraded()).isTrue();
		assertThat(FrameWire.normalize(wire.frames())).anySatisfy(frame ->
			assertThat(frame).containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE"));
		verify(wire.emitter()).complete();
	}

	@Test
	void degradedReplayDoesNotDuplicateAnAlreadyReadDone() {
		InMemoryRunStore store = new InMemoryRunStore();
		FrameStore frames = mock(FrameStore.class);
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt()))
			.thenReturn(new FrameStore.RawReadResult(List.of(), false));
		when(frames.readFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.ReadResult(
				List.of(Map.of("type", "done", "seq", 1L)), true, false, 0L, 0L));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = new FrameWire();

		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), null, true);

		assertThat(result.terminalFrame()).isTrue();
		List<Map<String, Object>> sent = FrameWire.normalize(wire.frames());
		assertThat(sent).hasSize(1);
		assertThat(sent.get(0)).containsEntry("type", "done");
		assertThat(sent).noneMatch(frame -> "error".equals(frame.get("type")));
		verify(wire.emitter()).complete();
	}

	@Test
	void degradedReplayDoesNotDuplicateAnAlreadyReadError() {
		InMemoryRunStore store = new InMemoryRunStore();
		FrameStore frames = mock(FrameStore.class);
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt()))
			.thenReturn(new FrameStore.RawReadResult(List.of(), false));
		when(frames.readFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.ReadResult(
				List.of(Map.of("type", "error", "code", "UPSTREAM_STREAM_ERROR", "seq", 1L)), true, false, 0L, 0L));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = new FrameWire();

		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(wire.emitter(), null, true);

		assertThat(result.terminalFrame()).isTrue();
		List<Map<String, Object>> sent = FrameWire.normalize(wire.frames());
		assertThat(sent).hasSize(1);
		assertThat(sent.get(0)).containsEntry("type", "error").containsEntry("code", "UPSTREAM_STREAM_ERROR");
		verify(wire.emitter()).complete();
	}

	@Test
	void replayReadFailureDegradesAndDoesNotLeakTheSubscription() {
		InMemoryRunStore store = new InMemoryRunStore();
		FrameStore frames = mock(FrameStore.class);
		IllegalStateException boom = new IllegalStateException("read boom");
		when(frames.readFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenThrow(boom);
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = new FrameWire();

		SseChatEmitter.ReplayResult plan = out.replayAndAttachWithStatus(wire.emitter(), null, false);

		assertThat(plan.degraded()).as("读失败 ⇒ 明确降级（typed error + 收流），不冒充空回放").isTrue();
		assertThat(FrameWire.normalize(wire.frames())).anySatisfy(frame ->
				assertThat(frame).containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE"));
		assertThat(out.subscriberCount()).as("回放读异常后不得留下已挂订阅（否则订阅表/唤醒订阅泄漏）").isZero();
	}

	@Test
	void terminalConflictDeliversTheWinningArchiveOnceAndCompletesWithoutSyntheticFailure() {
		InMemoryRunStore store = new InMemoryRunStore();
		store.seedRun(RUN_ID, "s-emit");
		FrameStore frames = mock(FrameStore.class);
		byte[] winner = "{\"type\":\"done\",\"seq\":1,\"cancelled\":false}".getBytes();
		when(frames.appendAndAllocateSeq(eq(RUN_ID), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
			.thenReturn(new FrameStore.AppendResult(1L, winner, FrameStore.AppendOutcome.TERMINAL_CONFLICT));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = FrameWire.attachTo(out);

		out.error("AI_UPSTREAM_ERROR", "failed");
		out.error("AI_UPSTREAM_ERROR", "failed");

		assertThat(FrameWire.normalize(wire.frames())).as("本地未收 winner 时只补投胜出原文一次")
				.hasSize(1)
				.first()
				.satisfies(frame -> {
					assertThat(frame).containsEntry("type", "done").containsEntry("seq", 1L);
				});
		verify(wire.emitter()).complete();
	}

	@Test
	void terminalAfterDeliversTheWinningArchiveAndCompletes() {
		InMemoryRunStore store = new InMemoryRunStore();
		store.seedRun(RUN_ID, "s-emit");
		FrameStore frames = mock(FrameStore.class);
		byte[] winner = "{\"type\":\"done\",\"seq\":1,\"cancelled\":false}".getBytes();
		when(frames.appendAndAllocateSeq(eq(RUN_ID), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
			.thenReturn(new FrameStore.AppendResult(1L, winner, FrameStore.AppendOutcome.TERMINAL_AFTER));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = FrameWire.attachTo(out);

		out.delta("late");

		assertThat(FrameWire.normalize(wire.frames())).hasSize(1)
				.first().satisfies(frame -> assertThat(frame).containsEntry("type", "done"));
		verify(wire.emitter()).complete();
	}

	@Test
	void terminalWinnerAboveOneCompletesOnlyAfterContinuousCatchUp() {
		InMemoryRunStore store = new InMemoryRunStore();
		store.seedRun(RUN_ID, "s-emit");
		FrameStore frames = mock(FrameStore.class);
		byte[] winner = "{\"type\":\"done\",\"seq\":3,\"cancelled\":false}".getBytes();
		when(frames.appendAndAllocateSeq(eq(RUN_ID), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
			.thenReturn(new FrameStore.AppendResult(3L, winner, FrameStore.AppendOutcome.TERMINAL_AFTER));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.RawReadResult(List.of(
				new FrameStore.RawFrame(1L, "{\"type\":\"delta\",\"seq\":1}"),
				new FrameStore.RawFrame(2L, "{\"type\":\"delta\",\"seq\":2}"),
				new FrameStore.RawFrame(3L, new String(winner))), false));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = FrameWire.attachTo(out);

		out.delta("late");

		assertThat(seqs(FrameWire.normalize(wire.frames()))).containsExactly(1L, 2L, 3L);
		assertThat(FrameWire.normalize(wire.frames()).getLast().get("type")).isEqualTo("done");
		verify(wire.emitter()).complete();
	}

	@Test
	void terminalWinnerAboveOneDoesNotCompleteWhenCatchUpPageIsInsufficient() {
		InMemoryRunStore store = new InMemoryRunStore();
		store.seedRun(RUN_ID, "s-emit");
		FrameStore frames = mock(FrameStore.class);
		byte[] winner = "{\"type\":\"done\",\"seq\":3,\"cancelled\":false}".getBytes();
		when(frames.appendAndAllocateSeq(eq(RUN_ID), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
			.thenReturn(new FrameStore.AppendResult(3L, winner, FrameStore.AppendOutcome.TERMINAL_AFTER));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.RawReadResult(
				List.of(new FrameStore.RawFrame(1L, "{\"type\":\"delta\",\"seq\":1}")), false));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = FrameWire.attachTo(out);

		out.delta("late");

		assertThat(FrameWire.normalize(wire.frames())).noneMatch(frame -> "done".equals(frame.get("type")));
		verify(wire.emitter(), org.mockito.Mockito.never()).complete();
		assertThat(this.bus.published).contains(RUN_ID + "@3:terminal");
	}

	@Test
	void terminalWinnerAboveOneDoesNotCompleteWhenCatchUpReadFails() {
		InMemoryRunStore store = new InMemoryRunStore();
		store.seedRun(RUN_ID, "s-emit");
		FrameStore frames = mock(FrameStore.class);
		byte[] winner = "{\"type\":\"done\",\"seq\":3,\"cancelled\":false}".getBytes();
		when(frames.appendAndAllocateSeq(eq(RUN_ID), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
			.thenReturn(new FrameStore.AppendResult(3L, winner, FrameStore.AppendOutcome.TERMINAL_AFTER));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt()))
			.thenReturn(new FrameStore.RawReadResult(List.of(), false));
		when(frames.readFromWithStatus(eq(RUN_ID), eq(0L), anyInt()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = FrameWire.attachTo(out);

		out.delta("late");

		assertThat(FrameWire.normalize(wire.frames())).noneMatch(frame -> "done".equals(frame.get("type")));
		verify(wire.emitter(), org.mockito.Mockito.never()).complete();
		assertThat(this.bus.published).contains(RUN_ID + "@3:terminal");
	}

	@Test
	void initialInsufficientCatchUpCompletesExactlyOnceAfterWakePaintsTheWinner() {
		InMemoryRunStore store = new InMemoryRunStore();
		store.seedRun(RUN_ID, "s-emit");
		FrameStore frames = mock(FrameStore.class);
		byte[] winner = "{\"type\":\"done\",\"seq\":3,\"cancelled\":false}".getBytes();
		when(frames.appendAndAllocateSeq(eq(RUN_ID), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
			.thenReturn(new FrameStore.AppendResult(3L, winner, FrameStore.AppendOutcome.TERMINAL_AFTER));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.RawReadResult(
				List.of(new FrameStore.RawFrame(1L, "{\"type\":\"delta\",\"seq\":1}")), false));
		SseChatEmitter out = emitter(store, frames);
		FrameWire wire = FrameWire.attachTo(out);
		out.delta("late");
		verify(wire.emitter(), org.mockito.Mockito.never()).complete();
		when(frames.readRawFromWithStatus(eq(RUN_ID), anyLong(), anyInt())).thenReturn(new FrameStore.RawReadResult(
				List.of(
						new FrameStore.RawFrame(1L, "{\"type\":\"delta\",\"seq\":1}"),
						new FrameStore.RawFrame(2L, "{\"type\":\"delta\",\"seq\":2}"),
						new FrameStore.RawFrame(3L, new String(winner))), false));

		out.onWake(RUN_ID, 3L);

		assertThat(seqs(FrameWire.normalize(wire.frames()))).containsExactly(1L, 2L, 3L);
		assertThat(FrameWire.normalize(wire.frames()).getLast().get("type")).isEqualTo("done");
		verify(wire.emitter()).complete();
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	@Test
	void archiveTimelineDiagnosticReportsMissingMiddleSeq() {
		SseChatEmitter out = emitter(new InMemoryRunStore());
		out.delta("A");
		out.toolStart(pending("t1"));
		out.delta("B");
		out.toolStart(pending("t2"));
		removeArchivedSeq(3L);
		Logger logger = (Logger) LoggerFactory.getLogger(SseChatEmitter.class);
		Level previous = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.setLevel(Level.DEBUG);
		logger.addAppender(appender);
		try {
			out.transcriptFullText();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previous);
		}

		String diagnostic = diagnosticMessage(appender);
		assertThat(diagnostic).as("归档缺少本地中段 seq 时必须报告")
			.contains("firstMissingArchiveSeq=3")
			.contains("missingSeqs=[3]")
			.contains("extraSeqs=[]")
			.contains("kind=text")
			.contains("localTextLen=1")
			.contains("archiveTextLen=0")
			.contains("segmentOffset=1")
			.contains("localSeqRange=1..4")
			.contains("localSeqCount=4")
			.contains("archiveSeqRange=1..4")
			.contains("archiveSeqCount=3")
			.contains("firstDiff=1")
			.contains("frames=3")
			.contains("degraded=false")
			.contains("truncated=false");
	}

	@Test
	void archiveTimelineDiagnosticReportsNoMissingSeq() {
		SseChatEmitter out = emitter(new InMemoryRunStore());
		out.delta("A");
		out.toolStart(pending("t1"));
		out.delta("B");
		Logger logger = (Logger) LoggerFactory.getLogger(SseChatEmitter.class);
		Level previous = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.setLevel(Level.DEBUG);
		logger.addAppender(appender);
		try {
			out.transcriptFullText();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previous);
		}

		String diagnostic = diagnosticMessage(appender);
		assertThat(diagnostic).as("无缺失时 firstMissingArchiveSeq 必须为 -1")
			.contains("firstMissingArchiveSeq=-1")
			.contains("missingSeqs=[]")
			.contains("extraSeqs=[]")
			.contains("firstDiff=-1")
			.contains("localSeqCount=3")
			.contains("archiveSeqCount=3");
	}

	@Test
	void archiveTimelineDiagnosticFailureLogsWarnWithThrowable() {
		SseChatEmitter out = emitter(new InMemoryRunStore());
		out.toolStart(pending("t1"));
		@SuppressWarnings("unchecked")
		List<Object> timeline = (List<Object>) ReflectionTestUtils.getField(out, "transcriptTimeline");
		assertThat(timeline).isNotNull();
		timeline.add(null);
		Logger logger = (Logger) LoggerFactory.getLogger(SseChatEmitter.class);
		Level previous = logger.getLevel();
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.setLevel(Level.DEBUG);
		logger.addAppender(appender);
		try {
			out.transcriptFullText();
		} finally {
			logger.detachAppender(appender);
			logger.setLevel(previous);
		}

		ILoggingEvent warning = appender.list.stream()
			.filter(event -> event.getLevel() == Level.WARN)
			.filter(event -> event.getFormattedMessage().startsWith("transcript timeline archive comparison skipped"))
			.findFirst()
			.orElse(null);
		assertThat(warning).as("诊断自身失败必须 WARN").isNotNull();
		assertThat(warning.getThrowableProxy()).as("WARN 必须携带最后 Throwable").isNotNull();
		assertThat(warning.getFormattedMessage())
			.as("日志消息不得拼接异常消息/正文")
			.doesNotContain("NullPointerException")
			.doesNotContain("Cannot invoke");
	}

	private static PendingToolCall pending(String id) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setName("tool-" + id);
		pending.setKind(PendingToolCall.KIND_BACKEND);
		return pending;
	}

	@SuppressWarnings("unchecked")
	private void removeArchivedSeq(long seq) {
		Map<String, TreeMap<Long, Map<String, Object>>> logs =
			(Map<String, TreeMap<Long, Map<String, Object>>>) ReflectionTestUtils.getField(this.frames, "logs");
		TreeMap<Long, Map<String, Object>> run = logs.get(RUN_ID);
		assertThat(run).as("测试替身中应已有 run 帧").isNotNull();
		run.remove(seq);
	}

	private static String diagnosticMessage(ListAppender<ILoggingEvent> appender) {
		return appender.list.stream()
			.map(ILoggingEvent::getFormattedMessage)
			.filter(message -> message.startsWith("transcript timeline archive comparison"))
			.findFirst()
			.orElse("");
	}

	@Test
	void archivedTranscriptFullTextRefreshesSharedFrameStoreAfterOtherEmitterAppend() {
		InMemoryFrameStore shared = spy(new InMemoryFrameStore());
		java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
		org.mockito.Mockito.doAnswer(invocation -> {
			reads.incrementAndGet();
			return rawFramesOf(shared, invocation.getArgument(0), invocation.getArgument(1),
					invocation.getArgument(2));
		}).when(shared).readRawFrom(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt());
		shared.seed(RUN_ID, archivedFrame(1L, "A"));
		SseChatEmitter a = emitter(new InMemoryRunStore(), shared);
		SseChatEmitter b = emitter(new InMemoryRunStore(), shared);

		assertThat(a.archivedTranscriptFullText()).isEqualTo("A");
		assertThat(reads.get()).isEqualTo(1);
		assertThat(ReflectionTestUtils.getField(a, "transcriptFrameGeneration")).isEqualTo(0L);
		assertThat(ReflectionTestUtils.getField(a, "archivedTranscriptGeneration")).isEqualTo(0L);

		b.delta("B");

		assertThat(ReflectionTestUtils.getField(a, "transcriptFrameGeneration")).isEqualTo(0L);
		assertThat((Long) ReflectionTestUtils.getField(b, "transcriptFrameGeneration")).isPositive();

		assertThat(a.archivedTranscriptFullText()).isEqualTo("AB");
		assertThat(reads.get()).isEqualTo(2);
	}

	/**
	 * 归档重建必须读<b>原文</b>：全局 {@code String} 反序列化会 strip 首尾空白，
	 * 走 typed {@code readFromWithStatus} 后正文/推理的首尾空白在归档时间线里消失。
	 */
	@Test
	void transcriptArchiveReadUsesRawFramesAndPreservesWhitespace() throws Exception {
		FrameStore textStore = mock(FrameStore.class);
		when(textStore.replayMeta(RUN_ID, 0L)).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(textStore.lastSeqIfKnown(RUN_ID)).thenReturn(java.util.OptionalLong.of(3L));
		List<FrameStore.RawFrame> textRaw = List.of(
				new FrameStore.RawFrame(1L, "{\"type\":\"delta\",\"kind\":\"text\",\"seq\":\"1\",\"text\":\"  A\"}"),
				new FrameStore.RawFrame(2L, "{\"type\":\"delta\",\"kind\":\"text\",\"seq\":\"2\",\"text\":\" \\t \"}"),
				new FrameStore.RawFrame(3L, "{\"type\":\"delta\",\"kind\":\"text\",\"seq\":\"3\",\"text\":\"B  \"}"));
		when(textStore.readRawFrom(RUN_ID, 0L, SseChatEmitter.ARCHIVE_SCAN_BUDGET)).thenReturn(textRaw);
		SseChatEmitter textOut = emitter(new InMemoryRunStore(), textStore);

		assertThat(textOut.archivedTranscriptFullText()).isEqualTo("  A \t B  ");
		verify(textStore).readRawFrom(eq(RUN_ID), eq(0L), eq(SseChatEmitter.ARCHIVE_SCAN_BUDGET));
		verify(textStore, org.mockito.Mockito.never()).readFromWithStatus(
				org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyLong(),
				org.mockito.ArgumentMatchers.anyInt());

		StringBuilder typed = new StringBuilder();
		StringBuilder tree = new StringBuilder();
		for (FrameStore.RawFrame frame : textRaw) {
			Map<?, ?> parsed = this.mapper.readValue(frame.json(), Map.class);
			if (parsed.get("text") instanceof String value) {
				typed.append(value);
			}
			tree.append(this.mapper.readTree(frame.json()).get("text").textValue());
		}
		assertThat(typed.toString()).as("typed Map 反序列化会 strip 首尾空白（对照）").isEqualTo("AB");
		assertThat(tree.toString()).as("tree 读取保留原文").isEqualTo("  A \t B  ");

		FrameStore reasoningStore = mock(FrameStore.class);
		when(reasoningStore.replayMeta(RUN_ID, 0L)).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(reasoningStore.lastSeqIfKnown(RUN_ID)).thenReturn(java.util.OptionalLong.of(5L));
		when(reasoningStore.readRawFrom(RUN_ID, 0L, SseChatEmitter.ARCHIVE_SCAN_BUDGET)).thenReturn(List.of(
				new FrameStore.RawFrame(1L, "{\"type\":\"message_start\",\"kind\":\"reasoning\",\"seq\":1}"),
				new FrameStore.RawFrame(2L, "{\"type\":\"delta\",\"kind\":\"reasoning\",\"seq\":2,\"text\":\"  R\"}"),
				new FrameStore.RawFrame(3L, "{\"type\":\"delta\",\"kind\":\"reasoning\",\"seq\":3,\"text\":\"\\n\"}"),
				new FrameStore.RawFrame(4L, "{\"type\":\"delta\",\"kind\":\"reasoning\",\"seq\":4,\"text\":\"S  \"}"),
				new FrameStore.RawFrame(5L,
						"{\"type\":\"suspended\",\"seq\":5,\"toolCalls\":[{\"toolCallId\":\"tool-1\"}]}")));
		SseChatEmitter reasoningOut = emitter(new InMemoryRunStore(), reasoningStore);

		List<com.example.configmgr.ai.history.TranscriptEntry.ToolCallView> calls =
				List.of(new com.example.configmgr.ai.history.TranscriptEntry.ToolCallView("tool-1", "function", "x", "{}"));
		List<com.example.configmgr.ai.history.TranscriptEntry.SegmentView> segments =
				reasoningOut.transcriptSegments(RUN_ID + ":assistant:tool-1", calls, "", "  R\nS  ");
		assertThat(segments).as("推理段首尾空白保留后才能与期望工具段内容精确匹配").isNotNull();
		assertThat(segments).extracting(com.example.configmgr.ai.history.TranscriptEntry.SegmentView::kind)
			.containsExactly("reasoning", "tool");
		assertThat(segments.getFirst().text()).isEqualTo("  R\nS  ");

		FrameStore emptyStore = mock(FrameStore.class);
		when(emptyStore.replayMeta(RUN_ID, 0L)).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(emptyStore.lastSeqIfKnown(RUN_ID)).thenReturn(java.util.OptionalLong.of(5L));
		when(emptyStore.readRawFrom(RUN_ID, 0L, SseChatEmitter.ARCHIVE_SCAN_BUDGET)).thenReturn(List.of());
		SseChatEmitter emptyOut = emitter(new InMemoryRunStore(), emptyStore);

		assertThat(emptyOut.archivedTranscriptFullText()).as("末号 > 0 却读到空原文，必须失败关闭").isNull();
	}

	/**
	 * 预算耗尽必须在"末号未知（0）"放行之前拒绝：满预算页不足以下结论。
	 */
	@Test
	void transcriptArchiveRejectsFullScanBudgetWhenTailIsUnknown() {
		List<FrameStore.RawFrame> fullBudget = new ArrayList<>();
		for (int index = 1; index <= SseChatEmitter.ARCHIVE_SCAN_BUDGET; index++) {
			fullBudget.add(new FrameStore.RawFrame(index,
					"{\"type\":\"delta\",\"seq\":" + index + ",\"text\":\"x\"}"));
		}

		assertThat(rawArchiveText(0L, fullBudget)).as("lastSeq=0 且原文占满扫描预算，不得当作完整归档").isNull();
	}

	/**
	 * 原文的 JSON seq 必须存在、合法，并与落档记录的 seq 一致；缺失/null/不匹配都失败关闭。
	 */
	@Test
	void transcriptArchiveRejectsRawFrameSeqMissingNullOrMismatched() {
		assertThat(rawArchiveText(1L, singleRawFrame(1L, "{\"type\":\"delta\",\"text\":\"A\"}")))
			.as("missing seq").isNull();
		assertThat(rawArchiveText(1L, singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":null,\"text\":\"A\"}")))
			.as("null seq").isNull();
		assertThat(rawArchiveText(1L, singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":\"abc\",\"text\":\"A\"}")))
			.as("non-numeric seq").isNull();
		assertThat(rawArchiveText(1L, singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":2,\"text\":\"A\"}")))
			.as("seq mismatch").isNull();
	}

	/**
	 * 字段存在但形状非法必须判坏帧，不得静默丢弃；缺失（或显式 null）才按缺省处理。
	 */
	@Test
	void transcriptArchiveRejectsFieldsWithInvalidShape() {
		assertThat(rawArchiveText(1L, singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":123}")))
			.as("non-textual text").isNull();
		assertThat(rawArchiveText(1L, singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":[\"A\"]}")))
			.as("array text").isNull();
		assertThat(rawArchiveText(1L,
				singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":\"A\",\"atMs\":\"abc\"}")))
			.as("non-numeric textual atMs").isNull();
		assertThat(rawArchiveText(1L,
				singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":\"A\",\"atMs\":{\"x\":1}}")))
			.as("object atMs").isNull();
		assertThat(rawArchiveText(1L,
				singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":\"A\",\"atMs\":\"1000\"}")))
			.as("valid textual atMs stays accepted").isEqualTo("A");
		assertThat(rawArchiveText(1L, singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":null}")))
			.as("explicit null text is treated as absent, like the write side emits").isEmpty();
	}

	/**
	 * 原文列表中的空元素必须失败关闭，且尾校验与解析日志都不得解引用空元素抛 NPE。
	 */
	@Test
	void transcriptArchiveRejectsNullRawElementsWithoutEscaping() {
		List<FrameStore.RawFrame> trailingNull = new ArrayList<>();
		trailingNull.add(singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":\"A\"}").getFirst());
		trailingNull.add(null);
		assertThat(rawArchiveText(1L, trailingNull)).as("tail check must not dereference null").isNull();

		List<FrameStore.RawFrame> leadingNull = new ArrayList<>();
		leadingNull.add(null);
		leadingNull.add(singleRawFrame(1L, "{\"type\":\"delta\",\"seq\":1,\"text\":\"A\"}").getFirst());
		assertThat(rawArchiveText(1L, leadingNull)).as("parse loop must not dereference null").isNull();
	}

	private String rawArchiveText(long lastSeq, List<FrameStore.RawFrame> raw) {
		FrameStore store = mock(FrameStore.class);
		when(store.replayMeta(RUN_ID, 0L)).thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(store.lastSeqIfKnown(RUN_ID)).thenReturn(java.util.OptionalLong.of(lastSeq));
		when(store.readRawFrom(RUN_ID, 0L, SseChatEmitter.ARCHIVE_SCAN_BUDGET)).thenReturn(raw);
		return emitter(new InMemoryRunStore(), store).archivedTranscriptFullText();
	}

	private static List<FrameStore.RawFrame> singleRawFrame(long seq, String json) {
		return List.of(new FrameStore.RawFrame(seq, json));
	}

	private Map<String, Object> archivedFrame(long seq, String text) {
		Map<String, Object> frame = new java.util.LinkedHashMap<>();
		frame.put("seq", seq);
		frame.put("type", "delta");
		frame.put("atMs", seq);
		frame.put("runId", RUN_ID);
		frame.put("text", text);
		return frame;
	}

	/**
	 * 事件日志替身默认不支持原文读取；归档重建改读原文后，替身需把 {@code readFrom} 的帧
	 * 序列化成与落档同形的原文，才能覆盖真实的归档路径。
	 */
	private static InMemoryFrameStore rawReadableStore(InMemoryFrameStore store) {
		InMemoryFrameStore readable = spy(store);
		org.mockito.Mockito.doAnswer(invocation -> rawFramesOf(store, invocation.getArgument(0),
				invocation.getArgument(1), invocation.getArgument(2)))
			.when(readable).readRawFrom(org.mockito.ArgumentMatchers.anyString(),
					org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt());
		return readable;
	}

	private static List<FrameStore.RawFrame> rawFramesOf(InMemoryFrameStore store, String runId, long afterSeq,
			int limit) throws Exception {
		List<FrameStore.RawFrame> raw = new ArrayList<>();
		for (Map<String, Object> frame : store.readFrom(runId, afterSeq, limit)) {
			Object seq = frame.get("seq");
			long value = seq instanceof Number number ? number.longValue() : 0L;
			raw.add(new FrameStore.RawFrame(value,
					com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(frame)));
		}
		return raw;
	}

	private SseChatEmitter emitter(RunStore store, FrameStore frames) {
		return new SseChatEmitter(RUN_ID, store, frames, Runnable::run,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY, AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				SseWriteBudget.direct(), this.bus, null, null);
	}

	private SseChatEmitter emitter(RunStore store) {
		return new SseChatEmitter(RUN_ID, store, this.frames, Runnable::run,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY, AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				SseWriteBudget.direct(), this.bus, null, null);
	}

	private static List<Long> seqs(List<Map<String, Object>> frames) {
		List<Long> out = new ArrayList<>();
		for (Map<String, Object> frame : frames) {
			Object seq = frame.get("seq");
			if (seq instanceof Number number) {
				out.add(number.longValue());
			}
		}
		return out;
	}

}
