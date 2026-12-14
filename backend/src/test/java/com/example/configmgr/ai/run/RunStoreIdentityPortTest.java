package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

/**
 * run 级<b>身份端口</b>的单点（真实 {@link RunStore} + B3c·R31 会话槽键形）：
 * <ol>
 * <li>{@link RunStore#get(String)}：<b>显式要求身份</b>，无身份线程直接失败；显式身份读口
 *     {@link RunStore#get(String, long, long)} 仍按记录身份复核；</li>
 * <li>{@link RunStore#deleteRun(String, long, long)}：会话槽键不再按身份分键，错误身份删除
 *     必须由记录归属复核<b>响亮失败</b>，不得删掉别人的共享槽键；</li>
 * <li>{@link RunStore#pruneRunIndex()}：恢复 due 索引里的<b>裸成员</b>（无复合身份，无法还原身份）
 *     被机会式摘掉；仍存活的复合成员原样保留；</li>
 * <li>快照写口：0/0 记录在<b>有身份</b>的线程上必须 fail-closed，<b>不得 adopt</b> 成当前身份。</li>
 * </ol>
 */
class RunStoreIdentityPortTest {

	private static final String SESSION_ID = "s-identity-port";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "identity-port");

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
	void threadIdentityReadFailsClosedWithoutIdentity() {
		createRun(TENANT_A, USER_A);
		assertThat(RequestContextUtils.currentOrNull()).as("前置：读线程没有身份").isNull();

		assertThatThrownBy(() -> this.store.get(RUN_ID))
			.as("get(String) 必须显式要求身份（B3c·R31），无身份线程不得猜读共享会话槽键")
			.isInstanceOf(IllegalStateException.class);
	}

	@Test
	void explicitIdentityReadUsesRunIdEncodedConversation() {
		createRun(TENANT_A, USER_A);

		assertThat(RunIds.conversationIdOf(RUN_ID)).isEqualTo(SESSION_ID);
		assertThat(this.store.runKey(RUN_ID)).isEqualTo("ai:run:{c:" + SESSION_ID + "}:" + RUN_ID);
		assertThat(this.store.get(RUN_ID, TENANT_A, USER_A)).as("显式身份读口命中记录身份").isNotNull();
		assertThat(this.store.get(RUN_ID, TENANT_B, USER_B)).as("记录身份不符 ⇒ 按不存在处理").isNull();
		assertThatThrownBy(() -> this.store.get(RUN_ID, 0L, 0L))
			.as("显式读口没有'无身份'这种合法形态：缺身份 fail-closed")
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void deleteRunWithAMismatchedIdentityFailsLoudlyInsteadOfNoop() {
		createRun(TENANT_A, USER_A);
		String listKeyA = RunStore.RUN_LIST_INDEX_PREFIX + TENANT_A + ":" + USER_A;
		String memberA = TENANT_A + "/" + USER_A + "/" + RUN_ID;

		assertThat(RequestContextUtils.currentOrNull()).as("前置：无身份线程").isNull();
		assertThatThrownBy(() -> this.store.deleteRun(RUN_ID, TENANT_B, USER_B))
			.as("会话槽键按 runId 共享：错误身份删除必须由记录归属复核响亮失败")
			.isInstanceOf(IllegalStateException.class);

		assertThat(this.store.get(RUN_ID, TENANT_A, USER_A)).as("拒绝之后记录仍在").isNotNull();
		assertThat(this.fake.zsetsByKey.getOrDefault(listKeyA, Map.of()))
			.as("拒绝时不得摘掉记录身份的列表索引").containsKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
			.as("拒绝时不得摘掉全局恢复发现面").containsKey(memberA);
		assertThat(this.fake.zsetsByKey)
			.as("错误身份不得凭空生成自己的列表索引")
			.doesNotContainKey(RunStore.RUN_LIST_INDEX_PREFIX + TENANT_B + ":" + USER_B);

		this.store.deleteRun(RUN_ID, TENANT_A, USER_A);
		assertThat(this.store.get(RUN_ID, TENANT_A, USER_A)).isNull();
		assertThat(this.fake.zsetsByKey.getOrDefault(listKeyA, Map.of()))
			.as("删除后记录身份的列表索引清空").doesNotContainKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
			.as("删除后全局恢复发现面清空").doesNotContainKey(memberA);
	}

	@Test
	void deleteRunFailsClosedWhenSnapshotReadFails() {
		createRun(TENANT_A, USER_A);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-delete-read");
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			this.store.putPending(RUN_ID, pending);
		}
		String runKey = this.store.runKey(RUN_ID);
		String listKeyA = RunStore.RUN_LIST_INDEX_PREFIX + TENANT_A + ":" + USER_A;
		String memberA = TENANT_A + "/" + USER_A + "/" + RUN_ID;
		this.fake.resetCounters();
		when(this.fake.redis.opsForValue().get(runKey)).thenThrow(new IllegalStateException("redis read failed"));

		assertThatThrownBy(() -> this.store.deleteRun(RUN_ID, TENANT_A, USER_A))
			.as("快照读取失败时无法确认归属 ⇒ 必须重抛，不得删除共享槽数据")
			.isInstanceOf(AiStateUnavailableException.class);

		assertThat(this.fake.strings).containsKey(runKey);
		assertThat(this.fake.hashTables.get(this.store.pendingKey(RUN_ID))).isNotNull();
		assertThat(this.fake.templateDeletes).hasValue(0);
		assertThat(this.fake.zsetsByKey.getOrDefault(listKeyA, Map.of())).containsKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
			.containsKey(memberA);
	}

	@Test
	void deleteRunRejectsSnapshotWithoutRecordedIdentity() throws Exception {
		RunSnapshot unowned = new RunSnapshot();
		unowned.setRunId(RUN_ID);
		unowned.setSessionId(SESSION_ID);
		unowned.setStatus(RunSnapshot.RUNNING);
		this.fake.strings.put(this.store.runKey(RUN_ID), this.mapper.writeValueAsString(unowned));
		this.fake.strings.put(this.store.uiSnapshotKey(RUN_ID), "{}");
		String listKeyA = RunStore.RUN_LIST_INDEX_PREFIX + TENANT_A + ":" + USER_A;
		String memberA = TENANT_A + "/" + USER_A + "/" + RUN_ID;
		this.fake.zsetsByKey.computeIfAbsent(listKeyA, ignored -> new java.util.concurrent.ConcurrentHashMap<>())
			.put(RUN_ID, 0.0);
		this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
				ignored -> new java.util.concurrent.ConcurrentHashMap<>()).put(memberA, 0.0);

		assertThatThrownBy(() -> this.store.deleteRun(RUN_ID, TENANT_A, USER_A))
			.as("快照存在但无记录身份 ⇒ 归属不可确认，必须拒绝删除")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("recorded identity");

		assertThat(this.fake.strings).containsKey(this.store.runKey(RUN_ID));
		assertThat(this.fake.strings).containsKey(this.store.uiSnapshotKey(RUN_ID));
		assertThat(this.fake.zsetsByKey.getOrDefault(listKeyA, Map.of())).containsKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
			.containsKey(memberA);
	}

	@Test
	void pruneRunIndexKeepsLegacyBareMembersAndDefersWithoutGuessingIdentity() {
		// pre-deploy 遗留：恢复 due 索引里是裸 runId（无身份复合成员，无法还原身份）⇒ 保留并 defer，不猜身份。
		this.fake.zsetsByKey.computeIfAbsent(RunStore.RECOVERY_DUE_INDEX,
				ignored -> new java.util.concurrent.ConcurrentHashMap<>()).put(RUN_ID, 0.0);
		createRun(TENANT_A, USER_A);
		String member = TENANT_A + "/" + USER_A + "/" + RUN_ID;

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			long before = System.currentTimeMillis();
			assertThat(this.store.pruneRunIndex()).as("非法裸成员不作为清理对象").isZero();
			long after = System.currentTimeMillis();
			assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
				.as("活轮次的恢复成员不得被删（调用线程有身份不改变判活口径）")
				.containsKey(member)
				.containsKey(RUN_ID);
			assertThat(this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).get(RUN_ID))
				.as("非法裸成员 defer 60s 且推进 score")
				.isBetween((double) (before + 60_000L), (double) (after + 60_000L));
		}
	}

	@Test
	void writingAZeroIdentityRecordUnderAnIdentityFailsClosedInsteadOfAdopting() {
		RunSnapshot legacy = new RunSnapshot();
		legacy.setRunId(RUN_ID);
		legacy.setSessionId(SESSION_ID);
		legacy.setStatus(RunSnapshot.RUNNING);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			assertThatThrownBy(() -> this.store.save(legacy))
				.as("0/0 记录不得以调用者身份 adopt 进新身份命名空间")
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("without ownership (0/0)")
				.hasMessageContaining("fails closed");
		}

		assertThat(this.fake.strings.keySet()).as("拒绝不得留下任何键").noneMatch(key -> key.contains(RUN_ID));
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

	private void createRun(long tenantId, long userId) {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
			this.store.create(RUN_ID, SESSION_ID, AiContext.empty(), List.of(), this.codec, 1L, "test-model",
					new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "请求文本", 1000L);
		}
	}

}
