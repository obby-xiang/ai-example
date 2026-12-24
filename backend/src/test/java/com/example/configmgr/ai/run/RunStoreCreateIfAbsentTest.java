package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 条件创建口（{@link RunStore#isCreatedIfAbsent}）的<b>真实键形</b>用例：恢复路径"读无 → 创建"不得覆盖活快照。
 *
 * <h2>被钉住的语义</h2>
 * <ul>
 * <li><b>已存在 ⇒ 不写</b>：返回 {@code false}，活快照的 {@code messageJson}/{@code round}/{@code toolSteps}
 * 一个字节都不变（旧实现无条件 {@code save} 会把它们覆盖成信封旧值）；</li>
 * <li><b>不存在 ⇒ 创建</b>：返回 {@code true} 且落库可读；第二次同样返回 {@code false}；</li>
 * <li><b>身份键语义不变</b>：快照写在记录身份的键上，无身份线程的 legacy 读口看不到它。</li>
 * </ul>
 */
class RunStoreCreateIfAbsentTest {

	private static final String RUN_ID = "run-create-if-absent";

	private static final String NEW_RUN_ID = "run-create-if-absent-new";

	private static final String SESSION_ID = "s-create-if-absent";

	private static final TenantUser RECORD_IDENTITY = new TenantUser(9001L, 7L);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	@Test
	void conditionalCreateNeverOverwritesAnExistingSnapshot() throws Exception {
		// 活快照：round=5 / 步数=9 / 有完整历史（信封里没有、且更旧的那一份）
		this.store.save(snapshot(RUN_ID, 5, 9, List.of("live-history"), RequestContext.ZH));
		assertThat(this.store.get(RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId())).isNotNull();

		assertThat(this.store.isCreatedIfAbsent(snapshot(RUN_ID, 2, 3, List.of(), RequestContext.EN)))
			.as("已存在 ⇒ 不创建（绝不覆盖活快照）")
			.isFalse();
		RunSnapshot after = this.store.get(RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId());
		assertThat(after).isNotNull();
		assertThat(jsonOf(after).path("language").asText())
			.as("已有 ZH 记录不得被候选 EN 覆盖")
			.isEqualTo(RequestContext.ZH);
		assertThat(after.getRound()).as("轮次不得回拨").isEqualTo(5);
		assertThat(after.getToolSteps()).as("步数不得回拨").isEqualTo(9);
		assertThat(after.getMessageJson()).as("完整历史不得被清空").containsExactly("live-history");
		try (RequestContextUtils.SafeCloseable otherIdentity =
				RequestContextUtils.useContext(1L, 101L)) {
			assertThat(this.store.get(RUN_ID)).as("身份键语义不变：其他身份的当前上下文读不到 9001/7 的记录").isNull();
		}

		RunSnapshot fresh = snapshot(NEW_RUN_ID, 1, 0, List.of("first"), RequestContext.EN);
		assertThat(this.store.isCreatedIfAbsent(fresh)).as("不存在 ⇒ 创建并落库").isTrue();
		RunSnapshot created = this.store.get(NEW_RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId());
		assertThat(created).isNotNull();
		assertThat(jsonOf(created).path("language").asText())
			.as("条件创建保留 EN 记录语言")
			.isEqualTo(RequestContext.EN);
		assertThat(created.getRound()).isEqualTo(1);
		assertThat(created.getMessageJson()).containsExactly("first");
		assertThat(this.store.isCreatedIfAbsent(snapshot(NEW_RUN_ID, 9, 9, List.of("overwrite"), RequestContext.ZH)))
			.as("第二次条件创建不再写")
			.isFalse();
		RunSnapshot afterSecond = this.store.get(NEW_RUN_ID, RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId());
		assertThat(jsonOf(afterSecond).path("language").asText())
			.as("第二次条件创建不得把 EN 改成 ZH")
			.isEqualTo(RequestContext.EN);
		assertThat(afterSecond.getRound()).isEqualTo(1);
		assertThat(afterSecond.getMessageJson()).containsExactly("first");
	}

	@Test
	void conditionalCreateRejectsMissingOrInvalidContextBeforeSerialization() throws Exception {
		List<RunSnapshot> candidates = new ArrayList<>();
		RunSnapshot missingTenant = snapshot(NEW_RUN_ID, 1, 0, List.of(), RequestContext.EN);
		missingTenant.setTenantId(null);
		candidates.add(missingTenant);
		RunSnapshot missingUser = snapshot(NEW_RUN_ID, 1, 0, List.of(), RequestContext.EN);
		missingUser.setUserId(null);
		candidates.add(missingUser);
		RunSnapshot missingLanguage = snapshot(NEW_RUN_ID, 1, 0, List.of(), RequestContext.EN);
		missingLanguage.setLanguage(null);
		candidates.add(missingLanguage);
		for (String language : List.of("", "   ", "zh", "en", "zh-CN", "en-US", " ZH", "FR")) {
			RunSnapshot invalidLanguage = snapshot(NEW_RUN_ID, 1, 0, List.of(), RequestContext.EN);
			invalidLanguage.setLanguage(language);
			candidates.add(invalidLanguage);
		}
		String key = RunStore.runScopedKey(RunStore.RUN_PREFIX, RECORD_IDENTITY.tenantId(),
				RECORD_IDENTITY.userId(), NEW_RUN_ID);
		for (RunSnapshot candidate : candidates) {
			assertThatThrownBy(() -> this.store.isCreatedIfAbsent(candidate))
					.as("条件写必须在序列化前拒绝不完整快照上下文 language=" + candidate.getLanguage()
							+ " tenantId=" + candidate.getTenantId() + " userId=" + candidate.getUserId())
					.isInstanceOf(IllegalStateException.class)
					.hasMessageContaining(NEW_RUN_ID);
			assertThat(this.fake.strings).as("被拒条件写不得落库").doesNotContainKey(key);
		}
		assertThat(this.store.isCreatedIfAbsent(snapshot(NEW_RUN_ID, 1, 0, List.of(), RequestContext.EN)))
				.as("完整上下文的条件写仍正常").isTrue();
	}

	private RunSnapshot snapshot(String runId, int round, int toolSteps, List<String> messageJson,
			String language) throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(RECORD_IDENTITY.tenantId());
		snapshot.setUserId(RECORD_IDENTITY.userId());
		snapshot.setStatus(RunSnapshot.RUNNING);
		snapshot.setRound(round);
		snapshot.setToolSteps(toolSteps);
		snapshot.setMessageJson(new ArrayList<>(messageJson));
		ObjectNode node = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(
				AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		node.put("language", language);
		return AiJsonUtils.OBJECT_MAPPER.readValue(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(node),
				RunSnapshot.class);
	}

	private static com.fasterxml.jackson.databind.JsonNode jsonOf(RunSnapshot snapshot) throws Exception {
		return AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
	}

}
