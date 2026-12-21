package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.sse.SseWriteBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 2：replay 期间实时帧的独立有界缓冲（replayLivePending）、有序补发、去重先于容量、终帧/降级/关闭/abort 语义。
 */
class SseChatEmitterReplayLiveBufferTest {

	private static final String RUN_ID = "run-replay-live";

	private static final String SESSION_ID = "s-replay-live";

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(IDENTITY.tenantId(), IDENTITY.userId());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(IDENTITY.tenantId());
		snapshot.setUserId(IDENTITY.userId());
		snapshot.setModelId("test-model");
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void tailRaceLiveFrameArrivingBeforeTailConfirmedIsBufferedThenFlushedOnceInOrder() throws Exception {
		ControlledFrameStore frames = new ControlledFrameStore();
		frames.seed(RUN_ID, 1L, "归档1");
		frames.seed(RUN_ID, 2L, "归档2");
		frames.seed(RUN_ID, 3L, "归档3");
		SseChatEmitter[] ref = new SseChatEmitter[1];
		AtomicInteger bufferedDuringHook = new AtomicInteger(-1);
		ref[0] = emitter(frames, Runnable::run, 256, null);
		frames.afterLastSeqProbe = () -> {
			ref[0].heartbeat(Map.of("note", "replay-heartbeat"));
			ref[0].delta("实时4");
			bufferedDuringHook.set(ref[0].replayLiveBufferedCount());
		};
		TestEmitter subscriber = new TestEmitter();

		ref[0].replayAndAttachWithStatus(subscriber.emitter(), null, false);

		assertThat(bufferedDuringHook.get()).as("锁外读尾期间到达的实时业务帧应先进入 replayLivePending（心跳不缓冲）")
				.isEqualTo(1);
		assertThat(businessSeqs(subscriber)).as("合并补发后业务帧升序且每帧恰好一次")
				.containsExactly(1L, 2L, 3L, 4L);
		assertThat(types(subscriber)).as("心跳保留").contains("heartbeat");
		assertThat(ref[0].replayLiveBufferedCount()).as("补发完成后缓冲清空").isZero();
		assertThat(ref[0].subscriberCount()).isEqualTo(1);
	}

	@Test
	void uniqueFrameArrivingDuringFlushIsDeliveredAfterFlushedFramesWithoutLossOrReordering() throws Exception {
		ControlledFrameStore frames = new ControlledFrameStore();
		frames.seed(RUN_ID, 1L, "归档1");
		frames.seed(RUN_ID, 2L, "归档2");
		frames.seed(RUN_ID, 3L, "归档3");
		SseChatEmitter[] ref = new SseChatEmitter[1];
		ref[0] = emitter(frames, Runnable::run, 256, null);
		AtomicInteger bufferedDuringHook = new AtomicInteger(-1);
		Thread second = new Thread(() -> ref[0].delta("并发5"), "replay-concurrent-live");
		frames.afterLastSeqProbe = () -> {
			ref[0].delta("实时4");
			bufferedDuringHook.set(ref[0].replayLiveBufferedCount());
			second.start();
		};
		TestEmitter subscriber = new TestEmitter();

		ref[0].replayAndAttachWithStatus(subscriber.emitter(), null, false);
		second.join(TimeUnit.SECONDS.toMillis(3));

		assertThat(second.isAlive()).as("并发实时帧线程应在 flush 后完成").isFalse();
		assertThat(bufferedDuringHook.get()).isEqualTo(1);
		assertThat(businessSeqs(subscriber)).as("flush 期间到达的第二个唯一帧不得丢失、重复或乱序")
				.containsExactly(1L, 2L, 3L, 4L, 5L);
		assertThat(ref[0].replayLiveBufferedCount()).isZero();
	}

	@Test
	void threePathDuplicateSeqIsDeduplicatedBeforeCapacityAndExactCapacityEvictsNextUniqueFrame() throws Exception {
		ControlledFrameStore frames = new ControlledFrameStore();
		frames.seed(RUN_ID, 1L, "归档1");
		frames.seed(RUN_ID, 2L, "归档2");
		frames.seed(RUN_ID, 3L, "归档3");
		frames.blockRawReadFrom = 3L;
		frames.rawReadEntered = new CountDownLatch(1);
		frames.rawReadRelease = new CountDownLatch(1);
		frames.captureSnapshotBeforeBlock = true;
		ExecutorService pool = Executors.newFixedThreadPool(2, runnable -> {
			Thread thread = new Thread(runnable, "replay-live-buffer-test");
			thread.setDaemon(true);
			return thread;
		});
		ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
			Thread thread = new Thread(runnable, "replay-live-scheduler");
			thread.setDaemon(true);
			return thread;
		});
		try {
			SseChatEmitter out = emitter(frames, pool, 4, scheduler);
			TestEmitter replaying = new TestEmitter();
			out.replayAndAttachWithStatus(replaying.emitter(), null, false);
			assertThat(frames.rawReadEntered.await(3, TimeUnit.SECONDS)).as("续读已进入锁外阻塞点").isTrue();
			await(() -> businessSeqs(replaying).size() == 3, "首屏 1..3 已写出");

			out.delta("实时4");
			assertThat(out.replayLiveBufferedCount()).as("fanOut 路径缓冲唯一实时帧").isEqualTo(1);

			TestEmitter reconciled = new TestEmitter();
			out.attach(reconciled.emitter());
			invokeReconcileArchive(out);
			await(() -> containsSeq(reconciled, 4L), "reconcile 页应把 1..4 投给活订阅者");
			assertThat(out.subscriberCount()).as("reconcile 重复 seq 不得触发容量摘除（去重先于容量）").isEqualTo(2);
			assertThat(out.replayLiveBufferedCount()).as("三路重复 seq 只缓冲一条").isEqualTo(1);

			TestEmitter woken = new TestEmitter();
			out.attach(woken.emitter());
			out.onWake(RUN_ID, 4L);
			await(() -> containsSeq(woken, 4L), "wake 页应把 1..4 投给活订阅者");
			assertThat(out.subscriberCount()).as("processWakePage 重复 seq 不得触发容量摘除").isEqualTo(3);
			assertThat(out.replayLiveBufferedCount()).as("wake 重复 seq 不重复计数").isEqualTo(1);

			out.delta("唯一5");
			out.delta("唯一6");
			out.delta("唯一7");
			assertThat(out.subscriberCount()).as("恰好容量内接受唯一帧").isEqualTo(3);
			assertThat(out.replayLiveBufferedCount()).as("缓冲达到容量 4").isEqualTo(4);

			out.delta("唯一8");
			await(() -> replaying.completes() == 1, "下一个唯一帧溢出应显式摘除并 complete");
			assertThat(out.subscriberCount()).as("仅 replay 订阅者被摘除").isEqualTo(2);
			assertThat(out.replayLiveBufferedCount()).as("摘除后缓冲清空").isZero();
			assertThat(businessSeqs(replaying)).as("被摘除订阅者不得收到 4..8").containsExactly(1L, 2L, 3L);
		}
		finally {
			frames.rawReadRelease.countDown();
			pool.shutdownNow();
			scheduler.shutdownNow();
		}
	}

	@Test
	void terminalFrameInBufferIsFlushedOnceAndCompletesSubscriber() throws Exception {
		ControlledFrameStore frames = new ControlledFrameStore();
		frames.seed(RUN_ID, 1L, "归档1");
		frames.seed(RUN_ID, 2L, "归档2");
		frames.seed(RUN_ID, 3L, "归档3");
		frames.blockRawReadFrom = 3L;
		frames.rawReadEntered = new CountDownLatch(1);
		frames.rawReadRelease = new CountDownLatch(1);
		frames.captureSnapshotBeforeBlock = true;
		ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "replay-terminal-test");
			thread.setDaemon(true);
			return thread;
		});
		try {
			SseChatEmitter out = emitter(frames, executor, 256, null);
			TestEmitter subscriber = new TestEmitter();
			out.replayAndAttachWithStatus(subscriber.emitter(), null, false);
			assertThat(frames.rawReadEntered.await(3, TimeUnit.SECONDS)).isTrue();

			out.done(Map.of(), "test-model", Map.of("cancelled", false));
			assertThat(out.replayLiveBufferedCount()).as("终帧进入 replay 缓冲").isEqualTo(1);

			frames.forcedLastSeqProbe = OptionalLong.of(3L);
			frames.rawReadRelease.countDown();
			await(() -> subscriber.completes() == 1, "终帧补发排空后订阅者应 complete");
			assertThat(businessSeqs(subscriber)).as("回放帧 + 缓冲终帧按序且终帧恰好一次")
					.containsExactly(1L, 2L, 3L, 4L);
			assertThat(types(subscriber)).containsExactly("delta", "delta", "delta", "done");
			assertThat(out.replayLiveBufferedCount()).isZero();
			assertThat(out.subscriberCount()).isZero();
		}
		finally {
			frames.rawReadRelease.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void degradedReplayFlushesBufferedLiveFramesBeforeTypedError() throws Exception {
		ControlledFrameStore frames = new ControlledFrameStore();
		frames.seed(RUN_ID, 1L, "归档1");
		frames.seed(RUN_ID, 2L, "归档2");
		frames.seed(RUN_ID, 3L, "归档3");
		frames.blockRawReadFrom = 3L;
		frames.rawReadEntered = new CountDownLatch(1);
		frames.rawReadRelease = new CountDownLatch(1);
		frames.failRawRead = true;
		ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "replay-degraded-test");
			thread.setDaemon(true);
			return thread;
		});
		try {
			SseChatEmitter out = emitter(frames, executor, 256, null);
			TestEmitter subscriber = new TestEmitter();
			out.replayAndAttachWithStatus(subscriber.emitter(), null, false);
			assertThat(frames.rawReadEntered.await(3, TimeUnit.SECONDS)).isTrue();

			out.delta("实时4");
			assertThat(out.replayLiveBufferedCount()).isEqualTo(1);

			frames.rawReadRelease.countDown();
			await(() -> subscriber.completes() == 1, "降级完成后订阅者应 complete");
			assertThat(businessSeqs(subscriber)).as("已缓冲实时帧先于降级终帧交付且只一次")
					.containsExactly(1L, 2L, 3L, 4L);
			List<Map<String, Object>> delivered = subscriber.frames();
			assertThat(types(subscriber)).containsExactly("delta", "delta", "delta", "delta", "error");
			Map<String, Object> error = delivered.get(delivered.size() - 1);
			assertThat(error).containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
					.containsEntry("degraded", true)
					.containsEntry("retryable", true);
			assertThat(out.replayLiveBufferedCount()).isZero();
			assertThat(out.subscriberCount()).isZero();
		}
		finally {
			frames.rawReadRelease.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void closingDuringReplayClearsBufferedLiveFramesAndWritesNothingAfterClose() throws Exception {
		ControlledFrameStore frames = new ControlledFrameStore();
		frames.seed(RUN_ID, 1L, "归档1");
		frames.seed(RUN_ID, 2L, "归档2");
		frames.seed(RUN_ID, 3L, "归档3");
		frames.blockRawReadFrom = 3L;
		frames.rawReadEntered = new CountDownLatch(1);
		frames.rawReadRelease = new CountDownLatch(1);
		frames.captureSnapshotBeforeBlock = true;
		ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "replay-close-test");
			thread.setDaemon(true);
			return thread;
		});
		try {
			SseChatEmitter out = emitter(frames, executor, 256, null);
			TestEmitter subscriber = new TestEmitter();
			out.replayAndAttachWithStatus(subscriber.emitter(), null, false);
			assertThat(frames.rawReadEntered.await(3, TimeUnit.SECONDS)).isTrue();

			out.delta("实时4");
			assertThat(out.replayLiveBufferedCount()).isEqualTo(1);

			subscriber.fireCompletion();
			assertThat(out.subscriberCount()).isZero();
			assertThat(out.replayLiveBufferedCount()).as("关闭即清空缓冲").isZero();

			frames.rawReadRelease.countDown();
			executor.submit(() -> {
			}).get(2, TimeUnit.SECONDS);
			assertThat(businessSeqs(subscriber)).as("关闭后不再写出任何帧").containsExactly(1L, 2L, 3L);
			assertThat(out.replayLiveBufferedCount()).isZero();
		}
		finally {
			frames.rawReadRelease.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void abortDuringReplayClearsBufferedLiveFramesAndDeliversTerminalOutcome() throws Exception {
		ControlledFrameStore frames = new ControlledFrameStore();
		frames.seed(RUN_ID, 1L, "归档1");
		frames.seed(RUN_ID, 2L, "归档2");
		frames.seed(RUN_ID, 3L, "归档3");
		frames.blockRawReadFrom = 3L;
		frames.rawReadEntered = new CountDownLatch(1);
		frames.rawReadRelease = new CountDownLatch(1);
		ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "replay-abort-test");
			thread.setDaemon(true);
			return thread;
		});
		try {
			SseChatEmitter out = emitter(frames, executor, 256, null);
			TestEmitter subscriber = new TestEmitter();
			out.replayAndAttachWithStatus(subscriber.emitter(), null, false);
			assertThat(frames.rawReadEntered.await(3, TimeUnit.SECONDS)).isTrue();

			out.delta("实时4");
			assertThat(out.replayLiveBufferedCount()).isEqualTo(1);

			int targets = out.unresolvedEnding("AI_TEST_ABORT", "ending", Map.of());
			assertThat(targets).isEqualTo(1);
			assertThat(out.replayLiveBufferedCount()).as("abort 清空缓冲").isZero();

			frames.rawReadRelease.countDown();
			await(() -> subscriber.completes() == 1, "结局帧排空后订阅者应 complete");
			assertThat(businessSeqs(subscriber)).as("被 abort 的缓冲实时帧不得交付").containsExactly(1L, 2L, 3L);
			assertThat(types(subscriber)).containsExactly("delta", "delta", "delta", "error");
			assertThat(containsText(subscriber, "实时4")).isFalse();
			assertThat(out.replayLiveBufferedCount()).isZero();
		}
		finally {
			frames.rawReadRelease.countDown();
			executor.shutdownNow();
		}
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private SseChatEmitter emitter(ControlledFrameStore frames, java.util.concurrent.Executor deliveryExecutor,
			int queueCapacity, java.util.concurrent.ScheduledExecutorService scheduler) {
		SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, frames, deliveryExecutor, queueCapacity,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), null, null, null);
		if (scheduler != null) {
			out.enableAttachKeepalive(scheduler, 600_000L);
		}
		return out;
	}

	private static void invokeReconcileArchive(SseChatEmitter out) throws Exception {
		Method method = SseChatEmitter.class.getDeclaredMethod("reconcileArchive");
		method.setAccessible(true);
		try {
			method.invoke(out);
		}
		catch (InvocationTargetException ex) {
			Throwable cause = ex.getCause();
			if (cause instanceof Exception exception) {
				throw exception;
			}
			if (cause instanceof Error error) {
				throw error;
			}
			throw ex;
		}
	}

	private static List<Map<String, Object>> normalize(TestEmitter emitter) {
		List<Map<String, Object>> frames = new ArrayList<>();
		for (String payload : emitter.payloads) {
			try {
				@SuppressWarnings("unchecked")
				Map<String, Object> frame = MAPPER.readValue(payload, Map.class);
				frames.add(frame);
			}
			catch (Exception ex) {
				throw new IllegalStateException("payload not json: " + payload, ex);
			}
		}
		return frames;
	}

	private static List<Long> businessSeqs(TestEmitter emitter) {
		List<Long> seqs = new ArrayList<>();
		for (Map<String, Object> frame : normalize(emitter)) {
			Object raw = frame.get("seq");
			if (raw == null) {
				continue;
			}
			long value = raw instanceof Number number ? number.longValue() : Long.parseLong(String.valueOf(raw));
			seqs.add(value);
		}
		return seqs;
	}

	private static boolean containsSeq(TestEmitter emitter, long seq) {
		return businessSeqs(emitter).contains(seq);
	}

	private static List<String> types(TestEmitter emitter) {
		List<String> out = new ArrayList<>();
		for (Map<String, Object> frame : normalize(emitter)) {
			out.add(String.valueOf(frame.get("type")));
		}
		return out;
	}

	private static boolean containsText(TestEmitter emitter, String text) {
		for (Map<String, Object> frame : normalize(emitter)) {
			if (text.equals(frame.get("text"))) {
				return true;
			}
		}
		return false;
	}

	private static void await(BooleanSupplier condition, String description) throws Exception {
		long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(3);
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			Thread.sleep(5L);
		}
		throw new AssertionError("等待超时：" + description);
	}

	private static final class TestEmitter extends SseEmitter {

		private final List<String> payloads = new CopyOnWriteArrayList<>();

		private final List<Runnable> completions = new CopyOnWriteArrayList<>();

		private final AtomicInteger completes = new AtomicInteger();

		private volatile boolean completed;

		@Override
		public void onCompletion(Runnable callback) {
			this.completions.add(callback);
		}

		@Override
		public void onTimeout(Runnable callback) {
		}

		@Override
		public void onError(java.util.function.Consumer<Throwable> callback) {
		}

		void fireCompletion() {
			this.completions.forEach(Runnable::run);
		}

		@Override
		public void send(Object object) throws IOException {
			if (this.completed) {
				throw new IllegalStateException("ResponseBodyEmitter has already completed");
			}
			this.payloads.add(String.valueOf(object));
		}

		@Override
		public void complete() {
			this.completed = true;
			this.completes.incrementAndGet();
		}

		SseEmitter emitter() {
			return this;
		}

		int completes() {
			return this.completes.get();
		}

		List<Map<String, Object>> frames() {
			return normalize(this);
		}

	}

	/**
	 * 可控制归档读口的测试替身：支持锁外读阻塞/失败、尾探测钩子与过期尾号快照，序号与委托存储一致。
	 */
	private static final class ControlledFrameStore implements FrameStore {

		private final InMemoryFrameStore delegate = new InMemoryFrameStore();

		private final AtomicLong seqs = new AtomicLong(0L);

		volatile Runnable afterLastSeqProbe;

		volatile long blockRawReadFrom = -1L;

		volatile CountDownLatch rawReadEntered;

		volatile CountDownLatch rawReadRelease;

		volatile boolean captureSnapshotBeforeBlock;

		volatile boolean failRawRead;

		volatile OptionalLong forcedLastSeqProbe;

		void seed(String runId, long seq, String text) {
			Map<String, Object> frame = new LinkedHashMap<>();
			frame.put("type", "delta");
			frame.put("seq", seq);
			frame.put("text", text);
			frame.put("atMs", 1_792_913_800_000L + seq);
			this.delegate.append(runId, frame);
			this.seqs.accumulateAndGet(seq, Math::max);
		}

		@Override
		public long nextSeq(String runId) {
			return this.seqs.incrementAndGet();
		}

		@Override
		public void append(String runId, Map<String, Object> frame) {
			Object seq = frame.get("seq");
			if (seq instanceof Number number) {
				this.seqs.accumulateAndGet(number.longValue(), Math::max);
			}
			this.delegate.append(runId, frame);
		}

		@Override
		public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
				long expectedEpoch) {
			long seq = this.seqs.incrementAndGet();
			frame.put("seq", seq);
			byte[] payload = payloadFactory == null ? null : payloadFactory.payload(frame);
			if (payloadFactory != null && payload == null) {
				return AppendResult.skipped();
			}
			this.delegate.append(runId, frame);
			return new AppendResult(seq, payload);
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
		public OptionalLong lastSeqIfKnown(String runId) {
			OptionalLong forced = this.forcedLastSeqProbe;
			if (forced != null) {
				this.forcedLastSeqProbe = null;
				return forced;
			}
			OptionalLong value = this.delegate.lastSeqIfKnown(runId);
			Runnable hook = this.afterLastSeqProbe;
			if (hook != null) {
				this.afterLastSeqProbe = null;
				hook.run();
			}
			return value;
		}

		@Override
		public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			if (this.blockRawReadFrom >= 0L && afterSeq == this.blockRawReadFrom) {
				List<RawFrame> snapshot = this.captureSnapshotBeforeBlock
						? this.delegate.readRawFrom(runId, afterSeq, limit)
						: List.of();
				CountDownLatch entered = this.rawReadEntered;
				if (entered != null) {
					entered.countDown();
				}
				CountDownLatch release = this.rawReadRelease;
				if (release != null) {
					try {
						release.await(5, TimeUnit.SECONDS);
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
					}
				}
				if (this.failRawRead) {
					throw new IllegalStateException("injected continuation read failure");
				}
				return snapshot;
			}
			return this.delegate.readRawFrom(runId, afterSeq, limit);
		}

		@Override
		public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			return new RawReadResult(readRawFrom(runId, afterSeq, limit), false);
		}

		@Override
		public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return this.delegate.readRawAfterEntry(runId, afterEntryId, limit);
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

}
