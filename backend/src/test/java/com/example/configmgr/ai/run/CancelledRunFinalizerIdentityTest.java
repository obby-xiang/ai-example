package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 取消收尾交棒（含<b>重试</b>）的身份链路（真实 {@link RunStore} + 真实键形）。
 *
 * <h2>被钉住的缺陷</h2>
 * {@link CancelledRunFinalizer} 的执行体跑在 {@code aiResumeTrigger} / 自己的重试调度线程上，那里
 * <b>没有</b>请求身份。旧实现先 {@code store.get(runId)} 再 {@code RunContextScope.open(快照身份)}：
 * 快照键由身份拼出 ⇒ 无身份线程恒读到 {@code null} ⇒ 空作用域 ⇒ 取消收尾执行体永远看不到这一轮，
 * 重试<b>一次都不可用</b>（首拍靠 TTL 传播 + 记录作用域通常能成，所以故障只在重试面暴露）。
 *
 * <p>修法：<b>交棒时刻</b>（还有身份的线程）抓记录身份，随任务携带；执行体与重试都用它开作用域。
 */
class CancelledRunFinalizerIdentityTest {

	private static final String RUN_ID = "run-cancel-finalizer-identity";

	private static final String SESSION_ID = "1001";

	private static final String CURRENT_ANCHOR =
			"{\"sessionId\":\"" + SESSION_ID + "\",\"conversationVersion\":1}";

	private static final TenantUser RECORD_IDENTITY = new TenantUser(9001L, 7L);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	@Test
	void handOffAndItsRetryRunCancelFinalizeUnderTheRecordIdentity() throws Exception {
		seedSuspendedRun(RequestContext.ZH);
		ResumeService resumeService = mock(ResumeService.class);
		when(resumeService.isConversationVersionCurrent(eq(RUN_ID), eq(RECORD_IDENTITY.tenantId()),
				eq(RECORD_IDENTITY.userId()))).thenReturn(true);
		List<TenantUser> observed = new CopyOnWriteArrayList<>();
		// 第一次让收尾"这拍没落定"（触发有界重试），第二次成功 —— 两条路径都必须看到记录身份。
		when(resumeService.cancelConfirmed(eq(RUN_ID))).thenAnswer(invocation -> {
			observed.add(RequestContextUtils.currentOrNull());
			return observed.size() == 1 ? ResumeService.CancelFinalize.PERSIST_DENIED
					: ResumeService.CancelFinalize.FINALIZED;
		});
		@SuppressWarnings("unchecked")
		ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(resumeService);

		List<Runnable> scheduled = new ArrayList<>();
		ScheduledExecutorService retryExecutor = mock(ScheduledExecutorService.class);
		when(retryExecutor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
			scheduled.add(invocation.getArgument(0));
			return mock(ScheduledFuture.class);
		});
		ExecutorService triggerPool = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "cancel-finalizer-identity-test");
			thread.setDaemon(true);
			return thread;
		});
		CancelledRunFinalizer finalizer = new CancelledRunFinalizer(provider, triggerPool, this.properties,
				retryExecutor);
		try {
			// 交棒发生在还有身份的线程上（驱动线程 / HTTP 线程）
			boolean handed;
			try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
					RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId())) {
				handed = finalizer.isHandedOff(RUN_ID, CancelledRunFinalizer.CAUSE_PARK_EXIT);
			}
			assertThat(handed).isTrue();
			assertThat(awaitAttempt(observed)).as("交棒执行体必须带本轮身份").isTrue();

			// 重试任务：在<b>无身份</b>线程上执行（调度线程的真实形态）
			assertThat(scheduled).as("首次未落定 ⇒ 排一次有界重试").hasSize(1);
			assertThat(RequestContextUtils.currentOrNull()).isNull();
			scheduled.get(0).run();
			assertThat(awaitSize(observed, 2)).as("重试收尾必须已执行").isTrue();
		}
		finally {
			triggerPool.shutdownNow();
		}

		assertThat(observed).as("首拍与重试都必须按记录身份执行取消收尾").hasSize(2).containsOnly(RECORD_IDENTITY);
		assertThat(RequestContextUtils.currentOrNull()).as("重试结束不得在执行线程残留身份").isNull();
	}

	@Test
	void firstAttemptAndSchedulerRetryCancelFinalizeUseRecordLanguageAndRestoreThreadLanguage() throws Exception {
		seedSuspendedRun(RequestContext.EN);
		ResilientChatService chat = mock(ResilientChatService.class);
		AtomicInteger archivedCalls = new AtomicInteger();
		when(chat.isTerminalCancelArchived(RUN_ID)).thenAnswer(invocation -> archivedCalls.getAndIncrement() >= 3);
		List<String> consumedLanguages = new CopyOnWriteArrayList<>();
		doAnswer(invocation -> {
			consumedLanguages.add(RequestContextUtils.currentLocale());
			return null;
		}).when(chat).cancelParked(RUN_ID);
		CancellationRegistry cancellations = mock(CancellationRegistry.class);
		when(cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
		ResumeService realService = new ResumeService(this.store, mock(RunRegistry.class), this.codec, chat,
				mock(SpToolCallingManager.class), mock(ThreadPoolTaskExecutor.class), this.properties, cancellations,
				new ToolResultLimiter(this.properties));
		@SuppressWarnings("unchecked")
		ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(realService);
		List<Runnable> scheduled = new ArrayList<>();
		ScheduledExecutorService retryExecutor = mock(ScheduledExecutorService.class);
		when(retryExecutor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
			scheduled.add(invocation.getArgument(0));
			return mock(ScheduledFuture.class);
		});
		CancelledRunFinalizer finalizer = new CancelledRunFinalizer(provider, Runnable::run, this.properties,
				retryExecutor);

		boolean handed;
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
			handed = finalizer.isHandedOff(RUN_ID, CancelledRunFinalizer.CAUSE_PARK_EXIT);
			assertThat(RequestContextUtils.currentLocale()).as("首次线程结束恢复旧上下文 EN").isEqualTo(RequestContext.EN);
		}
		assertThat(handed).isTrue();
		assertThat(scheduled).as("首次未落定 ⇒ 排一次有界重试").hasSize(1);
		assertThat(consumedLanguages).as("首次消费必须使用记录语言 EN").containsExactly(RequestContext.EN);

		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
			scheduled.getFirst().run();
			assertThat(RequestContextUtils.currentLocale()).as("scheduler 线程结束恢复旧上下文 ZH")
					.isEqualTo(RequestContext.ZH);
		}

		assertThat(consumedLanguages).as("首次与 scheduler 重试在相反线程语言下都必须使用记录语言 EN")
				.hasSize(2).containsOnly(RequestContext.EN);
		assertThat(RequestContextUtils.currentOrNull()).as("重试结束不得残留身份").isNull();
	}

	private boolean awaitAttempt(List<TenantUser> observed) throws InterruptedException {
		return awaitSize(observed, 1);
	}

	private boolean awaitSize(List<TenantUser> observed, int size) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
		while (System.nanoTime() < deadline) {
			if (observed.size() >= size) {
				return true;
			}
			Thread.sleep(10L);
		}
		return false;
	}

	private void seedSuspendedRun(String language) {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(RECORD_IDENTITY, language)) {
			this.fake.strings.put(AiSessionService.keyFor(SESSION_ID, RECORD_IDENTITY.tenantId(),
					RECORD_IDENTITY.userId()), CURRENT_ANCHOR);
			this.store.create(RUN_ID, SESSION_ID, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
					new RunSnapshot.FrozenParams(null, null, 4096, false), "client-finalize", "请求文本", 1_000L);
			RunSnapshot snapshot = this.store.get(RUN_ID);
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			snapshot.setLanguage(language);
			this.store.save(snapshot);
		}
	}

}
