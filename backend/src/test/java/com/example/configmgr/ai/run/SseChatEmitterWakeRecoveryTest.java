package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.sse.SseWriteBudget;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Task 2：唤醒首订失败的有界退避（5/10/20/40/60s）、静默丢失的强制重订闸门与真实 wake 的 30s 对账恢复。
 *
 * <p>用真实节拍线程（节拍压到 15ms）配合反射置时间戳，避免测试等待分钟级真实退避窗口。
 */
class SseChatEmitterWakeRecoveryTest {

	private static final String RUN_ID = "run-wake-recovery";

	private static final String SESSION_ID = "s-wake-recovery";

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	private static final long BEAT_MS = 15L;

	private static final ObjectMapper MAPPER = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final InMemoryFrameStore frames = new InMemoryFrameStore();

	private final FakeWakeBus bus = new FakeWakeBus();

	private final FrameWakeListener listener = spy(new FrameWakeListener(this.bus));

	private final CountDownLatch initialReconcileDone = new CountDownLatch(1);

	private ScheduledThreadPoolExecutor scheduler;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(IDENTITY.tenantId(), IDENTITY.userId());
		this.scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
			Thread thread = new Thread(runnable, "wake-recovery-test");
			thread.setDaemon(true);
			return thread;
		});
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(IDENTITY.tenantId());
		snapshot.setUserId(IDENTITY.userId());
		snapshot.setModelId("test-model");
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() throws Exception {
		if (this.identity != null) {
			this.identity.close();
		}
		this.scheduler.shutdownNow();
	}

	@Test
	void failedFirstSubscribeRetriesAtFiveTenTwentyFortySixtySecondsWithoutNewAttachAndNeverForces() throws Exception {
		this.bus.subscribeSucceeds = false;
		SseChatEmitter out = emitter();
		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());

		assertThat(this.bus.subscribes).as("attach 触发首次订阅").isEqualTo(1);
		assertThat(this.bus.subscribed(RUN_ID)).isFalse();
		assertThat(readInt(out, "wakeSubscribeFailures")).isEqualTo(1);
		long firstDelay = readLong(out, "nextWakeSubscribeRetryAtMs") - System.currentTimeMillis();
		assertThat(firstDelay).as("首订失败后第一次重试在 5s 后").isBetween(4_000L, 5_000L);

		Thread.sleep(BEAT_MS * 4);
		assertThat(this.bus.subscribes).as("未到退避窗口不得重试").isEqualTo(1);

		int expectedAttempts = 1;
		int expectedFailures = 1;
		for (long delay : new long[] { 10_000L, 20_000L, 40_000L, 60_000L, 60_000L }) {
			writeLong(out, "nextWakeSubscribeRetryAtMs", System.currentTimeMillis() - 1L);
			int target = ++expectedAttempts;
			int targetFailures = ++expectedFailures;
			await(() -> this.bus.subscribes >= target, "退避到期后应发起第 " + target + " 次订阅尝试");
			await(() -> readIntUnchecked(out, "wakeSubscribeFailures") >= targetFailures, "失败计数应递增");
			long nextDelay = readLong(out, "nextWakeSubscribeRetryAtMs") - System.currentTimeMillis();
			assertThat(nextDelay).as("退避间隔应按 5/10/20/40/60s 封顶").isBetween(delay - 2_000L, delay);
			Thread.sleep(BEAT_MS * 2);
			assertThat(this.bus.subscribes).as("窗口内不得重复重试").isEqualTo(target);
		}

		this.bus.subscribeSucceeds = true;
		writeLong(out, "nextWakeSubscribeRetryAtMs", System.currentTimeMillis() - 1L);
		await(() -> this.bus.subscribed(RUN_ID), "订阅恢复后桶应重新建立");
		await(() -> readIntUnchecked(out, "wakeSubscribeFailures") == 0, "成功后退避计数清零");
		assertThat(out.subscriberCount()).as("没有新的 attach").isEqualTo(1);
		verify(this.listener, never()).isResubscribed(any(), any());
		assertThat(readLong(out, "nextWakeSubscribeRetryAtMs")).isZero();
	}

	@Test
	void neverReceivedWakeDoesNotForceAndReconcilesAtFiveSeconds() throws Exception {
		SseChatEmitter out = emitter();
		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());
		await(() -> this.bus.subscribed(RUN_ID), "首订应成功");
		awaitInitialReconcileCompleted();

		this.frames.append(RUN_ID, frame(1L, "delta", "已归档"));
		await(() -> readLongUnchecked(out, "nextArchiveReconcileAtMs") - System.currentTimeMillis() <= 5_100L,
				"从未收到 wake 且有未读帧 ⇒ 切换 5s 对账");
		long dueIn = readLong(out, "nextArchiveReconcileAtMs") - System.currentTimeMillis();
		assertThat(dueIn).as("5s 快速对账窗口").isBetween(2_500L, 5_100L);

		Thread.sleep(BEAT_MS * 3);
		assertThat(wire.frames()).as("未到对账时刻不投递").noneMatch(frame -> Long.valueOf(1L).equals(frame.get("seq")));
		verify(this.listener, never()).isResubscribed(any(), any());

		writeLong(out, "nextArchiveReconcileAtMs", System.currentTimeMillis() - 1L);
		await(() -> containsSeq(wire, 1L), "对账到期应补投未读帧");
		verify(this.listener, never()).isResubscribed(any(), any());
	}

	@Test
	void suspendedRunNeverForcesAndRealWakeRestoresThirtySecondReconcile() throws Exception {
		RunSnapshot snapshot = this.store.get(RUN_ID, IDENTITY.tenantId(), IDENTITY.userId());
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(snapshot);

		SseChatEmitter out = emitter();
		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());
		await(() -> this.bus.subscribed(RUN_ID), "首订应成功");
		awaitInitialReconcileCompleted();

		out.onWake(RUN_ID, 0L);
		assertThat(readLong(out, "lastWakeReceivedAtMs")).as("真实 wake 应记录接收时间").isPositive();

		this.frames.append(RUN_ID, frame(1L, "delta", "挂起时未读"));
		writeLong(out, "lastWakeReceivedAtMs", System.currentTimeMillis() - 10_500L);
		await(() -> readLongUnchecked(out, "nextArchiveReconcileAtMs") - System.currentTimeMillis() <= 5_100L,
				"SUSPENDED 有未读帧时保持 5s 对账");
		Thread.sleep(BEAT_MS * 4);
		verify(this.listener, never()).isResubscribed(any(), any());
		assertThat(this.store.get(RUN_ID, IDENTITY.tenantId(), IDENTITY.userId()).getStatus())
				.as("SUSPENDED 不得被伪造为终态").isEqualTo(RunSnapshot.SUSPENDED);

		writeLong(out, "nextArchiveReconcileAtMs", System.currentTimeMillis() - 1L);
		await(() -> containsSeq(wire, 1L), "对账补投未读帧");
		verify(this.listener, never()).isResubscribed(any(), any());

		this.frames.append(RUN_ID, frame(2L, "delta", "唤醒后"));
		out.onWake(RUN_ID, 1L);
		long restored = readLong(out, "nextArchiveReconcileAtMs") - System.currentTimeMillis();
		assertThat(restored).as("真实 wake 恢复 30s 对账").isBetween(27_000L, 30_000L);
		Thread.sleep(BEAT_MS * 3);
		assertThat(containsSeq(wire, 2L)).as("恢复 30s 前不提前对账投递").isFalse();
		verify(this.listener, never()).isResubscribed(any(), any());
	}

	@Test
	void failedForceResubscribeKeepsWakeRegisteredAndRetriesAfterSixtySeconds() throws Exception {
		SseChatEmitter out = emitter();
		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());
		await(() -> this.bus.subscribed(RUN_ID), "首订应成功");
		awaitInitialReconcileCompleted();

		out.onWake(RUN_ID, 0L);
		this.frames.append(RUN_ID, frame(1L, "delta", "静默未读"));
		this.bus.subscribeSucceeds = false;
		writeLong(out, "lastWakeReceivedAtMs", System.currentTimeMillis() - 10_500L);

		verify(this.listener, timeout(2_000).times(1)).isResubscribed(eq(RUN_ID), any());
		await(() -> !this.bus.subscribed(RUN_ID), "重订失败：替换句柄未安装");
		assertThat(this.bus.subscribed(RUN_ID)).as("重订失败：替换句柄未安装").isFalse();
		assertThat(this.listener.subscribedRuns()).isZero();

		writeLong(out, "lastForceResubscribeAtMs", System.currentTimeMillis() - 60_001L);
		this.bus.subscribeSucceeds = true;
		verify(this.listener, timeout(2_000).times(2)).isResubscribed(eq(RUN_ID), any());
		await(() -> this.bus.subscribed(RUN_ID), "60s 后重试应安装唯一替换句柄");
		assertThat(this.listener.subscribedRuns()).isEqualTo(1);
		assertThat(this.bus.subscribes).as("重订失败仍走 resubscribe，不重新首订").isEqualTo(3);
		verify(this.listener, times(1)).isRegistered(eq(RUN_ID), any());
	}

	@Test
	void backgroundLivenessCheckCapturesIdentityBeforeSubmitAndRunsEntireCheckInScope() throws Exception {
		IdentityRequiringFrameStore identityFrames = new IdentityRequiringFrameStore();
		ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "identity-less-delivery-test");
			thread.setDaemon(true);
			return thread;
		});
		Executor backgroundWithoutIdentity = task -> worker.execute(() -> {
			try (RunContextScope.Scope ignored = RunContextScope.denied()) {
				task.run();
			}
		});
		try {
			SseChatEmitter out = emitter(backgroundWithoutIdentity, identityFrames);
			FrameWire wire = new FrameWire();
			out.attach(wire.emitter());
			await(() -> this.bus.subscribed(RUN_ID), "首订应成功");
			awaitInitialReconcileCompleted();

			out.onWake(RUN_ID, 0L);
			identityFrames.append(RUN_ID, frame(1L, "delta", "后台线程静默未读"));
			writeLong(out, "lastWakeReceivedAtMs", System.currentTimeMillis() - 10_500L);

			verify(this.listener, timeout(2_000).times(1)).isResubscribed(eq(RUN_ID), any());
			await(() -> this.bus.subscribed(RUN_ID) && this.listener.subscribedRuns() == 1,
					"后台线程作用域内完成强制重订");
		}
		finally {
			worker.shutdownNow();
		}
	}

	@Test
	void silencedEstablishedSubscriptionForcesOncePerSixtySecondsAndRealWakeRestoresThirtySeconds() throws Exception {
		SseChatEmitter out = emitter();
		FrameWire wire = new FrameWire();
		out.attach(wire.emitter());
		await(() -> this.bus.subscribed(RUN_ID), "首订应成功");
		awaitInitialReconcileCompleted();

		out.onWake(RUN_ID, 0L);
		this.frames.append(RUN_ID, frame(1L, "delta", "静默未读"));
		writeLong(out, "lastWakeReceivedAtMs", System.currentTimeMillis() - 10_500L);

		verify(this.listener, timeout(2_000).times(1)).isResubscribed(eq(RUN_ID), any());
		await(() -> this.bus.subscribes == 2, "强制重订应建立唯一替换句柄");
		assertThat(this.bus.unsubscribes).as("旧句柄先退订").isEqualTo(1);
		assertThat(this.bus.subscribed(RUN_ID)).isTrue();
		assertThat(this.listener.subscribedRuns()).isEqualTo(1);

		writeLong(out, "lastForceResubscribeAtMs", System.currentTimeMillis() - 58_000L);
		Thread.sleep(BEAT_MS * 4);
		verify(this.listener, times(1)).isResubscribed(eq(RUN_ID), any());

		writeLong(out, "lastForceResubscribeAtMs", System.currentTimeMillis() - 60_001L);
		verify(this.listener, timeout(2_000).times(2)).isResubscribed(eq(RUN_ID), any());
		await(() -> this.bus.subscribed(RUN_ID) && this.listener.subscribedRuns() == 1, "第二次重订句柄已安装");

		this.bus.inject(RUN_ID, 1L);
		assertThat(readLong(out, "lastWakeReceivedAtMs")).as("真实 wake 回调已到达").isGreaterThan(System.currentTimeMillis() - 1_000L);
		long restored = readLong(out, "nextArchiveReconcileAtMs") - System.currentTimeMillis();
		assertThat(restored).as("真实 wake 恢复 30s 对账").isBetween(27_000L, 30_000L);
		this.frames.append(RUN_ID, frame(2L, "delta", "真实唤醒后"));
		Thread.sleep(BEAT_MS * 3);
		assertThat(containsSeq(wire, 2L)).as("恢复 30s 前不提前对账投递").isFalse();
		verify(this.listener, times(2)).isResubscribed(eq(RUN_ID), any());
		writeLong(out, "nextArchiveReconcileAtMs", System.currentTimeMillis() - 1L);
		await(() -> containsSeq(wire, 2L), "30s 对账到期后补投");
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private SseChatEmitter emitter() {
		return emitter(Runnable::run, this.frames);
	}

	private SseChatEmitter emitter(Executor rawDeliveryExecutor, FrameStore frameStore) {
		SseChatEmitter[] ref = new SseChatEmitter[1];
		Executor trackingDeliveryExecutor = task -> {
			boolean reconcileTask = ref[0] != null
					&& readLongUnchecked(ref[0], "nextArchiveReconcileAtMs") > 0L;
			rawDeliveryExecutor.execute(() -> {
				try {
					task.run();
				}
				finally {
					if (reconcileTask) {
						this.initialReconcileDone.countDown();
					}
				}
			});
		};
		SseChatEmitter out = new SseChatEmitter(RUN_ID, this.store, frameStore, trackingDeliveryExecutor,
				AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
				AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES, SseWriteBudget.direct(), this.bus, this.listener,
				null);
		ref[0] = out;
		out.enableAttachKeepalive(this.scheduler, BEAT_MS);
		return out;
	}

	private void awaitInitialReconcileCompleted() throws Exception {
		await(() -> this.initialReconcileDone.getCount() == 0L, "初始 reconcileArchive 应实际执行完成");
	}

	private static final class IdentityRequiringFrameStore implements FrameStore {

		private final InMemoryFrameStore delegate = new InMemoryFrameStore();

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
			RequestContextUtils.require();
			return this.delegate.readFrom(runId, afterSeq, limit);
		}

		@Override
		public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			RequestContextUtils.require();
			return this.delegate.readFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public ReadResult replayMeta(String runId, long afterSeq) {
			return this.delegate.replayMeta(runId, afterSeq);
		}

		@Override
		public OptionalLong lastSeqIfKnown(String runId) {
			RequestContextUtils.require();
			return this.delegate.lastSeqIfKnown(runId);
		}

		@Override
		public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			RequestContextUtils.require();
			return this.delegate.readRawFrom(runId, afterSeq, limit);
		}

		@Override
		public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			RequestContextUtils.require();
			return this.delegate.readRawFromWithStatus(runId, afterSeq, limit);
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

	private static Map<String, Object> frame(long seq, String type, String text) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("seq", seq);
		frame.put("text", text);
		frame.put("atMs", 1_792_913_800_000L + seq);
		return frame;
	}

	private static boolean containsSeq(FrameWire wire, long seq) {
		List<Map<String, Object>> frames = wire.frames();
		return frames.stream().anyMatch(frame -> Long.valueOf(seq).equals(frame.get("seq")));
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

	private static long readLong(SseChatEmitter out, String fieldName) throws Exception {
		Field field = SseChatEmitter.class.getDeclaredField(fieldName);
		field.setAccessible(true);
		return ((AtomicLong) field.get(out)).get();
	}

	private static long readLongUnchecked(SseChatEmitter out, String fieldName) {
		try {
			return readLong(out, fieldName);
		}
		catch (Exception ex) {
			throw new IllegalStateException("读取字段失败：" + fieldName, ex);
		}
	}

	private static int readInt(SseChatEmitter out, String fieldName) throws Exception {
		Field field = SseChatEmitter.class.getDeclaredField(fieldName);
		field.setAccessible(true);
		return ((AtomicInteger) field.get(out)).get();
	}

	private static int readIntUnchecked(SseChatEmitter out, String fieldName) {
		try {
			return readInt(out, fieldName);
		}
		catch (Exception ex) {
			throw new IllegalStateException("读取字段失败：" + fieldName, ex);
		}
	}

	private static void writeLong(SseChatEmitter out, String fieldName, long value) throws Exception {
		Field field = SseChatEmitter.class.getDeclaredField(fieldName);
		field.setAccessible(true);
		((AtomicLong) field.get(out)).set(value);
	}

}
