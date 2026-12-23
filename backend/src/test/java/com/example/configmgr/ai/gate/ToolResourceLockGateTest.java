package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseKeys;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.entity.Job;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * L1 资源互斥的<b>门级</b>用例（B23L1 批③b）：真 {@link ConfirmGate} + 真 {@link SseChatEmitter}
 * + 进程内 store + <b>真</b> {@link LeaseService}（跑在 {@link FakeLeaseRedis} 的可控时钟上）。
 *
 * <h2>实例面维度（M8 / DC-11 口径）</h2>
 * 本类固定<b>一个</b> {@link LeaseService} 实例（{@code instance-lock}），用<b>不同 owner</b>
 * （{@code instanceId:runId:toolCallId}）扮演并发。这正是 L1 最容易写错的一面：同一实例内的两个
 * 不同业务持有者必须互斥 —— 若锁只按实例标识记主，下面 S1 会变成"两次都执行"。
 * 跨实例那一面（两个 LeaseService / 两份进程内视图）由 {@code LeaseServiceDistinctOwnerTest} 与
 * {@code fake.advanceTime} 的 TTL 用例覆盖，本类不重复。
 *
 * <h2>为什么把 {@code start_export} 按 BACKEND 披露</h2>
 * 资源锁与确认门<b>正交</b>（确认门管"人要不要做"，资源锁管"现在能不能做"）。本类把风险等级桩成
 * READ，让 {@code start_export} 直接走 {@code executeOnce}，把变量收在锁上；确认门那一面由既有
 * {@code ConfirmGate*} 用例覆盖。
 *
 * <h2>判据</h2>
 * 帧流（{@link FrameWire}）/ 台账（{@code ledger}）/ 待决条目状态 / {@code ai:lock:*} 键的存亡 ——
 * 不断言"某方法被调用过"。
 */
class ToolResourceLockGateTest {

	private static final String RUN_A = "run-lock-a";

	private static final String RUN_B = "run-lock-b";

	private static final String SESSION_ID = "s-lock";

	private static final long TASK_ID = 7L;

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final FakeRenewScheduler renew = new FakeRenewScheduler();

	private final LeaseService lease = new LeaseService(this.fake.redis, this.properties, this.renew, "instance-lock");

	/**
	 * MUL M-04 下沉（V7）：<b>另一个实例</b>的租约设施与锁门面 —— 只共享同一份 Redis
	 * （{@link FakeLeaseRedis}），进程内视图与 {@link #lease} 完全独立。
	 */
	private final LeaseService otherLease = new LeaseService(this.fake.redis, this.properties,
			new FakeRenewScheduler(), "instance-other");

	private final ToolResourceLocks otherLocks = new ToolResourceLocks(this.otherLease, this.properties);

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
			this.beacon, List.of());

	private final ToolResourceLocks locks = new ToolResourceLocks(this.lease, this.properties);

	private final SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, this.registry,
			this.gate, this.toolRegistry, this.codec, this.beacon, this.cancellations,
			new ToolResultLimiter(this.properties), List.of(), null, this.locks, null, null);

	private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);

	private final ExportLaunchService launchService = mock(ExportLaunchService.class);

	private ExecutorService workers;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.workers = Executors.newFixedThreadPool(2, runnable -> {
			Thread thread = new Thread(runnable, "lock-gate-worker");
			thread.setDaemon(true);
			return thread;
		});
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf(anyString())).thenReturn(ToolMeta.RiskLevel.READ);
		this.manager.setExportFilterDraftStore(this.draftStore);
		this.manager.setExportLaunchService(this.launchService);
		when(this.draftStore.readConfirmed(anyString(), anyString()))
			.thenReturn(new ExportFilterDraftStore.Draft(List.of(), 2L));
		when(this.launchService.launch(any(ExportJobInput.class), any()))
			.thenAnswer(invocation -> launchResult(invocation.getArgument(0), 5001L));
		seedRun(RUN_A);
		seedRun(RUN_B);
	}

	@AfterEach
	void tearDown() {
		this.workers.shutdownNow();
		this.fake.heal();
		this.identity.close();
	}

	// ── S1：同 taskId 并发，恰一个执行 ──────────────────────────────────────

	@Test
	void concurrentCallsOnSameTaskExecuteExactlyOnce() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger launches = new AtomicInteger();
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			launches.incrementAndGet();
			entered.countDown();
			release.await(5, TimeUnit.SECONDS);
			return launchResult(invocation.getArgument(0), 5001L);
		});
		FrameWire wireA = attach(RUN_A);
		FrameWire wireB = attach(RUN_B);

		Future<String> first = this.workers.submit(() -> executeHost(RUN_A));
		assertThat(entered.await(5, TimeUnit.SECONDS)).as("第一个调用已进入工具体（锁已到手）").isTrue();
		// I-1（复审裁决）：资源锁<b>不续租</b> —— 持锁期间调度器上不应出现任何续租任务
		assertThat(this.renew.activeCount()).as("I-1：资源锁不续租，持锁期间零续租任务").isZero();

		String second = executeHost(RUN_B);
		release.countDown();
		first.get(10, TimeUnit.SECONDS);
		finish(RUN_A);
		finish(RUN_B);

		// ① 恰一次执行：第二次没有进入工具体
		assertThat(launches.get()).as("同任务并发恰一执行").isEqualTo(1);

		// ② 第二条 blocked / RESOURCE_LOCKED / executed=false（帧面 + 条目面）
		Map<String, Object> blockedFrame = FrameContract.oneOfType(wireB.frames(), "tool_result");
		assertThat(blockedFrame).containsEntry("outcome", ToolOutcome.BLOCKED.wire())
			.containsEntry("code", ToolOutcome.CODE_RESOURCE_LOCKED)
			.containsEntry("executed", false)
			.containsEntry("retryable", true)
			.containsEntry("status", PendingToolCall.BLOCKED);
		assertThat(second).contains("已批准·未执行（RESOURCE_LOCKED）：该任务已有作业在执行。");

		PendingToolCall blockedPending = this.store.pending(RUN_B, hostCallId(RUN_B));
		assertThat(blockedPending.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
		assertThat(blockedPending.getCode()).isEqualTo(ToolOutcome.CODE_RESOURCE_LOCKED);
		assertThat(blockedPending.isExecuted()).isFalse();
		assertThat(blockedPending.getExecutedBy()).isNull();

		// ③ 台账恰 1 条（被阻断的那次不记账）
		assertThat(this.store.ledger(RUN_B)).isEmpty();
		assertThat(this.store.ledger(RUN_A)).hasSize(1);

		// ④ 执行完释放：两个锁键都消失（TTL 之外没有残留）
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).isNull();
		assertThat(this.fake.string(LeaseKeys.job(TASK_ID, "EXPORT"))).isNull();
		// 帧面：A 是成功，B 是阻断（都不抛）
		assertThat(FrameContract.types(wireA.frames())).containsSubsequence("tool_start", "tool_result", "done");
		assertThat(FrameContract.types(wireB.frames())).containsSubsequence("tool_start", "tool_result", "done");
	}

	// ── S3：撞锁不消耗认领（释放后重跑可执行） ─────────────────────────────

	@Test
	void blockedCallDoesNotConsumeClaimAndCanRunAfterLockRelease() {
		LeaseService.Lease other = this.lease
			.acquire(LeaseKeys.task(TASK_ID), this.properties.getLease().getResourceTtl(), "other:owner")
			.lease();
		FrameWire wire = attach(RUN_A);

		executeHost(RUN_A);
		finish(RUN_A);

		assertThat(FrameContract.oneOfType(wire.frames(), "tool_result")).containsEntry("code",
				ToolOutcome.CODE_RESOURCE_LOCKED);
		assertThat(this.store.claimedBy(RUN_A, hostCallId(RUN_A))).as("被锁挡住不占 ai:claim:").isNull();
		assertThat(this.store.ledger(RUN_A)).isEmpty();

		// 锁释放后重跑（换一轮 run）：可以执行，且台账一条
		this.lease.isReleased(other);
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).isNull();
		executeHost(RUN_B);
		finish(RUN_B);

		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
		assertThat(this.store.ledger(RUN_B)).hasSize(1);
	}

	// ── S4：TTL 过期可抢 + 错 owner 不误删 ─────────────────────────────────

	@Test
	void expiredLockCanBeTakenAndWrongOwnerCannotRelease() {
		Duration ttl = this.properties.getLease().getResourceTtl();
		ToolResourceLocks.LockHandle first = this.locks.acquire(TASK_ID, "IMPORT", "owner-a");
		assertThat(first.outcome()).isEqualTo(ToolResourceLocks.LockOutcome.ACQUIRED);
		LeaseService.Lease held = first.created().get(0);

		// 错 owner 的释放：不删别人的键
		assertThat(this.lease.isReleased(new LeaseService.Lease(held.key(), held.epoch(), "owner-x"))).isFalse();
		assertThat(this.fake.string(held.key())).as("错 owner 不误删").isNotNull();

		// TTL 到期：另一个 owner 可以拿到（无需先释放）
		this.fake.advanceTime(ttl.plusSeconds(1));
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).isNull();
		ToolResourceLocks.LockHandle second = this.locks.acquire(TASK_ID, "IMPORT", "owner-b");
		assertThat(second.outcome()).isEqualTo(ToolResourceLocks.LockOutcome.ACQUIRED);
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).endsWith("|owner-b");
		second.close();
		first.close();
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("关闭只放自己那一任").isNull();
	}

	// ── S5：异常/终态 finally 释放 + created=false 不释放 ───────────────────

	@Test
	void locksAreReleasedInFinallyEvenWhenToolThrows() {
		when(this.launchService.launch(any(ExportJobInput.class), any()))
			.thenThrow(new IllegalStateException("导出执行失败（受控）"));
		FrameWire wire = attach(RUN_A);

		executeHost(RUN_A);
		finish(RUN_A);

		assertThat(FrameContract.oneOfType(wire.frames(), "tool_result")).containsEntry("outcome",
				ToolOutcome.FAILED.wire());
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("异常路径也必须归还").isNull();
		assertThat(this.fake.string(LeaseKeys.job(TASK_ID, "EXPORT"))).isNull();
		assertThat(this.renew.activeCount()).as("释放路径不遗留续租任务（本层不续租，I-1）").isZero();
	}

	@Test
	void reentrantAcquireHasNoReleaseRight() {
		ToolResourceLocks.LockHandle first = this.locks.acquire(TASK_ID, "IMPORT", "same-owner");
		ToolResourceLocks.LockHandle second = this.locks.acquire(TASK_ID, "IMPORT", "same-owner");

		assertThat(second.outcome()).isEqualTo(ToolResourceLocks.LockOutcome.ACQUIRED);
		assertThat(second.created()).as("重入拿到的租约没有释放权").isEmpty();
		second.close();
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("重入关闭不得删创建者的锁").isNotNull();

		first.close();
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).isNull();
	}

	// ── S6：设施不可用 ⇒ 失败关闭、可恢复、零业务副作用 ─────────────────────

	@Test
	void unavailableLeaseFacilityBlocksExecutionAndRecoversWithoutSideEffects() {
		this.fake.goDown();
		FrameWire unavailableWire = attach(RUN_A);
		this.identity.close();
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);

		executeHost(RUN_A);
		finish(RUN_A);

		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		assertThat(FrameContract.oneOfType(unavailableWire.frames(), "tool_result"))
			.containsEntry("outcome", ToolOutcome.BLOCKED.wire())
			.containsEntry("code", ToolOutcome.CODE_PRECHECK_UNAVAILABLE)
			.containsEntry("executed", false);
		assertThat(this.store.claimedBy(RUN_A, hostCallId(RUN_A))).as("未执行不得消耗认领").isNull();
		assertThat(this.store.ledger(RUN_A)).as("未执行不得写业务台账").isEmpty();

		this.fake.heal();
		FrameWire recoveredWire = attach(RUN_B);
		this.identity.close();
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		executeHost(RUN_B);
		finish(RUN_B);

		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
		assertThat(FrameContract.oneOfType(recoveredWire.frames(), "tool_result"))
			.containsEntry("outcome", ToolOutcome.OK.wire())
			.containsEntry("executed", true);
	}

	@Test
	void acquiredNullJobLockFailsClosedAndReleasesTheTaskLock() {
		LeaseService emptyJobLease = new LeaseService(this.fake.redis, this.properties, this.renew, "instance-lock") {
			@Override
			public AcquireResult acquire(String key, Duration ttl, String owner) {
				if (LeaseKeys.job(TASK_ID, "EXPORT").equals(key)) {
					return new AcquireResult(AcquireOutcome.ACQUIRED, null, false);
				}
				return super.acquire(key, ttl, owner);
			}
		};
		ToolResourceLocks locks = new ToolResourceLocks(emptyJobLease, this.properties);

		ToolResourceLocks.LockHandle handle = locks.acquire(TASK_ID, "EXPORT", "test-owner");

		assertThat(handle.outcome()).isEqualTo(ToolResourceLocks.LockOutcome.UNAVAILABLE);
		assertThat(handle.created()).isEmpty();
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("空作业锁不得留下已创建的任务锁").isNull();
		assertThat(this.fake.scriptDeletes.get()).as("只归还本次创建的真实任务锁").isEqualTo(1);
	}

	@Test
	void unavailableLockLogStatesThatExecutionIsRefused() {
		ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
			.getLogger(ToolResourceLocks.class);
		ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
				new ch.qos.logback.core.read.ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		LeaseService throwingLease = new LeaseService(this.fake.redis, this.properties, this.renew, "instance-lock") {
			@Override
			public AcquireResult acquire(String key, Duration ttl, String owner) {
				throw new IllegalStateException("unavailable");
			}
		};
		ToolResourceLocks throwingLocks = new ToolResourceLocks(throwingLease, this.properties);
		try {
			this.fake.goDown();
			ToolResourceLocks.LockHandle handle = throwingLocks.acquire(TASK_ID, "IMPORT", "test-owner");

			assertThat(handle.outcome()).isEqualTo(ToolResourceLocks.LockOutcome.UNAVAILABLE);
			String expected = "resource lock acquisition failed; refusing execution key="
					+ LeaseKeys.task(TASK_ID) + " owner=test-owner";
			assertThat(appender.list)
				.as("日志不得再把拒绝执行写成 allow")
				.anyMatch(event -> expected.equals(event.getFormattedMessage()));
		}
		finally {
			logger.detachAppender(appender);
			this.fake.heal();
		}
	}

	// ── S9：enabled=false 整段跳过（零 Redis 往返） ─────────────────────────

	@Test
	void disabledLockSkipsWholeSectionWithoutRedisRoundTrip() {
		this.properties.getLock().setEnabled(false);
		int before = this.fake.scriptCalls.get();
		FrameWire wire = attach(RUN_A);

		executeHost(RUN_A);
		finish(RUN_A);

		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
		assertThat(FrameContract.oneOfType(wire.frames(), "tool_result")).containsEntry("outcome",
				ToolOutcome.OK.wire());
		assertThat(this.fake.scriptCalls.get()).as("关掉开关即零锁往返").isEqualTo(before);
	}

	// ── M-3（批③b 复审）：只占作业级锁 ⇒ 阻断，且先拿到的任务级锁必须归还 ────

	@Test
	void jobLockOnlyBlocksTheCallAndReturnsTheTaskLockItJustTook() {
		// 只占作业级锁、任务级锁空闲 ⇒ 调用方先拿到任务锁，再被作业锁挡下
		this.lease.acquire(LeaseKeys.job(TASK_ID, "EXPORT"), this.properties.getLease().getResourceTtl(), "other:owner");
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("语料：任务级锁确实空闲").isNull();
		FrameWire wire = attach(RUN_A);

		executeHost(RUN_A);
		finish(RUN_A);

		assertThat(FrameContract.oneOfType(wire.frames(), "tool_result"))
			.containsEntry("outcome", ToolOutcome.BLOCKED.wire())
			.containsEntry("code", ToolOutcome.CODE_RESOURCE_LOCKED)
			.containsEntry("executed", false);
		// 被 job 锁挡下 ⇒ 本次创建的 task 锁必须就地归还（否则白占一个 resource-ttl）
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("本次创建的 task 锁已归还").isNull();
		assertThat(this.fake.string(LeaseKeys.job(TASK_ID, "EXPORT"))).as("别人的 job 锁不得误删")
			.endsWith("|other:owner");
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		assertThat(this.store.claimedBy(RUN_A, hostCallId(RUN_A))).as("被挡不占认领").isNull();
		assertThat(this.store.ledger(RUN_A)).isEmpty();
	}

	/**
	 * M-3 的字面口径对照（裁决原文写作「预置 job:IMPORT → start_export 被 blocked」，但两者作业类型不同，
	 * 第二把锁带作业类型 ⇒ 这条组合在设计上<b>不应</b>被挡）。本用例把这一面钉住：不同类型的作业可以并行。
	 */
	@Test
	void anotherJobTypeDoesNotBlockTheSameTask() {
		this.lease.acquire(LeaseKeys.job(TASK_ID, "IMPORT"), this.properties.getLease().getResourceTtl(), "other:owner");
		FrameWire wire = attach(RUN_A);

		executeHost(RUN_A);
		finish(RUN_A);

		assertThat(FrameContract.oneOfType(wire.frames(), "tool_result")).containsEntry("outcome", ToolOutcome.OK.wire())
			.containsEntry("executed", true);
		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("终态归还 task 锁").isNull();
		assertThat(this.fake.string(LeaseKeys.job(TASK_ID, "IMPORT"))).as("别的作业类型不受影响").isNotNull();
	}

	// ── M-04（V7 下沉）：两个实例抢同一任务 —— 恰一个持有、另一个 blocked ──────

	/**
	 * 设计稿 §2.10 M-04 的进程内形态：<b>两个实例同时改同一任务 ⇒ 一胜一 RESOURCE_LOCKED</b>。
	 *
	 * <p>既有 S1–S4 都是"一个实例 + 一个外部 owner 预置语料"，本用例补的是<b>两个独立的
	 * {@link ToolResourceLocks}（各自背后是不同的 {@link LeaseService} 与 instanceId）
	 * 在同一份 Redis 上竞争</b>：进程内视图不共享时，"我拿到 / 别人持有"的判定只能来自 Redis 比对；
	 * 若视图短路（只看裸键的本地记忆），后到者会误报 ACQUIRED。
	 *
	 * <p>断言三面 = ①恰一个 ACQUIRED；②被拒者不持锁、不占任务级锁；③赢家释放后对方<b>真能</b>接手
	 * （释放是跨实例可见的）。
	 */
	@Test
	void twoInstancesContendingForTheSameTaskLeaveExactlyOneHolder() {
		ToolResourceLocks.LockHandle winner = this.locks.acquire(TASK_ID, "IMPORT", "inst-a:run-a:call-1");

		ToolResourceLocks.LockHandle loser = this.otherLocks.acquire(TASK_ID, "IMPORT", "inst-b:run-b:call-2");

		assertThat(winner.outcome()).isEqualTo(ToolResourceLocks.LockOutcome.ACQUIRED);
		assertThat(winner.created()).as("赢家拿到两把锁（任务级 + 作业级）").hasSize(2);
		assertThat(loser.outcome()).as("跨实例同任务 ⇒ 后到者被拒（不等待、不轮询）")
			.isEqualTo(ToolResourceLocks.LockOutcome.HELD_ELSEWHERE);
		assertThat(loser.isHeldElsewhere()).isTrue();
		assertThat(loser.created()).as("被拒的那次没有释放权").isEmpty();
		// 键值 = <epoch>|<owner>：owner 带实例前缀 ⇒ 同实例的不同调用也是不同 owner
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).endsWith("|inst-a:run-a:call-1");
		assertThat(this.fake.string(LeaseKeys.job(TASK_ID, "IMPORT"))).endsWith("|inst-a:run-a:call-1");

		winner.close();

		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).as("赢家释放后两把键都消失").isNull();
		assertThat(this.fake.string(LeaseKeys.job(TASK_ID, "IMPORT"))).isNull();
		try (ToolResourceLocks.LockHandle retry = this.otherLocks.acquire(TASK_ID, "IMPORT",
				"inst-b:run-b:call-3")) {
			assertThat(retry.outcome()).as("释放跨实例可见：另一实例能接手（可重试语义成立）")
				.isEqualTo(ToolResourceLocks.LockOutcome.ACQUIRED);
		}
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID))).isNull();
	}

	/**
	 * M-04 的第二条断言点：<b>锁顺序固定（先任务后作业）</b>在跨实例下仍然不给活锁留门。
	 *
	 * <p>另一实例只持<b>作业级</b>锁（任务级空闲）。本实例按固定顺序先拿任务锁、再撞作业锁 ⇒
	 * 必须就地归还刚拿到的任务锁：否则一次被拒的调用会把整个任务白占一个 {@code resource-ttl}，
	 * 期间<b>任何</b>实例连只读作业都进不来。同时钉住"作业锁带类型"（EXPORT 的锁不妨碍 PUBLISH）。
	 */
	@Test
	void fixedLockOrderAcrossInstancesLeavesNoHalfHeldTask() {
		LeaseService.Lease jobOnly = this.otherLease
			.acquire(LeaseKeys.job(TASK_ID, "EXPORT"), this.properties.getLease().getResourceTtl(),
					"inst-b:run-b:call-1")
			.lease();

		ToolResourceLocks.LockHandle blocked = this.locks.acquire(TASK_ID, "EXPORT", "inst-a:run-a:call-2");

		assertThat(blocked.outcome()).isEqualTo(ToolResourceLocks.LockOutcome.HELD_ELSEWHERE);
		assertThat(this.fake.string(LeaseKeys.task(TASK_ID)))
			.as("半途失败不得白占任务级锁（否则整任务被卡一个 resource-ttl）").isNull();
		assertThat(this.fake.string(LeaseKeys.job(TASK_ID, "EXPORT"))).endsWith("|inst-b:run-b:call-1");

		try (ToolResourceLocks.LockHandle publish = this.locks.acquire(TASK_ID, "PUBLISH",
				"inst-a:run-a:call-3")) {
			assertThat(publish.outcome()).as("导出锁不妨碍发布（作业锁带类型）")
				.isEqualTo(ToolResourceLocks.LockOutcome.ACQUIRED);
		}
		this.otherLease.isReleased(jobOnly);
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private void seedRun(String runId) {
		RunSnapshot snapshot = this.store.seedRun(runId, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, null).toMap());
		this.store.save(snapshot);
	}

	private static LaunchResult launchResult(ExportJobInput input, long jobId) {
		Job job = new Job();
		job.setId(jobId);
		job.setTaskId(TASK_ID);
		job.setJobType(Job.JobType.EXPORT);
		job.setStatus(Job.JobStatus.RUNNING);
		return new LaunchResult(job, input, false);
	}

	private static String hostCallId(String runId) {
		return ExportStartForm.toolCallId(runId, TASK_ID);
	}

	private PendingToolCall hostPending(String runId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(hostCallId(runId));
		pending.setName(AiToolNames.START_EXPORT);
		pending.setType("function");
		pending.setArguments(taskArgs());
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setHostIssued(true);
		this.store.putPending(runId, pending);
		return pending;
	}

	private String executeHost(String runId) {
		return this.manager.resolvePending(runId, prompt(runId), hostPending(runId));
	}

	private FrameWire attach(String runId) {
		SseChatEmitter out = this.registry.of(runId);
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);
		return wire;
	}

	private void finish(String runId) {
		this.registry.of(runId).done(Map.of(), "deepseek-flash", Map.of("cancelled", false));
	}

	private static String taskArgs() {
		return "{\"taskId\":" + TASK_ID + "}";
	}

	private Prompt prompt(String runId) {
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolContext(Map.of("runId", runId, "sessionId", SESSION_ID))
			.build();
		return new Prompt(List.of(new UserMessage("继续启动导出")), options);
	}

}
