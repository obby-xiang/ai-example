package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 会话槽 runs ZSET + run-count 的创建/删除簿记（{@code ai:v1:{c:<cid>}:runs} / {@code :run-count}）。
 */
class RunStoreSessionRunIndexTest {

	private static final String SESSION = "s-index";

	private static final String RUN = TestRunIds.of(SESSION, "index-1");

	private final AiProperties properties = new AiProperties();

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private RequestContextUtils.SafeCloseable tenantScope;

	@BeforeEach
	void enterTenantIdentity() {
		this.tenantScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void leaveTenantIdentity() {
		if (this.tenantScope != null) {
			this.tenantScope.close();
		}
	}

	@Test
	void createAddsSessionSlotMemberAndCountWithTtlAndDeleteDecrementsOnce() {
		createAs(RUN, SESSION);

		String runsKey = ConversationFactStore.runsKey(SESSION);
		String countKey = ConversationFactStore.runCountKey(SESSION);
		assertThat(this.store.sessionRunsKey(SESSION)).isEqualTo(runsKey);
		assertThat(this.fake.zsetsByKey.getOrDefault(runsKey, java.util.Map.of())).containsKey(RUN);
		assertThat(this.fake.strings.get(countKey)).isEqualTo("1");
		assertThat(this.fake.expiry(runsKey)).isGreaterThanOrEqualTo(this.properties.getEffectiveSessionContentTtl().minusSeconds(1));
		assertThat(this.fake.expiry(countKey)).isGreaterThanOrEqualTo(this.properties.getEffectiveSessionContentTtl().minusSeconds(1));
		assertThat(this.store.sessionRunIds(SESSION)).containsExactly(RUN);

		this.store.deleteRun(RUN);

		assertThat(this.fake.zsetsByKey).doesNotContainKey(runsKey);
		assertThat(this.fake.strings.get(countKey)).isEqualTo("0");
		assertThat(this.store.sessionRunIds(SESSION)).isEmpty();
		this.store.deleteRun(RUN);
		assertThat(this.fake.strings.get(countKey)).as("重复删除不再 DECR").isEqualTo("0");
	}

	@Test
	void sessionIndexIsConversationSlotScopedNotIdentityScoped() {
		String runA = TestRunIds.of(SESSION, "a");
		String runC = TestRunIds.of("s-other", "c");
		createAs(runA, SESSION);
		createAs(runC, "s-other");

		assertThat(this.store.sessionRunIds(SESSION)).containsExactly(runA);
		assertThat(this.store.sessionRunIds("s-other")).containsExactly(runC);

		this.store.deleteRun(runA);

		assertThat(this.store.sessionRunIds(SESSION)).isEmpty();
		assertThat(this.store.sessionRunIds("s-other")).containsExactly(runC);
	}

	@Test
	void sessionIndexWriteFailureFailsCreateClosed() {
		this.fake.failSessionRunsRegister = true;

		assertThatThrownBy(() -> this.store.create(RUN, SESSION, AiContext.empty(), List.of(), this.codec, 1L,
				"model", new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "请求文本", 1_000L))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("session->run index");

		assertThat(this.store.get(RUN)).as("索引没登记 ⇒ 不得留下快照").isNull();
		assertThatThrownBy(() -> this.store.sessionRunIds(SESSION))
			.as("count 缺失必须失败关闭，不得把缺失索引当空集")
			.isInstanceOf(AiStateUnavailableException.class);
		assertThat(this.store.sessionCurrentRunId(SESSION)).isNull();
	}

	private void createAs(String runId, String sessionId) {
		this.store.create(runId, sessionId, AiContext.empty(), List.of(), this.codec, 1L, "model",
				new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId, "请求文本", 1_000L);
	}
}
