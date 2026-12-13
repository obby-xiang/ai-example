package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 内部持久化 JSON 的读取口径：字段拼错必须失败，当前字段必须完整往返。
 *
 * <p>三处读取点（Redis 快照 / 会话草案 / 工具结果信封）只用于内部写入后再读回，
 * 未知键只可能是写入代码拼错或数据被篡改，静默忽略会把错误藏到下一轮才暴露。
 * 因此读取器显式开启 {@code FAIL_ON_UNKNOWN_PROPERTIES}；全局
 * {@code AiJsonUtils.OBJECT_MAPPER} 的配置（HTTP 入站等）不随之改变。
 */
class AiPersistenceStrictJsonTest {

    private static final long TENANT_ID = 1L;

    private static final long USER_ID = 101L;

    private static final String SESSION_ID = "sess-strict";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "strict");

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
    void runSnapshotReadRejectsUnknownFieldAndAcceptsCurrentSchema() throws Exception {
        String key = RunStore.runScopedKey(RunStore.RUN_PREFIX, RUN_ID);
        RunStore store = new RunStore(this.redis, new AiProperties());
        when(this.valueOps.get(key)).thenReturn(
                "{\"runId\":\"" + RUN_ID + "\",\"status\":\"SUSPENDED\",\"roundd\":2}");

        assertThatThrownBy(() -> store.get(RUN_ID, TENANT_ID, USER_ID))
                .as("快照字段拼错（roundd）必须读取失败，不得静默忽略")
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(UnrecognizedPropertyException.class);

        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION_ID);
        snapshot.setTenantId(TENANT_ID);
        snapshot.setUserId(USER_ID);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.freezeParams(new RunSnapshot.FrozenParams(0.3, 0.9, 2048, true));
        snapshot.setMessageJson(List.of("{\"role\":\"user\",\"content\":\"hi\"}"));
        when(this.valueOps.get(key)).thenReturn(this.mapper.writeValueAsString(snapshot));

        RunSnapshot back = store.get(RUN_ID, TENANT_ID, USER_ID);

        assertThat(back).isNotNull();
        assertThat(back.getRunId()).isEqualTo(RUN_ID);
        assertThat(back.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(back.frozenParams().maxTokens()).isEqualTo(2048);
        assertThat(back.getMessageJson()).containsExactly("{\"role\":\"user\",\"content\":\"hi\"}");
    }

    @Test
    void taskDraftReadRejectsUnknownFieldAndAcceptsCurrentSchema() throws Exception {
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(this.redis);
        ObjectProvider<RunStore> runStoreProvider = mock(ObjectProvider.class);
        when(runStoreProvider.getIfAvailable()).thenReturn(this.runStore);
        CreateTaskDraftStore store = new CreateTaskDraftStore(redisProvider, new AiProperties(), runStoreProvider);
        String key = CreateTaskDraftStore.sessionKey(SESSION_ID);
        when(this.hashOps.get(anyString(), any())).thenReturn(
                "{\"defCodes\":[\"A\"],\"atMs\":1,\"conditions\":[]}");

        assertThatThrownBy(() -> store.read(RUN_ID, TASK_ID))
                .as("草案字段拼错（conditions）必须读取失败，不得静默忽略")
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(UnrecognizedPropertyException.class);

        CreateTaskDraftStore.Draft draft = new CreateTaskDraftStore.Draft(List.of("A", "B"), 9L);
        when(this.hashOps.get(anyString(), any())).thenReturn(this.mapper.writeValueAsString(draft));

        CreateTaskDraftStore.Draft back = store.read(RUN_ID, TASK_ID);

        assertThat(back).isEqualTo(draft);
    }

    @Test
    void toolEnvelopeFromJsonRejectsUnknownFieldAndAcceptsCurrentSchema() throws Exception {
        assertThatThrownBy(() -> ToolResultEnvelope.fromJson(
                "{\"ok\":true,\"outcome\":\"ok\",\"retryable\":false,\"message\":\"m\","
                        + "\"truncated\":false,\"originalChars\":0,\"returnedChars\":0,\"outcom\":\"ok\"}"))
                .as("信封字段拼错（outcom）必须解析失败，不得静默忽略")
                .isInstanceOf(CodedIllegalArgumentException.class)
                .hasCauseInstanceOf(UnrecognizedPropertyException.class);

        ToolResultEnvelope envelope = ToolResultEnvelope.failed("SOME_CODE", "boom", null);
        ToolResultEnvelope back = ToolResultEnvelope.fromJson(
                this.mapper.writeValueAsString(envelope));

        assertThat(back).isEqualTo(envelope);
        assertThat(back.code()).isEqualTo("SOME_CODE");
    }
}
