package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.sse.SseWriteBudget;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SSE 写出器的合成错误帧使用已缓存记录语言，不依赖当前线程语言，并覆盖三条实际出口：
 * 降级回放、终帧未归档的恢复链、离线重挂终帧宽限。另覆盖首次使用即解析与缓存、
 * 首轮请求语言提示及快照建立后重新校准、记录读取异常使用已捕获请求语言、
 * 记录确认后不被新请求头覆盖。
 */
class SseChatEmitterRecordLanguageTest {

	private static final String RUN_ID = "run-sse-record-language";

	private static final String SESSION_ID = "s-sse-record-language";

	private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

	private static final String ZH_MESSAGE = "AI 服务暂不可用，请稍后重试。";

	private static final String EN_MESSAGE = "AI is temporarily unavailable. Please try again later.";

	@AfterEach
	void resetLocaleContext() {
		org.springframework.context.i18n.LocaleContextHolder.resetLocaleContext();
	}

	@Test
	void degradedReplayOnChineseRequestThreadUsesEnglishRecordLanguage() {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.EN, RunSnapshot.SUSPENDED);
		FrameWire wire = new FrameWire();
		SseChatEmitter out;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH)) {
			out = newEmitter(store, degradedReplayFrames(), Runnable::run);
			out.replayAndAttachWithStatus(wire.emitter(), null, true);
			assertThat(RequestContextUtils.currentLocale()).as("重挂请求上下文保持 ZH").isEqualTo(RequestContext.ZH);
		}
		assertThat(wire.frames()).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error")
			.containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
			.containsEntry("message", EN_MESSAGE)
			.containsEntry("degraded", true)
			.containsEntry("retryable", true));
		verify(wire.emitter()).complete();
		assertThat(store.recordReads).hasValue(1);
	}

	@Test
	void degradedReplayOnEnglishRequestThreadUsesChineseRecordLanguage() {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.ZH, RunSnapshot.SUSPENDED);
		FrameWire wire = new FrameWire();
		SseChatEmitter out;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			out = newEmitter(store, degradedReplayFrames(), Runnable::run);
			out.replayAndAttachWithStatus(wire.emitter(), null, true);
			assertThat(RequestContextUtils.currentLocale()).as("重挂请求上下文保持 EN").isEqualTo(RequestContext.EN);
		}
		assertThat(wire.frames()).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error")
			.containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
			.containsEntry("message", ZH_MESSAGE)
			.containsEntry("degraded", true)
			.containsEntry("retryable", true));
		verify(wire.emitter()).complete();
		assertThat(store.recordReads).hasValue(1);
	}

	@Test
	void onlineUnarchivedTerminalOnChineseThreadUsesEnglishRecordLanguage() {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.EN, RunSnapshot.SUSPENDED);
		TerminalFailingFrameStore frames = new TerminalFailingFrameStore();
		FrameWire wire = new FrameWire();
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH)) {
			SseChatEmitter out = newEmitter(store, frames, Runnable::run);
			out.attach(wire.emitter());
			out.delta("正文");
			out.done(Map.of(), "test-model", Map.of("cancelled", false));
			assertThat(RequestContextUtils.currentLocale()).as("出帧线程上下文保持 ZH").isEqualTo(RequestContext.ZH);
		}
		List<Map<String, Object>> received = wire.frames();
		assertThat(received).extracting(frame -> frame.get("type")).containsExactly("delta", "error");
		assertThat(received.getLast())
			.containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
			.containsEntry("message", EN_MESSAGE)
			.containsEntry("degraded", true)
			.containsEntry("retryable", true)
			.containsEntry("unarchivedTerminal", true);
		verify(wire.emitter()).complete();
	}

	@Test
	void onlineUnarchivedTerminalOnEnglishThreadUsesChineseRecordLanguage() {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.ZH, RunSnapshot.SUSPENDED);
		TerminalFailingFrameStore frames = new TerminalFailingFrameStore();
		FrameWire wire = new FrameWire();
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			SseChatEmitter out = newEmitter(store, frames, Runnable::run);
			out.attach(wire.emitter());
			out.delta("正文");
			out.done(Map.of(), "test-model", Map.of("cancelled", false));
			assertThat(RequestContextUtils.currentLocale()).as("出帧线程上下文保持 EN").isEqualTo(RequestContext.EN);
		}
		List<Map<String, Object>> received = wire.frames();
		assertThat(received).extracting(frame -> frame.get("type")).containsExactly("delta", "error");
		assertThat(received.getLast())
			.containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
			.containsEntry("message", ZH_MESSAGE)
			.containsEntry("degraded", true)
			.containsEntry("retryable", true)
			.containsEntry("unarchivedTerminal", true);
		verify(wire.emitter()).complete();
	}

	@Test
	void degradedReplayContinuationOnPreloadedChineseDrainThreadUsesEnglishRecordLanguageAndRestoresContext()
			throws Exception {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.EN, RunSnapshot.SUSPENDED);
		FrameStore frames = mock(FrameStore.class);
		when(frames.replayMeta(eq(RUN_ID), anyLong()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(0L), anyInt())).thenReturn(new FrameStore.RawReadResult(
			List.of(new FrameStore.RawFrame(1L,
				"{\"type\":\"delta\",\"seq\":\"1\",\"text\":\"第一帧\"}")), false));
		when(frames.readRawFromWithStatus(eq(RUN_ID), eq(1L), anyInt()))
			.thenThrow(new IllegalStateException("continuation read failed"));
		when(frames.lastSeqIfKnown(eq(RUN_ID))).thenReturn(OptionalLong.of(1L));

		ExecutorService pool = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "record-language-drain-test");
			thread.setDaemon(true);
			return thread;
		});
		AtomicReference<Throwable> deliveryFailure = new AtomicReference<>();
		AtomicInteger deliveryTasks = new AtomicInteger();
		Executor delivery = task -> pool.execute(() -> {
			try (RequestContextUtils.SafeCloseable preloaded =
					 RequestContextUtils.useContext((TenantUser) null, RequestContext.ZH)) {
				task.run();
				deliveryTasks.incrementAndGet();
				assertPreloadedContextRestored(deliveryFailure);
			}
			catch (Throwable ex) {
				deliveryFailure.compareAndSet(null, ex);
			}
		});
		try {
			FrameWire wire = new FrameWire();
			try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH)) {
				SseChatEmitter out = newEmitter(store, frames, delivery);
				out.replayAndAttachWithStatus(wire.emitter(), null, false);
				assertThat(RequestContextUtils.currentLocale()).as("重挂请求上下文保持 ZH").isEqualTo(RequestContext.ZH);
			}
			await(() -> wire.size() >= 2 && deliveryTasks.get() > 0, 5_000L, "drain 续读降级帧应交付");
			assertThat(deliveryFailure.get()).isNull();
			List<Map<String, Object>> received = wire.frames();
			assertThat(received).extracting(frame -> frame.get("type")).containsExactly("delta", "error");
			assertThat(received.getLast())
				.containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
				.containsEntry("message", EN_MESSAGE)
				.containsEntry("degraded", true)
				.containsEntry("retryable", true);
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void offlineReattachGraceOnPreloadedChineseDrainThreadUsesEnglishRecordLanguageAndRestoresContext()
			throws Exception {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.EN, RunSnapshot.DONE);
		InMemoryFrameStore frames = new InMemoryFrameStore();
		ExecutorService pool = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "record-language-grace-delivery-test");
			thread.setDaemon(true);
			return thread;
		});
		ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
			Thread thread = new Thread(runnable, "record-language-grace-scheduler-test");
			thread.setDaemon(true);
			return thread;
		});
		AtomicReference<Throwable> deliveryFailure = new AtomicReference<>();
		AtomicInteger deliveryTasks = new AtomicInteger();
		Executor delivery = task -> pool.execute(() -> {
			try (RequestContextUtils.SafeCloseable preloaded =
					 RequestContextUtils.useContext((TenantUser) null, RequestContext.ZH)) {
				task.run();
				deliveryTasks.incrementAndGet();
				assertPreloadedContextRestored(deliveryFailure);
			}
			catch (Throwable ex) {
				deliveryFailure.compareAndSet(null, ex);
			}
		});
		try {
			FrameWire wire = new FrameWire();
			SseChatEmitter out;
			try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH)) {
				out = newEmitter(store, frames, delivery);
				out.enableAttachKeepalive(scheduler, 600_000L);
				out.replayAndAttachWithStatus(wire.emitter(), null, true);
				assertThat(RequestContextUtils.currentLocale()).as("重挂请求上下文保持 ZH").isEqualTo(RequestContext.ZH);
			}
			await(() -> wire.size() > 0 && out.subscriberCount() == 0, 8_000L, "终态快照缺帧应由统一对账补帧并收流");
			assertThat(deliveryFailure.get()).isNull();
			assertThat(deliveryTasks.get()).isGreaterThan(0);
			assertThat(wire.frames()).singleElement().satisfies(frame -> assertThat(frame)
				.containsEntry("type", "done")
				.containsEntry("cancelled", false)
				.containsEntry("model", "test-model"));
			verify(wire.emitter()).complete();
		}
		finally {
			scheduler.shutdownNow();
			pool.shutdownNow();
		}
	}

	@Test
	void firstUseOfSyntheticErrorMessageResolvesRecordLanguageAndCachesWithoutExtraReads() throws Exception {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.EN, RunSnapshot.SUSPENDED);
		SseChatEmitter out;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.ZH)) {
			out = newEmitter(store, degradedReplayFrames(), Runnable::run);
		}
		assertThat(store.recordReads).hasValue(0);

		String first = aiUnavailableMessage(out);
		assertThat(first).as("首次使用即解析记录语言 EN，不沿用线程语言 ZH").isEqualTo(EN_MESSAGE);
		assertThat(store.recordReads).hasValue(1);

		String second;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			second = aiUnavailableMessage(out);
		}
		assertThat(second).as("缓存命中仍为记录语言 EN").isEqualTo(EN_MESSAGE);
		assertThat(store.recordReads).as("缓存命中不得新增 Redis 读").hasValue(1);
	}

	@Test
	void confirmedRecordLanguageIsNotOverriddenByLaterRequestHeader() throws Exception {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.ZH, RunSnapshot.SUSPENDED);
		SseChatEmitter out;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			out = newEmitter(store, degradedReplayFrames(), Runnable::run);
		}
		assertThat(aiUnavailableMessage(out)).as("构造请求头为 EN，但记录语言 ZH 胜出").isEqualTo(ZH_MESSAGE);
		assertThat(store.recordReads).hasValue(1);

		String later;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			later = aiUnavailableMessage(out);
		}
		assertThat(later).as("确认记录后新请求头 EN 不得覆盖记录 ZH").isEqualTo(ZH_MESSAGE);
		assertThat(store.recordReads).hasValue(1);
	}

	@Test
	void firstTurnWithoutSnapshotUsesRequestHintThenRecalibratesToSnapshotLanguage() throws Exception {
		CountingStore store = new CountingStore();
		SseChatEmitter out;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			out = newEmitter(store, degradedReplayFrames(), Runnable::run);
		}
		String first = aiUnavailableMessage(out);
		assertThat(first).as("首轮快照尚未创建：使用构造请求语言 EN").isEqualTo(EN_MESSAGE);
		assertThat(store.recordReads).hasValue(1);

		seedRecord(store, RequestContext.ZH, RunSnapshot.SUSPENDED);
		String afterSnapshot;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			afterSnapshot = aiUnavailableMessage(out);
		}
		assertThat(afterSnapshot).as("快照建立后必须重新校准为快照语言 ZH，不冻结首轮 hint EN").isEqualTo(ZH_MESSAGE);
		assertThat(store.recordReads).hasValue(2);

		String later;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			later = aiUnavailableMessage(out);
		}
		assertThat(later).as("快照确认后新请求头 EN 不得覆盖记录 ZH").isEqualTo(ZH_MESSAGE);
		assertThat(store.recordReads).as("快照校准后缓存命中，不新增读取").hasValue(2);
	}

	@Test
	void recordReadFailureUsesRequestLanguageHintWithoutFakingConfirmedRecordLanguage() throws Exception {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.EN, RunSnapshot.SUSPENDED);
		store.failOnRead = 1;
		SseChatEmitter out;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			out = newEmitter(store, degradedReplayFrames(), Runnable::run);
		}
		assertThat(aiUnavailableMessage(out)).as("读取异常时使用创建时捕获的请求语言 EN，不回落默认 ZH")
			.isEqualTo(EN_MESSAGE);
		assertThat(store.recordReads).hasValue(1);
		assertThat(aiUnavailableMessage(out)).as("退避窗口内仍使用已捕获的请求语言 EN，不伪造记录语言")
			.isEqualTo(EN_MESSAGE);
		assertThat(store.recordReads).hasValue(1);

		clearIdentityBackoff(out);
		assertThat(aiUnavailableMessage(out)).as("退避到期后重新读取记录 EN").isEqualTo(EN_MESSAGE);
		assertThat(store.recordReads).hasValue(2);
	}

	@Test
	void reattachHintDiffersFromSnapshotAfterReadFailureFinallyUsesSnapshotLanguage() throws Exception {
		CountingStore store = new CountingStore();
		seedRecord(store, RequestContext.ZH, RunSnapshot.SUSPENDED);
		store.failOnRead = 1;
		SseChatEmitter out;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, RequestContext.EN)) {
			out = newEmitter(store, degradedReplayFrames(), Runnable::run);
		}
		assertThat(aiUnavailableMessage(out)).as("读取异常暂用重挂请求语言 EN").isEqualTo(EN_MESSAGE);
		assertThat(store.recordReads).hasValue(1);

		clearIdentityBackoff(out);
		assertThat(aiUnavailableMessage(out)).as("记录可读后最终使用快照语言 ZH，不让重挂 hint 覆盖快照")
			.isEqualTo(ZH_MESSAGE);
		assertThat(store.recordReads).hasValue(2);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private void seedRecord(InMemoryRunStore store, String language, String status) {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(IDENTITY, language)) {
			RunSnapshot snapshot = store.seedRun(RUN_ID, SESSION_ID);
			snapshot.setTenantId(IDENTITY.tenantId());
			snapshot.setUserId(IDENTITY.userId());
			snapshot.setModelId("test-model");
			snapshot.setStatus(status);
			store.save(snapshot);
		}
	}

	private static SseChatEmitter newEmitter(RunStore store, FrameStore frames, Executor deliveryExecutor) {
		return new SseChatEmitter(RUN_ID, store, frames, deliveryExecutor,
			AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
			AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
			SseWriteBudget.direct(), null, null, null);
	}

	private static FrameStore degradedReplayFrames() {
		FrameStore frames = mock(FrameStore.class);
		when(frames.replayMeta(eq(RUN_ID), anyLong()))
			.thenReturn(new FrameStore.ReadResult(List.of(), false, false, 0L, 0L));
		when(frames.readRawFrom(eq(RUN_ID), anyLong(), anyInt())).thenReturn(List.of());
		when(frames.lastSeqIfKnown(eq(RUN_ID))).thenReturn(OptionalLong.empty());
		when(frames.readFromWithStatus(eq(RUN_ID), anyLong(), anyInt()))
			.thenReturn(new FrameStore.ReadResult(List.of(), true, false, 0L, 0L));
		return frames;
	}

	private static String aiUnavailableMessage(SseChatEmitter out) throws Exception {
		Method method = SseChatEmitter.class.getDeclaredMethod("aiUnavailableMessage");
		method.setAccessible(true);
		return (String) method.invoke(out);
	}

	private static void clearIdentityBackoff(SseChatEmitter out) throws Exception {
		Field field = SseChatEmitter.class.getDeclaredField("identityRetryAtMs");
		field.setAccessible(true);
		((AtomicLong) field.get(out)).set(0L);
	}

	private static void assertPreloadedContextRestored(AtomicReference<Throwable> failure) {
		if (!RequestContext.ZH.equals(RequestContextUtils.currentLocale())
				|| RequestContextUtils.currentOrNull() != null) {
			failure.compareAndSet(null, new AssertionError("投递线程旧上下文未恢复: locale="
				+ RequestContextUtils.currentLocale() + " identity=" + RequestContextUtils.currentOrNull()));
		}
	}

	private static void await(BooleanSupplier condition, long timeoutMs, String description) throws Exception {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			Thread.sleep(10L);
		}
		throw new AssertionError("等待超时：" + description);
	}

	private static final class CountingStore extends InMemoryRunStore {

		private final AtomicInteger recordReads = new AtomicInteger();

		private volatile int failOnRead = -1;

		@Override
		public RunSnapshot get(String runId, long tenantId, long userId) {
			int read = this.recordReads.incrementAndGet();
			if (read == this.failOnRead) {
				throw new QueryTimeoutException("record read failed (test)");
			}
			return super.get(runId, tenantId, userId);
		}

	}

	/** 只让终帧落档失败：模拟快照终态已写而 done 未落档。 */
	private static final class TerminalFailingFrameStore implements FrameStore {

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
			String type = String.valueOf(frame.get("type"));
			if ("done".equals(type) || "error".equals(type)) {
				return AppendResult.skipped();
			}
			return this.delegate.appendAndAllocateSeq(runId, frame, payloadFactory, expectedEpoch);
		}

		@Override
		public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			return this.delegate.readRawFromWithStatus(runId, afterSeq, limit);
		}

		@Override
		public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readFrom(runId, afterSeq, limit);
		}

		@Override
		public long lastSeq(String runId) {
			return this.delegate.lastSeq(runId);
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
		public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			return this.delegate.readRawFrom(runId, afterSeq, limit);
		}

		@Override
		public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return this.delegate.readRawAfterEntry(runId, afterEntryId, limit);
		}

		@Override
		public void forget(String runId) {
			this.delegate.forget(runId);
		}

	}

}
