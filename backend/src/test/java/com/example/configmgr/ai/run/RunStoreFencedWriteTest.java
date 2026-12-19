package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link RunStore#save} 的 fence 写（B23L1 批②a / 设计稿 §2.2 · 方案第 9 条）。
 *
 * <h2>为什么要 fence</h2>
 * 续跑权主人换了以后，旧主人手里那条"我还在跑"的写回不能再落库 —— 否则新主人刚推进的状态
 * 会被旧主人用陈旧视图覆盖（Camunda INVALID_STATE 同型）。fence = {@code ai:fence:run:<runId>}
 * 记"已落库的最大 epoch"，写入要求 {@code fence ≤ 本次 epoch}，并在同一步把 fence 推到本次 epoch。
 *
 * <p><b>红线 E3</b>：<b>不持租</b>（epoch = 0）时不得被 fence 写拒之门外 —— 单实例/降级路径的
 * 既有语义（同一个快照键、内容 TTL 26h、无 fence 键）一点不变，快照写仍照落；只是非取消状态改为过一次
 * 单键取消守卫 Lua（{@code TERMINAL_SET_IF_NOT_CANCELLED}），"无租约不拒写"仍是对"租约设施故障
 * 即全面停写"的拒绝。
 */
class RunStoreFencedWriteTest {

	static {
		// 类初始化即计算 run 键：先建立身份作用域，避免静态初始化阶段被 fail-closed 拒绝。
		com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	private static final String RUN_ID = "run-fence";

	private static final String RUN_KEY = RunStore.runScopedKey(RunStore.RUN_PREFIX, RUN_ID);

	private static final String FENCE_KEY = RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, RUN_ID);

	private static final String LEASE_KEY = RunStore.runScopedKey(RunStore.LEASE_RUN_PREFIX, RUN_ID);

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final LeaseService leaseA = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-a");

	private final LeaseService leaseB = new LeaseService(this.fake.redis, this.properties, new FakeRenewScheduler(),
			"inst-b");

	private final RunStore storeA = new RunStore(this.fake.redis, this.properties, this.leaseA);

	private final RunStore storeB = new RunStore(this.fake.redis, this.properties, this.leaseB);

	private ListAppender<ILoggingEvent> appender;

	@BeforeEach
	void attachLogAppender() {
		this.appender = new ListAppender<>();
		this.appender.start();
		((Logger) LoggerFactory.getLogger(RunStore.class)).addAppender(this.appender);
		seedRunning();
	}

	@AfterEach
	void detachLogAppender() {
		((Logger) LoggerFactory.getLogger(RunStore.class)).detachAppender(this.appender);
	}

	/** E1：持租写成功，fence 推进到本次 epoch，fence 键 TTL 随快照。 */
	@Test
	void fencedWriteSucceedsAndPushesTheFence() {
		LeaseService.Lease lease = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot snapshot = load();
		snapshot.setStatus(RunSnapshot.SUSPENDED);

		this.storeA.save(snapshot);

		assertThat(this.fake.string(FENCE_KEY)).as("fence 推到本次 epoch").isEqualTo(String.valueOf(lease.epoch()));
		assertThat(load().getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(load().getRunEpoch()).as("快照记下写入者的 epoch").isEqualTo(lease.epoch());
		assertThat(this.fake.expiry(FENCE_KEY)).as("fence 键 TTL 随快照（内容 TTL 26h）").isEqualTo(Duration.ofHours(26));
	}

	/** E2：陈旧 epoch 写被拒 —— Redis 原值不变，且留 STALE_EPOCH 日志。 */
	@Test
	void staleEpochWriteIsRejectedAndTheStoredValueIsUntouched() {
		// A 抢到第一任租约并写了一次（fence=1）
		this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot byA = load();
		byA.setStatus(RunSnapshot.SUSPENDED);
		this.storeA.save(byA);

		// 租约 TTL 到点（A 死了/停顿了），B 抢到第二任并推进：fence=2
		this.fake.dropKey(LEASE_KEY);
		LeaseService.Lease leaseB = this.storeB.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot byB = load();
		byB.setStatus(RunSnapshot.DONE);
		byB.setFinalText("by-b");
		this.storeB.save(byB);
		assertThat(this.fake.string(FENCE_KEY)).isEqualTo(String.valueOf(leaseB.epoch()));
		assertThat(this.storeA.heldRunEpoch(RUN_ID)).as("A 仍以为自己持第一任").isEqualTo(1L);

		// A 用陈旧 epoch 写回：必须被拒
		RunSnapshot staleByA = load();
		staleByA.setStatus(RunSnapshot.FAILED);
		staleByA.setFinalText("by-a");
		this.storeA.save(staleByA);

		RunSnapshot stored = load();
		assertThat(stored.getStatus()).as("陈旧写不得覆盖新主人的状态").isEqualTo(RunSnapshot.DONE);
		assertThat(stored.getFinalText()).isEqualTo("by-b");
		assertThat(this.fake.string(FENCE_KEY)).as("被拒的写不得推进 fence").isEqualTo(String.valueOf(leaseB.epoch()));
		assertThat(this.appender.list).as("拒绝必须可观测（STALE_EPOCH）")
				.anySatisfy(event -> assertThat(event.getFormattedMessage()).contains("STALE_EPOCH"));
	}

	/**
	 * F2：持租 fenced 写成功后不得再执行 plain 重写。
	 *
	 * <p>缺陷形态：{@code isPersistInScope} 的条件在 {@code persistFenced} 成功时进入 {@code else}，
	 * 于是 fenced 写（已在同一脚本内落快照 + fence + 状态键）之后又执行一次无 fence 的 plain 写，
	 * 并在同一条路径上触发 {@code lease-less write} 告警 —— 持租轮的首笔写就会 WARN，
	 * 且旧视图有机会覆盖接管者刚写入的新 JSON。
	 *
	 * <p>红线：fenced 成功只允许这一条写脚本、写后联动只执行一次；{@code epoch==0} 的 plain 路径不变。
	 */
	@Test
	void fencedSuccessDoesNotPlainRewrite() {
		LeaseService.Lease lease = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		this.fake.scriptBodies.clear();
		this.appender.list.clear();

		RunSnapshot snapshot = load();
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setFinalText("fenced-only");
		this.storeA.save(snapshot);

		List<String> snapshotWrites = this.fake.scriptBodies.stream()
			.filter(body -> body.contains(FakeLeaseRedis.FENCED_TERMINAL_SET_MARK)
					|| body.contains(FakeLeaseRedis.TERMINAL_SET_IF_NOT_CANCELLED_MARK))
			.map(body -> body.contains(FakeLeaseRedis.FENCED_TERMINAL_SET_MARK) ? "fenced" : "plain")
			.toList();
		long fenced = snapshotWrites.stream().filter("fenced"::equals).count();
		long plain = snapshotWrites.stream().filter("plain"::equals).count();
		long sessionRunsRegistrations = this.fake.scriptBodies.stream()
			.filter(body -> body.contains(FakeLeaseRedis.SESSION_RUNS_REGISTER_MARK)).count();
		boolean leaseLessWarned = this.appender.list.stream()
			.anyMatch(event -> event.getFormattedMessage().contains("lease-less"));

		SoftAssertions soft = new SoftAssertions();
		soft.assertThat(snapshotWrites).as("持租写脚本序：fenced 成功后不得追加 plain 重写").containsExactly("fenced");
		soft.assertThat(fenced).as("fenced 写一次").isEqualTo(1L);
		soft.assertThat(plain).as("plain 写零次").isZero();
		soft.assertThat(sessionRunsRegistrations).as("写后联动（会话→run 索引）只执行一次").isEqualTo(1L);
		soft.assertThat(leaseLessWarned).as("持租路径不得出现 lease-less 告警").isFalse();
		soft.assertAll();

		RunSnapshot stored = load();
		assertThat(stored.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(stored.getFinalText()).isEqualTo("fenced-only");
		assertThat(stored.getRunEpoch()).as("快照由 fenced 写落库（epoch 与租约一致）").isEqualTo(lease.epoch());
	}

	/**
	 * 挂起 context 条件写：owner 已经写入 DONE（epoch/updatedAt 前进）后，旧读视图不得覆盖它。
	 * 同毫秒 DONE（epoch/updatedAt 都未前进）证明拒绝不是只靠毫秒时间戳。
	 */
	@Test
	void staleContextWriteIsRejectedAfterOwnerTerminalWrite() {
		long epoch = 3L;
		long updatedAt = 1_000L;
		seedSnapshot(RunSnapshot.SUSPENDED, epoch, updatedAt, 4, "old-text",
				Map.of("page", "export", "step", "SELECT_DEFS"), List.of("m1"), "s-1");
		RunSnapshot caller = load();

		seedSnapshot(RunSnapshot.DONE, epoch + 1L, updatedAt + 1L, 9, "owner-done",
				Map.of("page", "owner"), List.of("owner-message"), "s-1");

		boolean written = this.storeA.isContextUpdatedIfSuspended(caller,
				Map.of("page", "stale", "step", "EXPORT"));

		assertThat(written).as("owner 已写 DONE ⇒ 旧 context 写必须被拒").isFalse();
		RunSnapshot stored = load();
		assertThat(stored.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(stored.getFinalText()).isEqualTo("owner-done");
		assertThat(stored.getRound()).isEqualTo(9);
		assertThat(stored.getMessageJson()).containsExactly("owner-message");
		assertThat(stored.getContext()).containsEntry("page", "owner");

		seedSnapshot(RunSnapshot.SUSPENDED, epoch, updatedAt, 4, "old-text",
				Map.of("page", "export", "step", "SELECT_DEFS"), List.of("m1"), "s-1");
		RunSnapshot sameMsCaller = load();
		seedSnapshot(RunSnapshot.DONE, epoch, updatedAt, 8, "same-ms-done",
				Map.of("page", "owner-same-ms"), List.of("same-ms-message"), "s-1");

		boolean sameMsWritten = this.storeA.isContextUpdatedIfSuspended(sameMsCaller,
				Map.of("page", "stale-same-ms"));

		assertThat(sameMsWritten).as("同毫秒 DONE 必须由状态校验拒绝，不能只看 updatedAtMs").isFalse();
		RunSnapshot sameMsStored = load();
		assertThat(sameMsStored.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(sameMsStored.getFinalText()).isEqualTo("same-ms-done");
		assertThat(sameMsStored.getContext()).containsEntry("page", "owner-same-ms");
	}

	/**
	 * 正常未变路径：只替换 context，其他字段、runEpoch、updatedAtMs 保持读取值；
	 * TTL 刷新，索引联动只执行一次。
	 */
	@Test
	void contextWriteReplacesOnlyContextWhenSnapshotUnchanged() {
		seedSnapshot(RunSnapshot.SUSPENDED, 3L, 1_000L, 4, "keep-text",
				Map.of("page", "export", "step", "SELECT_DEFS"), List.of("m1", "m2"), "s-1");
		RunSnapshot caller = load();
		this.fake.scriptBodies.clear();

		boolean written = this.storeA.isContextUpdatedIfSuspended(caller,
				Map.of("page", "export", "step", "EXPORT", "taskId", 42L));

		assertThat(written).isTrue();
		RunSnapshot stored = load();
		assertThat(stored.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(stored.getContext()).containsEntry("page", "export").containsEntry("step", "EXPORT");
		assertThat(stored.getMessageJson()).containsExactly("m1", "m2");
		assertThat(stored.getRound()).isEqualTo(4);
		assertThat(stored.getFinalText()).isEqualTo("keep-text");
		assertThat(readTree(stored).path("language").asText())
			.as("raw context patch 不改记录语言").isEqualTo("ZH");
		assertThat(stored.getRunEpoch()).as("runEpoch 保持读取值").isEqualTo(3L);
		assertThat(stored.getUpdatedAtMs()).as("updatedAtMs 保持读取值（只替换 context）").isEqualTo(1_000L);
		assertThat(this.fake.expiry(RUN_KEY)).as("TTL 刷新").isEqualTo(Duration.ofHours(26));
		assertThat(this.fake.string(this.storeA.runStateKey(RUN_ID))).isEqualTo(RunSnapshot.SUSPENDED);
		long registrations = this.fake.scriptBodies.stream()
			.filter(body -> body.contains(FakeLeaseRedis.SESSION_RUNS_REGISTER_MARK)).count();
		assertThat(registrations).as("写后索引联动只执行一次").isEqualTo(1L);
	}

	/**
	 * E3（红线）：不持租 ⇒ 不进 fence 写（无 fence 键、内容 TTL 仍 26h）；但非取消状态的写要过一次
	 * 单键取消守卫 Lua（{@code TERMINAL_SET_IF_NOT_CANCELLED}），不再是不经脚本的 plain SET。
	 */
	@Test
	void withoutALeaseSaveStaysAPlainSet() {
		assertThat(this.storeA.heldRunEpoch(RUN_ID)).isZero();
		this.fake.resetCounters();

		RunSnapshot snapshot = load();
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.storeA.save(snapshot);

		assertThat(this.fake.scriptBodies.stream()
			.filter(body -> body.contains("TERMINAL_SET_IF_NOT_CANCELLED")).count())
			.as("无租约的非取消状态写 ⇒ 至少一次取消守卫 Lua（两次为快照+索引配套原子写，均无 fence）")
			.isGreaterThanOrEqualTo(1L);
		assertThat(this.fake.scriptBodies).as("配套脚本不得包含 fence 写")
			.noneMatch(body -> body.contains("FENCED_TERMINAL_SET") || body.contains("LEASE_FENCE_SET"));
		assertThat(this.fake.scriptBodies).as("写路径包含取消守卫脚本")
			.anySatisfy(body -> assertThat(body).contains("TERMINAL_SET_IF_NOT_CANCELLED"));
		assertThat(this.fake.scriptBodies).as("无租约路径不得出现任何 fence 写脚本")
			.noneMatch(body -> body.contains("FENCED_TERMINAL_SET") || body.contains("LEASE_FENCE_SET"));
		assertThat(this.fake.string(FENCE_KEY)).as("无租约 ⇒ 不产生 fence 键").isNull();
		assertThat(this.fake.string(RUN_KEY)).isNotNull();
		assertThat(this.fake.expiry(RUN_KEY)).as("TTL 仍是内容 TTL（26h）").isEqualTo(Duration.ofHours(26));
		assertThat(load().getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
	}

	/** E4：终态写 best-effort 释放租约。 */
	@Test
	void terminalWriteReleasesTheLease() {
		LeaseService.Lease lease = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot snapshot = load();
		snapshot.setStatus(RunSnapshot.DONE);
		snapshot.setFinalText("done");

		this.storeA.save(snapshot);

		assertThat(this.fake.string(LEASE_KEY)).as("终态释放租约").isNull();
		assertThat(this.storeA.heldRunEpoch(RUN_ID)).isZero();
		assertThat(this.fake.string(FENCE_KEY)).as("fence 是进度标记，终态不删").isEqualTo(String.valueOf(lease.epoch()));
	}

	/** E6：{@code deleteRun} 清掉本批新增的四族键（否则同 id 重跑会继承前任的 fence 与决策）。 */
	@Test
	void deleteRunClearsTheNewKeyFamilies() {
		this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		this.storeA.markRequestEmitted(RUN_ID, "call-1", 1_000L);
		this.storeA.tryRecordDecision(RUN_ID, "call-2", PendingToolCall.APPROVED);
		RunSnapshot snapshot = load();
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		this.storeA.save(snapshot);
		assertThat(this.fake.string(FENCE_KEY)).isNotNull();

		this.storeA.deleteRun(RUN_ID);

		assertThat(this.storeA.heldRunEpoch(RUN_ID)).as("删除即放弃进程内租约视图").isZero();
		assertThat(this.fake.string(LEASE_KEY)).isNull();
		assertThat(this.fake.string(FENCE_KEY)).isNull();
		assertThat(this.fake.hashTables.get(this.storeA.reqKey(RUN_ID))).isNull();
		assertThat(this.fake.hashTables.get(this.storeA.decidedKey(RUN_ID))).isNull();
	}

	/**
	 * E7：{@code STALE_EPOCH} 的<b>事后复核自己读不出来</b>时（{@code fenceAheadOf} 的一次单键
	 * {@code GET} 失败），拒写结论与"不误标陈旧"两条不变量都不得变。
	 *
	 * <p>语料 = fence <b>没有</b>推进（仍等于本任 epoch）且当前快照已是取消态 —— 脚本把
	 * "fence 陈旧"与"已是取消态"合成同一个返回码 0，复核是唯一能区分二者的地方。fence 键读不出来 ⇒
	 * 只能回退合并日志：
	 * <ul>
	 * <li>这一笔<b>仍被拒</b>（{@code saveStatusUnlessCancelled} 返回 false），快照仍是 CANCELLED；</li>
	 * <li><b>不抛异常</b>：诊断读失败只影响日志精度，不得把一次"取消优先"升级成写失败；</li>
	 * <li><b>不得误报 {@code STALE_EPOCH}</b>：fence 压根没推进，把它说成"被接管"会误导排障。</li>
	 * </ul>
	 */
	@Test
	@SuppressWarnings("unchecked")
	void unreadableFenceKeepsTheRejectionAndDoesNotReportStaleEpoch() throws Exception {
		LeaseService.Lease lease = this.storeA.tryAcquireRunLease(RUN_ID).orElseThrow();
		RunSnapshot running = load();
		running.setStatus(RunSnapshot.RUNNING);
		this.storeA.save(running);
		assertThat(this.fake.string(FENCE_KEY)).as("fence = 本任 epoch，没有推进")
			.isEqualTo(String.valueOf(lease.epoch()));

		// 取消侧已落库（终态出口不在本实例走过 ⇒ 本实例仍持租，走 fence 写分支）
		RunSnapshot cancelled = load();
		cancelled.setStatus(RunSnapshot.CANCELLED);
		this.fake.strings.put(RUN_KEY, com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(cancelled));

		AtomicInteger fenceReads = new AtomicInteger();
		ValueOperations<String, String> fenceUnreadable = mock(ValueOperations.class);
		when(fenceUnreadable.get(anyString())).thenAnswer(invocation -> {
			String key = invocation.getArgument(0);
			if (FENCE_KEY.equals(key)) {
				fenceReads.incrementAndGet();
				throw new IllegalStateException("读取 fence 不可用（模拟 Redis 抖动）");
			}
			return this.fake.string(key);
		});
		when(this.fake.redis.opsForValue()).thenReturn(fenceUnreadable);
		this.appender.list.clear();

		RunSnapshot attempt = load();
		attempt.setStatus(RunSnapshot.SUSPENDED);
		attempt.setFinalText("must-not-land");
		boolean written = assertDoesNotThrow(() -> this.storeA.isStatusSavedUnlessCancelled(attempt));

		assertThat(written).as("fence 读不出来不得把拒写翻成落库").isFalse();
		assertThat(fenceReads.get()).as("拒写后的 fence 复核确实执行过（失败被吞掉，未改变结论）").isEqualTo(1);
		RunSnapshot stored = load();
		assertThat(stored.getStatus()).as("快照仍是取消态").isEqualTo(RunSnapshot.CANCELLED);
		assertThat(stored.getFinalText()).as("本笔内容不得落库").isNull();
		assertThat(this.fake.string(FENCE_KEY)).as("被拒的写不得推进 fence")
			.isEqualTo(String.valueOf(lease.epoch()));
		assertThat(this.appender.list).as("现行日志按具体拒写动作/原因可观测")
			.anySatisfy(event -> assertThat(event.getFormattedMessage())
				.contains("refused snapshot write")
				.contains("runId=run-fence")
				.contains("snapshot already cancelled"));
		assertThat(this.appender.list).as("fence 未推进 + 已是取消态：不得误报 STALE_EPOCH")
			.noneMatch(event -> event.getFormattedMessage().contains("STALE_EPOCH"));
	}

	// ── 语料 ────────────────────────────────────────────────────────────────

	private void seedRunning() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId("s-1");
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setCreatedBy("inst-seed");
		snapshot.setLanguage("ZH");
		this.storeA.save(snapshot);
	}

	private void seedSnapshot(String status, long epoch, long updatedAtMs, int round, String finalText,
							  Map<String, Object> context, List<String> messageJson, String sessionId) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(sessionId);
		snapshot.setStatus(status);
		snapshot.setCreatedBy("inst-seed");
		snapshot.setRunEpoch(epoch);
		snapshot.setUpdatedAtMs(updatedAtMs);
		snapshot.setRound(round);
		snapshot.setFinalText(finalText);
		snapshot.setContext(context);
		snapshot.setMessageJson(messageJson);
		try {
			com.fasterxml.jackson.databind.node.ObjectNode node = (com.fasterxml.jackson.databind.node.ObjectNode)
					this.mapper.readTree(this.mapper.writeValueAsString(snapshot));
			node.put("language", "ZH");
			this.fake.strings.put(RUN_KEY, this.mapper.writeValueAsString(node));
		} catch (Exception ex) {
			throw new IllegalStateException("seed snapshot failed", ex);
		}
	}

	private RunSnapshot load() {
		try {
			return this.mapper.readValue(this.fake.string(RUN_KEY), RunSnapshot.class);
		}
		catch (Exception ex) {
			throw new IllegalStateException("读取快照失败", ex);
		}
	}

	private com.fasterxml.jackson.databind.JsonNode readTree(RunSnapshot snapshot) {
		try {
			return this.mapper.readTree(this.mapper.writeValueAsString(snapshot));
		}
		catch (Exception ex) {
			throw new IllegalStateException("序列化快照失败", ex);
		}
	}

}
