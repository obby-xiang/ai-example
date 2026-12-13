package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 租户隔离在 B3c·R31 键形下的回归：run 级键只按<b>会话槽</b>共享 hash tag
 * {@code {c:<escaped-conversationId>}}，租户/用户身份不再编码进 Redis 键；
 * 隔离由记录身份复核、索引成员（{@code tenantId/userId/runId}）与删除归属校验保证。
 *
 * <p>R31 同时禁止"同一 runId 落在两个身份"的旧前提：runId 自带会话，不同身份使用不同
 * 会话/runId，本类按真实会话槽断言读、写、删与恢复面。
 */
class RunStoreTenantIsolationTest {

	private static final String CONVERSATION_A = "s-tenant-a";

	private static final String CONVERSATION_B = "s-tenant-b";

	private static final String RUN_A = TestRunIds.of(CONVERSATION_A, "tenant-a");

	private static final String RUN_B = TestRunIds.of(CONVERSATION_B, "tenant-b");

	private static final long TENANT_A = 1L;

	private static final long USER_A = 101L;

	private static final long TENANT_B = 2L;

	private static final long USER_B = 202L;

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	/** 当前身份下建一轮（首笔快照必须冻结 model/frozen/请求三件套）。 */
	private RunSnapshot create(String runId, String sessionId) {
		return this.store.create(runId, sessionId, AiContext.empty(), List.of(), this.codec, 7L, "model-x",
				new RunSnapshot.FrozenParams(null, null, null, false), "client-test", "请求文本", 1_000L);
	}

	@Test
	void differentConversationsNeverShareRunKeysAndDeleteOnlyTouchesItsOwnSlot() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			RunSnapshot created = create(RUN_A, CONVERSATION_A);
			assertThat(created.getTenantId()).isEqualTo(TENANT_A);
			assertThat(this.store.runKey(RUN_A))
				.as("run 级 tag 只含会话槽，runId 放在 tag 之后")
				.isEqualTo("ai:run:{c:" + CONVERSATION_A + "}:" + RUN_A);
		}

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			assertThat(this.store.runKey(RUN_B)).isEqualTo("ai:run:{c:" + CONVERSATION_B + "}:" + RUN_B);
			assertThat(this.store.get(RUN_A))
				.as("B 的身份读不到 A 的记录（记录身份复核）").isNull();
			assertThat(this.store.runListPage(TENANT_B, USER_B, 0L, 64).runIds())
				.as("列表只看当前归属").isEmpty();

			RunSnapshot created = create(RUN_B, CONVERSATION_B);
			assertThat(created.getTenantId()).isEqualTo(TENANT_B);
			assertThat(this.store.get(RUN_B).getSessionId()).isEqualTo(CONVERSATION_B);

			// 16 键 DEL 只作用于本会话槽；不得碰 A 的另一会话槽
			this.fake.enableClusterMode();
			this.store.deleteRun(RUN_B);
			assertThat(this.store.get(RUN_B)).isNull();
		}

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			RunSnapshot kept = this.store.get(RUN_A);
			assertThat(kept).as("B 的删除不得删掉 A 的轮次").isNotNull();
			assertThat(kept.getTenantId()).isEqualTo(TENANT_A);
			assertThat(kept.getUserId()).isEqualTo(USER_A);
			assertThat(kept.getSessionId()).isEqualTo(CONVERSATION_A);
			assertThat(this.store.runListPage(TENANT_A, USER_A, 0L, 64).runIds()).containsExactly(RUN_A);
		}

		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RUN_LIST_INDEX_PREFIX + "1:101",
				java.util.Map.of()))
			.as("A 的 run 列表索引仍在").containsKey(RUN_A);
		assertThat(this.fake.zsetsByKey)
			.as("B 删除只摘自己的索引键").doesNotContainKey(RunStore.RUN_LIST_INDEX_PREFIX + "2:202");
	}

	/**
	 * 缺身份 = 失败，而不是"写进 0/0 兼容命名空间"：创建必须冻结记录身份，
	 * 凭空补一个身份就是把这些轮次写进"谁都读不到"或"别人读得到"的地方。
	 */
	@Test
	void createWithoutIdentityFailsClosed() {
		org.assertj.core.api.Assertions
			.assertThatThrownBy(() -> create(RUN_A, CONVERSATION_A))
			.as("没有身份上下文 ⇒ 不建轮次")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("identity context is required");

		assertThat(this.fake.strings).as("失败不得留下任何快照").isEmpty();
		assertThat(this.fake.zsetsByKey).as("失败不得登记任何索引").isEmpty();
	}

	/**
	 * 取号计数器与解析：{@code ai:lease:epoch:} 由会话槽 tag + 完整 runId 后缀组成 ⇒ 与租约键同槽；
	 * {@link com.example.configmgr.ai.tenant.RunKeyScope.RunRef} 只回答会话与 runId，不再含身份。
	 */
	@Test
	void leaseEpochCounterAndLeaseParsingUseTheConversationSlot() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			String leaseKey = this.store.runLeaseKey(RUN_A);
			String epochKey = this.store.runLeaseEpochKey(RUN_A);

			assertThat(leaseKey).isEqualTo("ai:lease:run:{c:" + CONVERSATION_A + "}:" + RUN_A);
			assertThat(epochKey).isEqualTo("ai:lease:epoch:{c:" + CONVERSATION_A + "}:" + RUN_A);
			assertThat(FakeLeaseRedis.hashTagOf(epochKey))
				.as("取号计数器必须与租约键同 tag（号与占用同序，ACQUIRE 才能是一条 Lua）")
				.isEqualTo(FakeLeaseRedis.hashTagOf(leaseKey));

			com.example.configmgr.ai.tenant.RunKeyScope.RunRef ref = RunStore.runRefFromLeaseKey(leaseKey);
			assertThat(ref).isNotNull();
			assertThat(ref.conversationId()).isEqualTo(CONVERSATION_A);
			assertThat(ref.runId()).isEqualTo(RUN_A);
			assertThat(RunStore.runIdFromLeaseKey(leaseKey)).isEqualTo(RUN_A);
		}

		// 无会话槽键：既不能反解出 runId，也不能恢复出会话（判据退化比猜一个会话安全）
		assertThat(RunStore.runIdFromLeaseKey(RunStore.LEASE_RUN_PREFIX + RUN_A)).isNull();
		assertThat(RunStore.runRefFromLeaseKey(RunStore.LEASE_RUN_PREFIX + RUN_A))
			.as("无归属键不得被猜成任何会话")
			.isNull();
		assertThat(RunStore.runRefFromLeaseKey("ai:lease:run:{1:101:run:" + RUN_A + "}"))
			.as("旧身份 tag 不再有可恢复的会话槽")
			.isNull();
		assertThat(RunStore.runRefFromLeaseKey("ai:lease:run:{c:other}:" + RUN_A))
			.as("tag 会话与 runId 不一致必须拒绝")
			.isNull();
	}

	/**
	 * 系统恢复面：{@code ai:runs} 的复合成员自带身份，恢复方按成员身份 {@code useContext} 就能
	 * 逐轮读回（不扫描租户列表、不靠"当前线程是谁"）。会话槽由 runId 自带，恢复记录必须与之一致。
	 */
	@Test
	void globalIndexRecordsCarryIdentitySoRestoreNeedsNoTenantScan() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			create(RUN_A, CONVERSATION_A);
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			create(RUN_B, CONVERSATION_B);
		}
		// 恢复面按"到期"取候选：把两条恢复索引的分数拨到过去，模拟已到期。
		this.fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX).replaceAll((member, score) -> 0.0);

		var candidates = this.store.recoveryDueRecords(System.currentTimeMillis(), 64);
		assertThat(candidates).as("不同会话的轮次都要能被恢复面看见").hasSize(2);
		for (var candidate : candidates) {
			var record = candidate.ref();
			try (com.example.configmgr.ai.tenant.RunIdentityScope.Scope ignored =
					com.example.configmgr.ai.tenant.RunIdentityScope.open(record.tenantId(), record.userId())) {
				RunSnapshot snapshot = this.store.get(record.runId());
				assertThat(snapshot).isNotNull();
				assertThat(snapshot.getTenantId()).as("按记录身份读到的必须是该记录自己的快照")
					.isEqualTo(record.tenantId());
				assertThat(snapshot.getUserId()).isEqualTo(record.userId());
				assertThat(com.example.configmgr.ai.run.RunIds.conversationIdOf(record.runId()))
					.as("runId 自带会话必须与快照 sessionId 一致")
					.isEqualTo(snapshot.getSessionId());
			}
		}
	}

	/** 16 键删除与多键 Lua 的同槽前提：全部 run 级键共享<b>同一个</b>会话槽 tag。 */
	@Test
	void everyRunLevelKeyOfOneTurnSharesTheConversationSlot() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			create(RUN_B, CONVERSATION_B);
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
			Set<Integer> slots = new java.util.LinkedHashSet<>();
			List<String> keys = List.of(this.store.runKey(RUN_B), this.store.runStateKey(RUN_B),
					this.store.pendingKey(RUN_B), this.store.claimKey(RUN_B), this.store.ledgerKey(RUN_B),
					this.store.idemKey(RUN_B), this.store.seqKey(RUN_B), this.store.xeventsKey(RUN_B),
					this.store.runLeaseKey(RUN_B), this.store.fenceKey(RUN_B), this.store.reqKey(RUN_B),
					this.store.decidedKey(RUN_B), this.store.runLeaseEpochKey(RUN_B),
					this.store.uiSnapshotKey(RUN_B), this.store.uiSnapshotVersionKey(RUN_B),
					this.store.terminalOutboxKey(RUN_B));
			assertThat(keys).allSatisfy(key -> assertThat(key).as("键形必须带会话槽")
				.contains("{c:" + CONVERSATION_B + "}:" + RUN_B));
			for (String key : keys) {
				slots.add(FakeLeaseRedis.slot(key));
			}
			assertThat(slots).as("一轮的 16 键必须同槽（deleteRun 才是一条原子 DEL）").hasSize(1);
		}
	}

}
