package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.feedback.RedisFeedbackStore;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.observe.SettlementObservationStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClientRequestRegistry;
import com.example.configmgr.ai.run.CreateTaskDraftStore;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 会话销毁的编排/存储语义（真 RunStore + 真 Redis 记忆仓储 + H2 + 进程内 Redis 替身）。
 *
 * <p>覆盖用户裁决的验收面：A/B 只删 A、合法号前缀相邻安全、业务数据全在、重复删除幂等、
 * 枚举失败不半删、Redis 部分失败如实且可重试、feedback/chat 删除、
 * 活跃 run 先取消且 16 键延后、销毁后记忆不被写回、本地镜像/草稿给出客户端清理指令。
 */
class AiSessionPurgeServiceTest {

	private static final String SESSION_A = "1001";

	private static final String SESSION_B = "1002";

	private static final long TENANT_A = 1L;

	private static final long USER_A = 101L;

	private static final long TENANT_B = 2L;

	private static final long USER_B = 201L;

	private static final String RUN_A = TestRunIds.of(SESSION_A, "a");

	private static final String RUN_B = TestRunIds.of(SESSION_B, "b");

	private static final String RUN_OLD = TestRunIds.of(SESSION_A, "old");

	private static final String RUN_NEW = TestRunIds.of(SESSION_A, "new");

	/** 同一 sessionId 的另一身份用例：runId 的会话仍是 SESSION_A，只是 run 不同。 */
	private static final String RUN_B_SAME_SESSION = TestRunIds.of(SESSION_A, "b-same-session");

	@TempDir
	Path tempDir;

	private Fixture fixture;

	/** 用例默认身份（与生产 HTTP 边界一致：所有键/台账都按当前身份拼）。 */
	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT_A, USER_A);
		this.fixture = new Fixture(this.tempDir);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	// ── A/B 与业务隔离 ───────────────────────────────────────────────────────

	@Test
	void purgeDeletesOnlySessionAAndLeavesSessionBAndBusinessDataUntouched() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		seedFullSession(SESSION_B, RUN_B, "call-b");
		Path businessFile = writeFile("business.bin", "keep");
		seedBusinessKeys();
		this.fixture.jdbc.execute("CREATE TABLE jobs (id BIGINT PRIMARY KEY, name VARCHAR(50))");
		this.fixture.jdbc.update("INSERT INTO jobs (id, name) VALUES (1, 'keep-job')");

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A,
				this.fixture.store.instanceId());

		assertThat(result.complete()).as("静态数据全删成功").isTrue();
		assertThat(result.found()).isTrue();
		assertThat(result.errors()).isEmpty();
		assertThat(result.deferred()).isEmpty();
		assertThat(countFeedback(SESSION_A)).as("反馈 HASH 一并删净").isZero();
		assertThat(result.clientCleanup().mirrorKey())
			.as("镜像键形与身份段一致").isEqualTo("ai-mirror:" + TENANT_A + ":" + USER_A + ":" + SESSION_A);

		// A 的 AI 数据全没了
		for (String key : sixteenKeys(RUN_A)) {
			assertThat(this.fixture.fake.strings).as("run 级 16 键之一必须删除：%s", key)
				.doesNotContainKey(key);
		}
		for (String key : List.of(this.fixture.store.beatKey(RUN_A), this.fixture.store.activityKey(RUN_A),
				this.fixture.cancellations.keyFor(RUN_A))) {
			assertThat(this.fixture.fake.strings).as("观测/取消键也必须删除：%s", key).doesNotContainKey(key);
		}
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.runKey(RUN_A));
		assertThat(this.fixture.fake.hashes).doesNotContainKey(this.fixture.store.contextKey(SESSION_A));
		assertThat(this.fixture.fake.lists).doesNotContainKey(this.fixture.store.contextLedgerKey(SESSION_A));
		assertThat(this.fixture.fake.hashes)
			.doesNotContainKey(ConversationTranscriptStore.dataKey(SESSION_A));
		assertThat(this.fixture.fake.zsets)
			.doesNotContainKey(ConversationTranscriptStore.orderKey(SESSION_A));
		assertThat(this.fixture.fake.lists)
			.doesNotContainKey(TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, SESSION_A));
		assertThat(this.fixture.fake.lists).doesNotContainKey(this.fixture.memory.keyFor(SESSION_A));
		assertThat(this.fixture.fake.strings).doesNotContainKey(AiSessionService.keyFor(SESSION_A));
		assertThat(this.fixture.fake.strings)
			.doesNotContainKey(this.fixture.store.sessionCurrentKey(SESSION_A));
		assertThat(this.fixture.fake.zsets.getOrDefault(runListIndexKey(), java.util.Map.of()))
			.as("身份 run 索引里不得再有 run-a").doesNotContainKey(RUN_A);
		assertThat(this.fixture.store.runListPage(TENANT_A, USER_A, 0L, 64).runIds())
			.as("重启扫描的发现面只剩 B（A 不会复活）").containsExactly(RUN_B);
		assertThat(this.fixture.store.get(RUN_A)).isNull();
		assertThat(this.fixture.store.sessionCurrentRunId(SESSION_A)).isNull();
		assertThat(countFeedback(SESSION_A)).isZero();

		// B 的 AI 数据一条都没动
		for (String key : sixteenKeys(RUN_B)) {
			assertThat(this.fixture.fake.strings).as("B 的 run 级键必须保留：%s", key).containsKey(key);
		}
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.runKey(RUN_B));
		assertThat(this.fixture.fake.hashes).containsKey(this.fixture.store.contextKey(SESSION_B));
		assertThat(this.fixture.fake.lists).containsKey(this.fixture.memory.keyFor(SESSION_B));
		assertThat(this.fixture.fake.strings).containsKey(AiSessionService.keyFor(SESSION_B));
		assertThat(this.fixture.fake.zsets.getOrDefault(runListIndexKey(), java.util.Map.of()))
			.as("B 的 run 仍在身份索引里").containsKey(RUN_B);
		assertThat(countFeedback(SESSION_B)).isEqualTo(1);

		// 业务面：键、文件、表都不得被碰
		for (String key : businessKeys()) {
			assertThat(this.fixture.fake.strings).as("业务键 %s 必须原样保留", key).containsKey(key);
		}
		assertThat(Files.exists(businessFile)).as("业务文件不得被删").isTrue();
		assertThat(this.fixture.jdbc.queryForObject("SELECT COUNT(*) FROM jobs", Integer.class)).isEqualTo(1);
	}

	/**
	 * <b>B3c·R31：run 级键按会话槽删除</b>。runId 自带会话，purge 的 16 键必须与写入方落同一把
	 * {@code {c:<escaped-cid>}:<runId>} 键；旧身份 tag 形不得出现或残留。
	 */
	@Test
	void purgeDeletesConversationScopedRunKeys() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		String runKey = this.fixture.store.runKey(RUN_A);
		assertThat(runKey).as("run 快照使用会话槽")
			.isEqualTo(RunStore.RUN_PREFIX + "{c:" + SESSION_A + "}:" + RUN_A);
		assertThat(this.fixture.fake.strings).containsKey(runKey);

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(result.deferred()).isEmpty();
		assertThat(this.fixture.fake.strings).as("会话槽 run 快照已删除").doesNotContainKey(runKey);
		assertThat(this.fixture.fake.strings)
			.doesNotContainKey(this.fixture.store.pendingKey(RUN_A))
			.doesNotContainKey(this.fixture.store.claimKey(RUN_A))
			.doesNotContainKey(this.fixture.cancellations.keyFor(RUN_A));
		assertThat(this.fixture.fake.strings)
			.as("旧身份 tag 的 run 键不得出现")
			.doesNotContainKey(RunStore.RUN_PREFIX + "{" + TENANT_A + ":" + USER_A + ":run:" + RUN_A + "}");
	}

	@Test
	void invalidSessionIdIsRejectedBeforeAnyRedisInteraction() {
		assertThatThrownBy(() -> this.fixture.service.purge("{}", "test"))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> this.fixture.service.purge("0", "test"))
			.isInstanceOf(IllegalArgumentException.class);

		assertThat(this.fixture.fake.deleted).as("非法号不得删除任何键").isEmpty();
		assertThat(this.fixture.fake.strings).isEmpty();
		assertThat(this.fixture.fake.hashes).isEmpty();
		assertThat(this.fixture.fake.lists).isEmpty();
	}

	@Test
	void prefixCollisionsDoNotDeleteNeighbourSessions() throws Exception {
		// 1001 / 10011 / 10012 前缀碰撞：所有删除都按精确键（transcript/ctx/memory），不做前缀匹配
		seedContextAndMemory("1001", null);
		seedContextAndMemory("10011", null);
		seedContextAndMemory("10012", null);
		seedContextAndMemory("1002", null);
		seedContextAndMemory("10021", null);

		this.fixture.service.purge("1001", "test");
		this.fixture.service.purge("1002", "test");

		assertThat(this.fixture.fake.hashes).doesNotContainKey(this.fixture.store.contextKey("1001"));
		assertThat(this.fixture.fake.lists).doesNotContainKey(this.fixture.store.contextLedgerKey("1001"));
		assertThat(this.fixture.fake.lists)
			.doesNotContainKey(TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, "1001"));
		assertThat(this.fixture.fake.hashes).doesNotContainKey(ConversationTranscriptStore.dataKey("1001"));
		assertThat(this.fixture.fake.lists).doesNotContainKey(this.fixture.memory.keyFor("1001"));

		assertThat(this.fixture.fake.hashes).as("abcd 的上下文必须保留")
			.containsKey(this.fixture.store.contextKey("10011"));
		assertThat(this.fixture.fake.lists).as("abcd 的台账必须保留")
			.containsKey(this.fixture.store.contextLedgerKey("10011"));
		assertThat(this.fixture.fake.lists).as("abcd 的安全台账必须保留")
			.containsKey(TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, "10011"));
		assertThat(this.fixture.fake.hashes).as("abcd 的 transcript 必须保留")
			.containsKey(ConversationTranscriptStore.dataKey("10011"));
		assertThat(this.fixture.fake.lists).as("abcd 的记忆必须保留")
			.containsKey(this.fixture.memory.keyFor("10011"));

		assertThat(this.fixture.fake.hashes).as("abc:1 的上下文必须保留")
			.containsKey(this.fixture.store.contextKey("10012"));
		assertThat(this.fixture.fake.hashes).as("abc 的销毁不得误删 abc:1 的 transcript")
			.containsKey(ConversationTranscriptStore.dataKey("10012"));
		assertThat(this.fixture.fake.lists).as("abc:1 的记忆必须保留")
			.containsKey(this.fixture.memory.keyFor("10012"));

		// 数值前缀相邻：1002 的销毁不得影响 10021
		assertThat(this.fixture.fake.hashes).as("a*b 自己的上下文已删")
			.doesNotContainKey(this.fixture.store.contextKey("1002"));
		assertThat(this.fixture.fake.hashes).as("a*b 自己的 transcript 已删")
			.doesNotContainKey(ConversationTranscriptStore.dataKey("1002"));
		assertThat(this.fixture.fake.hashes).as("axb 的上下文不得被 a*b 的通配误删")
			.containsKey(this.fixture.store.contextKey("10021"));
		assertThat(this.fixture.fake.hashes).as("axb 的 transcript 不得被 a*b 的通配误删")
			.containsKey(ConversationTranscriptStore.dataKey("10021"));
	}

	@Test
	void currentIndexValueFromAnotherSessionFailsClosedWithoutCollisionSkip() {
		// 1001 的 current 索引里放着另一会话的会话记录 JSON：该值不是 runId，枚举必须失败关闭，
		// 不得再以“前缀碰撞”名义静默跳过并继续删除其他键。
		String foreignCurrentKey = this.fixture.store.sessionCurrentKey("1001");
		this.fixture.fake.strings.put(foreignCurrentKey,
				"{\"sessionId\":\"10012\",\"lastActivity\":\"2026-10-25T00:00:00Z\",\"rounds\":1}");
		String ownRecordKey = AiSessionService.keyFor("10012");
		this.fixture.fake.strings.put(ownRecordKey, "{\"sessionId\":\"10012\",\"rounds\":1}");

		AiSessionPurgeService.PurgeResult first = this.fixture.service.purge("1001", "test");

		assertThat(first.phase()).as("损坏 current 值导致枚举失败关闭").isEqualTo("enumerate");
		assertThat(first.complete()).isFalse();
		assertThat(first.warnings()).as("不再误判前缀碰撞").noneMatch(warning -> warning.contains("前缀碰撞"));
		assertThat(this.fixture.fake.strings).as("失败关闭不得误删本会话或他会话的键")
			.containsKey(foreignCurrentKey).containsKey(ownRecordKey);

		AiSessionPurgeService.PurgeResult second = this.fixture.service.purge("10012", "test");

		assertThat(second.complete()).isTrue();
		assertThat(this.fixture.fake.strings).as("按自己的 sessionId 销毁时，才删自己的会话记录")
			.doesNotContainKey(ownRecordKey);
		assertThat(this.fixture.fake.strings).as("1001 的损坏 current 索引仍不是 10012 的所有物")
			.containsKey(foreignCurrentKey);
	}

	// ── 会话级 create_task 候选草案（ai:ctdraft）：精确单键删除 + 失败可重试 ─────

	@Test
	void purgeDeletesExportDraftAndConfirmedKeysWithoutTouchingAnotherRun() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		ExportFilterDraftStore exportDrafts = new ExportFilterDraftStore(this.fixture.fake.redis,
				this.fixture.properties);
		ReflectionTestUtils.setField(this.fixture.service, "exportFilterDraftStore", exportDrafts);
		String draft = ExportFilterDraftStore.draftKey(SESSION_A, RUN_A);
		String confirmed = ExportFilterDraftStore.confirmedKey(RUN_A, "call-a");
		String otherDraft = ExportFilterDraftStore.draftKey(SESSION_B, RUN_B);
		String otherConfirmed = ExportFilterDraftStore.confirmedKey(RUN_B, "call-b");
		this.fixture.fake.strings.put(draft, "{}");
		this.fixture.fake.strings.put(confirmed, "{}");
		this.fixture.fake.strings.put(otherDraft, "{}");
		this.fixture.fake.strings.put(otherConfirmed, "{}");

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(this.fixture.fake.strings).doesNotContainKey(draft).doesNotContainKey(confirmed);
		assertThat(this.fixture.fake.strings).containsKey(otherDraft).containsKey(otherConfirmed);
	}

	@Test
	void exportDraftDeleteFailureKeepsRunDiscoverableForRetry() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		ExportFilterDraftStore exportDrafts = new ExportFilterDraftStore(this.fixture.fake.redis,
				this.fixture.properties);
		ReflectionTestUtils.setField(this.fixture.service, "exportFilterDraftStore", exportDrafts);
		String draft = ExportFilterDraftStore.draftKey(SESSION_A, RUN_A);
		String confirmed = ExportFilterDraftStore.confirmedKey(RUN_A, "call-a");
		this.fixture.fake.strings.put(draft, "{}");
		this.fixture.fake.strings.put(confirmed, "{}");
		this.fixture.fake.failDeleteContaining = "ai:export:";

		AiSessionPurgeService.PurgeResult partial = this.fixture.service.purge(SESSION_A, "test");

		assertThat(partial.complete()).isFalse();
		assertThat(partial.errors()).anyMatch(error -> error.contains("export filter draft"));
		assertThat(this.fixture.fake.strings).containsKey(draft).containsKey(confirmed);
		assertThat(this.fixture.store.get(RUN_A)).isNotNull();
		assertThat(this.fixture.pendingStore.current(SESSION_A)).isNotNull();

		this.fixture.fake.failDeleteContaining = null;
		AiSessionPurgeService.PurgeResult retry = this.fixture.service.purge(SESSION_A, "test");

		assertThat(retry.complete()).isTrue();
		assertThat(this.fixture.fake.strings).doesNotContainKey(draft).doesNotContainKey(confirmed);
	}

	@Test
	void purgeDeletesTheSessionCreateTaskDraftKey() {
		// 没有独立索引/枚举面的会话键：只有草案时 found 也必须为真，且按同一键拼接口精确删除。
		String draftKey = CreateTaskDraftStore.sessionKey(SESSION_A);
		this.fixture.fake.hashes.put(draftKey, new LinkedHashMap<>(Map.of("42", "{}")));

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(result.found()).as("草案键存在即计入 found（不靠 TTL 静默残留）").isTrue();
		assertThat(this.fixture.fake.hashes).doesNotContainKey(draftKey);
		assertThat(this.fixture.fake.deleted).contains(draftKey);
	}

	@Test
	void purgeDeletesTheSessionActivityShardCursorKey() {
		String draftKey = CreateTaskDraftStore.sessionKey(SESSION_A);
		this.fixture.fake.hashes.put(draftKey, new LinkedHashMap<>(Map.of("42", "{}")));
		String cursorKey = TenantKeyScope.scoped(SessionActivityRenewal.SHARD_CURSOR_PREFIX, SESSION_A);
		this.fixture.fake.hashes.put(cursorKey, new LinkedHashMap<>(Map.of("pass", "7", "runsScan", "42")));

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("errors=" + result.errors() + " warnings=" + result.warnings()).isTrue();
		assertThat(this.fixture.fake.hashes).as("活动续期游标不靠 TTL 自然过期").doesNotContainKey(cursorKey);
		assertThat(this.fixture.fake.deleted).contains(cursorKey);
	}

	@Test
	void createTaskDraftDeleteFailureIsReportedThenRetriedToCompletion() {
		String draftKey = CreateTaskDraftStore.sessionKey(SESSION_A);
		this.fixture.fake.hashes.put(draftKey, new LinkedHashMap<>(Map.of("42", "{}")));
		this.fixture.fake.failDeleteContaining = "ai:ctdraft:";

		AiSessionPurgeService.PurgeResult partial = this.fixture.service.purge(SESSION_A, "test");

		assertThat(partial.complete()).as("草案键没删掉不得报成功").isFalse();
		assertThat(partial.errors()).as("失败必须如实列出（可重试）").anyMatch(error -> error.contains("ctdraft"));
		assertThat(this.fixture.fake.hashes).as("键仍在 ⇒ 由 pending/重试补删").containsKey(draftKey);
		assertThat(this.fixture.pendingStore.current(SESSION_A)).as("失败保留 pending").isNotNull();

		this.fixture.fake.failDeleteContaining = null;
		AiSessionPurgeService.PurgeResult retry = this.fixture.service.purge(SESSION_A, "test");

		assertThat(retry.complete()).as("修复后重试应完成").isTrue();
		assertThat(retry.errors()).isEmpty();
		assertThat(this.fixture.fake.hashes).doesNotContainKey(draftKey);
	}

	@Test
	void repeatPurgeIsIdempotentAndSecondCallReportsNothingFound() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");

		AiSessionPurgeService.PurgeResult first = this.fixture.service.purge(SESSION_A, "test");
		AiSessionPurgeService.PurgeResult second = this.fixture.service.purge(SESSION_A, "test");

		assertThat(first.complete()).isTrue();
		assertThat(second.complete()).as("重复删除必须 200/complete=true").isTrue();
		assertThat(second.found()).as("第二次什么也没有").isFalse();
		assertThat(second.errors()).isEmpty();
		assertThat(second.deferred()).isEmpty();
		assertThat(countFeedback(SESSION_A)).as("反馈 HASH 已随首轮删除").isZero();
	}

	// ── 失败口径：枚举失败不半删；部分失败如实可重试 ─────────────────────────

	@Test
	void enumerationFailureDeletesNothing() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		RunStore spyStore = org.mockito.Mockito.spy(this.fixture.store);
		when(spyStore.sessionRunIds(SESSION_A, AiSessionPurgeService.MAX_ENUMERATED_RUNS))
			.thenThrow(new com.example.configmgr.common.AiStateUnavailableException("模拟索引读失败", null));
		AiSessionPurgeService service = serviceWithStore(spyStore);

		AiSessionPurgeService.PurgeResult result = service.purge(SESSION_A, "test");

		assertThat(result.complete()).isFalse();
		assertThat(result.phase()).isEqualTo("enumerate");
		assertThat(this.fixture.fake.deleted).as("枚举失败：除登记台账的写路径外一个数据键都不许删")
			.noneMatch(key -> key.contains(":run:") || key.contains(":ctx:") || key.contains("chat:mem:")
					|| key.contains("ai:session:") || key.contains("ai:purge:guard:"));
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.runKey(RUN_A));
		assertThat(this.fixture.fake.hashes).containsKey(this.fixture.store.contextKey(SESSION_A));
		assertThat(countFeedback(SESSION_A)).isEqualTo(1);
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.guard.keyFor(SESSION_A));
		assertThat(this.fixture.pendingStore.current(SESSION_A))
			.as("枚举失败必须保留 durable 台账（可重试），但不得装守卫").isNotNull();
	}

	@Test
	void redisPartialFailureIsReportedThenRetryCompletes() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		this.fixture.fake.failDelete = true;

		AiSessionPurgeService.PurgeResult partial = this.fixture.service.purge(SESSION_A, "test");

		assertThat(partial.complete()).isFalse();
		assertThat(partial.errors()).as("部分失败必须如实列出").isNotEmpty();
		assertThat(this.fixture.fake.strings).as("Redis 键仍在（可重试）")
			.containsKey(this.fixture.store.runKey(RUN_A));

		this.fixture.fake.failDelete = false;
		AiSessionPurgeService.PurgeResult retry = this.fixture.service.purge(SESSION_A, "test");

		assertThat(retry.complete()).as("修复后重试应完成").isTrue();
		assertThat(retry.errors()).isEmpty();
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.runKey(RUN_A));
		assertThat(this.fixture.fake.hashes).doesNotContainKey(RunStore.CONTEXT_PREFIX + SESSION_A);
	}

	// ── 活跃 run：取消一次 + 16 键延后 + 终态后补删 ─────────────────────────

	@Test
	void activeRunIsCancelledOnceAndItsRunKeysAreDeferredUntilTerminal() throws Exception {
		seedRun(RUN_A, SESSION_A, RunSnapshot.RUNNING);
		seedPending(RUN_A, "call-a");
		seedMemory(SESSION_A);
		this.fixture.store.markSessionCurrent(SESSION_A, RUN_A);

		AiSessionPurgeService.PurgeResult first = this.fixture.service.purge(SESSION_A, "test");

		assertThat(first.complete()).isFalse();
		assertThat(first.deferred()).hasSize(1);
		assertThat(first.deferred().get(0).runId()).isEqualTo(RUN_A);
		assertThat(first.deferred().get(0).reason()).isEqualTo("RUN_ACTIVE");
		assertThat(this.fixture.fake.strings).as("活跃 run 的 16 键必须延后").containsKey(
				this.fixture.store.runKey(RUN_A));
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.pendingKey(RUN_A));
		assertThat(this.fixture.fake.strings).as("取消标志是重启不复活的前提").containsKey(
				this.fixture.cancellations.keyFor(RUN_A));
		assertThat(this.fixture.cancellations.cancelState(RUN_A))
			.as("重启续跑扫描看到的是 CANCELLED（不会复活执行）")
			.isEqualTo(CancellationRegistry.CancelState.CANCELLED);
		assertThat(this.fixture.store.runListPage(TENANT_A, USER_A, 0L, 64).runIds())
			.as("活跃 run 仍可被发现，但带着取消标志").contains(RUN_A);
		this.fixture.memory.saveAll(SESSION_A, List.of(new UserMessage("终局迟到写回")));
		assertThat(this.fixture.fake.lists).as("活跃 run 延后期间，终局记忆写仍被 guard 拒绝")
			.doesNotContainKey(this.fixture.memory.keyFor(SESSION_A));
		assertThat(first.clientCleanup().draftToolCallIds()).containsExactly("call-a");
		verify(this.fixture.cancellations, times(1)).cancel(RUN_A, "test");

		// 第二次仍活跃：不得重复取消（真实 CancellationRegistry 从 Redis/本地加速态读到已取消）
		AiSessionPurgeService.PurgeResult second = this.fixture.service.purge(SESSION_A, "test");
		assertThat(second.deferred()).hasSize(1);
		verify(this.fixture.cancellations, times(1)).cancel(RUN_A, "test");

		// 终态后重试：16 键补删，不再调用 cancel
		writeSnapshot(RUN_A, SESSION_A, RunSnapshot.CANCELLED);
		AiSessionPurgeService.PurgeResult third = this.fixture.service.purge(SESSION_A, "test");

		assertThat(third.complete()).isTrue();
		assertThat(third.deferred()).isEmpty();
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.runKey(RUN_A));
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.pendingKey(RUN_A));
		assertThat(this.fixture.fake.strings).as("终态后取消标志随观测键一起清掉")
			.doesNotContainKey(this.fixture.cancellations.keyFor(RUN_A));
		verify(this.fixture.cancellations, times(1)).cancel(RUN_A, "test");
	}

	/**
	 * <b>F3：驱动已死的取消轮必须被销毁流程收尾，销毁才能 complete</b>。
	 *
	 * <h2>缺陷</h2>
	 * {@code cancelActiveRuns} 只写 Redis 旗标，然后 {@code awaitTerminal} 等一个短窗口；
	 * 驱动进程已死（或被 kill -9）时没人写终态 ⇒ 该 run 永远 {@code RUN_ACTIVE} /
	 * {@code deferred}，而 {@code ai:purge:pending} 无 TTL ⇒ <b>会话永久 410 且删不掉</b>。
	 *
	 * <h2>本批口径</h2>
	 * 已确认取消（旗标存在）的活跃 run 调 {@link RecoveryCoordinator#stop(String)}
	 * （抢租约 + 校验取消事实 + 按归档终帧幂等，绝不驱动模型）；收敛成终态后按既有路径删键。
	 */
	@Test
	void canceledRunWithoutDriverIsFinalizedSoThePurgeCompletes() throws Exception {
		seedRun(RUN_A, SESSION_A, RunSnapshot.RUNNING);
		seedPending(RUN_A, "call-a");
		seedMemory(SESSION_A);
		this.fixture.store.markSessionCurrent(SESSION_A, RUN_A);

		RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);
		when(coordinator.stop(RUN_A)).thenAnswer(invocation -> {
			// 复刻 stop 的可判定后果：run 落 CANCELLED（卡收口另测）。
			writeSnapshot(RUN_A, SESSION_A, RunSnapshot.CANCELLED);
			return RecoveryExecutionResult.of("CANCELLED", null, SESSION_A, RUN_A);
		});
		wireRecoveryCoordinator(this.fixture.service, coordinator);

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.deferred()).as("无驱动方的取消轮不得再被当成活跃 run 延后").isEmpty();
		assertThat(result.complete()).as("取消收尾落终态后，销毁必须能完成（不再永久重试）").isTrue();
		verify(coordinator).stop(RUN_A);
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.runKey(RUN_A));
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.pendingKey(RUN_A));
	}

	@Test
	void purgeCancelFinalizeUsesStopWithoutSessionGate() throws Exception {
		seedRun(RUN_A, SESSION_A, RunSnapshot.RUNNING);
		seedPending(RUN_A, "call-gate-free");
		seedMemory(SESSION_A);

		RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);
		when(coordinator.stop(RUN_A)).thenAnswer(invocation -> {
			writeSnapshot(RUN_A, SESSION_A, RunSnapshot.CANCELLED);
			return RecoveryExecutionResult.of("CANCELLED", null, SESSION_A, RUN_A);
		});
		wireRecoveryCoordinator(this.fixture.service, coordinator);

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		verify(coordinator).stop(RUN_A);
	}

	/**
	 * 装配取消收尾协调器；未注入时上面的用例必须因"活跃 run 被延后、销毁不 complete"而红。
	 */
	private static void wireRecoveryCoordinator(AiSessionPurgeService service, RecoveryCoordinator coordinator) {
		if (org.springframework.util.ReflectionUtils.findField(AiSessionPurgeService.class,
				"recoveryCoordinatorProvider") != null) {
			ObjectProvider<RecoveryCoordinator> provider = mock(ObjectProvider.class);
			when(provider.getIfAvailable()).thenReturn(coordinator);
			ReflectionTestUtils.setField(service, "recoveryCoordinatorProvider", provider);
		}
	}

	@Test
	void purgeGuardBlocksLateMemoryWriteBack() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		seedMemory(SESSION_A);

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");
		assertThat(result.complete()).isTrue();
		assertThat(this.fixture.fake.lists).doesNotContainKey(this.fixture.memory.keyFor(SESSION_A));

		this.fixture.memory.saveAll(SESSION_A, List.of(new UserMessage("收盘写回")));

		assertThat(this.fixture.fake.lists).as("销毁后终局 saveAll 不得复活记忆")
			.doesNotContainKey(this.fixture.memory.keyFor(SESSION_A));
	}

	// ── 会话→runId 索引：枚举只信本会话索引 ─────────────────────────────────

	private AiSessionPurgeService serviceWithStore(RunStore runStore) {
		return new AiSessionPurgeService(this.fixture.fake.redis, runStore,
				this.fixture.cancellations, this.fixture.memory,
				this.fixture.guard, this.fixture.pendingStore, this.fixture.properties,
				Duration.ZERO);
	}

	@Test
	void sessionRunIndexLimitsEnumerationToThisSessionAndLeavesOthersUntouched() throws Exception {
		seedRun(RUN_A, SESSION_A, RunSnapshot.DONE);
		seedRun(RUN_B, SESSION_B, RunSnapshot.DONE);
		this.fixture.fake.sets.put(this.fixture.store.sessionRunsKey(SESSION_A),
				new java.util.LinkedHashSet<>(Set.of(RUN_A)));
		RunStore spyStore = org.mockito.Mockito.spy(this.fixture.store);
		AiSessionPurgeService service = serviceWithStore(spyStore);

		AiSessionPurgeService.PurgeResult result = service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(result.runs()).extracting(AiSessionPurgeService.RunView::runId).containsExactly(RUN_A);
		org.mockito.Mockito.verify(spyStore, org.mockito.Mockito.never()).get(RUN_B);
		assertThat(this.fixture.fake.zsets.getOrDefault(runListIndexKey(), java.util.Map.of()))
			.as("他会话的 run 仍在自己的身份索引里").containsKey(RUN_B);
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.runKey(RUN_B));
		assertThat(this.fixture.store.sessionRunIds(SESSION_A)).as("会话销毁删除本会话索引")
			.isEmpty();
		assertThat(this.fixture.fake.sets).doesNotContainKey(this.fixture.store.sessionRunsKey(SESSION_A));

		// 重复删除：索引已空 ⇒ 无候选；仍不得误删 B、仍幂等。
		AiSessionPurgeService.PurgeResult again = service.purge(SESSION_A, "test");
		assertThat(again.complete()).isTrue();
		assertThat(again.runs()).isEmpty();
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.runKey(RUN_B));
	}

	/**
	 * 全局会话 run 索引已退役：session→runs、session:active、gate/current 共同构成 purge 候选面。
	 *
	 * <p>因此不在 session→runs 且未被其他候选面点名的 run 本轮不删（不回退全局枚举）。这一条钉住当前口径：
	 * 升级/补写由快照写入方回填索引，销毁不在枚举阶段做全量扫描。
	 */
	@Test
	void runsMissingFromTheSessionIndexAreNotDeleted() throws Exception {
		seedRun(RUN_OLD, SESSION_A, RunSnapshot.DONE);
		seedRun(RUN_NEW, SESSION_A, RunSnapshot.DONE);
		// 升级后 create 只登记了新 run；老 run 没进 session 索引。
		this.fixture.fake.sets.put(this.fixture.store.sessionRunsKey(SESSION_A),
				new java.util.LinkedHashSet<>(Set.of(RUN_NEW)));

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(result.runs()).extracting(AiSessionPurgeService.RunView::runId).containsExactly(RUN_NEW);
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.runKey(RUN_NEW));
		assertThat(this.fixture.fake.strings).as("不在索引里的 run 不在候选面（无全局回退）")
			.containsKey(this.fixture.store.runKey(RUN_OLD));
	}

	@Test
	void sessionIndexReadFailureAbortsWithoutDeletingAnything() throws Exception {
		seedRun(RUN_OLD, SESSION_A, RunSnapshot.DONE);
		seedRun(RUN_NEW, SESSION_A, RunSnapshot.DONE);
		RunStore spyStore = org.mockito.Mockito.spy(this.fixture.store);
		when(spyStore.sessionRunIds(SESSION_A, AiSessionPurgeService.MAX_ENUMERATED_RUNS))
			.thenThrow(new com.example.configmgr.common.AiStateUnavailableException("模拟索引读失败", null));
		AiSessionPurgeService service = serviceWithStore(spyStore);

		AiSessionPurgeService.PurgeResult result = service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("索引读不出来 = 候选不可知，必须 fail-closed").isFalse();
		assertThat(result.phase()).isEqualTo("enumerate");
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.runKey(RUN_OLD));
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.runKey(RUN_NEW));
		// 两个 run 都进不了删除阶段
		for (String runId : List.of(RUN_OLD, RUN_NEW)) {
			for (String key : sixteenKeys(runId)) {
				assertThat(this.fixture.fake.strings).as("枚举失败不得删 16 键：%s", key).containsKey(key);
			}
		}
	}

	// ── durable pending + 自动重试闭环 ────────────────────────────────────────

	@Test
	void failedPurgeIsRetriedByRunnerToCompletionAndGuardEntersRetention() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		this.fixture.fake.failDelete = true;
		AiSessionPurgeService.PurgeResult first = this.fixture.service.purge(SESSION_A, "test");
		assertThat(first.complete()).isFalse();
		String purgeId = first.purgeId();
		assertThat(this.fixture.pendingStore.current(SESSION_A)).isNotNull();
		assertThat(this.fixture.pendingStore.current(SESSION_A).purgeId()).isEqualTo(purgeId);

		this.fixture.fake.failDelete = false;
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(System.currentTimeMillis() + 3_600_000L);

		assertThat(report.completed()).isEqualTo(1);
		assertThat(report.failed()).isZero();
		// fix4：complete 后不再立刻移除台账 —— 保留为"一次性记忆复核"（崩溃残留补偿），到点后才移除。
		// API 语义不变：report.completed()/PurgeResult.complete() 仍然是"删除主体完成"。
		assertThat(this.fixture.pendingStore.current(SESSION_A))
			.as("完成后保留一次性记忆复核台账（fix4）").isNotNull();
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.runKey(RUN_A));
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.contextKey(SESSION_A));
		assertThat(this.fixture.guard.isArmed(SESSION_A)).as("完成后进入有限保留期").isTrue();
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.guard.keyFor(SESSION_A));
	}

	@Test
	void pendingKeepsGuardArmedAfterGuardTtlWouldHaveExpired() {
		// 只有 pending、没有 guard key（模拟 guard TTL 已到）：仍必须 armed，且记忆写被拒绝。
		this.fixture.pendingStore.register(new TenantUser(TENANT_A, USER_A), SESSION_A, "purge-pending", "test",
				1_000L);
		this.fixture.fake.strings.remove(this.fixture.guard.keyFor(SESSION_A));

		assertThat(this.fixture.guard.isArmed(SESSION_A)).isTrue();
		this.fixture.memory.saveAll(SESSION_A, List.of(new UserMessage("延迟写回")));
		assertThat(this.fixture.fake.lists).doesNotContainKey(this.fixture.memory.keyFor(SESSION_A));
	}

	@Test
	void runnerFailureDoesNotDisarmOrDropPending() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		this.fixture.fake.failDelete = true;
		this.fixture.service.purge(SESSION_A, "test");
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(System.currentTimeMillis() + 3_600_000L);

		assertThat(report.failed()).isEqualTo(1);
		assertThat(this.fixture.pendingStore.current(SESSION_A)).as("失败不得删 pending").isNotNull();
		assertThat(this.fixture.guard.isArmed(SESSION_A)).as("失败不得 blind disarm").isTrue();
	}

	/**
	 * 自动尝试耗尽的台账：runner 只退役（摘 due 成员、保留 durable 台账），不执行第 11 次；
	 * 这替代了已删除的"LIST/SCAN 孤儿恢复"——到期 ZSET 是唯一发现面，耗尽项不再占用它。
	 */
	@Test
	void runnerRetiresExhaustedPendingInsteadOfRetryingAgain() {
		long now = System.currentTimeMillis();
		this.fixture.pendingStore.register(new TenantUser(TENANT_A, USER_A), SESSION_A, "purge-exhausted",
				"test", now);
		for (int attempt = 0; attempt < SessionPurgeRetryRunner.MAX_ATTEMPTS; attempt++) {
			assertThat(this.fixture.pendingStore.isFailureRecorded(SESSION_A, "purge-exhausted", "boom")).isTrue();
		}
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(now + 3_600_000L);

		assertThat(report.attempted()).as("耗尽后不得再执行第 11 次").isZero();
		assertThat(report.completed()).isZero();
		SessionPurgePendingStore.Pending pending = this.fixture.pendingStore.current(SESSION_A);
		assertThat(pending).as("退役不删 durable 台账").isNotNull();
		assertThat(pending.attempts()).isEqualTo(SessionPurgeRetryRunner.MAX_ATTEMPTS);
		assertThat(this.fixture.fake.zsets.getOrDefault(SessionPurgePendingStore.DUE_KEY, java.util.Map.of()))
			.as("退役项不再占全局发现面")
			.doesNotContainKey(SessionPurgePendingStore.pendingKey(SESSION_A, TENANT_A, USER_A));
	}

	@Test
	void runnerDoesNothingWhenAnotherInstanceHoldsTheLease() {
		SessionPurgePendingStore pending = mock(SessionPurgePendingStore.class);
		AiSessionPurgeService service = mock(AiSessionPurgeService.class);
		LeaseService leases = mock(LeaseService.class);
		when(leases.acquire(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Duration.class)))
			.thenReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.HELD_ELSEWHERE, null, false));
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(pending, service, leases);

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(System.currentTimeMillis() + 3_600_000L);

		assertThat(report.lockAcquired()).isFalse();
		org.mockito.Mockito.verifyNoInteractions(service);
		org.mockito.Mockito.verifyNoInteractions(pending);
	}

	// ── 重复 DELETE：复用第一轮的 durable 义务（不得被后续中止抹掉） ─────────

	@Test
	void secondPurgeEnumerateFailureKeepsFirstRoundPendingAndGuard() throws Exception {
		seedRun(RUN_A, SESSION_A, RunSnapshot.RUNNING);
		seedPending(RUN_A, "call-a");
		seedMemory(SESSION_A);
		this.fixture.store.markSessionCurrent(SESSION_A, RUN_A);

		AiSessionPurgeService.PurgeResult first = this.fixture.service.purge(SESSION_A, "test");
		String firstPurgeId = this.fixture.pendingStore.current(SESSION_A).purgeId();
		int attempts = this.fixture.pendingStore.current(SESSION_A).attempts();

		RunStore spyStore = org.mockito.Mockito.spy(this.fixture.store);
		when(spyStore.sessionRunIds(SESSION_A, AiSessionPurgeService.MAX_ENUMERATED_RUNS))
			.thenThrow(new com.example.configmgr.common.AiStateUnavailableException("模拟索引读失败", null));
		AiSessionPurgeService failing = serviceWithStore(spyStore);
		AiSessionPurgeService.PurgeResult second = failing.purge(SESSION_A, "test");

		assertThat(second.phase()).isEqualTo("enumerate");
		assertThat(second.complete()).isFalse();
		assertThat(second.purgeId()).isEqualTo(firstPurgeId);
		SessionPurgePendingStore.Pending pending = this.fixture.pendingStore.current(SESSION_A);
		assertThat(pending).as("枚举失败不得删掉第一轮的 pending").isNotNull();
		assertThat(pending.attempts()).as("每轮失败如实记一次（不重置）").isEqualTo(attempts + 1);
		assertThat(this.fixture.guard.isArmed(SESSION_A)).isTrue();
		assertThat(this.fixture.fake.strings).containsKey(this.fixture.store.runKey(RUN_A));
	}

	// ── 前缀碰撞：ai:session:runs:<sid> 可能是 id="runs:<sid>" 的会话记录 ─────

	@Test
	void sessionRunsKeyHeldByAnotherSessionRecordIsNotDeleted() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		String collidingRecord = this.fixture.store.sessionRunsKey(SESSION_A);
		this.fixture.fake.strings.put(collidingRecord, "{\"sessionId\":\"runs:" + SESSION_A + "\",\"title\":\"t\"}");

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(this.fixture.fake.strings).as("他会话（id=runs:<sid>）的会话记录必须保留")
			.containsKey(collidingRecord);
		assertThat(result.warnings()).anyMatch(warning -> warning.contains("sessionRuns"));
		assertThat(result.complete()).as("跳过他会话键不算本会话删除失败").isTrue();
		assertThat(result.errors()).isEmpty();
	}

	// ── 身份隔离（租户任务 2）：跨租户同 sessionId ──────────────────────────

	/**
	 * <b>跨租户相同 sessionId 的销毁隔离</b>：A 的删除只能碰 A 身份下的键/台账。
	 *
	 * <p>覆盖面：会话记录、销毁台账/守卫、run 快照与 16 键、浏览器清理指令键形。
	 */
	@Test
	void purgeInOneIdentityDoesNotTouchAnotherIdentityWithTheSameSessionId() throws Exception {
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			seedIdentitySession(RUN_A, "call-a");
			this.fixture.fake.hashes.put(RedisFeedbackStore.keyFor(SESSION_A, TENANT_A, USER_A),
					new LinkedHashMap<>(Map.of("msg-a", "{\"r\":1}")));
		}
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			seedIdentitySession(RUN_B_SAME_SESSION, "call-b");
			this.fixture.fake.hashes.put(RedisFeedbackStore.keyFor(SESSION_A, TENANT_B, USER_B),
					new LinkedHashMap<>(Map.of("msg-b", "{\"r\":-1}")));
		}

		AiSessionPurgeService.PurgeResult result;
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			result = this.fixture.service.purge(SESSION_A, "test");
		}

		assertThat(result.complete()).as("A 自己的数据应当删净").isTrue();
		assertThat(result.found()).isTrue();
		assertThat(result.clientCleanup().mirrorKey())
			.as("镜像键形与前端一致：ai-mirror:<t>:<u>:<sid>")
			.isEqualTo("ai-mirror:" + TENANT_A + ":" + USER_A + ":" + SESSION_A);
		assertThat(result.clientCleanup().draftPrefix())
			.as("草稿前缀与前端一致：cm.ai.form.draft.<t>:<u>.")
			.isEqualTo("cm.ai.form.draft." + TENANT_A + ":" + USER_A + ".");
		assertThat(result.clientCleanup().draftToolCallIds()).containsExactly("call-a");

		// A 面确实删了（会话记录 / 台账 / 守卫 / run）
		assertThat(this.fixture.fake.strings)
			.doesNotContainKey(AiSessionService.keyFor(SESSION_A, TENANT_A, USER_A));
		// fix4：complete 之后台账仍留一条"记忆面待复核"，且它带 A 的身份（不是 B 的）。
		assertThat(this.fixture.fake.strings)
			.containsKey(SessionPurgePendingStore.pendingKey(SESSION_A, TENANT_A, USER_A));
		assertThat(this.fixture.fake.strings.get(SessionPurgePendingStore.pendingKey(SESSION_A, TENANT_A, USER_A)))
			.contains("\"tenantId\":\"1\"", "\"userId\":\"101\"", "\"verifyAtMs\"");
		assertThat(this.fixture.fake.strings)
			.containsKey(SessionPurgeGuard.keyFor(SESSION_A, TENANT_A, USER_A));
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.runKey(RUN_A));

		// B 面一条都没动（同 sessionId、不同身份）
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			assertThat(this.fixture.fake.strings)
				.as("B 的会话记录必须保留")
				.containsKey(AiSessionService.keyFor(SESSION_A, TENANT_B, USER_B));
			assertThat(this.fixture.fake.strings)
				.as("B 的 run 快照必须保留")
				.containsKey(this.fixture.store.runKey(RUN_B_SAME_SESSION));
			assertThat(this.fixture.fake.strings)
				.as("B 的销毁台账必须保留")
				.containsKey(SessionPurgePendingStore.pendingKey(SESSION_A, TENANT_B, USER_B));
			assertThat(this.fixture.guard.isArmed(SESSION_A)).as("B 的守卫必须仍然 armed").isTrue();
		}

		// 反馈面同一口径：反馈按 sessionId + tenantId + userId 精确键删，跨租户同 sessionId 不误删
		assertThat(countFeedbackFor(SESSION_A, TENANT_A, USER_A)).as("A 的反馈 HASH 必须删").isZero();
		assertThat(countFeedbackFor(SESSION_A, TENANT_B, USER_B)).as("B 的反馈 HASH 不得被 A 的销毁误删").isEqualTo(1);
	}

	private int countFeedbackFor(String sessionId, long tenantId, long userId) {
		Map<String, String> hash = this.fixture.fake.hashes.get(
				RedisFeedbackStore.keyFor(sessionId, tenantId, userId));
		return hash == null ? 0 : hash.size();
	}

	/**
	 * <b>销毁面的观测/取消键</b>：{@code ai:cancel:} 与 run 键共用会话槽
	 * {@code {c:<escaped-cid>}:<runId>}；{@code ai:observed:} 保持 tenant/user 单键边界。
	 * 删除必须与写入方是<b>同一把键</b>，不同 run 的键互不误删。
	 *
	 * <p>证红：把 {@code deleteObservabilityKeys} 里的 cancel 键改回旧身份 tag 形 ⇒
	 * 本会话的取消旗标删不掉、旧键残留，本用例立刻红。
	 */
	@Test
	void observabilityKeysAreDeletedOnlyForTheCurrentIdentity() throws Exception {
		SettlementObservationStore observations = new SettlementObservationStore();
		String cancelA = CancellationRegistry.cancelKey(RUN_A);
		String observedA;
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			observedA = observations.observedKey(RUN_A);
			seedIdentitySession(RUN_A, "call-a");
			this.fixture.fake.strings.put(cancelA, "inst-a");
			this.fixture.fake.hashes.put(observedA, new LinkedHashMap<>(Map.of("call-a", "1|inst-a")));
		}
		String cancelB;
		String observedB;
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			cancelB = CancellationRegistry.cancelKey(RUN_B_SAME_SESSION);
			observedB = observations.observedKey(RUN_B_SAME_SESSION);
			this.fixture.fake.strings.put(cancelB, "inst-b");
			this.fixture.fake.hashes.put(observedB, new LinkedHashMap<>(Map.of("call-a", "2|inst-b")));
		}
		String oldCancelA = CancellationRegistry.CANCEL_PREFIX + "{" + TENANT_A + ":" + USER_A + ":run:" + RUN_A + "}";
		assertThat(cancelA).as("cancel 键使用会话槽")
			.isEqualTo(CancellationRegistry.CANCEL_PREFIX + "{c:" + SESSION_A + "}:" + RUN_A);
		assertThat(cancelB).as("不同 run 的取消键互不相同").isNotEqualTo(cancelA);
		assertThat(observedB).isNotEqualTo(observedA);
		assertThat(this.fixture.fake.strings).as("旧身份 tag 的取消键不再产生").doesNotContainKey(oldCancelA);

		AiSessionPurgeService.PurgeResult result;
		try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			result = this.fixture.service.purge(SESSION_A, "test");
		}

		assertThat(result.complete()).isTrue();
		assertThat(this.fixture.fake.strings).as("A 的取消旗标必须随销毁删除").doesNotContainKey(cancelA);
		assertThat(this.fixture.fake.hashes).as("A 的结算观测位必须随销毁删除").doesNotContainKey(observedA);
		assertThat(this.fixture.fake.strings).as("B 的取消旗标不得被 A 的销毁误删").containsKey(cancelB);
		assertThat(this.fixture.fake.hashes).as("B 的结算观测位不得被 A 的销毁误删").containsKey(observedB);
	}

	/**
	 * <b>standalone 拓扑中性</b>：native 连接是普通 {@code RedisAsyncCommands}（非 Cluster 命令面）时，
	 * 销毁仍必须完成；观测/帧附加键按 pipeline 逐键删除。
	 */
	@Test
	void purgeCompletesOnStandaloneConnectionWithoutClusterAsyncCommands() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		String observed = TenantKeyScope.scoped(AiSessionPurgeService.OBSERVED_PREFIX, RUN_A);
		String xtrim = RunStore.runScopedKey("ai:xtrim:", RUN_A);
		String xack = RunStore.runScopedKey("ai:xack:", RUN_A);
		this.fixture.fake.hashes.put(observed, new LinkedHashMap<>(Map.of("call-a", "1|inst-a")));
		this.fixture.fake.strings.put(xtrim, "0");
		this.fixture.fake.strings.put(xack, "0");
		assertThat(this.fixture.fake.standaloneNativeAsync)
			.as("standalone native 连接是普通 RedisAsyncCommands")
			.isInstanceOf(io.lettuce.core.api.async.RedisAsyncCommands.class);

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		verify(this.fixture.fake.standaloneConnection, org.mockito.Mockito.never()).getNativeConnection();

		assertThat(result.complete()).isTrue();
		assertThat(result.errors()).isEmpty();
		assertThat(this.fixture.fake.strings).doesNotContainKey(this.fixture.store.beatKey(RUN_A))
			.doesNotContainKey(this.fixture.store.activityKey(RUN_A))
			.doesNotContainKey(this.fixture.cancellations.keyFor(RUN_A))
			.doesNotContainKey(xtrim)
			.doesNotContainKey(xack);
		assertThat(this.fixture.fake.hashes).doesNotContainKey(observed);
	}

	/** run 级 16 键必须一次删净，包含 UI 快照/版本与终态 outbox。 */
	@Test
	void purgeDeletesAllSixteenRunKeys() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		List<String> keys = sixteenKeys(RUN_A);
		assertThat(keys).as("run 级键清单必须完整").hasSize(16).doesNotHaveDuplicates();
		this.fixture.fake.strings.put(this.fixture.store.uiSnapshotKey(RUN_A), "{}");
		this.fixture.fake.strings.put(this.fixture.store.uiSnapshotVersionKey(RUN_A), "1");
		this.fixture.fake.strings.remove(this.fixture.store.terminalOutboxKey(RUN_A));
		this.fixture.fake.hashes.put(this.fixture.store.terminalOutboxKey(RUN_A),
				new LinkedHashMap<>(Map.of("payload", "{}", "state", "PENDING", "runEpoch", "0")));

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(result.errors()).isEmpty();
		for (String key : keys) {
			assertThat(this.fixture.fake.deleted).as("16 键之一必须被删除：%s", key).contains(key);
		}
		assertThat(this.fixture.fake.strings).doesNotContainKeys(keys.toArray(String[]::new));
		assertThat(this.fixture.fake.hashes).doesNotContainKey(this.fixture.store.terminalOutboxKey(RUN_A));
		assertThat(this.fixture.store.get(RUN_A)).isNull();
	}

	/** 观测/取消/帧附加键必须与写入方同一把键，standalone 下逐键删净且不产生旧身份 tag。 */
	@Test
	void observabilityKeysMatchWritersOnStandalone() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		SettlementObservationStore observations = new SettlementObservationStore();
		String observed = observations.observedKey(RUN_A);
		String xack = RunStore.runScopedKey("ai:xack:", RUN_A);
		List<String> expected = List.of(this.fixture.store.beatKey(RUN_A), this.fixture.store.activityKey(RUN_A),
				this.fixture.cancellations.keyFor(RUN_A), observed, RunStore.runScopedKey("ai:xtrim:", RUN_A), xack);
		this.fixture.fake.hashes.put(observed, new LinkedHashMap<>(Map.of("call-a", "1|inst-a")));
		this.fixture.fake.hashes.put(xack, new LinkedHashMap<>(Map.of("call-a", "1")));

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		for (String key : expected) {
			assertThat(this.fixture.fake.deleted).as("purge 必须删除写入方的同一把键：%s", key).contains(key);
		}
		assertThat(this.fixture.fake.strings).as("旧身份 tag 的取消键不得产生")
			.doesNotContainKey(CancellationRegistry.CANCEL_PREFIX + "{" + TENANT_A + ":" + USER_A + ":run:" + RUN_A
					+ "}");
	}

	/** TYPE+DEL 必须经 {@code scriptingCommands()} 下发，并覆盖 HASH/LIST/SET/ZSET/STRING 与类型不符告警。 */
	@Test
	void typeDelUsesScriptingCommandsAndDeletesExpectedTypes() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		this.fixture.fake.lists.put(this.fixture.store.contextEventsKey(SESSION_A), new ArrayList<>());
		this.fixture.fake.zsets
			.computeIfAbsent(this.fixture.store.sessionActiveKey(SESSION_A),
					ignored -> new java.util.concurrent.ConcurrentHashMap<>())
			.put(RUN_A, 0.0);
		this.fixture.fake.strings.put(ClientRequestRegistry.sessionKey(SESSION_A), "collision");

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).isTrue();
		assertThat(this.fixture.fake.scriptingCommandsCalls).as("TYPE+DEL 必须经 scriptingCommands() 下发")
			.hasPositiveValue();
		assertThat(result.warnings()).anySatisfy(warning -> assertThat(warning).contains("clientreq")
			.contains("键类型不符"));
		for (String key : List.of(ConversationTranscriptStore.dataKey(SESSION_A),
				ConversationTranscriptStore.orderKey(SESSION_A), ConversationTranscriptStore.metaKey(SESSION_A),
				ConversationTranscriptStore.truncatedKey(SESSION_A), this.fixture.store.contextKey(SESSION_A),
				this.fixture.store.contextLedgerKey(SESSION_A),
				TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, SESSION_A),
				this.fixture.store.contextEventsKey(SESSION_A))) {
			assertThat(this.fixture.fake.deleted).as("TYPE+DEL 必须删除该键：%s", key).contains(key);
		}
		assertThat(this.fixture.fake.hashes).doesNotContainKey(ConversationTranscriptStore.dataKey(SESSION_A));
		assertThat(this.fixture.fake.zsets).doesNotContainKey(ConversationTranscriptStore.orderKey(SESSION_A))
			.doesNotContainKey(this.fixture.store.sessionActiveKey(SESSION_A));
		assertThat(this.fixture.fake.lists).doesNotContainKey(this.fixture.store.contextLedgerKey(SESSION_A));
		assertThat(this.fixture.fake.sets).doesNotContainKey(this.fixture.store.sessionRunsKey(SESSION_A));
		assertThat(this.fixture.fake.strings).doesNotContainKey(ConversationTranscriptStore.truncatedKey(SESSION_A));
	}

	/** 一个身份下的一整套最小可删面（会话记录 + run + 台账 + 记忆 + 守卫）。 */
	private void seedIdentitySession(String runId, String toolCallId) throws Exception {
		TenantUser identity = RequestContextUtils.require();
		this.fixture.fake.zsets
			.computeIfAbsent(runListIndexKey(), ignored -> new java.util.concurrent.ConcurrentHashMap<>())
			.put(runId, 0.0);
		for (String key : sixteenKeys(runId)) {
			this.fixture.fake.strings.put(key, "seed");
		}
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(SESSION_A);
		snapshot.setStatus(RunSnapshot.DONE);
		snapshot.setTenantId(identity.tenantId());
		snapshot.setUserId(identity.userId());
		this.fixture.fake.strings.put(this.fixture.store.runKey(runId),
				this.fixture.mapper.writeValueAsString(snapshot));
		this.fixture.fake.strings.put(this.fixture.store.beatKey(runId), "1");
		this.fixture.fake.strings.put(this.fixture.store.activityKey(runId), "1");
		seedPending(runId, toolCallId);
		this.fixture.fake.strings.put(AiSessionService.keyFor(SESSION_A), "{}");
		this.fixture.fake.strings.put(this.fixture.store.sessionCurrentKey(SESSION_A), runId);
		// 记忆面直接落"已是最终形态"的键（saveAll 走 staging 脚本，替身只建模销毁侧脚本）。
		this.fixture.fake.lists.put(this.fixture.memory.keyFor(SESSION_A), new ArrayList<>(List.of("{}")));
		this.fixture.pendingStore.register(identity, SESSION_A, "purge-" + runId, "tester",
				System.currentTimeMillis());
		this.fixture.guard.arm(SESSION_A, "purge-" + runId, Duration.ofHours(1));
	}

	private LeaseService grantedLease() {
		LeaseService leases = mock(LeaseService.class);
		when(leases.acquire(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(Duration.class),
				org.mockito.ArgumentMatchers.anyString()))
			.thenReturn(new LeaseService.AcquireResult(LeaseService.AcquireOutcome.ACQUIRED,
					new LeaseService.Lease("ai:purge:retry:lock", 1L, "test"), true));
		when(leases.release(org.mockito.ArgumentMatchers.any())).thenReturn(true);
		when(leases.instanceId()).thenReturn("test-instance");
		return leases;
	}

	// ── 种子 ────────────────────────────────────────────────────────────────

	private void seedFullSession(String sessionId, String runId, String toolCallId) throws Exception {
		seedRun(runId, sessionId, RunSnapshot.DONE);
		seedPending(runId, toolCallId);
		seedContextAndMemory(sessionId, runId);
		this.fixture.fake.strings.put(AiSessionService.keyFor(sessionId), "{}");
		this.fixture.fake.strings.put(this.fixture.store.sessionCurrentKey(sessionId), runId);
		TenantUser identity = RequestContextUtils.require();
		this.fixture.fake.hashes.put(RedisFeedbackStore.keyFor(sessionId, identity.tenantId(), identity.userId()),
				new LinkedHashMap<>(Map.of("msg-" + sessionId, "{\"r\":1}")));
	}

	private void seedContextAndMemory(String sessionId, String runId) {
		this.fixture.fake.hashes.put(this.fixture.store.contextKey(sessionId),
				new LinkedHashMap<>(Map.of("turnNo", "0")));
		this.fixture.fake.lists.put(this.fixture.store.contextLedgerKey(sessionId), new ArrayList<>());
		this.fixture.fake.hashes.put(ConversationTranscriptStore.dataKey(sessionId),
				new LinkedHashMap<>(Map.of("1", "{\"type\":\"USER\"}")));
		this.fixture.fake.zsets.put(ConversationTranscriptStore.orderKey(sessionId),
				new java.util.concurrent.ConcurrentHashMap<>(Map.of("1", 1.0)));
		this.fixture.fake.hashes.put(ConversationTranscriptStore.metaKey(sessionId),
				new LinkedHashMap<>(Map.of("entries", "1")));
		this.fixture.fake.strings.put(ConversationTranscriptStore.truncatedKey(sessionId), "0");
		this.fixture.fake.lists.put(TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, sessionId), new ArrayList<>());
		if (runId != null) {
			this.fixture.fake.strings.put(this.fixture.store.sessionCurrentKey(sessionId), runId);
		}
		seedMemory(sessionId);
	}

	private void seedMemory(String sessionId) {
		this.fixture.fake.lists.put(this.fixture.memory.keyFor(sessionId), new ArrayList<>(List.of("{}")));
	}

	private void seedRun(String runId, String sessionId, String status) throws Exception {
		this.fixture.fake.zsets
			.computeIfAbsent(runListIndexKey(), ignored -> new java.util.concurrent.ConcurrentHashMap<>())
			.put(runId, 0.0);
		this.fixture.fake.sets
			.computeIfAbsent(this.fixture.store.sessionRunsKey(sessionId),
					ignored -> java.util.concurrent.ConcurrentHashMap.newKeySet())
			.add(runId);
		for (String key : sixteenKeys(runId)) {
			this.fixture.fake.strings.put(key, "seed");
		}
		// 快照必须最后写：16 键清单里也含 ai:run:<runId>，先写会被占位值覆盖。
		writeSnapshot(runId, sessionId, status);
		this.fixture.fake.strings.put(this.fixture.store.beatKey(runId), "1");
		this.fixture.fake.strings.put(this.fixture.store.activityKey(runId), "1");
	}

	private void writeSnapshot(String runId, String sessionId, String status) throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(sessionId);
		snapshot.setStatus(status);
		TenantUser identity = RequestContextUtils.require();
		snapshot.setTenantId(identity.tenantId());
		snapshot.setUserId(identity.userId());
		this.fixture.fake.strings.put(this.fixture.store.runKey(runId),
				this.fixture.mapper.writeValueAsString(snapshot));
	}

	private static String runListIndexKey() {
		TenantUser identity = RequestContextUtils.require();
		return RunStore.RUN_LIST_INDEX_PREFIX + identity.tenantId() + ":" + identity.userId();
	}

	private void seedPending(String runId, String toolCallId) throws Exception {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		Map<String, String> table = new LinkedHashMap<>();
		table.put(toolCallId, this.fixture.mapper.writeValueAsString(pending));
		this.fixture.fake.hashes.put(this.fixture.store.pendingKey(runId), table);
	}

	private List<String> sixteenKeys(String runId) {
		return List.of(this.fixture.store.runKey(runId), this.fixture.store.runStateKey(runId),
				this.fixture.store.pendingKey(runId), this.fixture.store.claimKey(runId),
				this.fixture.store.ledgerKey(runId), this.fixture.store.idemKey(runId),
				this.fixture.store.seqKey(runId), this.fixture.store.xeventsKey(runId),
				this.fixture.store.runLeaseKey(runId), this.fixture.store.fenceKey(runId),
				this.fixture.store.reqKey(runId), this.fixture.store.decidedKey(runId),
				this.fixture.store.runLeaseEpochKey(runId), this.fixture.store.uiSnapshotKey(runId),
				this.fixture.store.uiSnapshotVersionKey(runId), this.fixture.store.terminalOutboxKey(runId));
	}

	private void seedBusinessKeys() {
		for (String key : businessKeys()) {
			this.fixture.fake.strings.put(key, "business");
		}
	}

	private static List<String> businessKeys() {
		return List.of("jobs", "jobs:1", "job_items:job-1", "task_files:task-1", "config_staging_rows:1",
				"ai:lock:task:7", "ai:lock:job:7:IMPORT", "ai:cfg:ver", "kb:cache:doc-1", "ai:config:audit:1",
				"ai:provider:1", "ai:model:1", "ai:setting:allow.userParams");
	}

	private Path writeFile(String name, String content) throws Exception {
		Path dir = this.tempDir.resolve("files");
		Files.createDirectories(dir);
		Path file = dir.resolve(name);
		Files.writeString(file, content);
		return file;
	}

	private int countFeedback(String sessionId) {
		TenantUser identity = RequestContextUtils.require();
		return countFeedbackFor(sessionId, identity.tenantId(), identity.userId());
	}

	// ── fix4：complete 之后的一次有界"记忆面"复核（crash 残留补偿） ────────────

	/**
	 * <b>RED（fix4）：complete=true 之后必须保留一次"只复核记忆面"的台账</b>。
	 *
	 * <h2>缺陷形态</h2>
	 * 写者在 <b>RENAME 已生效、finally 复检完成之前</b> crash（JVM 死/线程被 Error 打断）时，
	 * 销毁早已报 {@code complete=true} 并把 pending 移除 —— 那份额外落地到 {@code chat:mem:*} 的历史
	 * <b>再没有人会清</b>，只能等 TTL。
	 *
	 * <h2>本批口径</h2>
	 * complete 时不再立刻移除台账：把它保留到一次<b>短期</b> {@code verifyAt}（静态常量，不新增配置面），
	 * 由既有 runner 到点只做记忆面 delete + staging + 删后复核，成功才移除台账。
	 * <b>API 语义不变</b>：{@code complete=true} 仍表示"本次删除主体已完成"。
	 */
	@Test
	void completedPurgeKeepsAOneShotVerifyPendingForCrashResidue() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");

		AiSessionPurgeService.PurgeResult result = this.fixture.service.purge(SESSION_A, "test");

		assertThat(result.complete()).as("API 语义不变：删除主体仍然完成").isTrue();
		assertThat(this.fixture.pendingStore.current(SESSION_A))
			.as("complete 后必须保留一次记忆复核台账（否则 crash 残留永远无人清）").isNotNull();
		assertThat(this.fixture.guard.isArmed(SESSION_A)).as("复核窗口内守卫必须仍 armed").isTrue();
	}

	/**
	 * <b>RED（fix4）：崩溃残留只在"到点"后被清掉，且复核只碰记忆面（DB/业务数据全不动）</b>。
	 *
	 * <p>崩溃残留直接用"最终键还在"表达（写者已死，没有任何代码再运行）——不依赖 sleep/线程运气；
	 * 时间由 {@code runner.runOnce(nowMs)} 注入。
	 */
	@Test
	void crashResidueIsRemovedOnlyAfterTheOneShotVerifyAndDbAndBusinessAreUntouched() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		assertThat(this.fixture.service.purge(SESSION_A, "test").complete()).isTrue();
		// 模拟"RENAME 生效后、finally 复检前 crash"：最终键上留着整窗历史（写者不再运行）
		List<String> lateHistory = List.of("{\"type\":\"USER\",\"content\":\"崩溃前的写回\"}",
				"{\"type\":\"ASSISTANT\",\"content\":\"崩溃前的回答\"}");
		this.fixture.fake.lists.put(this.fixture.memory.keyFor(SESSION_A), new ArrayList<>(lateHistory));
		Path businessFile = writeFile("business-fix4.bin", "keep");
		this.fixture.fake.strings.put("jobs", "business");
		// 复核前后可能还有新的反馈 field：复核绝不能再删/增它们
		this.fixture.fake.hashes
			.computeIfAbsent(RedisFeedbackStore.keyFor(SESSION_A, TENANT_A, USER_A),
					ignored -> new LinkedHashMap<>())
			.put("msg-after-" + SESSION_A, "{\"r\":1}");
		int feedbackBefore = countFeedback(SESSION_A);

		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());
		long completeAt = System.currentTimeMillis();

		SessionPurgeRetryRunner.RetryReport early = runner.runOnce(completeAt);
		assertThat(early.attempted()).as("未到 verifyAt：一条都不许执行").isZero();
		assertThat(this.fixture.fake.lists).as("未到点不得删（窗口内旧写者可能仍在收尾）")
			.containsKey(this.fixture.memory.keyFor(SESSION_A));

		runner.runOnce(completeAt + 120_000L);

		assertThat(this.fixture.fake.lists).as("到点后崩溃残留必须删净")
			.doesNotContainKey(this.fixture.memory.keyFor(SESSION_A));
		assertThat(this.fixture.pendingStore.current(SESSION_A)).as("复核成功后台账才移除").isNull();
		assertThat(countFeedback(SESSION_A)).as("复核不得再删反馈（字段数不变）").isEqualTo(feedbackBefore);
		assertThat(Files.exists(businessFile)).as("复核不得碰业务文件").isTrue();
		assertThat(this.fixture.fake.strings).as("复核不得碰业务键").containsKey("jobs");
		assertThat(this.fixture.guard.isArmed(SESSION_A)).as("复核后守卫仍按保留期 armed").isTrue();
	}

	/**
	 * <b>复核失败沿用既有有界退避/MAX_ATTEMPTS 语义</b>：删不掉就不删台账、不 disarm，
	 * 故障恢复后由同一条台账继续复核并删净（不重跑整轮销毁）。
	 */
	@Test
	void failedVerifyKeepsThePendingAndSucceedsAfterTheFailureClears() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		assertThat(this.fixture.service.purge(SESSION_A, "test").complete()).isTrue();
		this.fixture.fake.lists.put(this.fixture.memory.keyFor(SESSION_A), new ArrayList<>(List.of("{}")));
		this.fixture.fake.failDeleteContaining = "chat:mem:";
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());
		long completeAt = System.currentTimeMillis();

		SessionPurgeRetryRunner.RetryReport failed = runner.runOnce(completeAt + 120_000L);

		assertThat(failed.failed()).isEqualTo(1);
		assertThat(this.fixture.pendingStore.current(SESSION_A)).as("复核失败不得删台账").isNotNull();
		assertThat(this.fixture.fake.lists).as("残留仍在（如实失败）").containsKey(this.fixture.memory.keyFor(SESSION_A));
		assertThat(this.fixture.guard.isArmed(SESSION_A)).as("失败不得 disarm").isTrue();

		this.fixture.fake.failDeleteContaining = null;
		runner.runOnce(completeAt + 240_000L);

		assertThat(this.fixture.fake.lists).as("恢复后同一条台账继续复核并删净")
			.doesNotContainKey(this.fixture.memory.keyFor(SESSION_A));
		assertThat(this.fixture.pendingStore.current(SESSION_A)).isNull();
	}

	/**
	 * <b>老台账 JSON（没有 {@code verifyAtMs}）必须逐字兼容</b>：解析成"普通待重试"，
	 * 由 runner 走原有 retry 路径（不是复核态）；retry 完成后同样转入一次性记忆复核。
	 */
	@Test
	void legacyPendingJsonWithoutVerifyFieldIsTreatedAsANormalRetry() {
		String legacyJson = "{\"sessionId\":\"" + SESSION_A + "\",\"purgeId\":\"purge-old\",\"requestedBy\":\"t\","
				+ "\"attempts\":0,\"nextAtMs\":1000,\"createdAtMs\":1000,\"lastError\":null,"
				+ "\"tenantId\":" + TENANT_A + ",\"userId\":" + USER_A + "}";
		String key = SessionPurgePendingStore.pendingKey(SESSION_A, TENANT_A, USER_A);
		this.fixture.fake.strings.put(key, legacyJson);
		this.fixture.fake.zsets.put(SessionPurgePendingStore.DUE_KEY,
				new java.util.concurrent.ConcurrentHashMap<>(Map.of(key, 999.0)));

		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());
		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(10_000L);

		assertThat(report.attempted()).as("老 JSON 必须能解析，并走普通 retry（本会话无数据也照样收敛）")
			.isEqualTo(1);
		assertThat(report.completed()).isEqualTo(1);
		assertThat(this.fixture.pendingStore.current(SESSION_A)).as("retry 完成后转入一次性记忆复核").isNotNull();
	}

	// ── 复核阶段的独立预算（fix5 / M-7） ────────────────────────────────────

	/**
	 * <b>RED（fix5 / M-7）：台账已经耗尽 {@code MAX_ATTEMPTS}，之后那次成功销毁排出的 60s 记忆复核仍必须执行</b>。
	 *
	 * <p>真实路径：销毁主体连续失败/延后把 {@code attempts} 推到上限（这里用台账 API 精确铺出同一状态，
	 * 不靠 sleep/时钟运气）→ 运维再发一次 DELETE，这次主体成功 → {@code scheduleVerify} 排一次记忆复核 →
	 * runner 到点执行。修复前 {@code scheduleVerify} 原样保留 {@code attempts=10}，而 runner 的
	 * {@code attempts >= MAX_ATTEMPTS} 短路排在复核分支<b>之前</b> ⇒ 复核 <b>0 次</b>：
	 * 崩溃残留只能等记忆键自身 TTL，pending/守卫/队列项永久驻留。
	 */
	@Test
	void verifyStillRunsAfterTheLedgerAlreadyBurnedItsRetryBudget() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		String purgeId = "purge-exhausted";
		long now = System.currentTimeMillis();
		this.fixture.pendingStore.register(new TenantUser(TENANT_A, USER_A), SESSION_A, purgeId, "test", now);
		for (int attempt = 0; attempt < SessionPurgeRetryRunner.MAX_ATTEMPTS; attempt++) {
			assertThat(this.fixture.pendingStore.isFailureRecorded(SESSION_A, purgeId, "boom")).isTrue();
		}
		assertThat(this.fixture.pendingStore.current(SESSION_A).attempts())
			.as("前置：台账已耗尽历史自动尝试")
			.isEqualTo(SessionPurgeRetryRunner.MAX_ATTEMPTS);
		this.fixture.guard.arm(SESSION_A, purgeId + "|test", Duration.ofHours(1));
		long verifyAt = now + 60_000L;

		assertThat(this.fixture.pendingStore.isVerifyScheduled(SESSION_A, purgeId, verifyAt))
			.as("复核排程必须成功（不然 runner 根本看不到）").isTrue();
		SessionPurgePendingStore.Pending scheduled = this.fixture.pendingStore.current(SESSION_A);
		assertThat(scheduled).as("complete 后仍留一条待复核台账").isNotNull();
		assertThat(scheduled.verifyAtMs()).isNotNull();
		assertThat(scheduled.attempts()).as("复核是新阶段：自带一次有界预算，不从耗尽的旧计数继续").isZero();
		int feedbackAfterPurge = countFeedback(SESSION_A);

		// 崩溃残留：RENAME 已生效、写者在复检完成前死掉 ⇒ 最终键上留着历史。
		this.fixture.fake.lists.put(this.fixture.memory.keyFor(SESSION_A),
				new ArrayList<>(List.of("{\"type\":\"USER\",\"content\":\"崩溃前的写回\"}")));
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(verifyAt + 1_000L);

		assertThat(report.attempted()).as("复核必须真的被执行（修复前被 attempts 短路，恒为 0）").isEqualTo(1);
		assertThat(report.completed()).isEqualTo(1);
		assertThat(this.fixture.fake.lists).as("到点后崩溃残留必须删净").doesNotContainKey(
				this.fixture.memory.keyFor(SESSION_A));
		assertThat(this.fixture.pendingStore.current(SESSION_A)).as("复核成功后台账才移除（不永久驻留）").isNull();
		assertThat(countFeedback(SESSION_A)).as("复核不得再删反馈").isEqualTo(feedbackAfterPurge);
	}

	/**
	 * <b>反例锁（fix5）：普通待重试台账的上限与退避不变</b>。
	 *
	 * <p>复核的新预算只属于"删除主体已完成"这一阶段；普通 pending（{@code verifyAtMs == null}）
	 * 到 {@code MAX_ATTEMPTS} 后只退役（摘 due 成员、保留台账）—— 不执行 retry、不重置 attempts、
	 * 下一轮也不会偷偷再试（没有无限重试）。
	 */
	@Test
	void exhaustedNormalPendingIsRetiredWithoutExecutingRetry() throws Exception {
		seedFullSession(SESSION_A, RUN_A, "call-a");
		String purgeId = "purge-normal";
		long now = System.currentTimeMillis();
		this.fixture.pendingStore.register(new TenantUser(TENANT_A, USER_A), SESSION_A, purgeId, "test", now);
		for (int attempt = 0; attempt < SessionPurgeRetryRunner.MAX_ATTEMPTS; attempt++) {
			assertThat(this.fixture.pendingStore.isFailureRecorded(SESSION_A, purgeId, "boom")).isTrue();
		}
		SessionPurgeRetryRunner runner = new SessionPurgeRetryRunner(this.fixture.pendingStore,
				this.fixture.service, grantedLease());
		long later = now + 3_600_000L;

		SessionPurgeRetryRunner.RetryReport report = runner.runOnce(later);

		assertThat(report.attempted()).as("普通台账耗尽后不得再执行第 11 次").isZero();
		assertThat(report.skipped()).isEqualTo(1);
		SessionPurgePendingStore.Pending pending = this.fixture.pendingStore.current(SESSION_A);
		assertThat(pending).as("耗尽项仍是有主的 durable 台账（手动 DELETE 可续）").isNotNull();
		assertThat(pending.attempts()).as("退役不得重置 attempts").isEqualTo(SessionPurgeRetryRunner.MAX_ATTEMPTS);
		assertThat(pending.verifyAtMs()).isNull();
		assertThat(pending.nextAtMs()).as("nextAt 必须推到有界未来").isGreaterThan(later);
		assertThat(this.fixture.fake.zsets.getOrDefault(SessionPurgePendingStore.DUE_KEY, java.util.Map.of()))
			.as("退役项不再占全局发现面")
			.doesNotContainKey(SessionPurgePendingStore.pendingKey(SESSION_A, TENANT_A, USER_A));
		assertThat(this.fixture.fake.lists).as("不得执行 retry：记忆仍在")
			.containsKey(this.fixture.memory.keyFor(SESSION_A));
		assertThat(countFeedback(SESSION_A)).as("不得执行 retry：反馈 HASH 仍在").isEqualTo(1);
		assertThat(this.fixture.fake.strings).as("没有成功销毁就不得装墓碑（守卫只因 pending 仍 armed）")
			.doesNotContainKey(this.fixture.guard.keyFor(SESSION_A));

		SessionPurgeRetryRunner.RetryReport next = runner.runOnce(later + 1_000L);
		assertThat(next.attempted()).as("退役后没到点 ⇒ 依然一次都不执行").isZero();
		assertThat(this.fixture.pendingStore.current(SESSION_A).attempts())
			.as("跨轮也不得重置 attempts")
			.isEqualTo(SessionPurgeRetryRunner.MAX_ATTEMPTS);
	}

	// ── 装配 ────────────────────────────────────────────────────────────────

	private static final class Fixture {

		final PurgeFakeRedis fake = new PurgeFakeRedis();

		final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

		final AiProperties properties = new AiProperties();

		final CancellationRegistry cancellations;

		final SessionPurgeGuard guard;

		final SessionPurgePendingStore pendingStore;

		final RunStore store;

		final RedisChatMemoryRepository memory;

		final JdbcTemplate jdbc;

		final JdbcDataSource source;

		final AiSessionPurgeService service;

		Fixture(Path tempDir) {
			JdbcDataSource source = new JdbcDataSource();
			source.setURL("jdbc:h2:mem:purge-service-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
			source.setUser("sa");
			this.source = source;
			this.jdbc = new JdbcTemplate(source);

			this.guard = new SessionPurgeGuard(this.fake.redis);
			this.pendingStore = new SessionPurgePendingStore(this.fake.redis, this.properties);
			this.store = new RunStore(this.fake.redis, this.properties);
			this.memory = new RedisChatMemoryRepository(this.fake.redis, new MessageJsonCodec(),
					Duration.ofHours(24), this.guard);

			this.cancellations = org.mockito.Mockito.spy(
					new CancellationRegistry(this.fake.redis, this.properties));

			this.service = new AiSessionPurgeService(this.fake.redis, this.store, this.cancellations,
					this.memory, this.guard, this.pendingStore,
					this.properties, Duration.ZERO);
		}

	}

}
