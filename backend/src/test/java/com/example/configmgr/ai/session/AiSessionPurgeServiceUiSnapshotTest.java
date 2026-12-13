package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RedisChatMemoryRepository;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话销毁必须连带删除该会话每一轮的 UI 恢复快照与版本键（{@code ai:uisnap:} / {@code ai:uiver:}）。
 */
class AiSessionPurgeServiceUiSnapshotTest {

	private static final String SESSION_ID = "1001";

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "ui-purge");

	private PurgeFakeRedis fake;

	private RunStore store;

	private RedisChatMemoryRepository memory;

	private AiSessionPurgeService service;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT_ID, USER_ID);
		this.fake = new PurgeFakeRedis();
		AiProperties properties = new AiProperties();
		SessionPurgeGuard guard = new SessionPurgeGuard(this.fake.redis);
		SessionGate gate = mock(SessionGate.class);
		when(gate.currentRunId(anyString())).thenReturn(null);
		this.store = new RunStore(this.fake.redis, properties);
		this.memory = new RedisChatMemoryRepository(this.fake.redis, new MessageJsonCodec(), Duration.ofHours(24), guard);
		this.service = new AiSessionPurgeService(this.fake.redis, this.store, gate,
				new CancellationRegistry(this.fake.redis, properties), this.memory, guard,
				new SessionPurgePendingStore(this.fake.redis, properties), properties, Duration.ZERO);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void purgeRemovesUiSnapshotKeysOfSessionRuns() throws Exception {
		seedSessionRun();
		this.fake.strings.put(this.store.uiSnapshotKey(RUN_ID), "{\"runId\":\"" + RUN_ID + "\"}");
		this.fake.strings.put(this.store.uiSnapshotVersionKey(RUN_ID), "7");
		this.fake.hashes.put(this.store.terminalOutboxKey(RUN_ID),
				new ConcurrentHashMap<>(Map.of("state", "PENDING", "payload", "{}", "runEpoch", "0")));

		AiSessionPurgeService.PurgeResult result = this.service.purge(SESSION_ID, this.store.instanceId());

		assertThat(result.complete()).as("UI 快照键清理失败必须使销毁不完整").isTrue();
		assertThat(result.found()).isTrue();
		assertThat(result.errors()).isEmpty();
		assertThat(this.fake.strings).as("UI 快照随轮次删除")
			.doesNotContainKey(this.store.uiSnapshotKey(RUN_ID));
		assertThat(this.fake.strings).as("UI 快照版本随轮次删除")
			.doesNotContainKey(this.store.uiSnapshotVersionKey(RUN_ID));
		assertThat(this.fake.hashes).as("终态 outbox 随轮次删除")
			.doesNotContainKey(this.store.terminalOutboxKey(RUN_ID));
		assertThat(this.fake.strings).doesNotContainKey(this.store.runKey(RUN_ID));
	}

	private void seedSessionRun() throws Exception {
		TenantUser tenant = RequestContextUtils.require();
		this.fake.zsets.computeIfAbsent(RunStore.RUN_LIST_INDEX_PREFIX + tenant.tenantId() + ":" + tenant.userId(),
				ignored -> new ConcurrentHashMap<>()).put(RUN_ID, 0.0);
		this.fake.sets.computeIfAbsent(this.store.sessionRunsKey(SESSION_ID),
				ignored -> ConcurrentHashMap.newKeySet()).add(RUN_ID);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(tenant.tenantId());
		snapshot.setUserId(tenant.userId());
		snapshot.setStatus(RunSnapshot.DONE);
		this.fake.strings.put(this.store.runKey(RUN_ID), AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		this.fake.strings.put(this.store.sessionCurrentKey(SESSION_ID), RUN_ID);
		this.fake.strings.put(AiSessionService.keyFor(SESSION_ID), "{}");
		this.fake.hashes.put(this.store.contextKey(SESSION_ID), new LinkedHashMap<>(Map.of("turnNo", "0")));
		this.fake.lists.put(this.store.contextLedgerKey(SESSION_ID), new ArrayList<>());
		this.fake.hashes.put(ConversationTranscriptStore.dataKey(SESSION_ID),
				new LinkedHashMap<>(Map.of("1", "{\"type\":\"USER\"}")));
		this.fake.zsets.put(ConversationTranscriptStore.orderKey(SESSION_ID),
				new ConcurrentHashMap<>(Map.of("1", 1.0)));
		this.fake.hashes.put(ConversationTranscriptStore.metaKey(SESSION_ID),
				new LinkedHashMap<>(Map.of("entries", "1")));
		this.fake.strings.put(ConversationTranscriptStore.truncatedKey(SESSION_ID), "0");
		this.fake.lists.put(TenantKeyScope.scoped(RunStore.SAFETY_PREFIX, SESSION_ID), new ArrayList<>());
		this.fake.lists.put(this.memory.keyFor(SESSION_ID), new ArrayList<>(List.of("{}")));
		this.fake.hashes.put("ai:fb:" + tenant.tenantId() + ":" + tenant.userId() + ":" + SESSION_ID,
				new LinkedHashMap<>(Map.of("msg-" + SESSION_ID, "{\"r\":1}")));
	}

}
