package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * run 级<b>身份端口</b>的四条单点（真实 {@link RunStore} + 真实键形）：
 * <ol>
 * <li>{@link RunStore#get(String, long, long)}：无身份线程上也读得到带身份的轮次（键由<b>入参身份</b>拼）；</li>
 * <li>{@link RunStore#deleteRun(String, long, long)}：身份不符<b>响亮失败</b>，不得静默 no-op；
 *     发现面已从全局 {@code ai:runs} SET 改为<b>按身份 ZSET</b>（{@code ai:runs:<t>:<u>}）+
 *     全局/身份恢复 due 索引，因此索引断言直接看 ZSET；</li>
 * <li>{@link RunStore#pruneRunIndex()}：恢复 due 索引里的<b>裸 runId</b>（迁移前遗留，无法还原身份）
 *     被机会式摘掉；仍存活的复合成员原样保留（不得误删活轮次的发现面）；</li>
 * <li>快照写口：归属不一致必须 fail-closed（0/0、负数与正数身份均有效，但不能跨身份写入）。</li>
 * </ol>
 */
class RunStoreIdentityPortTest {

	private static final String RUN_ID = "run-identity-port";

	private static final String SESSION_ID = "s-identity-port";

	private static final long TENANT_A = 1L;

	private static final long USER_A = 101L;

	private static final long TENANT_B = 2L;

	private static final long USER_B = 202L;

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	@Test
	void explicitIdentityReadPortReadsTheRecordFromANonIdentityThread() {
		createRun(TENANT_A, USER_A);
		assertThat(RequestContextUtils.currentOrNull()).as("前置：读线程没有身份").isNull();

		assertThatThrownBy(() -> this.store.get(RUN_ID))
			.as("线程身份读口在无身份线程上直接失败（不存在无身份 run 键；显式身份读口才是唯一读法）")
			.isInstanceOf(IllegalStateException.class);
		assertThat(this.store.get(RUN_ID, TENANT_A, USER_A)).as("显式身份读口必须命中本身份的记录").isNotNull();
		assertThat(this.store.get(RUN_ID, TENANT_B, USER_B)).as("别人的身份读不到这一轮（键面 + 归属复核）").isNull();
		assertThat(this.store.get(RUN_ID, 0L, 0L))
			.as("0/0 是有效身份读口，但读不到 1/101 命名空间的记录")
			.isNull();
	}

	@Test
	void zeroAndNegativeIdentitiesCanBeWrittenAndReadInTheirOwnScope() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(0L, 0L)) {
			RunSnapshot created = createRun("run-zero-identity");
			assertThat(created.getTenantId()).isZero();
			assertThat(created.getUserId()).isZero();
			assertThat(this.store.get("run-zero-identity")).isNotNull();
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(-5L, -7L)) {
			RunSnapshot created = createRun("run-negative-identity");
			assertThat(created.getTenantId()).isEqualTo(-5L);
			assertThat(created.getUserId()).isEqualTo(-7L);
			assertThat(this.store.get("run-negative-identity")).isNotNull();
		}
	}

	@Test
	void deleteRunWithAMismatchedIdentityFailsLoudlyInsteadOfNoop() {
		createRun(TENANT_A, USER_A);
		String listKey = RunStore.RUN_LIST_INDEX_PREFIX + TENANT_A + ":" + USER_A;
		String identityDueKey = RunStore.RECOVERY_DUE_IDENTITY_PREFIX + TENANT_A + ":" + USER_A;
		String member = TENANT_A + "/" + USER_A + "/" + RUN_ID;

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThat(this.fake.zsetsByKey.getOrDefault(listKey, Map.of())).as("创建时登记身份列表索引")
				.containsKey(RUN_ID);
			assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
				.as("创建时登记全局恢复发现面").containsKey(member);

			assertThatThrownBy(() -> this.store.deleteRun(RUN_ID, TENANT_B, USER_B))
				.as("身份不符的删除必须响亮失败（静默 no-op 会让销毁报告成功而数据仍在）")
				.isInstanceOf(IllegalStateException.class);
			assertThat(this.store.get(RUN_ID)).as("拒绝之后数据仍在").isNotNull();
			assertThat(this.fake.zsetsByKey.getOrDefault(listKey, Map.of()))
				.as("拒绝时不得摘掉身份列表索引").containsKey(RUN_ID);
			assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
				.as("拒绝时不得摘掉全局恢复发现面").containsKey(member);

			this.store.deleteRun(RUN_ID, TENANT_A, USER_A);
			assertThat(this.store.get(RUN_ID)).isNull();
			assertThat(this.fake.zsetsByKey.getOrDefault(listKey, Map.of()))
				.as("删除后身份列表索引清空").doesNotContainKey(RUN_ID);
			assertThat(this.fake.zsetsByKey.getOrDefault(identityDueKey, Map.of()))
				.as("删除后身份恢复 due 索引清空").doesNotContainKey(RUN_ID);
			assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
				.as("删除后全局恢复发现面清空").doesNotContainKey(member);
		}
	}

	@Test
	void pruneRunIndexRemovesLegacyBareMembersButKeepsLiveDiscovery() {
		// pre-deploy 遗留：恢复 due 索引里是裸 runId（无身份复合成员，无法还原身份）⇒ 机会式清理摘掉。
		this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
				ignored -> new java.util.concurrent.ConcurrentHashMap<>()).put(RUN_ID, 0.0);
		createRun(TENANT_A, USER_A);
		String member = TENANT_A + "/" + USER_A + "/" + RUN_ID;

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThat(this.store.pruneRunIndex()).as("只摘无法还原身份的裸成员").isEqualTo(1);
			assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
				.as("活轮次的恢复成员不得被删（调用线程有身份不改变判活口径）")
				.containsKey(member)
				.doesNotContainKey(RUN_ID);
		}
	}

	@Test
	void writingAZeroIdentityRecordUnderAnotherIdentityFailsClosedInsteadOfAdopting() {
		RunSnapshot legacy = new RunSnapshot();
		legacy.setRunId(RUN_ID);
		legacy.setSessionId(SESSION_ID);
		legacy.setStatus(RunSnapshot.RUNNING);
		legacy.setTenantId(0L);
		legacy.setUserId(0L);
		legacy.setLanguage("ZH");

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThatThrownBy(() -> this.store.save(legacy))
				.as("0/0 记录与其他身份归属不一致 ⇒ 不得 adopt 进当前身份命名空间")
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("owned by another identity");
		}

		assertThat(this.fake.strings.keySet()).as("拒绝不得留下任何键").noneMatch(key -> key.contains(RUN_ID));
	}

	@Test
	void savingSnapshotWithoutRecordIdentityFailsClosedWithoutWritingAnyKey() {
		RunSnapshot missingIdentity = new RunSnapshot();
		missingIdentity.setRunId(RUN_ID);
		missingIdentity.setSessionId(SESSION_ID);
		missingIdentity.setStatus(RunSnapshot.RUNNING);
		missingIdentity.setLanguage("ZH");

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThatThrownBy(() -> this.store.save(missingIdentity))
				.as("缺记录身份写快照必须失败关闭，不得自动拆箱或默认成 0/0")
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("without a snapshot record");
		}
		assertThat(this.fake.strings.keySet()).as("拒绝不得留下任何键")
			.noneMatch(key -> key.contains(RUN_ID));
	}

	@Test
	void saveSuspendedUnderTheWrongIdentityRejectsBeforeWritingPending() {
		createRun(TENANT_A, USER_A);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-suspended-identity");
		pending.setName("navigate_to");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setArguments("{}");

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			assertThatThrownBy(() -> this.store.saveSuspended(RUN_ID, "", List.of(pending),
					List.of(new UserMessage("hi")), this.codec))
				.as("错误身份下快照拒绝必须发生在 pending 写之前")
				.isInstanceOf(IllegalStateException.class);
			assertThat(this.fake.hashTables)
				.as("错误身份不得留下自己的 pending 表")
				.doesNotContainKey(this.store.pendingKey(RUN_ID));
		}

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			this.store.saveSuspended(RUN_ID, "", List.of(pending), List.of(new UserMessage("hi")), this.codec);
			assertThat(this.store.pendings(RUN_ID)).extracting(PendingToolCall::getToolCallId)
				.containsExactly("call-suspended-identity");
			assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		}
	}

	private RunSnapshot createRun(long tenantId, long userId) {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
			return this.store.create(RUN_ID, SESSION_ID, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
					new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "请求文本", 1000L);
		}
	}

	private RunSnapshot createRun(String runId) {
		return this.store.create(runId, SESSION_ID, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
				new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "请求文本", 1000L);
	}

}
