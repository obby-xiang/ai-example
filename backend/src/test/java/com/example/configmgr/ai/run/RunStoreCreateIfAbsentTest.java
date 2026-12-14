package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 条件创建口（{@link RunStore#createIfAbsent}）的<b>真实键形</b>用例：恢复路径"读无 → 创建"不得覆盖活快照。
 *
 * <h2>被钉住的语义</h2>
 * <ul>
 * <li><b>已存在 ⇒ 不写</b>：即使已存在的记录属于<b>别的身份</b>，也返回 {@code false}，
 * 活快照的 {@code round}/{@code toolSteps} 一个字节都不变；</li>
 * <li><b>不存在 ⇒ 创建</b>：返回 {@code true} 且落库可读；第二次同样返回 {@code false}；</li>
 * <li><b>记录身份复核不变</b>：调用方身份读不到记录身份的轮次。</li>
 * </ul>
 */
class RunStoreCreateIfAbsentTest {

	private static final String SESSION_ID = "s-create-if-absent";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "create-if-absent");

	private static final String NEW_RUN_ID = TestRunIds.of(SESSION_ID, "create-if-absent-new");

	private static final TenantUser RECORD_IDENTITY = new TenantUser(9001L, 7L);

	private static final TenantUser FOREIGN_IDENTITY = new TenantUser(9002L, 8L);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	@Test
	void existingForeignSnapshotIsNotOverwritten() {
		// 活快照归 RECORD_IDENTITY：round=5 / 步数=9（信封里没有、且更旧的那一份）
		this.store.save(snapshot(RUN_ID, 5, 9, RECORD_IDENTITY));
		assertThat(this.store.get(RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId())).isNotNull();

		RunSnapshot foreign = snapshot(RUN_ID, 2, 3, FOREIGN_IDENTITY);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				FOREIGN_IDENTITY.tenantId(), FOREIGN_IDENTITY.userId())) {
			assertThat(this.store.createIfAbsent(foreign))
				.as("已有他身份快照 ⇒ 条件创建绝不覆盖")
				.isFalse();
			assertThat(this.store.get(RUN_ID)).as("调用方身份读不到记录身份的轮次").isNull();
		}

		RunSnapshot after = this.store.get(RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId());
		assertThat(after).isNotNull();
		assertThat(after.getRound()).as("轮次不得回拨").isEqualTo(5);
		assertThat(after.getToolSteps()).as("步数不得回拨").isEqualTo(9);
		assertThat(after.getTenantId()).isEqualTo(RECORD_IDENTITY.tenantId());
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RUN_LIST_INDEX_PREFIX
				+ FOREIGN_IDENTITY.tenantId() + ":" + FOREIGN_IDENTITY.userId(), java.util.Map.of()))
			.as("created=false 不得用调用方快照写他身份列表索引").doesNotContainKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_IDENTITY_PREFIX
				+ FOREIGN_IDENTITY.tenantId() + ":" + FOREIGN_IDENTITY.userId(), java.util.Map.of()))
			.as("created=false 不得用调用方快照写他身份恢复 due 索引").doesNotContainKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, java.util.Map.of()))
			.as("created=false 不得把调用方身份写进全局恢复发现面")
			.doesNotContainKey(FOREIGN_IDENTITY.tenantId() + "/" + FOREIGN_IDENTITY.userId() + "/" + RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RUN_LIST_INDEX_PREFIX
				+ RECORD_IDENTITY.tenantId() + ":" + RECORD_IDENTITY.userId(), java.util.Map.of()))
			.as("记录身份自己的索引保持不变").containsKey(RUN_ID);
		assertThat(this.store.createIfAbsent(snapshot(RUN_ID, 1, 0, RECORD_IDENTITY)))
			.as("同身份的条件创建同样不得覆盖").isFalse();

		RunSnapshot fresh = snapshot(NEW_RUN_ID, 1, 0, RECORD_IDENTITY);
		assertThat(this.store.createIfAbsent(fresh)).as("不存在 ⇒ 创建并落库").isTrue();
		RunSnapshot created = this.store.get(NEW_RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId());
		assertThat(created).isNotNull();
		assertThat(created.getRound()).isEqualTo(1);
		assertThat(this.store.createIfAbsent(fresh)).as("第二次条件创建不再写").isFalse();
	}

	@Test
	void failedConcurrentCreateDoesNotRemoveMemberRegisteredByWinner() {
		RunSnapshot winner = snapshot(RUN_ID, 3, 4, RECORD_IDENTITY);
		RunSnapshot loser = snapshot(RUN_ID, 1, 0, RECORD_IDENTITY);
		String member = RunKeyScope.indexMember(RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId(), RUN_ID);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId())) {
			this.fake.beforeSnapshotWrite(() -> {
				Double loserScore = this.fake.zsetsByKey
					.getOrDefault(RunStore.RECOVERY_DUE_INDEX, java.util.Map.of()).get(member);
				assertThat(loserScore).as("前置：B 已先行登记 due").isNotNull();
				assertThat(this.store.createIfAbsent(winner)).as("前置：A 并发创建成功").isTrue();
				this.store.markRecoveryDue(RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId(), RUN_ID,
					loserScore.longValue());
			});

			assertThat(this.store.createIfAbsent(loser)).as("B 条件创建返回未创建").isFalse();
		}

		assertThat(this.store.get(RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId()))
			.as("并发创建者的快照必须存在").isNotNull();
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, java.util.Map.of()))
			.as("失败方不得删除已存在快照对应的恢复 member")
			.containsKey(member);
	}

	private RunSnapshot snapshot(String runId, int round, int toolSteps, TenantUser identity) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(identity.tenantId());
		snapshot.setUserId(identity.userId());
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setRound(round);
		snapshot.setToolSteps(toolSteps);
		return snapshot;
	}

}
