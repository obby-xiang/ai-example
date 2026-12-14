package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 恢复到期索引（{@code ai:recovery:due}）的<b>有界核对</b>：每拍最多 64 项、按偏移轮转，
 * 清理只允许 TERMINAL_SETTLED（权威终态且无未完成 outbox）；快照缺失/非法成员保留并 defer，
 * 终态但 outbox 未 relay completed 的成员不得清理。
 *
 * <p>证红：去掉 score 条件 CAS ⇒ 并发更新会被旧读者误删；去掉"按成员身份读快照"⇒ 系统线程
 * 读不到任何带身份的轮次、全部误清；去掉批大小/偏移 ⇒ 一次全量扫描（无界）。
 */
@ExtendWith(OutputCaptureExtension.class)
class RunStoreRunIndexPruneTest {

	private static final long TENANT_A = 1L;

	private static final long USER_A = 101L;

	private static final long TENANT_B = 2L;

	private static final long USER_B = 202L;

	private static final String SESSION_ID = "s-prune";

	private static final String LIVE = TestRunIds.of(SESSION_ID, "live");

	private static final String STALE = TestRunIds.of(SESSION_ID, "stale");

	private static final String FOREIGN = TestRunIds.of(SESSION_ID, "foreign");

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	// ── 死成员收敛 / 活成员保留 ──────────────────────────────────────────────

	@Test
	void missingSnapshotIsKeptAndDeferredWithoutRemovingEitherIndex() throws Exception {
		seedDue(TENANT_A, USER_A, LIVE, 500L);
		seedDue(TENANT_A, USER_A, STALE, 500L);
		seedRunList(TENANT_A, USER_A, LIVE);
		seedRunList(TENANT_A, USER_A, STALE);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.RUNNING);
		long before = System.currentTimeMillis();

		int removed = this.store.pruneRunIndex();
		long after = System.currentTimeMillis();

		assertThat(removed).as("快照缺失不是 TERMINAL_SETTLED，不得清理").isZero();
		assertThat(dueMembers()).as("缺失快照 member 保留")
			.containsExactlyInAnyOrder(member(TENANT_A, USER_A, LIVE), member(TENANT_A, USER_A, STALE));
		assertThat(dueScore(member(TENANT_A, USER_A, LIVE))).as("活轮 score 不被改写").isEqualTo(500.0);
		assertThat(dueScore(member(TENANT_A, USER_A, STALE)))
			.as("缺失快照按临时项 defer 30s 且推进 score")
			.isBetween((double) (before + 30_000L), (double) (after + 30_000L));
		assertThat(runList(TENANT_A, USER_A)).as("prune 不再按快照缺失摘除 run 列表成员")
			.containsExactlyInAnyOrder(LIVE, STALE);
		assertThat(this.fake.strings).as("活轮快照不得被清理顺手删掉")
			.containsKey(RunStore.runScopedKey(RunStore.RUN_PREFIX, LIVE));
	}

	@Test
	void terminalRunLeavesTheDueIndexButKeepsItsHistoryIndexMember() throws Exception {
		seedDue(TENANT_A, USER_A, LIVE, 500L);
		seedRunList(TENANT_A, USER_A, LIVE);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.DONE);

		assertThat(this.store.pruneRunIndex()).as("TERMINAL_SETTLED（终态且无 outbox）按 score CAS 清理").isEqualTo(1);

		assertThat(dueMembers()).isEmpty();
		assertThat(runList(TENANT_A, USER_A)).as("run 列表索引是历史发现面，终态不摘").containsExactly(LIVE);
	}

	@Test
	void terminalRunWithUnfinishedOutboxIsKeptUntilRelayCompleted() throws Exception {
		String history = TestRunIds.of(SESSION_ID, "history-written");
		seedDue(TENANT_A, USER_A, LIVE, 500L);
		seedDue(TENANT_A, USER_A, history, 500L);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.DONE);
		seedSnapshot(TENANT_A, USER_A, history, RunSnapshot.DONE);
		seedTerminalOutbox(TENANT_A, USER_A, LIVE, TerminalOutbox.PENDING);
		seedTerminalOutbox(TENANT_A, USER_A, history, TerminalOutbox.HISTORY_WRITTEN);

		assertThat(this.store.pruneRunIndex()).as("outbox 未 relay completed 不得清理").isZero();

		assertThat(dueMembers()).containsExactlyInAnyOrder(member(TENANT_A, USER_A, LIVE),
			member(TENANT_A, USER_A, history));
		assertThat(this.store.readTerminalOutbox(LIVE)).as("PENDING outbox 保留给 relay").isNotNull();
		assertThat(this.store.readTerminalOutbox(history)).as("HISTORY_WRITTEN outbox 保留给 relay").isNotNull();
	}

	/** score 已变化 = 有更新写者：旧读者不得删除该成员（CAS 语义）。 */
	@Test
	void staleReaderCannotRemoveACandidateWhoseScoreMoved() {
		seedDue(TENANT_A, USER_A, LIVE, 500L);

		assertThat(this.store.isRecoveryCandidateRemoved(LIVE, TENANT_A, USER_A, 999L))
			.as("score 不符 ⇒ 不摘").isFalse();
		assertThat(dueMembers()).containsExactly(member(TENANT_A, USER_A, LIVE));

		assertThat(this.store.isRecoveryCandidateRemoved(LIVE, TENANT_A, USER_A, 500L)).isTrue();
		assertThat(dueMembers()).isEmpty();
	}

	@Test
	void emptyDueIndexDisappearsWithItsLastMember() throws Exception {
		seedDue(TENANT_A, USER_A, STALE, 500L);
		seedSnapshot(TENANT_A, USER_A, STALE, RunSnapshot.DONE);

		assertThat(this.store.pruneRunIndex()).isEqualTo(1);
		assertThat(this.fake.zsetsByKey).doesNotContainKey(RunStore.RECOVERY_DUE_INDEX);
		assertThat(this.store.pruneRunIndex()).as("空索引 ⇒ 无事可做").isZero();
	}

	// ── 身份：成员自带身份决定判活键（不是调用线程） ─────────────────────────

	/**
	 * 系统线程（无请求身份）同样按<b>成员自带身份</b>读快照：A 的活轮保留、B 的同名死轮剔除。
	 * 若按调用线程身份读，A 的活轮会被误判为"快照不存在"而删掉。
	 */
	@Test
	void livenessIsJudgedWithTheMembersOwnIdentityNotTheCallerThread() throws Exception {
		seedDue(TENANT_A, USER_A, LIVE, 500L);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.RUNNING);
		seedDue(TENANT_B, USER_B, LIVE, 500L);
		seedSnapshot(TENANT_B, USER_B, LIVE, RunSnapshot.DONE);
		assertThat(RequestContextUtils.currentOrNull()).as("前置：无请求身份（系统线程视图）").isNull();

		int removed = this.store.pruneRunIndex();

		assertThat(removed).as("按成员自身身份判活：只清理 B 的 TERMINAL_SETTLED；A 的同名活轮保留").isEqualTo(1);
		assertThat(dueMembers()).containsExactly(member(TENANT_A, USER_A, LIVE));
	}

	/** 无身份段的非法成员：无法判归属 ⇒ 保留并按 score CAS defer 60s，不猜身份。 */
	@Test
	void legacyBareMemberIsKeptAndDeferredWithoutGuessingAnIdentity() {
		seedDueMember("run-legacy", 500L);
		long before = System.currentTimeMillis();

		assertThat(this.store.pruneRunIndex()).as("非法 member 不作为清理对象").isZero();
		long after = System.currentTimeMillis();

		assertThat(dueMembers()).containsExactly("run-legacy");
		assertThat(dueScore("run-legacy"))
			.as("非法 member defer 60s 且推进 score")
			.isBetween((double) (before + 60_000L), (double) (after + 60_000L));
	}

	// ── 有界 + 轮转 ─────────────────────────────────────────────────────────

	@Test
	void reconciliationIsBoundedTo64PerTickAndRotatesThroughTheRest() throws Exception {
		for (int i = 0; i < 70; i++) {
			String runId = TestRunIds.of(SESSION_ID, "dead-" + i);
			seedDue(TENANT_A, USER_A, runId, 500L);
			seedSnapshot(TENANT_A, USER_A, runId, RunSnapshot.DONE);
		}

		assertThat(this.store.pruneRunIndex()).as("单拍最多 64 项").isEqualTo(64);
		assertThat(dueMembers()).hasSize(6);
		assertThat(this.store.pruneRunIndex()).as("下一拍处理剩余 6 项（偏移轮转）").isEqualTo(6);
		assertThat(dueMembers()).isEmpty();
	}

	// ── run 列表索引的读口：有界分页、只读本身份 ───────────────────────────────

	@Test
	void runListPageReadsOnlyTheCallersIdentityWithoutDeserializingSnapshots() throws Exception {
		// score 决定分页顺序（updatedAtMs 小者在前）；不使用同分，避免依赖 member 字典序。
		seedRunList(TENANT_A, USER_A, LIVE, 100L);
		seedRunList(TENANT_A, USER_A, STALE, 200L);
		seedRunList(TENANT_B, USER_B, FOREIGN);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.RUNNING);
		seedSnapshot(TENANT_A, USER_A, STALE, RunSnapshot.DONE);
		seedSnapshot(TENANT_B, USER_B, FOREIGN, RunSnapshot.RUNNING);
		this.fake.getCounts.clear();

		RunStore.RunListPage page = this.store.runListPage(TENANT_A, USER_A, 0L, 64);

		assertThat(page.runIds()).containsExactly(LIVE, STALE);
		assertThat(page.offset()).isZero();
		assertThat(page.limit()).isEqualTo(64);
		assertThat(page.nextOffset()).as("无摘除时推进量 = 本页读取条数").isEqualTo(2L);
		assertThat(page.complete()).isTrue();
		assertThat(this.fake.getCounts).as("读发现面不得逐个反序列化快照").isEmpty();
	}

	@Test
	void runListPageDropsDeadMembersButKeepsMembersWithLiveSnapshots() throws Exception {
		seedRunList(TENANT_A, USER_A, LIVE);
		seedRunList(TENANT_A, USER_A, STALE);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.DONE);

		RunStore.RunListPage page = this.store.runListPage(TENANT_A, USER_A, 0L, 64);

		assertThat(page.runIds()).as("死成员不进列表页").containsExactly(LIVE);
		assertThat(page.nextOffset()).as("摘除后后续成员前移，推进量扣掉摘除数").isEqualTo(1L);
		assertThat(page.complete()).isTrue();
		assertThat(runList(TENANT_A, USER_A))
			.as("快照仍存在的终态成员是历史发现面，不得删除；快照已不存在的死成员摘除")
			.containsExactly(LIVE);
	}

	// ── 失败可观测（不抛、不猜） ──────────────────────────────────────────────

	@Test
	void pruneFailureIsCountedAndNeverBreaksTheCaller(CapturedOutput output) {
		this.fake.goDown();
		long before = RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE);

		assertThatCode(() -> this.store.pruneRunIndex()).doesNotThrowAnyException();
		assertThat(this.store.pruneRunIndex()).isZero();

		assertThat(RedisDegradation.count(RedisDegradation.C1_RUN_INDEX_PRUNE)).isGreaterThan(before);
		assertThat(output.getAll()).contains("recovery due index bounded reconcile failed");
	}

	// ── 节流（由恢复扫描触发；create 路径不再做清理） ─────────────────────────

	@Test
	void reconcileThrottleHonoursTheConfiguredInterval() throws Exception {
		this.properties.getStream().setIndexPruneInterval(Duration.ofMinutes(10));
		seedDue(TENANT_A, USER_A, STALE, 500L);
		seedSnapshot(TENANT_A, USER_A, STALE, RunSnapshot.DONE);

		this.store.reconcileRecoveryIndexThrottled();
		assertThat(dueMembers()).as("首次调用执行核对").isEmpty();

		String staleAgain = TestRunIds.of(SESSION_ID, "stale-2");
		seedDue(TENANT_A, USER_A, staleAgain, 500L);
		seedSnapshot(TENANT_A, USER_A, staleAgain, RunSnapshot.DONE);
		this.store.reconcileRecoveryIndexThrottled();
		assertThat(dueMembers()).as("间隔内不再清理（留到下一拍）")
			.containsExactly(member(TENANT_A, USER_A, staleAgain));
	}

	@Test
	void zeroIntervalDisablesTheThrottledReconcileOnly() throws Exception {
		this.properties.getStream().setIndexPruneInterval(Duration.ZERO);
		seedDue(TENANT_A, USER_A, STALE, 500L);
		seedSnapshot(TENANT_A, USER_A, STALE, RunSnapshot.DONE);

		this.store.reconcileRecoveryIndexThrottled();
		assertThat(dueMembers()).as("0 = 关闭机会式核对").containsExactly(member(TENANT_A, USER_A, STALE));

		assertThat(this.store.pruneRunIndex()).isEqualTo(1);
		assertThat(dueMembers()).isEmpty();
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private static String member(long tenantId, long userId, String runId) {
		return RunKeyScope.indexMember(tenantId, userId, runId);
	}

	private void seedDue(long tenantId, long userId, String runId, long score) {
		seedDueMember(member(tenantId, userId, runId), score);
	}

	private void seedDueMember(String member, long score) {
		this.fake.zsetsByKey
			.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX, ignored -> new ConcurrentHashMap<>())
			.put(member, (double) score);
	}

	private void seedRunList(long tenantId, long userId, String runId) {
		seedRunList(tenantId, userId, runId, 0L);
	}

	private void seedRunList(long tenantId, long userId, String runId, long score) {
		this.fake.zsetsByKey
			.computeIfAbsent(RunStore.RUN_LIST_INDEX_PREFIX + tenantId + ":" + userId,
					ignored -> new ConcurrentHashMap<>())
			.put(runId, (double) score);
	}

	private void seedSnapshot(long tenantId, long userId, String runId, String status) throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setStatus(status);
		snapshot.setTenantId(tenantId);
		snapshot.setUserId(userId);
		this.fake.strings.put(RunStore.runScopedKey(RunStore.RUN_PREFIX, runId),
				this.mapper.writeValueAsString(snapshot));
	}

	private void seedTerminalOutbox(long tenantId, long userId, String runId, String state) {
		TerminalOutbox outbox = new TerminalOutbox(runId, SESSION_ID, tenantId, userId, 0L,
			RunSnapshot.DONE, 3L, List.of(), false, 1L);
		Map<String, String> table = new ConcurrentHashMap<>();
		table.put("payload", outbox.toJson());
		table.put("state", state);
		table.put("runEpoch", "0");
		this.fake.hashTables.put(this.store.terminalOutboxKey(runId), table);
	}

	private Double dueScore(String member) {
		return this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()).get(member);
	}

	private java.util.Set<String> dueMembers() {
		return this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, java.util.Map.of()).keySet();
	}

	private java.util.Set<String> runList(long tenantId, long userId) {
		return this.fake.zsetsByKey
			.getOrDefault(RunStore.RUN_LIST_INDEX_PREFIX + tenantId + ":" + userId, java.util.Map.of())
			.keySet();
	}

}
