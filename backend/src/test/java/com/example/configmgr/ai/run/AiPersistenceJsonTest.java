package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 内部持久化 JSON 的读取口径：未知字段忽略，已知字段按现有规则读取，当前字段必须完整往返。
 *
 * <p>三处读取点（Redis 快照 / 会话草案 / 工具结果信封）沿用
 * {@code AiJsonUtils.OBJECT_MAPPER} 的宽松读取口径；未知键被忽略，已识别字段照常解析。
 */
class AiPersistenceJsonTest {

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private static final String RUN_ID = "run-strict";

    private static final String SESSION_ID = "sess-strict";

    private static final long TASK_ID = 7L;

    private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private final HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);

    private final RunStore runStore = mock(RunStore.class);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(TENANT_ID, USER_ID);
        when(this.redis.opsForValue()).thenReturn(this.valueOps);
        when(this.redis.opsForHash()).thenReturn(this.hashOps);
        when(this.runStore.snapshotOwner(RUN_ID)).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void runSnapshotReadIgnoresUnknownFieldAndAcceptsCurrentSchema() throws Exception {
        String key = RunStore.runScopedKey(RunStore.RUN_PREFIX, TENANT_ID, USER_ID, RUN_ID);
        RunStore store = new RunStore(this.redis, new AiProperties());
        when(this.valueOps.get(key)).thenReturn(
                "{\"runId\":\"" + RUN_ID + "\",\"status\":\"SUSPENDED\",\"runEpoch\":\"0\",\"language\":\"ZH\","
                        + "\"tenantId\":1,\"userId\":101,\"roundd\":2}");

        RunSnapshot back = store.get(RUN_ID, TENANT_ID, USER_ID);

        assertThat(back).isNotNull();
        assertThat(back.getRunId()).isEqualTo(RUN_ID);
        assertThat(back.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(back.getRunEpoch()).isZero();
        assertThat(back.getTenantId()).isEqualTo(TENANT_ID);
        assertThat(back.getUserId()).isEqualTo(USER_ID);
        assertThat(this.mapper.readTree(this.mapper.writeValueAsString(back)).path("language").asText())
                .isEqualTo(RequestContext.ZH);

        RunSnapshot raw = new RunSnapshot();
        raw.setRunId(RUN_ID);
        raw.setSessionId(SESSION_ID);
        raw.setTenantId(TENANT_ID);
        raw.setUserId(USER_ID);
        raw.setStatus(RunSnapshot.SUSPENDED);
        raw.freezeParams(new RunSnapshot.FrozenParams(0.3, 0.9, 2048, true));
        raw.setMessageJson(List.of("{\"role\":\"user\",\"content\":\"hi\"}"));
        ObjectNode node = (ObjectNode) this.mapper.readTree(this.mapper.writeValueAsString(raw));
        node.put("language", RequestContext.EN);
        RunSnapshot snapshot = this.mapper.readValue(this.mapper.writeValueAsString(node), RunSnapshot.class);
        when(this.valueOps.get(key)).thenReturn(this.mapper.writeValueAsString(snapshot));

        RunSnapshot roundTripped = store.get(RUN_ID, TENANT_ID, USER_ID);

        assertThat(roundTripped).isNotNull();
        assertThat(roundTripped.getRunId()).isEqualTo(RUN_ID);
        assertThat(roundTripped.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(roundTripped.frozenParams().maxTokens()).isEqualTo(2048);
        assertThat(this.mapper.readTree(this.mapper.writeValueAsString(roundTripped)).path("language").asText())
                .isEqualTo(RequestContext.EN);
        assertThat(roundTripped.getMessageJson()).containsExactly("{\"role\":\"user\",\"content\":\"hi\"}");
    }

    @Test
    void taskDraftReadIgnoresUnknownFieldAndAcceptsCurrentSchema() throws Exception {
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(this.redis);
        ObjectProvider<RunStore> runStoreProvider = mock(ObjectProvider.class);
        when(runStoreProvider.getIfAvailable()).thenReturn(this.runStore);
        CreateTaskDraftStore store = new CreateTaskDraftStore(redisProvider, new AiProperties(), runStoreProvider);
        String key = CreateTaskDraftStore.sessionKey(SESSION_ID);
        when(this.hashOps.get(anyString(), any())).thenReturn(
                "{\"defCodes\":[\"A\"],\"atMs\":1,\"conditions\":[]}");

        CreateTaskDraftStore.Draft back = store.read(RUN_ID, TASK_ID);

        assertThat(back).isNotNull();
        assertThat(back.defCodes()).containsExactly("A");
        assertThat(back.atMs()).isEqualTo(1L);

        CreateTaskDraftStore.Draft draft = new CreateTaskDraftStore.Draft(List.of("A", "B"), 9L);
        when(this.hashOps.get(anyString(), any())).thenReturn(this.mapper.writeValueAsString(draft));

        CreateTaskDraftStore.Draft roundTripped = store.read(RUN_ID, TASK_ID);

        assertThat(roundTripped).isEqualTo(draft);
    }

    @Test
    void toolEnvelopeFromJsonIgnoresUnknownFieldAndAcceptsCurrentSchema() throws Exception {
        ToolResultEnvelope back = ToolResultEnvelope.fromJson(
                "{\"ok\":true,\"outcome\":\"ok\",\"retryable\":false,\"message\":\"m\","
                        + "\"truncated\":false,\"originalChars\":0,\"returnedChars\":0,"
                        + "\"outcom\":\"ok\",\"evidence\":\"legacy-evidence\"}");

        assertThat(back).isNotNull();
        assertThat(back.ok()).isTrue();
        assertThat(back.outcome()).isEqualTo("ok");
        assertThat(back.retryable()).isFalse();
        assertThat(back.message()).isEqualTo("m");
        assertThat(back.truncated()).isFalse();
        assertThat(back.originalChars()).isZero();
        assertThat(back.returnedChars()).isZero();
        assertThat(back.toJson()).as("旧 evidence 与未知 outcom 均按宽松读取忽略，不重新输出")
                .doesNotContain("\"evidence\"").doesNotContain("\"outcom\"");

        ToolResultEnvelope envelope = ToolResultEnvelope.failed("SOME_CODE", "boom", null);
        ToolResultEnvelope roundTripped = ToolResultEnvelope.fromJson(
                this.mapper.writeValueAsString(envelope));

        assertThat(roundTripped).isEqualTo(envelope);
        assertThat(roundTripped.code()).isEqualTo("SOME_CODE");
    }
}
