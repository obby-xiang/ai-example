package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运行快照的身份归属（additive 字段）：首轮创建时从 {@link RequestContextUtils} <b>固定</b>
 * {@code tenantId/userId}，随快照持久化，续跑只读。
 *
 * <p>
 * 为什么必须进快照：续跑/恢复/跨实例接管都发生在原 HTTP 请求早已结束之后，唯一还能证身份的地方
 * 就是这条记录本身。没有它，恢复只能猜默认身份或扫描租户目录。
 */
class RunSnapshotTenantIdentityTest {

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	@Test
	void createFixesTheTenantAndUserOfTheTurnFromTheContext() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunSnapshot created = this.store.create("run-tenant", "s-tenant", AiContext.empty(),
					List.of(new UserMessage("你好")), this.codec, 7L, "test-model",
					new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "你好", 1000L);
			RunSnapshot persisted = this.store.get("run-tenant");

			assertThat(created.getTenantId()).isEqualTo(1L);
			assertThat(created.getUserId()).isEqualTo(101L);
			assertThat(persisted.getTenantId()).as("身份必须随快照持久化").isEqualTo(1L);
			assertThat(persisted.getUserId()).isEqualTo(101L);
			assertThat(created.asMap()).containsEntry("tenantId", "1").containsEntry("userId", "101");
		}
	}

	@Test
	void realStoreWritesTheIdentityIntoThePersistedSnapshotJson() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;
		RunStore realStore = new RunStore(fake.redis, new AiProperties());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
			realStore.create("run-real-tenant", "s-real-tenant", AiContext.empty(),
					List.of(new UserMessage("你好")), new MessageJsonCodec(), 7L, "test-model",
					new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "你好", 1000L);
		}

		// 读回同样必须带身份：键面按身份分开，无身份读只落到 legacy 命名空间（读不到新键）。
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
			RunSnapshot persisted = realStore.get("run-real-tenant");
			assertThat(persisted.getTenantId()).as("真实 RunStore 的 JSON 持久化必须带上租户").isEqualTo(2L);
			assertThat(persisted.getUserId()).isEqualTo(202L);
		}
	}

	@Test
	void snapshotWithoutIdentityKeepsIdentityAbsentAndAsMapDoesNotThrow() throws Exception {
		RunSnapshot snapshot = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(
				"{\"runId\":\"run-no-identity\",\"sessionId\":\"s-no-identity\",\"status\":\"RUNNING\","
						+ "\"runEpoch\":\"0\",\"language\":\"ZH\"}",
				RunSnapshot.class);

		Map<String, Object> map = snapshot.asMap();

		assertThat(snapshot.getTenantId()).as("缺字段反序列化为 null，而不是 0").isNull();
		assertThat(snapshot.getUserId()).as("缺字段反序列化为 null，而不是 0").isNull();
		assertThat(map.get("tenantId")).as("asMap 对 null 身份不得 NPE，也不得写成 0").isNull();
		assertThat(map.get("userId")).as("asMap 对 null 身份不得 NPE，也不得写成 0").isNull();
	}

	@Test
	void explicitZeroAndNegativeIdentityRemainValidInSerializationAndAsMap() throws Exception {
		RunSnapshot zero = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(
				"{\"runId\":\"run-zero-identity\",\"sessionId\":\"s-zero\",\"status\":\"RUNNING\","
						+ "\"runEpoch\":\"0\",\"language\":\"ZH\",\"tenantId\":\"0\",\"userId\":\"0\"}",
				RunSnapshot.class);
		RunSnapshot negative = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readValue(
				"{\"runId\":\"run-negative-identity\",\"sessionId\":\"s-neg\",\"status\":\"RUNNING\","
						+ "\"runEpoch\":\"0\",\"language\":\"ZH\",\"tenantId\":\"-5\",\"userId\":\"-7\"}",
				RunSnapshot.class);

		assertThat(zero.asMap()).containsEntry("tenantId", "0").containsEntry("userId", "0");
		assertThat(negative.asMap()).containsEntry("tenantId", "-5").containsEntry("userId", "-7");
	}

}
