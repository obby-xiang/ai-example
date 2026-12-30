package com.example.configmgr.ai.session;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话销毁的 <b>run 发现面与观测位</b>：session→runs、session:active、gate/current 共同构成
 * purge 候选面，身份段决定键面与隔离，归属不可读必须 fail-closed，观测位（{@code ai:observed:}）随销毁删除。
 *
 * <h2>当前口径（与旧 RT-28/全局回退不同）</h2>
 * <ul>
 * <li>候选 = 本会话 session→runs SET + session:active ZSET + 会话门/sessionCurrent 点名；
 * <b>没有全局 {@code ai:runs} 回退</b>——不在候选面的 run 不会被发现（升级/补写由快照写入方回填）；</li>
 * <li>活跃轮延后（{@code deferred}/{@code complete=false}），durable 台账保留可重试；</li>
 * <li>快照归属不可读（坏 JSON）⇒ 整次枚举中止（phase=enumerate），一个数据键都不删；</li>
 * <li>快照属于他会话 ⇒ 跳过不删；快照消失但被 current 索引点名 ⇒ 仍按 UNKNOWN/active 收进候选并清孤儿键。</li>
 * </ul>
 */
class AiSessionPurgeRunIndexResidueTest {

	private static final String SESSION_A = "1001";

	private static final TenantUser ALICE = new TenantUser(1L, 101L);

	private static final TenantUser BOB = new TenantUser(2L, 201L);

	private final PurgeFakeRedis fake = new PurgeFakeRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	private final SessionGate gate = mock(SessionGate.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final SessionPurgeGuard guard = new SessionPurgeGuard(this.fake.redis);

	private final SessionPurgePendingStore pendingStore = new SessionPurgePendingStore(this.fake.redis,
			this.properties);

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final RedisChatMemoryRepository memory = new RedisChatMemoryRepository(this.fake.redis, this.codec,
			Duration.ofHours(24), this.guard);

	private final AiSessionPurgeService service = new AiSessionPurgeService(this.fake.redis, this.store, this.gate,
			this.cancellations, this.memory, this.guard,
			this.pendingStore, this.properties);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(ALICE.tenantId(), ALICE.userId());
		when(this.gate.currentRunId(anyString())).thenReturn(null);
		when(this.cancellations.keyFor(anyString())).thenAnswer(invocation -> "ai:cancel:test:" + invocation.getArgument(0));
		when(this.cancellations.cancelState(anyString()))
			.thenReturn(CancellationRegistry.CancelState.CANCELLED);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void runListedInTheSessionIndexIsDeletedWithItsObservationKeys() {
		seedRun("run-a", SESSION_A, RunSnapshot.DONE, true);
		seedObserved(ALICE, "run-a");

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(this.fake.strings).doesNotContainKey(this.store.runKey("run-a"));
		assertThat(this.fake.strings).doesNotContainKey(this.store.pendingKey("run-a"));
		assertThat(this.fake.hashes).as("结算观测位随销毁删除（不只靠 TTL）")
			.doesNotContainKey(observedKey(ALICE, "run-a"));
	}

	/** 不在 session→runs、session:active、gate/current 任一候选面的 run 不会被发现（无全局回退）。 */
	@Test
	void runMissingFromTheSessionIndexIsNotDiscovered() {
		seedRun("run-b", SESSION_A, RunSnapshot.DONE, false);

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("当前口径：没有全局回退，残留留待索引回填/再次 DELETE").isTrue();
		assertThat(result.runs()).extracting(AiSessionPurgeService.RunView::runId).doesNotContain("run-b");
		assertThat(this.fake.strings).as("不在候选面 ⇒ 14 键原样保留")
			.containsKey(this.store.runKey("run-b"));
		assertThat(this.fake.strings).containsKey(this.store.pendingKey("run-b"));
	}

	@Test
	void activeRunInTheSessionIndexIsDeferredAndKeepsDurableState() {
		seedRun("run-b", SESSION_A, RunSnapshot.RUNNING, true);

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("活跃 run ⇒ 不许报 complete").isFalse();
		assertThat(result.deferred()).extracting(AiSessionPurgeService.DeferredView::runId)
			.as("延后事实如实报出（调度/再次 DELETE 会重试）").contains("run-b");
		assertThat(this.fake.strings).as("活跃 run 的键不得删（会被收尾写回/续跑复活）")
			.containsKey(this.store.runKey("run-b"));
		assertThat(this.fake.strings).as("durable 台账保留 ⇒ 可重试")
			.containsKey(SessionPurgePendingStore.pendingKey(SESSION_A, ALICE.tenantId(), ALICE.userId()));
	}

	/** 观测位键带身份段：A 的随销毁删除，B 的同名 run 一个字节都不动。 */
	@Test
	void observedKeysAreIdentityScopedSoOtherIdentitiesSurvive() {
		seedRun("run-a", SESSION_A, RunSnapshot.DONE, true);
		seedObserved(ALICE, "run-a");
		seedObserved(BOB, "run-a");

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(this.fake.hashes).doesNotContainKey(observedKey(ALICE, "run-a"));
		assertThat(this.fake.hashes).as("他会话身份的观测位原样保留").containsKey(observedKey(BOB, "run-a"));
	}

	@Test
	void observedKeyDeleteFailureIsReportedAsRetryableIncomplete() {
		seedRun("run-a", SESSION_A, RunSnapshot.DONE, true);
		seedObserved(ALICE, "run-a");
		this.fake.failDeleteContaining = "ai:observed:";

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("观测位没删掉就不能报 complete").isFalse();
		assertThat(result.errors()).as("如实列入可重试错误").anyMatch(error -> error.contains("观测"));
		assertThat(this.fake.hashes).as("失败事实保留（可重试）").containsKey(observedKey(ALICE, "run-a"));
	}

	@Test
	void unreadableSnapshotInTheSessionIndexAbortsEnumerationFailClosed() {
		seedRun("run-a", SESSION_A, RunSnapshot.DONE, true);
		seedRawIndexedRun("run-b", "{not-json");

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.phase()).as("归属不可读 ⇒ 整次枚举中止").isEqualTo("enumerate");
		assertThat(result.complete()).isFalse();
		assertThat(this.fake.strings).as("中止时一个数据键都不许删").containsKey(this.store.runKey("run-a"));
		assertThat(this.fake.strings).containsKey(this.store.runKey("run-b"));
		assertThat(this.fake.strings).as("durable 台账保留（可重试）")
			.containsKey(SessionPurgePendingStore.pendingKey(SESSION_A, ALICE.tenantId(), ALICE.userId()));
	}

	@Test
	void snapshotBelongingToAnotherSessionIsSkippedNotDeleted() {
		seedRun("run-x", "sess-other", RunSnapshot.DONE, true);
		this.fake.sets.get(this.store.sessionRunsKey(SESSION_A)).add("run-x");

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(result.runs()).extracting(AiSessionPurgeService.RunView::runId).doesNotContain("run-x");
		assertThat(this.fake.strings).as("他会话 run 的键不得被本会话销毁删除")
			.containsKey(this.store.runKey("run-x"));
	}

	@Test
	void ghostRunNamedByTheCurrentRunIndexIsStillCleanedUp() {
		seedRun("run-a", SESSION_A, RunSnapshot.DONE, true);
		this.fake.strings.put(this.store.sessionCurrentKey(SESSION_A), "run-ghost");
		this.fake.strings.put(this.store.pendingKey("run-ghost"), "{}");

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.runs()).extracting(AiSessionPurgeService.RunView::runId)
			.as("被 current 索引点名的死轮仍进候选（UNKNOWN/active 旧语义）").contains("run-ghost");
		assertThat(this.fake.strings).as("孤儿键照常清掉").doesNotContainKey(this.store.pendingKey("run-ghost"));
		assertThat(result.complete()).isTrue();
	}

	@Test
	void unrelatedRunsAreNeverReadForOwnership() {
		seedRun("run-a", SESSION_A, RunSnapshot.DONE, true);
		for (int i = 0; i < 300; i++) {
			seedRun(String.format("other-%03d", i), "sess-other-" + i, RunSnapshot.DONE, false);
		}
		RunStore spyStore = org.mockito.Mockito.spy(this.store);

		AiSessionPurgeService.PurgeResult result = serviceWith(spyStore).purge(SESSION_A, "test");

		org.mockito.Mockito.verify(spyStore, org.mockito.Mockito.never())
			.get(org.mockito.ArgumentMatchers.startsWith("other-"));
		assertThat(this.fake.strings).as("无关 run 的快照一个字节都不许动")
			.containsKey(this.store.runKey("other-000"));
		assertThat(this.fake.strings).doesNotContainKey(this.store.runKey("run-a"));
		assertThat(result.complete()).isTrue();
	}

	@Test
	void activeOnlyRunningRunIsDeferredBeforeThePurgeCanComplete() {
		seedRun("run-active-only", SESSION_A, RunSnapshot.RUNNING, false);
		this.fake.zsets
			.computeIfAbsent(this.store.sessionActiveKey(SESSION_A),
					ignored -> new java.util.concurrent.ConcurrentHashMap<>())
			.put("run-active-only", 1.0);

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("active 索引里的活轮必须进入候选，不得假完成").isFalse();
		assertThat(result.runs()).extracting(AiSessionPurgeService.RunView::runId).contains("run-active-only");
		assertThat(result.deferred()).extracting(AiSessionPurgeService.DeferredView::runId)
			.contains("run-active-only");
		assertThat(this.fake.strings).as("活轮的键不得删除").containsKey(this.store.runKey("run-active-only"));
		assertThat(this.fake.strings).as("durable 台账保留可重试")
			.containsKey(SessionPurgePendingStore.pendingKey(SESSION_A, ALICE.tenantId(), ALICE.userId()));
	}

	@Test
	void activeRunIndexBeyondLimitAbortsBeforeDeletingBusinessKeys() {
		String runId = "run-active-overflow";
		seedBusinessKeys(runId);
		Map<String, Double> active = this.fake.zsets.computeIfAbsent(this.store.sessionActiveKey(SESSION_A),
				ignored -> new java.util.concurrent.ConcurrentHashMap<>());
		for (int i = 0; i <= AiSessionPurgeService.MAX_ENUMERATED_RUNS; i++) {
			active.put("run-active-overflow-" + i, 1.0);
		}

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertEnumerationFailurePreservesBusinessKeys(result, runId);
	}

	@Test
	void activeRunIndexScanFailureAbortsBeforeDeletingBusinessKeys() {
		String runId = "run-active-scan-failure";
		seedBusinessKeys(runId);
		this.fake.zsets.computeIfAbsent(this.store.sessionActiveKey(SESSION_A),
				ignored -> new java.util.concurrent.ConcurrentHashMap<>()).put(runId, 1.0);
		this.fake.failZsetScan = true;

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertEnumerationFailurePreservesBusinessKeys(result, runId);
	}

	@Test
	void activeRunIndexNullCursorAbortsBeforeDeletingBusinessKeys() {
		String runId = "run-active-null-cursor";
		seedBusinessKeys(runId);
		this.fake.zsets.computeIfAbsent(this.store.sessionActiveKey(SESSION_A),
				ignored -> new java.util.concurrent.ConcurrentHashMap<>()).put(runId, 1.0);
		this.fake.nullZsetScanCursor = true;

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertEnumerationFailurePreservesBusinessKeys(result, runId);
	}

	@Test
	void boundedOverloadStillUsesBoundedSetScanWithoutNativeSscan() {
		Set<String> runs = this.fake.sets.computeIfAbsent(this.store.sessionRunsKey(SESSION_A),
				ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet());
		for (int i = 0; i < AiSessionPurgeService.MAX_ENUMERATED_RUNS; i++) {
			runs.add("run-bounded-" + i);
		}

		Set<String> members = this.store.sessionRunIds(SESSION_A, AiSessionPurgeService.MAX_ENUMERATED_RUNS);

		assertThat(members).hasSize(AiSessionPurgeService.MAX_ENUMERATED_RUNS);
		assertThat(this.fake.nativeSetScanCalls.get()).as("有界重载不得切换到原生 SSCAN 路径").isZero();
	}

	@Test
	void enumerationIsBoundedByTheSharedRunLimit() {
		Set<String> within = this.fake.sets.computeIfAbsent(this.store.sessionRunsKey(SESSION_A),
				ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet());
		for (int i = 0; i < AiSessionPurgeService.MAX_ENUMERATED_RUNS; i++) {
			within.add("run-within-" + i);
		}

		AiSessionPurgeService.PurgeResult inside = this.service.purge(SESSION_A, "test");

		assertThat(inside.complete()).as("上限内的候选仍按正常流程处理").isTrue();
		assertThat(this.fake.sets).doesNotContainKey(this.store.sessionRunsKey(SESSION_A));

		Set<String> beyond = this.fake.sets.computeIfAbsent(this.store.sessionRunsKey("1002"),
				ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet());
		for (int i = 0; i <= AiSessionPurgeService.MAX_ENUMERATED_RUNS; i++) {
			beyond.add("run-beyond-" + i);
		}

		AiSessionPurgeService.PurgeResult over = this.service.purge("1002", "test");

		assertThat(over.phase()).as("超过共享上限必须失败关闭").isEqualTo("enumerate");
		assertThat(over.complete()).isFalse();
		assertThat(this.fake.sets).as("失败关闭不得删除发现键").containsKey(this.store.sessionRunsKey("1002"));

		this.fake.sets.computeIfAbsent(this.store.sessionRunsKey("1003"),
				ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet()).add("run-scan-fail");
		this.fake.failSetScan = true;

		AiSessionPurgeService.PurgeResult scanFailure = this.service.purge("1003", "test");

		assertThat(scanFailure.phase()).as("扫描异常同样失败关闭").isEqualTo("enumerate");
		assertThat(scanFailure.complete()).isFalse();
		assertThat(this.fake.sets).containsKey(this.store.sessionRunsKey("1003"));
		this.fake.failSetScan = false;

		Set<String> splitRuns = this.fake.sets.computeIfAbsent(this.store.sessionRunsKey("1007"),
				ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet());
		Map<String, Double> splitActive = this.fake.zsets.computeIfAbsent(
				this.store.sessionActiveKey("1007"), ignored -> new java.util.concurrent.ConcurrentHashMap<>());
		for (int i = 0; i < AiSessionPurgeService.MAX_ENUMERATED_RUNS / 2 + 100; i++) {
			splitRuns.add("run-split-" + i);
			splitActive.put("run-split-active-" + i, 1.0);
		}

		AiSessionPurgeService.PurgeResult split = this.service.purge("1007", "test");

		assertThat(split.phase()).as("两路各自未超限但合并超限，同样失败关闭").isEqualTo("enumerate");
		assertThat(split.complete()).isFalse();
		assertThat(this.fake.sets).containsKey(this.store.sessionRunsKey("1007"));
	}

	@Test
	void malformedCurrentAndRecordValuesAreNotTreatedAsPrefixCollisions() {
		// 记录值损坏：仅 purge arm 重建最小锚点，删除完成后锚点移除；pending 转入一次性复核并最终清理。
		String recordKey = AiSessionService.keyFor("1004");
		this.fake.strings.put(recordKey, "{malformed-record");

		AiSessionPurgeService.PurgeResult recordResult = this.service.purge("1004", "test");

		assertThat(recordResult.complete()).as("损坏 record 在 arm 阶段被重建后完成删除").isTrue();
		assertThat(recordResult.phase()).isNull();
		assertThat(recordResult.errors()).isEmpty();
		assertThat(recordResult.warnings()).noneMatch(warning -> warning.contains("前缀碰撞"));
		assertThat(this.fake.strings).as("重建后的锚点随销毁完成删除").doesNotContainKey(recordKey);
		SessionPurgePendingStore.Pending pending = this.pendingStore.current("1004");
		assertThat(pending).as("完成后保留一次性记忆复核台账").isNotNull();
		assertThat(pending.verifyAtMs()).isNotNull();
		AiSessionPurgeService.MemoryVerify verify = this.service.verifyMemoryOnly("1004", recordResult.purgeId());
		assertThat(verify.verified()).as("坏锚点清理后一次性复核可完成并移除 pending").isTrue();
		assertThat(this.pendingStore.current("1004")).as("复核成功 pending 最终清理").isNull();
		assertThat(this.fake.strings).containsKey(this.guard.keyFor("1004"));
		assertThat(this.fake.ttls).containsKey(this.guard.keyFor("1004"));

		// current 值不是 runId：枚举阶段失败关闭，不得误删本会话记录。
		String currentKey = this.store.sessionCurrentKey("1005");
		this.fake.strings.put(currentKey, "{malformed-current");
		String currentRecordKey = AiSessionService.keyFor("1005");
		this.fake.strings.put(currentRecordKey, "{\"sessionId\":\"1005\"}");

		AiSessionPurgeService.PurgeResult currentResult = this.service.purge("1005", "test");

		assertThat(currentResult.phase()).as("畸形 current 不是 runId，枚举失败关闭").isEqualTo("enumerate");
		assertThat(currentResult.complete()).isFalse();
		assertThat(currentResult.warnings()).noneMatch(warning -> warning.contains("前缀碰撞"));
		assertThat(this.fake.strings).as("失败关闭不得误删本会话键")
			.containsKey(currentKey).containsKey(currentRecordKey);

		// 合法对照：正常记录/current 走通用流程，发现键删净（不遗留）。
		String legalRecordKey = AiSessionService.keyFor("1006");
		this.fake.strings.put(legalRecordKey, "{\"sessionId\":\"1006\"}");
		this.fake.strings.put(this.store.sessionCurrentKey("1006"), "run-ghost-1006");

		AiSessionPurgeService.PurgeResult legal = this.service.purge("1006", "test");

		assertThat(legal.complete()).as("合法记录与 ghost current 不影响正常销毁").isTrue();
		assertThat(this.fake.strings).doesNotContainKey(legalRecordKey)
			.doesNotContainKey(this.store.sessionCurrentKey("1006"))
			.doesNotContainKey(this.store.sessionRunsKey("1006"))
			.doesNotContainKey(this.store.sessionActiveKey("1006"));
	}

	@Test
	void nonObjectRecordAnchorIsRebuiltAndPurged() {
		String recordKey = AiSessionService.keyFor("1008");
		this.fake.strings.put(recordKey, "[\"not-object\"]");

		AiSessionPurgeService.PurgeResult result = this.service.purge("1008", "test");

		assertThat(result.complete()).as("非对象 record 锚点在 arm 阶段被重建后完成删除").isTrue();
		assertThat(result.errors()).isEmpty();
		assertThat(this.fake.strings).doesNotContainKey(recordKey);
	}

	@Test
	void sessionRecordRewrittenAfterGuardIsDeletedWithoutPrefixCollisionSkip() {
		String runId = "run-record-race";
		seedBusinessKeys(runId);
		String recordKey = AiSessionService.keyFor(SESSION_A);
		String foreignRecordKey = AiSessionService.keyFor("foreign-record-race");
		this.fake.strings.put(foreignRecordKey, "{\"sessionId\":\"foreign-record-race\"}");
		java.util.concurrent.atomic.AtomicInteger rewrites = new java.util.concurrent.atomic.AtomicInteger();
		this.fake.beforeStringRead = (key, read) -> {
			if (recordKey.equals(key) && read == 2) {
				this.fake.strings.put(recordKey, "foreign-current-index");
				rewrites.incrementAndGet();
			}
		};

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(rewrites).as("改写必须发生在 guard 之后、删除前 GET 之前").hasValue(1);
		assertThat(result.complete()).isTrue();
		assertThat(result.session().recordDeleted()).isTrue();
		assertThat(result.warnings()).noneMatch(warning -> warning.contains("前缀碰撞"));
		assertThat(this.fake.strings).as("当前会话的精确键照常删除")
			.doesNotContainKey(recordKey)
			.doesNotContainKey(this.store.runKey(runId))
			.doesNotContainKey(this.store.pendingKey(runId))
			.doesNotContainKey(this.store.sessionCurrentKey(SESSION_A));
		assertThat(this.fake.strings).as("他会话记录不因前缀或值形状被误删").containsKey(foreignRecordKey);
		assertThat(this.fake.deleted).contains(recordKey).doesNotContain(foreignRecordKey);
	}

	@Test
	void sessionCurrentRewrittenAfterEnumerationIsDeletedWithoutPrefixCollisionSkip() {
		String runId = "run-current-race";
		seedBusinessKeys(runId);
		String currentKey = this.store.sessionCurrentKey(SESSION_A);
		String foreignRunId = "run-foreign-current-race";
		seedRun(foreignRunId, "foreign-current-race", RunSnapshot.DONE, false);
		String foreignRecordKey = AiSessionService.keyFor("foreign-current-race");
		String foreignCurrentKey = this.store.sessionCurrentKey("foreign-current-race");
		this.fake.strings.put(foreignRecordKey, "{\"sessionId\":\"foreign-current-race\"}");
		this.fake.strings.put(foreignCurrentKey, foreignRunId);
		java.util.concurrent.atomic.AtomicInteger rewrites = new java.util.concurrent.atomic.AtomicInteger();
		this.fake.beforeStringRead = (key, read) -> {
			if (currentKey.equals(key) && read == 2) {
				this.fake.strings.put(currentKey, "{\"sessionId\":\"foreign-current-race\"}");
				rewrites.incrementAndGet();
			}
		};

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_A, "test");

		assertThat(rewrites).as("改写必须发生在枚举之后、删除前 GET 之前").hasValue(1);
		assertThat(result.complete()).isTrue();
		assertThat(result.session().currentDeleted()).isTrue();
		assertThat(result.warnings()).noneMatch(warning -> warning.contains("前缀碰撞"));
		assertThat(this.fake.strings).as("当前会话的精确键照常删除")
			.doesNotContainKey(currentKey)
			.doesNotContainKey(this.store.runKey(runId))
			.doesNotContainKey(this.store.pendingKey(runId))
			.doesNotContainKey(AiSessionService.keyFor(SESSION_A));
		assertThat(this.fake.strings).as("他会话 run/current/record 全部保留")
			.containsKey(this.store.runKey(foreignRunId))
			.containsKey(this.store.pendingKey(foreignRunId))
			.containsKey(foreignCurrentKey)
			.containsKey(foreignRecordKey);
		assertThat(this.fake.deleted).contains(currentKey)
			.doesNotContain(foreignCurrentKey, foreignRecordKey, this.store.runKey(foreignRunId));
	}

	// ── 种子 ────────────────────────────────────────────────────────────────

	private AiSessionPurgeService serviceWith(RunStore runStore) {
		return new AiSessionPurgeService(this.fake.redis, runStore, this.gate, this.cancellations, this.memory,
				this.guard, this.pendingStore, this.properties);
	}

	private void seedBusinessKeys(String runId) {
		seedRun(runId, SESSION_A, RunSnapshot.DONE, true);
		this.fake.strings.put(this.store.sessionCurrentKey(SESSION_A), runId);
		this.fake.strings.put(AiSessionService.keyFor(SESSION_A), "{\"sessionId\":\"" + SESSION_A + "\"}");
	}

	private void assertEnumerationFailurePreservesBusinessKeys(AiSessionPurgeService.PurgeResult result, String runId) {
		assertThat(result.phase()).as("active 枚举失败必须在删除前中止").isEqualTo("enumerate");
		assertThat(result.complete()).isFalse();
		assertThat(this.fake.strings).as("run/current/record 代表键全部保留")
			.containsKey(this.store.runKey(runId))
			.containsKey(this.store.pendingKey(runId))
			.containsKey(this.store.sessionCurrentKey(SESSION_A))
			.containsKey(AiSessionService.keyFor(SESSION_A));
		assertThat(this.fake.sets).containsKey(this.store.sessionRunsKey(SESSION_A));
		assertThat(this.fake.zsets).containsKey(this.store.sessionActiveKey(SESSION_A));
	}

	private void seedRun(String runId, String sessionId, String status, boolean indexedForSession) {
		writeSnapshot(runId, sessionId, status);
		this.fake.strings.put(this.store.pendingKey(runId), "{}");
		if (indexedForSession) {
			this.fake.sets
				.computeIfAbsent(this.store.sessionRunsKey(SESSION_A),
						ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet())
				.add(runId);
		}
	}

	/** 原样写入快照 JSON（坏值）并登记进本会话索引。 */
	private void seedRawIndexedRun(String runId, String json) {
		this.fake.strings.put(this.store.runKey(runId), json);
		this.fake.strings.put(this.store.pendingKey(runId), "{}");
		this.fake.sets
			.computeIfAbsent(this.store.sessionRunsKey(SESSION_A),
					ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet())
			.add(runId);
	}

	private void writeSnapshot(String runId, String sessionId, String status) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(sessionId);
		snapshot.setStatus(status);
		snapshot.setTenantId(ALICE.tenantId());
		snapshot.setUserId(ALICE.userId());
		try {
			this.fake.strings.put(this.store.runKey(runId), com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private void seedObserved(TenantUser identity, String runId) {
		this.fake.hashes.computeIfAbsent(observedKey(identity, runId),
				ignored -> new java.util.concurrent.ConcurrentHashMap<>()).put("call-1", "1|inst-a");
	}

	private static String observedKey(TenantUser identity, String runId) {
		return TenantKeyScope.scoped(com.example.configmgr.ai.observe.SettlementObservationStore.KEY_PREFIX,
				identity.tenantId(), identity.userId(), runId);
	}

}
