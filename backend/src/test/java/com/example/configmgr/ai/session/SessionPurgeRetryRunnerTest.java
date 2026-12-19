package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 自动重试闭环的<b>耗尽项</b>语义（替身 Redis + 真台账 + mock 删除主体）。
 *
 * <p>证红：把 runner 的耗尽分支改回"原地 skip"（不摘 due 成员、不推 nextAt）⇒ 耗尽项永久 due，
 * 正常候选永远进不了本轮候选预算。
 *
 * <p>当前口径：到期 ZSET 是唯一发现面；耗尽项<b>退役</b>—— durable 台账与 attempts 保留、
 * 到期成员摘除（不再占全局发现面），手动 DELETE 才能重开；正常项照常 retry。
 */
class SessionPurgeRetryRunnerTest {

	private static final String SESSION = "1001";

	private static final int MAX_ATTEMPTS = 10;

	private static final TenantUser OWNER = new TenantUser(1L, 101L);

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private final SessionPurgePendingStore store = new SessionPurgePendingStore(this.fake.redis,
			new AiProperties());

	@Test
	void exhaustedPendingsAreRetiredAndDoNotStarveDueSessions() {
		long now = System.currentTimeMillis();
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(OWNER.tenantId(),
				OWNER.userId())) {
			for (int i = 0; i < 10; i++) {
				String zombie = zombie(i);
				this.store.register(OWNER, zombie, "purge-zombie-" + i, "tester", now);
				for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
					SessionPurgePendingStore.Execution execution = this.store.acquire(zombie, "purge-zombie-" + i,
							"tester", System.currentTimeMillis(), 60_000L).execution();
					assertThat(execution).isNotNull();
					assertThat(this.store.isFailureRecorded(execution, "boom")).isTrue();
				}
			}
			// 第 11 条是正常待重试。
			this.store.register(OWNER, SESSION, "purge-real", "tester", now);
		}
		assertThat(this.fake.zsets.get(SessionPurgePendingStore.DUE_KEY)).hasSize(11);

		AiSessionPurgeService purgeService = mock(AiSessionPurgeService.class);
		when(purgeService.retry(anyString(), anyString(), anyString())).thenReturn(completedPurge());
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.store, purgeService, grantedLease());
		long later = now + 3_600_000L;

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(later);

		assertThat(report.attempted()).as("耗尽项不得占本轮候选预算：只有正常项被执行").isEqualTo(1);
		assertThat(report.completed()).isEqualTo(1);
		assertThat(report.skipped()).as("每轮候选上限 %d：本轮退役 9 条耗尽项", SessionPurgeRetryRunner.MAX_CANDIDATES)
			.isEqualTo(SessionPurgeRetryRunner.MAX_CANDIDATES - 1);
		verify(purgeService).retry(SESSION, "purge-real", "purge-retry");
		verify(purgeService, never()).retry(startsWith("sess-zombie-"), anyString(), anyString());
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(OWNER.tenantId(),
				OWNER.userId())) {
			// 真实删除主体成功后会移除 pending（这里用台账 API 等价模拟已完成）。
			SessionPurgePendingStore.Execution completed = this.store.acquire(SESSION, "purge-real", "tester",
					System.currentTimeMillis(), 60_000L).execution();
			assertThat(completed).isNotNull();
			assertThat(this.store.isCompleted(completed)).isTrue();
			// 剩余 1 条耗尽项在下一拍退役（有界候选，不在一轮内无限拉长）。
			SessionPurgeRetryRunner.RetryReport second = runner.runOnce(later + 1_000L);
			assertThat(second.attempted()).isZero();
			assertThat(second.skipped()).as("第 %d 条耗尽项在下一拍退役",
					SessionPurgeRetryRunner.MAX_CANDIDATES).isEqualTo(1);
			for (int i = 0; i < 10; i++) {
				SessionPurgePendingStore.Pending pending = this.store.current(zombie(i));
				assertThat(pending).as("退役不删 durable 台账（手动 DELETE 可续）").isNotNull();
				assertThat(pending.attempts()).as("退役不得重置 attempts（不得强行第 11 次）")
					.isEqualTo(MAX_ATTEMPTS);
				assertThat(pending.nextAtMs()).as("nextAt 必须推到有界未来").isGreaterThan(later);
				assertThat(this.fake.zsets.getOrDefault(SessionPurgePendingStore.DUE_KEY, Map.of()))
					.as("退役项不再占全局发现面")
					.doesNotContainKey(SessionPurgePendingStore.pendingKey(zombie(i), OWNER.tenantId(),
							OWNER.userId()));
			}
		}
		SessionPurgeRetryRunner.RetryReport next = runner.runOnce(later + 2_000L);
		assertThat(next.attempted()).as("未到 nextAt / 已退役 ⇒ 不得再执行").isZero();
		assertThat(next.skipped()).isZero();
		verify(purgeService, never()).retry(startsWith("sess-zombie-"), anyString(), anyString());
	}

	private static String zombie(int index) {
		return "sess-zombie-" + index;
	}

	/**
	 * 重试线程没有请求身份：处理每条台账前必须按<b>记录</b>里的 {@code tenantId/userId}
	 * {@code useContext}，否则会去删 legacy 键（或干脆删不干净）。
	 */
	@Test
	void runOnceRestoresTheRecordedIdentityBeforeRetrying() {
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(OWNER.tenantId(),
				OWNER.userId())) {
			this.store.register(OWNER, SESSION, "purge-tenant", "tester", System.currentTimeMillis());
		}
		AiSessionPurgeService purgeService = mock(AiSessionPurgeService.class);
		AtomicReference<TenantUser> seen = new AtomicReference<>();
		when(purgeService.retry(anyString(), anyString(), anyString())).thenAnswer(invocation -> {
			seen.set(RequestContextUtils.currentOrNull());
			return completedPurge();
		});
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.store, purgeService, grantedLease());

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(System.currentTimeMillis() + 3_600_000L);

		assertThat(report.completed()).isEqualTo(1);
		assertThat(seen.get()).as("删除主体必须在记录身份的作用域里执行").isEqualTo(OWNER);
		assertThat(RequestContextUtils.currentOrNull())
			.as("作用域关闭后不得把身份留在调度线程上").isNull();
	}

	// ── 周期注册开关（app.ai.session.purge-retry.periodic-enabled）────────────────

	@Test
	void periodicRegistrationIsOnByProductionDefaultAndBindableOff() {
		assertThat(new AiProperties().getSession().getPurgeRetry().isPeriodicEnabled())
			.as("生产缺省 = 行为原样（周期注册开）").isTrue();

		AiProperties bound = new Binder(new MapConfigurationPropertySource(
				Map.of("app.ai.session.purge-retry.periodic-enabled", "false")))
			.bind("app.ai", Bindable.of(AiProperties.class)).get();
		assertThat(bound.getSession().getPurgeRetry().isPeriodicEnabled())
			.as("键名/绑定口径：application.properties 的关闭必须落到这个开关上").isFalse();
	}

	@Test
	void periodicRegistrationOffDoesNotRegisterAScheduler() {
		SessionPurgePendingStore pending = mock(SessionPurgePendingStore.class);
		AiSessionPurgeService purgeService = mock(AiSessionPurgeService.class);
		AiProperties properties = new AiProperties();
		properties.getSession().getPurgeRetry().setPeriodicEnabled(false);
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(pending, purgeService, null, properties);

		runner.onReady();

		assertThat(schedulerOf(runner)).as("关闭后调度器不得被注册（不只是日志/不打首拍）").isNull();
		verifyNoInteractions(pending);
		verifyNoInteractions(purgeService);
		runner.shutdown();
	}

	@Test
	void periodicRegistrationOnRegistersTheScheduler() {
		SessionPurgePendingStore pending = mock(SessionPurgePendingStore.class);
		ScheduledExecutorService scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(pending,
				mock(AiSessionPurgeService.class), null, new AiProperties(), scheduler);

		runner.onReady();

		Object registered = schedulerOf(runner);
		assertThat(registered).as("缺省（开）必须真的注册调度器").isInstanceOf(ScheduledExecutorService.class);
		assertThat(((ScheduledExecutorService) registered).isShutdown())
			.as("缺省（开）：调度器已创建且仍在跑（周期确实注册了）").isFalse();
		runner.shutdown();
		scheduler.shutdownNow();
	}

	private static Object schedulerOf(SessionPurgeRetryRunner runner) {
		return ReflectionTestUtils.getField(runner, "scheduler");
	}

	private static AiSessionPurgeService.PurgeResult completedPurge() {
		return new AiSessionPurgeService.PurgeResult(SESSION, "purge-real", true, false, null,
				new AiSessionPurgeService.MemoryView(false, 0, true),
				new AiSessionPurgeService.TranscriptView(false, 0L, false),
				List.of(), List.of(),
				new AiSessionPurgeService.ContextView(false, false, false, 0),
				new AiSessionPurgeService.SessionView(false, false),
				new AiSessionPurgeService.ClientCleanup("mirror", "draft", List.of()), List.of(), List.of());
	}

	private static LeaseService grantedLease() {
		LeaseService leases = mock(LeaseService.class);
		when(leases.instanceId()).thenReturn("test-instance");
		when(leases.acquire(anyString(), any(Duration.class), anyString())).thenReturn(new LeaseService.AcquireResult(
				LeaseService.AcquireOutcome.ACQUIRED, new LeaseService.Lease("ai:purge:retry:lock", 1L, "test"),
				true));
		when(leases.isReleased(any())).thenReturn(true);
		return leases;
	}

}
