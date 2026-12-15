package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 挂起态 TTL 的<b>读侧续期</b>唯一入口 {@link RunStore#touchActiveRun}（B23L1 批②a · 方案第 10 条）。
 *
 * <h2>为什么要有这个入口</h2>
 * 批②b 起，挂起线程不再被假设一定活着（多实例下挂起在 A、读取/决策落在 B）。"谁把卡的后台数据
 * 养着"因此从"挂起线程的心跳"改为"任何实例的读/决策都 touch 一次"。入口必须<b>自带终态判据</b>：
 * 已终态（或快照已消失）的轮绝不续期 —— 否则删掉的轮会被读侧重新养出一堆孤儿键。
 *
 * <p>红线：心跳本体 {@link RunStore#renewSuspensionTtl} 不动（{@code RunStoreSlidingTtlTest}
 * 断言它的 5 个键都续到），本方法在它之上再叠会话索引与新键族。
 */
class RunStoreTouchTest {

	private static final String SESSION_ID = "s-touch";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "touch");

	private static final String RUN_KEY;

	private static final String SESSION_KEY = RunStore.SESSION_CURRENT_PREFIX + SESSION_ID;

	private static final Duration SESSION_TTL = Duration.ofHours(26);

	static {
		// run 键由当前身份拼出：只在类初始化期间短暂建立作用域，算完立即关闭。
		// 不关闭会把 1/101 留在测试线程上，污染同一 JVM 内后续所有身份敏感测试。
		try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
				com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
			RUN_KEY = RunStore.runScopedKey(RunStore.RUN_PREFIX, RUN_ID);
		}
	}

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final LeaseService lease = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-a");

	private final RunStore store = new RunStore(this.fake.redis, this.properties, this.lease);

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void seed() {
		// 键按当前身份拼出。作用域只覆盖本用例，用例结束立即关闭 ——
		// 类初始化期开一个永不关闭的作用域会把 1/101 泄漏给同一 JVM 内后续测试。
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setCreatedAtMs(System.currentTimeMillis());
		this.store.save(snapshot);
	}

	@AfterEach
	void closeIdentity() {
		this.identity.close();
	}

	/** T1'：挂起态 touch ⇒ 快照键族 + 会话索引 + 契约位键族全部续满一个 session-ttl。 */
	@Test
	void touchingASuspendedRunRenewsBothKeyFamilies() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(snapshot);
		// 待决条目、req 位、decided guard 都已在（挂起期的真实形态）
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-1");
		pending.setName("start_import");
		this.store.putPending(RUN_ID, pending);
		this.store.markRequestEmitted(RUN_ID, "call-1", 1_000L);
		this.store.tryRecordDecision(RUN_ID, "call-2", PendingToolCall.APPROVED);
		// fence 键（M1）：它若先于快照过期，下一次 fence 写会把号"推回去"，fencing 的单调前提就破了
		this.fake.strings.put(this.store.fenceKey(RUN_ID), "7");
		// 把所有 TTL 打回 1s：之后只要被续期就会回到 24h
		this.fake.expiries.replaceAll((key, value) -> Duration.ofSeconds(1));

		assertThat(this.store.touchActiveRun(RUN_ID)).as("挂起态 ⇒ 续期").isTrue();

		assertThat(this.fake.expiry(RUN_KEY)).as("快照按 runDeadline+5min 上限续期")
			.isBetween(Duration.ofMinutes(64), Duration.ofMinutes(65));
		assertThat(this.fake.expiry(this.store.pendingKey(RUN_ID))).as("待决条目").isEqualTo(SESSION_TTL);
		assertThat(this.fake.expiry(this.store.sessionCurrentKey(SESSION_ID))).as("session → current 索引").isEqualTo(SESSION_TTL);
		assertThat(this.fake.expiry(this.store.reqKey(RUN_ID))).as("req 位（L0 契约位）").isEqualTo(SESSION_TTL);
		assertThat(this.fake.expiry(this.store.decidedKey(RUN_ID))).as("decided guard").isEqualTo(SESSION_TTL);
		assertThat(this.fake.expiry(this.store.runLeaseEpochKey(RUN_ID)))
			.as("per-run 取号计数器（与 fence 同面：号一旦比 fence 先过期，新租约会被残留 fence 拒死）")
			.isEqualTo(SESSION_TTL);
		assertThat(this.fake.expiry(this.store.fenceKey(RUN_ID))).as("fence（M1：与快照同寿）")
			.isEqualTo(SESSION_TTL);
	}

	/** T4：终态或快照缺失 ⇒ 不续期（读侧不得复活已收尾的轮）。 */
	@Test
	void terminalOrMissingRunIsNotRenewed() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.DONE);
		this.store.save(snapshot);
		this.fake.expiries.replaceAll((key, value) -> Duration.ofSeconds(5));

		assertThat(this.store.touchActiveRun(RUN_ID)).as("终态 ⇒ 不续").isFalse();
		assertThat(this.fake.expiry(RUN_KEY)).as("终态的快照 TTL 不被读侧续期").isEqualTo(Duration.ofSeconds(5));
		assertThat(this.fake.expiry(this.store.pendingKey(RUN_ID))).isNull();

		assertThat(this.store.touchActiveRun(TestRunIds.of(SESSION_ID, "touch-missing")))
			.as("快照缺失 ⇒ 不续").isFalse();
	}

	/**
	 * <b>I5：读侧 touch 只在"等人类"状态写活动锚点</b>。
	 *
	 * <p>为什么必须分状态：{@code ai:activity} 是僵尸判据的输入。若 RUNNING 也被读侧刷新，
	 * "界面一直轮询、进程里的轮其实已卡死"就会被永远养年轻 —— 读侧续期（TTL）与"业务在前进"
	 * 是两件事，不能混。SUSPENDED（等人）没有业务帧，读侧 touch 才是"还有人管"的合法证据。
	 */
	@Test
	void runningRoundIsNotKeptYoungByReadSideTouches() {
		this.fake.strings.put(this.store.activityKey(RUN_ID), "7000");

		assertThat(this.store.touchActiveRun(RUN_ID)).isTrue();

		assertThat(this.store.lastActivityAtMs(RUN_ID))
			.as("RUNNING：读侧只续 TTL，不得刷新业务活动锚点").isEqualTo(7000L);
	}

	@Test
	void suspendedRoundReadSideTouchRefreshesTheActivityAnchor() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(snapshot);
		this.fake.strings.put(this.store.activityKey(RUN_ID), "7000");
		long before = System.currentTimeMillis();

		assertThat(this.store.touchActiveRun(RUN_ID)).isTrue();

		assertThat(this.store.lastActivityAtMs(RUN_ID))
			.as("SUSPENDED（等人）：读/决策/重挂就是'还有人管'的证据").isGreaterThanOrEqualTo(before);
	}

	/**
	 * 超时面治理批① 第 11 项：取消信号并入读侧续期面（用户裁：取消信号随会话共亡）。
	 *
	 * <p>原状态：{@code ai:cancel:} 的 TTL 自己算（{@code total-budget × 2 = 600s}）且<b>不在任何
	 * 续期点</b> —— 一次 15 分钟的挂起就能让取消标志先于会话消失。
	 */
	@Test
	void touchingAlsoRenewsTheCancelFlag() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(snapshot);
		this.fake.strings.put(CancellationRegistry.CANCEL_PREFIX + RUN_ID, "inst-a");
		this.fake.expiries.replaceAll((key, value) -> Duration.ofSeconds(1));

		assertThat(this.store.touchActiveRun(RUN_ID)).isTrue();

		assertThat(this.fake.expiry(CancellationRegistry.cancelKey(RUN_ID)))
			.as("取消标志与会话同寿（原 600s、且不在续期面）")
			.isEqualTo(SESSION_TTL);
	}

	/** T4 重载：传快照的入口省掉一次快照读（调用方刚从 Redis 读到它）。 */
	@Test
	void snapshotOverloadSkipsTheSnapshotRead() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(snapshot);
		this.fake.resetCounters();

		assertThat(this.store.touchActiveRun(snapshot)).isTrue();

		assertThat(this.fake.getCount(RUN_KEY)).as("重载入口不得再读一次快照").isZero();
		assertThat(this.fake.expiry(RUN_KEY)).isBetween(Duration.ofMinutes(64), Duration.ofMinutes(65));
	}

	// ── M-10（V7 下沉）：跨实例读侧续期 + 压缩时钟 ─────────────────────────

	/**
	 * 设计稿 §2.10 M-10 的进程内形态：<b>挂起 30 分钟（压缩时钟）不掉卡，读侧续期不依赖挂起线程</b>。
	 *
	 * <p>多实例下"养着这张卡"的线程可能早已不在（挂起在 A、刷新后的读取落在 B，A 的等待线程随进程
	 * 重启消失）。本用例把时间压到 40 分钟一档，用<b>可控时钟</b>推进而不是 sleep：
	 * <ol>
	 * <li>挂起现场写入后<b>没有任何心跳</b>，30 分钟时键仍在（不被提前过期）；</li>
	 * <li>另一实例（读侧，即 {@code GET /runs/current} 的调用点）touch 一次 ⇒ 续满；</li>
	 * <li>再走到累计 175 分钟：已超对照轮的<b>内容 TTL</b>（40 分钟口子 + 固定 2h 宽限 = 2h40m，
	 *     到 160 分钟到期），但被读侧续过的轮（30 分钟时续满，到 190 分钟到期）仍活着 ——
	 *     证明确实是读侧续期救的这一轮，不是时钟没走。</li>
	 * </ol>
	 */
	@Test
	void anotherInstancesReadKeepsASuspensionAliveAcrossAPausedClock() {
		String controlRunId = TestRunIds.of("s-touch-control", "touch-control");
		this.properties.setSessionTtl(Duration.ofMinutes(40));
		RunSnapshot suspended = this.store.get(RUN_ID);
		suspended.setStatus(RunSnapshot.SUSPENDED);
		suspended.setCreatedAtMs(System.currentTimeMillis()
				- Duration.ofMinutes(30).toMillis());
		this.store.save(suspended);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-1");
		pending.setName("start_import");
		this.store.putPending(RUN_ID, pending);
		// 对照轮：同样的 40 分钟寿命，但没有任何实例读它
		RunSnapshot control = new RunSnapshot();
		control.setTenantId(1L);
		control.setUserId(101L);
		control.setModelId("test-model");
		control.setRunId(controlRunId);
		control.setSessionId("s-touch-control");
		control.setStatus(RunSnapshot.SUSPENDED);
		this.store.save(control);

		// 压缩时钟：挂起 30 分钟，期间<b>没有</b>任何心跳线程
		this.fake.advanceTime(Duration.ofMinutes(30));

		assertThat(this.store.get(RUN_ID)).as("挂起 30 分钟不被提前过期").isNotNull();
		RunStore readerInstance = new RunStore(this.fake.redis, this.properties);
		assertThat(readerInstance.touchActiveRun(RUN_ID)).as("另一实例的读侧续期（/runs/current 的调用点）")
			.isTrue();

		// run 记录本身受 runDeadline+5min（65 分钟）硬上限约束，读侧续期只能续到该 deadline。
		assertThat(this.fake.expiry(RUN_KEY)).isBetween(Duration.ofMinutes(34), Duration.ofMinutes(35));
		// 再走到累计 66 分钟：run 记录按 deadline+5min 到期（读侧续期也不能越过），但挂起卡后台数据
		// 仍靠 30 分钟时的读侧续期活着（内容 TTL 2h40m）。
		this.fake.advanceTime(Duration.ofMinutes(36));

		assertThat(this.store.get(RUN_ID)).as("run 记录受 runDeadline+5min 上限约束").isNull();
		assertThat(this.store.get(controlRunId)).as("对照：无人读的轮同样按 run 记录上限到期").isNull();
		assertThat(this.store.pendings(RUN_ID)).as("卡的后台数据靠读侧续期活着，不依赖挂起线程").isNotEmpty();
	}

}
