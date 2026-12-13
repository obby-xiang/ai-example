package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link RunStore#create} 的 B3c·R31 契约：
 * <ul>
 * <li>runId 自带的会话必须与 sessionId 一致，否则拒绝；</li>
 * <li>创建走原子 create-if-absent：已有记录（含他身份记录）不得被覆盖；</li>
 * <li>created=false 时不得用调用方快照盲补索引，尤其不得写他身份的发现面。</li>
 * </ul>
 */
class RunStoreCreateTest {

	private static final String CONVERSATION_ID = "s-create";

	private static final String RUN_ID = TestRunIds.of(CONVERSATION_ID, "create");

	private static final TenantUser OWNER = new TenantUser(9001L, 7L);

	private static final TenantUser FOREIGN = new TenantUser(9002L, 8L);

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private final MessageJsonCodec codec = new MessageJsonCodec();

	@Test
	void createRejectsRunIdConversationMismatch() {
		String runId = TestRunIds.of("conv-a", "mismatch");

		assertThatThrownBy(() -> createAs(OWNER, runId, "conv-b"))
			.as("runId 自带的会话必须与 sessionId 一致")
			.isInstanceOf(IllegalArgumentException.class);

		assertThat(this.fake.strings).as("拒绝创建不得落任何快照").isEmpty();
	}

	@Test
	void createDoesNotOverwriteForeignSnapshot() {
		createAs(OWNER, RUN_ID, CONVERSATION_ID);
		seedExistingSnapshot(OWNER, 5, 9);

		assertThatThrownBy(() -> createAs(FOREIGN, RUN_ID, CONVERSATION_ID))
			.as("已有他身份记录：create 必须失败关闭，不得覆盖")
			.isInstanceOf(IllegalStateException.class);

		RunSnapshot after = this.store.get(RUN_ID, OWNER.tenantId(), OWNER.userId());
		assertThat(after).isNotNull();
		assertThat(after.getRound()).as("轮次不得被调用方快照覆盖").isEqualTo(5);
		assertThat(after.getToolSteps()).as("步数不得被调用方快照覆盖").isEqualTo(9);
		assertThat(after.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(after.getTenantId()).isEqualTo(OWNER.tenantId());
		assertThat(after.getUserId()).isEqualTo(OWNER.userId());
	}

	@Test
	void createExistingRecordDoesNotBackfillForeignIndex() {
		createAs(OWNER, RUN_ID, CONVERSATION_ID);
		seedExistingSnapshot(OWNER, 5, 9);

		assertThatThrownBy(() -> createAs(FOREIGN, RUN_ID, CONVERSATION_ID))
			.isInstanceOf(IllegalStateException.class);

		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RUN_LIST_INDEX_PREFIX
				+ FOREIGN.tenantId() + ":" + FOREIGN.userId(), Map.of()))
			.as("created=false 不得给他身份写列表索引").doesNotContainKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_IDENTITY_PREFIX
				+ FOREIGN.tenantId() + ":" + FOREIGN.userId(), Map.of()))
			.as("created=false 不得给他身份写恢复 due 索引").doesNotContainKey(RUN_ID);
		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RECOVERY_DUE_INDEX, Map.of()))
			.as("created=false 不得把调用方身份写进全局恢复发现面")
			.doesNotContainKey(FOREIGN.tenantId() + "/" + FOREIGN.userId() + "/" + RUN_ID);

		assertThat(this.fake.zsetsByKey.getOrDefault(RunStore.RUN_LIST_INDEX_PREFIX
				+ OWNER.tenantId() + ":" + OWNER.userId(), Map.of()))
			.as("原记录自己的索引保持不变").containsKey(RUN_ID);
	}

	private void seedExistingSnapshot(TenantUser owner, int round, int toolSteps) {
		RunSnapshot existing = this.store.get(RUN_ID, owner.tenantId(), owner.userId());
		existing.setRound(round);
		existing.setToolSteps(toolSteps);
		existing.setStatus(RunSnapshot.SUSPENDED);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(owner.tenantId(),
				owner.userId())) {
			this.store.save(existing);
		}
	}

	private RunSnapshot createAs(TenantUser identity, String runId, String sessionId) {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(identity.tenantId(),
				identity.userId())) {
			return this.store.create(runId, sessionId, AiContext.empty(), List.of(new UserMessage("hi")), this.codec,
					7L, "model-x", new RunSnapshot.FrozenParams(null, null, null, false), "client-test", "请求文本",
					1_000L);
		}
	}

}
