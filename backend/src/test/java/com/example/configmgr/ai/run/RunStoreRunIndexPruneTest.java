package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 恢复到期索引（{@code ai:recovery:due}）的<b>有界核对</b>：每拍最多 64 项、按偏移轮转，
 * 死成员（快照不存在）从到期索引与本人身份 run 索引一起摘除；终态成员在终帧归档确认前保留。
 *
 * <p>证红：去掉 score 条件 CAS ⇒ 并发更新会被旧读者误删；去掉"按成员身份读快照"⇒ 系统线程
 * 读不到任何带身份的轮次、全部误删；去掉批大小/偏移 ⇒ 一次全量扫描（无界）。
 */
@ExtendWith(OutputCaptureExtension.class)
class RunStoreRunIndexPruneTest {

	private static final long TENANT_A = 1L;

	private static final long USER_A = 101L;

	private static final long TENANT_B = 2L;

	private static final long USER_B = 202L;

	private static final String LIVE = "run-live";

	private static final String STALE = "run-stale";

	private static final String SESSION_ID = "1001";

	private static final String CURRENT_ANCHOR =
			"{\"sessionId\":\"" + SESSION_ID + "\",\"conversationVersion\":1}";

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	// ── 死成员收敛 / 活成员保留 ──────────────────────────────────────────────

	@Test
	void missingSnapshotCandidateIsNotRemovedFromEitherIndex() throws Exception {
		seedDue(TENANT_A, USER_A, LIVE, 500L);
		seedDue(TENANT_A, USER_A, STALE, 500L);
		seedRunList(TENANT_A, USER_A, LIVE);
		seedRunList(TENANT_A, USER_A, STALE);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.RUNNING);

		int removed = this.store.pruneRunIndex();

		assertThat(removed).as("快照缺失时无会话版本可判：不 ZREM、不伪报清理").isZero();
		assertThat(dueMembers()).as("到期索引不删除合法/不可判定成员")
			.containsExactlyInAnyOrder(member(TENANT_A, USER_A, LIVE), member(TENANT_A, USER_A, STALE));
		assertThat(runList(TENANT_A, USER_A)).as("列表索引不摘除不可判定成员").containsExactlyInAnyOrder(LIVE, STALE);
		assertThat(this.fake.strings).as("快照不得被清理顺手删掉")
			.containsKey(RunStore.runScopedKey(RunStore.RUN_PREFIX, TENANT_A, USER_A, LIVE));
	}

	@Test
	void terminalRunKeepsTheDueIndexUntilTerminalFrameArchiveIsConfirmed() throws Exception {
		seedDue(TENANT_A, USER_A, LIVE, 500L);
		seedRunList(TENANT_A, USER_A, LIVE);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.DONE);

		assertThat(this.store.pruneRunIndex()).as("终帧归档确认前终态候选必须保留给统一对账").isZero();

		assertThat(dueMembers()).containsExactly(member(TENANT_A, USER_A, LIVE));
		assertThat(runList(TENANT_A, USER_A)).as("run 列表索引是历史发现面，终态不摘").containsExactly(LIVE);
	}

	/** score 已变化 = 有更新写者：旧读者不得删除该成员（CAS 语义）。 */
	@Test
	void staleReaderCannotRemoveACandidateWhoseScoreMoved() throws Exception {
		seedDue(TENANT_A, USER_A, LIVE, 500L);
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.RUNNING);

		assertThat(this.store.isRecoveryCandidateRemoved(LIVE, TENANT_A, USER_A, 999L))
			.as("score 不符 ⇒ 不摘").isFalse();
		assertThat(dueMembers()).containsExactly(member(TENANT_A, USER_A, LIVE));

		assertThat(this.store.isRecoveryCandidateRemoved(LIVE, TENANT_A, USER_A, 500L)).isTrue();
		assertThat(dueMembers()).isEmpty();
	}

	@Test
	void missingSnapshotDueMemberIsNotRemoved() {
		seedDue(TENANT_A, USER_A, STALE, 500L);

		assertThat(this.store.pruneRunIndex()).isZero();
		assertThat(dueMembers()).containsExactly(member(TENANT_A, USER_A, STALE));
		assertThat(this.store.pruneRunIndex()).isZero();
	}

	// ── 批内坏记录隔离：一条损坏不拖垮同批其他成员 ─────────────────────────────

	@Test
	void corruptedSnapshotInBatchIsIsolatedAndOtherMembersAreStillPruned(CapturedOutput output) throws Exception {
		String corrupt = "run-corrupt";
		seedDue(TENANT_A, USER_A, corrupt, 500L);
		seedDue(TENANT_A, USER_A, STALE, 500L);
		seedDue(TENANT_A, USER_A, "run-done", 500L);
		seedRunList(TENANT_A, USER_A, corrupt);
		seedRunList(TENANT_A, USER_A, STALE);
		seedRunList(TENANT_A, USER_A, "run-done");
		this.fake.strings.put(RunStore.runScopedKey(RunStore.RUN_PREFIX, TENANT_A, USER_A, corrupt),
				"{not-valid-json");
		seedSnapshot(TENANT_A, USER_A, "run-done", RunSnapshot.DONE);

		int removed = this.store.pruneRunIndex();

		assertThat(removed).as("损坏/缺失快照与终态成员均保留，不伪报清理").isZero();
		assertThat(dueMembers()).as("损坏成员、缺失快照成员与终态成员均保留待后续统一对账")
			.containsExactlyInAnyOrder(member(TENANT_A, USER_A, corrupt), member(TENANT_A, USER_A, STALE),
					member(TENANT_A, USER_A, "run-done"));
		assertThat(output.getAll()).as("损坏成员必须留下可观测 WARN").contains("run-corrupt");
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
		assertThat(RequestContextUtils.currentOrNull()).as("前置：无请求身份（系统线程视图）").isNull();

		int removed = this.store.pruneRunIndex();

		assertThat(removed).as("B 缺失快照不可判定版本 ⇒ 不剔除；A 活轮保留").isZero();
		assertThat(dueMembers()).containsExactlyInAnyOrder(member(TENANT_A, USER_A, LIVE),
				member(TENANT_B, USER_B, LIVE));
	}

	/** 无身份段的 legacy 成员：无法判归属/版本 ⇒ 不 ZREM、不猜身份。 */
	@Test
	void legacyBareMemberIsNotRemovedWithoutGuessingAnIdentity() {
		seedDueMember("run-legacy", 500L);

		assertThat(this.store.pruneRunIndex()).isZero();
		assertThat(dueMembers()).containsExactly("run-legacy");
	}

	// ── 有界 + 轮转 ─────────────────────────────────────────────────────────

	@Test
	void reconciliationDoesNotRemoveUnjudgeableMembers() {
		for (int i = 0; i < 70; i++) {
			seedDue(TENANT_A, USER_A, "run-dead-" + i, 500L);
		}

		assertThat(this.store.pruneRunIndex()).as("无快照/版本不可判定的成员不删除").isZero();
		assertThat(dueMembers()).hasSize(70);
		assertThat(this.store.pruneRunIndex()).isZero();
		assertThat(dueMembers()).hasSize(70);
	}

	// ── run 列表索引的读口：有界分页、只读本身份 ───────────────────────────────

	@Test
	void runListPageReadsOnlyTheCallersIdentityWithoutDeserializingSnapshots() throws Exception {
		seedRunList(TENANT_A, USER_A, LIVE);
		seedRunList(TENANT_A, USER_A, STALE);
		seedRunList(TENANT_B, USER_B, "run-foreign");
		seedSnapshot(TENANT_A, USER_A, LIVE, RunSnapshot.RUNNING);
		seedSnapshot(TENANT_A, USER_A, STALE, RunSnapshot.DONE);
		seedSnapshot(TENANT_B, USER_B, "run-foreign", RunSnapshot.RUNNING);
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
		assertThat(page.nextOffset()).as("未实际摘除不得扣减推进量").isEqualTo(2L);
		assertThat(page.complete()).isTrue();
		assertThat(runList(TENANT_A, USER_A))
			.as("快照仍存在的终态成员是历史发现面；快照缺失成员不可判定版本，不删除也不伪报清理")
			.containsExactlyInAnyOrder(LIVE, STALE);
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
	void reconcileThrottleHonoursTheConfiguredInterval() {
		this.properties.getStream().setIndexPruneInterval(Duration.ofMinutes(10));
		seedDue(TENANT_A, USER_A, STALE, 500L);

		this.store.reconcileRecoveryIndexThrottled();
		assertThat(dueMembers()).as("缺失快照成员不可判定版本 ⇒ 清理不再摘除")
			.containsExactly(member(TENANT_A, USER_A, STALE));

		seedDue(TENANT_A, USER_A, "run-stale-2", 500L);
		this.store.reconcileRecoveryIndexThrottled();
		assertThat(dueMembers()).as("间隔内与间隔后均不伪报清理")
			.containsExactlyInAnyOrder(member(TENANT_A, USER_A, STALE),
					member(TENANT_A, USER_A, "run-stale-2"));
	}

	@Test
	void zeroIntervalDisablesTheThrottledReconcileOnly() {
		this.properties.getStream().setIndexPruneInterval(Duration.ZERO);
		seedDue(TENANT_A, USER_A, STALE, 500L);

		this.store.reconcileRecoveryIndexThrottled();
		assertThat(dueMembers()).as("0 = 关闭机会式核对").containsExactly(member(TENANT_A, USER_A, STALE));

		assertThat(this.store.pruneRunIndex()).isZero();
		assertThat(dueMembers()).containsExactly(member(TENANT_A, USER_A, STALE));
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
		this.fake.zsetsByKey
			.computeIfAbsent(RunStore.RUN_LIST_INDEX_PREFIX + tenantId + ":" + userId,
					ignored -> new ConcurrentHashMap<>())
			.put(runId, 0.0);
	}

	private void seedSnapshot(long tenantId, long userId, String runId, String status) throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setStatus(status);
		snapshot.setTenantId(tenantId);
		snapshot.setUserId(userId);
		snapshot.setLanguage("ZH");
		this.fake.strings.put(RunStore.runScopedKey(RunStore.RUN_PREFIX, tenantId, userId, runId),
				this.mapper.writeValueAsString(snapshot));
		this.fake.strings.put(AiSessionService.keyFor(SESSION_ID, tenantId, userId), CURRENT_ANCHOR);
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
