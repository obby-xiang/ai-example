package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.springframework.ai.chat.prompt.Prompt;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 批次8B / Task 12 Step 3：<b>运行期低频死轮扫描</b>。
 *
 * <p>
 * 扫描不是第二套判据：候选清单仍取 {@link ResumeService#listRunsForRecoveryAfter(int, long, String)}
 * （启动扫描同一份"发现态"），
 * "有没有人管"仍取 {@link RunLiveness#isDead}（会话门放行 / 重挂自愈同一份活度判据），
 * 判死窗口仍取 {@code app.ai.resume.zombie-age}（180s，<b>不放宽</b>）。
 *
 * <p>
 * 三面必须同时成立，缺一条都会出事：
 * <ul>
 * <li><b>活跃不接管</b>：有租约、本进程有活订阅、业务活动仍在窗口内 ⇒ 一跳都不动（否则同一轮双执行，
 * 第二遍是新的模型请求 + 新的工具副作用）；</li>
 * <li><b>挂起已决、无驱动才接管</b>：SUSPENDED 且待决条目全部结算、业务活动已超龄 ⇒ 交给同一条
 * 续跑路径（决策不能停在"批准了但没人执行"）；仍 {@code PENDING} 的外部项一律不碰（不绕开人审）；</li>
 * <li><b>终态不复活</b>：DONE / FAILED / CANCELLED 不因"超龄"被重新驱动（失败现场与完成事实不得改写）。</li>
 * </ul>
 */
@SuppressWarnings("unchecked")
class StartupResumeRunnerRuntimeSweepTest {

	private static final String RUN_ACTIVE = "run-sweep-active";

	private static final String RUN_PARKED = "run-sweep-parked";

	private static final String RUN_FAILED = "run-sweep-failed";

	private static final String RUN_ZOMBIE = "run-sweep-zombie";

	private static final String RUN_CANCELLED = "run-sweep-cancelled";

	private static final String RUN_PENDING = "run-sweep-pending";

	private static final Duration STALE = Duration.ofMinutes(10);

	/** 僵尸窗口内（150s < 180s）：最长合法静默 + 余量都在里面的活轮。 */
	private static final Duration INSIDE_WINDOW = Duration.ofSeconds(150);

	/** 本组语料都带归属（生产里的活轮恒如此）；无身份 legacy 轮的扫描口径另见 {@code StartupResumeLegacyNoIdentityTest}。 */
	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private final AiProperties properties = sweepProperties();

	/**
	 * 构造期按"启动扫描/运行期扫描任一开关"决定是否创建调度器；本类要测运行期开关的启停，
	 * 先用启动扫描开关把调度器带起来，再在用例里逐项切换 runtime 开关。
	 */
	private static AiProperties sweepProperties() {
		AiProperties props = new AiProperties();
		props.getResume().setOnStartup(true);
		return props;
	}

	/**
	 * 运行期扫描的候选清单来自"到期索引"（{@link RunStore#recoveryDueRecordsAfter}）：真实现是
	 * Redis ZSET，本替身没有 Redis，按同一口径（非终态 + due = updatedAt + zombie-age）从进程内
	 * 快照生成一页。只替换发现面；判定、续跑、取消收尾仍走生产管线。
	 */
	private final InMemoryRunStore store = new InMemoryRunStore() {

		@Override
		public List<RunStore.RecoveryCandidate> recoveryDueRecordsAfter(long nowMs, long afterDueAtMs,
				String afterMember, int limit) {
			long zombieAgeMs = StartupResumeRunnerRuntimeSweepTest.this.properties.getResume().getZombieAge()
				.toMillis();
			List<RunStore.RecoveryCandidate> page = new ArrayList<>();
			for (RunKeyScope.IndexRef ref : allRunRecords()) {
				RunSnapshot snapshot = get(ref.runId(), ref.tenantId(), ref.userId());
				if (snapshot == null || RunSnapshot.isTerminal(snapshot.getStatus())) {
					continue;
				}
				long dueAtMs = Math.max(0L, snapshot.getUpdatedAtMs()) + zombieAgeMs;
				if (dueAtMs > nowMs) {
					continue;
				}
				if (afterMember != null
						&& (dueAtMs != afterDueAtMs || ref.member().compareTo(afterMember) <= 0)) {
					continue;
				}
				page.add(new RunStore.RecoveryCandidate(ref, dueAtMs, ref.member()));
			}
			page.sort(Comparator.comparingLong(RunStore.RecoveryCandidate::dueAtMs)
				.thenComparing(candidate -> candidate.ref().member()));
			return page.size() > limit ? page.subList(0, limit) : page;
		}
	};

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final SessionGate sessionGate = mock(SessionGate.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ResumeService service = new ResumeService(this.store, mock(RunRegistry.class), this.codec,
			this.chatService, this.toolCallingManager, this.executor,
			this.properties, this.cancellations, new ToolResultLimiter(this.properties));

	private final AiAvailability availability = mock(AiAvailability.class);

	private final StartupResumeRunner runner = new StartupResumeRunner(this.service, this.store, this.properties,
			this.availability);

	@BeforeEach
	void setUp() {
		when(this.availability.isAvailable()).thenReturn(true);
		when(this.sessionGate.acquire(anyString(), anyString(), anyString())).thenReturn(null);
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
		when(this.chatService.buildResumedPrompt(anyString(), anyString(), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.toolCallingManager.resolvePending(anyString(), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("作业正在执行");
		ReflectionTestUtils.setField(this.service, "sessionGate", this.sessionGate);
	}

	/**
	 * 聚焦用例：同一拍里放三种现场，只有"挂起已决 + 无驱动 + 超龄"那一轮被接管。
	 *
	 * <p>候选清单来自到期索引：窗口内的活轮与终态轮<b>根本不进候选</b>（比"进了再跳过"更强），
	 * 因此这里断言它们不在 resumed/skipped 里，且状态与写入时刻一字节不动。
	 */
	@Test
	void sweepTakesOverOnlyDeadParkedRunAndLeavesActiveAndTerminalAlone() {
		RunSnapshot active = seed(RUN_ACTIVE, RunSnapshot.RUNNING, Duration.ZERO);
		RunSnapshot parked = seed(RUN_PARKED, RunSnapshot.SUSPENDED, STALE);
		RunSnapshot failed = seed(RUN_FAILED, RunSnapshot.FAILED, STALE);
		long activeUpdatedAt = active.getUpdatedAtMs();
		long failedUpdatedAt = failed.getUpdatedAtMs();

		Map<String, Object> report = this.runner.sweep();

		assertThat(report).containsEntry("swept", true);
		assertThat(report).as("到期索引只收非终态且已过判死窗口的轮").containsEntry("candidates", 1);
		assertThat(resumedRunIds(report)).containsExactly(RUN_PARKED);
		assertThat(resumedOutcomes(report)).containsEntry(RUN_PARKED, "ACCEPTED");
		assertThat(resumed(report).get(0)).containsEntry("zombieTakeover", false);
		assertThat(skippedReasons(report)).doesNotContainKeys(RUN_ACTIVE, RUN_FAILED);
		assertThat(active.getStatus()).as("活跃轮不得被接管/改写").isEqualTo(RunSnapshot.RUNNING);
		assertThat(active.getUpdatedAtMs()).as("活跃轮不得被写").isEqualTo(activeUpdatedAt);
		assertThat(failed.getStatus()).as("失败终态不复活").isEqualTo(RunSnapshot.FAILED);
		assertThat(failed.getUpdatedAtMs()).as("失败终态不得被改写").isEqualTo(failedUpdatedAt);
		assertThat(parked.getStatus()).as("接管后转 RUNNING（交给续跑路径）").isEqualTo(RunSnapshot.RUNNING);
	}

	/** 僵尸 RUNNING（超龄、无租约、无活订阅）且有正常待决工具事实 → 带 {@code forceTakeover} 走既有接管分支。 */
	@Test
	void sweepTakesOverZombieRunningRoundWithTakeoverFlag() {
		seedZombieWithNormalPending();

		Map<String, Object> report = this.runner.sweep();

		assertThat(resumedRunIds(report)).containsExactly(RUN_ZOMBIE);
		assertThat(resumedOutcomes(report)).containsEntry(RUN_ZOMBIE, "ACCEPTED");
		assertThat(((List<Map<String, Object>>) report.get("resumed")).get(0))
			.containsEntry("zombieTakeover", true);
	}

	/** 僵尸 RUNNING 超龄但没有任何可证明的 inFlight/pending 事实：启动/运行期恢复也必须收敛为 STATE_UNKNOWN，不交棒。 */
	@Test
	void sweepFailsClosedZombieRunningWithoutEvidenceAsStateUnknown() {
		seed(RUN_ZOMBIE, RunSnapshot.RUNNING, STALE);

		Map<String, Object> report = this.runner.sweep();

		assertThat(resumedRunIds(report)).containsExactly(RUN_ZOMBIE);
		assertThat(resumedOutcomes(report)).containsEntry(RUN_ZOMBIE, "STATE_UNKNOWN");
		org.mockito.Mockito.verify(this.executor, org.mockito.Mockito.never()).execute(any(Runnable.class));
		assertThat(this.store.get(RUN_ZOMBIE).getStatus()).isEqualTo(RunSnapshot.RUNNING);
	}

	/** 窗口内（150s）的 RUNNING 仍是活轮：扫码不得借"低频"之名缩短 180s（到期时刻未到 ⇒ 不进候选）。 */
	@Test
	void sweepDoesNotShortenTheZombieWindow() {
		seed(RUN_ACTIVE, RunSnapshot.RUNNING, INSIDE_WINDOW);

		Map<String, Object> report = this.runner.sweep();

		assertThat(report).containsEntry("candidates", 0);
		assertThat(resumedRunIds(report)).isEmpty();
		assertThat(((Number) report.get("zombieAgeMs")).longValue())
			.as("判死窗口必须仍是配置值（180s）")
			.isEqualTo(Duration.ofSeconds(180).toMillis());
	}

	/** 租约在别人手里 = "有人在管"：即使业务活动超龄也不接管。 */
	@Test
	void sweepDoesNotTakeOverWhenTheLeaseIsHeldElsewhere() {
		seed(RUN_ZOMBIE, RunSnapshot.RUNNING, STALE);
		LeaseService leases = mock(LeaseService.class);
		// 判死路径用的是严格读取口（F4）：isHeld 吞异常的口径只留给对账。
		when(leases.isHeldStrict(anyString())).thenReturn(true);
		this.store.useLeaseFacility(leases);

		Map<String, Object> report = this.runner.sweep();

		assertThat(resumedRunIds(report)).isEmpty();
		assertThat(skippedReasons(report)).containsEntry(RUN_ZOMBIE, "ACTIVE");
	}

	@Test
	void unavailableScanLeaseDefersWithoutSideEffectsAndRecoversNextTick() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		LeaseService leases = new LeaseService(fake.redis, this.properties, new FakeRenewScheduler(), "inst-scan") {
			private boolean first = true;

			@Override
			public AcquireResult acquire(String key, Duration ttl, String owner) {
				if (this.first) {
					this.first = false;
					return new AcquireResult(AcquireOutcome.UNAVAILABLE, null);
				}
				return super.acquire(key, ttl, owner);
			}
		};
		this.store.useLeaseFacility(leases);
		seedZombieWithNormalPending();

		Map<String, Object> unavailable = this.runner.sweep();

		assertThat(unavailable).containsEntry("deferred", true)
			.containsEntry("reason", com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE)
			.containsEntry("candidates", 0);
		assertThat(resumedRunIds(unavailable)).isEmpty();
		org.mockito.Mockito.verify(this.executor, org.mockito.Mockito.never()).execute(any(Runnable.class));

		Map<String, Object> recovered = this.runner.sweep();

		assertThat(recovered).doesNotContainKey("deferred");
		assertThat(resumedRunIds(recovered)).containsExactly(RUN_ZOMBIE);
		assertThat(resumedOutcomes(recovered)).containsEntry(RUN_ZOMBIE, "ACCEPTED");
	}

	@Test
	void acquiredNullScanLeaseDefersAndReleasesTheScanGateForRecovery() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		LeaseService leases = new LeaseService(fake.redis, this.properties, new FakeRenewScheduler(), "inst-scan") {
			private boolean first = true;

			@Override
			public AcquireResult acquire(String key, Duration ttl, String owner) {
				if (this.first) {
					this.first = false;
					return new AcquireResult(AcquireOutcome.ACQUIRED, null, true);
				}
				return super.acquire(key, ttl, owner);
			}
		};
		this.store.useLeaseFacility(leases);
		seedZombieWithNormalPending();

		Map<String, Object> unavailable = this.runner.sweep();

		assertThat(unavailable).containsEntry("deferred", true)
			.containsEntry("reason", com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE)
			.containsEntry("candidates", 0);
		assertThat(resumedRunIds(unavailable)).isEmpty();
		org.mockito.Mockito.verify(this.executor, org.mockito.Mockito.never()).execute(any(Runnable.class));

		Map<String, Object> recovered = this.runner.sweep();

		assertThat(recovered).doesNotContainKey("deferred");
		assertThat(resumedRunIds(recovered)).containsExactly(RUN_ZOMBIE);
		assertThat(resumedOutcomes(recovered)).containsEntry(RUN_ZOMBIE, "ACCEPTED");
	}

	/**
	 * 取消旗标与未决外部输入都优先于"超龄"：一个不复活、一个不绕开人审。
	 *
	 * <p>F3 起取消旗标不再等于"跳过"：非终态时扫描会尝试一次取消收尾
	 * （{@code cancelConfirmed}）；本用例的收尾设施是桩（终帧判据不可知），故落定在
	 * {@code CANCEL_*} 跳过项 —— 关键是<b>没有被续跑</b>，也没有被驱动。
	 */
	@Test
	void sweepSkipsCancelledAndPendingUnresolvedRuns() {
		seed(RUN_CANCELLED, RunSnapshot.SUSPENDED, STALE);
		seed(RUN_PENDING, RunSnapshot.SUSPENDED, STALE);
		when(this.cancellations.cancelState(RUN_CANCELLED))
			.thenReturn(CancellationRegistry.CancelState.CANCELLED);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("tc-sweep-1");
		pending.setName("confirm_publish");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		this.store.seedPending(RUN_PENDING, pending);

		Map<String, Object> report = this.runner.sweep();

		assertThat(resumedRunIds(report)).doesNotContain(RUN_CANCELLED, RUN_PENDING);
		assertThat(skippedReasons(report)).containsEntry(RUN_PENDING, "PENDING_UNRESOLVED");
		assertThat(skippedReasons(report).getOrDefault(RUN_CANCELLED, ""))
			.as("取消轮不再被记成 CANCELLED 跳过：它必须进入取消收尾（结果可能是 CANCEL_*）")
			.startsWith("CANCEL_");
		assertThat(this.store.get(RUN_CANCELLED).getStatus()).as("取消收尾失败也不得因此驱动").isEqualTo(
				RunSnapshot.SUSPENDED);
	}

	/** 定时器：开关关掉不注册、启动后可停（{@code @PreDestroy} 走同一入口）。 */
	@Test
	void sweepTimerHonoursTheSwitchAndStopsOnShutdown() {
		this.properties.getResume().setRuntimeSweepEnabled(false);
		this.runner.startRuntimeSweep();
		assertThat(this.runner.isRuntimeSweepRunning()).as("开关关闭时不注册定时器").isFalse();

		this.properties.getResume().setRuntimeSweepEnabled(true);
		this.properties.getResume().setRuntimeSweepInterval(Duration.ofMinutes(5));
		this.runner.startRuntimeSweep();
		assertThat(this.runner.isRuntimeSweepRunning()).isTrue();

		this.runner.stopRuntimeSweep();
		assertThat(this.runner.isRuntimeSweepRunning()).as("应用停机/显式停止后不得留线程").isFalse();
	}

	/**
	 * 铺一轮：归属 + 状态 + 消息历史 + 业务活动锚点（活动年龄决定"活/死"）。
	 *
	 * <p>运行期键一律带身份（{@code RunStore#runLeaseKey} 等按当前上下文拼键），因此铺现场必须在
	 * 本轮身份作用域内执行；扫描线程本身无身份，按记录身份逐条恢复。
	 */
	private RunSnapshot seed(String runId, String status, Duration businessAge) {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
			RunSnapshot snapshot = this.store.create(runId, "s-" + runId, AiContext.empty(), List.of(),
					this.codec, null, "sweep-test-model", new RunSnapshot.FrozenParams(null, null, 4096, false));
			// 归属显式铺：扫描按记录身份推进（任意 long 值均有效）
			snapshot.setTenantId(TENANT_ID);
			snapshot.setUserId(USER_ID);
			snapshot.setStatus(status);
			snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("继续"))));
			// save() 会把 updatedAtMs 刷成当下 —— 超龄现场必须在保存<b>之后</b>铺
			this.store.save(snapshot);
			long atMs = System.currentTimeMillis() - businessAge.toMillis();
			snapshot.setUpdatedAtMs(atMs);
			this.store.appendEvent(runId, Map.of("type", "tool_start", "seq", 1L, "atMs", atMs));
			return snapshot;
		}
	}

	/** 超龄 RUNNING 但带正常待决工具（inFlight + pending 可证明运行事实）。 */
	private RunSnapshot seedZombieWithNormalPending() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
			RunSnapshot snapshot = seed(RUN_ZOMBIE, RunSnapshot.RUNNING, STALE);
			PendingToolCall pending = new PendingToolCall();
			pending.setToolCallId("tc-sweep-zombie-1");
			pending.setName("check_job_status");
			pending.setType("function");
			pending.setKind(PendingToolCall.KIND_BACKEND);
			pending.setStatus(PendingToolCall.PENDING);
			snapshot.setInFlightToolCalls(new ArrayList<>(List.of(pending)));
			this.store.save(snapshot);
			this.store.seedPending(RUN_ZOMBIE, pending);
			snapshot.setUpdatedAtMs(System.currentTimeMillis() - STALE.toMillis());
			return snapshot;
		}
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> resumed(Map<String, Object> report) {
		return (List<Map<String, Object>>) report.getOrDefault("resumed", List.of());
	}

	private static List<String> resumedRunIds(Map<String, Object> report) {
		return resumed(report).stream().map(item -> String.valueOf(item.get("runId"))).toList();
	}

	private static Map<String, String> resumedOutcomes(Map<String, Object> report) {
		Map<String, String> out = new LinkedHashMap<>();
		for (Map<String, Object> item : resumed(report)) {
			out.put(String.valueOf(item.get("runId")), String.valueOf(item.get("outcome")));
		}
		return out;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, String> skippedReasons(Map<String, Object> report) {
		Map<String, String> out = new LinkedHashMap<>();
		for (Map<String, Object> item : (List<Map<String, Object>>) report.getOrDefault("skipped", List.of())) {
			out.put(String.valueOf(item.get("runId")), String.valueOf(item.get("reason")));
		}
		return out;
	}

}
