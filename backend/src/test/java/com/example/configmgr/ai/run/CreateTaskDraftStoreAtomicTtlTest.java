package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class CreateTaskDraftStoreAtomicTtlTest {

    private static final String RUN_ID = "run-1";

    private static final String SESSION_ID = "sess-atomic";

    private static final long TASK_ID = 42L;

    private static final Duration TTL = Duration.ofMinutes(30);

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);

    private final RunStore runStore = mock(RunStore.class);

    private final String key = CreateTaskDraftStore.sessionKey(SESSION_ID);

    private CreateTaskDraftStore store;

    @BeforeEach
    void setUp() {
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(this.redis);
        ObjectProvider<RunStore> runStoreProvider = mock(ObjectProvider.class);
        when(runStoreProvider.getIfAvailable()).thenReturn(this.runStore);
        when(this.runStore.snapshotOwner(RUN_ID)).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
        when(this.redis.opsForHash()).thenReturn(this.hashOps);
        when(this.hashOps.get(anyString(), any())).thenReturn(null);
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(1L);
        AiProperties properties = new AiProperties();
        properties.setSessionTtl(TTL);
        this.store = new CreateTaskDraftStore(redisProvider, properties, runStoreProvider);
    }

    @Test
    void saveWritesValueAndTtlInOneSingleKeyCommand() {
        this.store.save(RUN_ID, TASK_ID, List.of("CURRENCY"));

        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), keys.capture(), args.capture());

        assertThat(keys.getValue()).containsExactly(this.key);
        assertThat(args.getValue()).hasSize(3);
        assertThat(args.getValue()[0]).isEqualTo(Long.toString(TASK_ID));
        assertThat(args.getValue()[2]).isEqualTo(Long.toString(TTL.toMillis()));
        CreateTaskDraftStore.Draft written = parseDraft(String.valueOf(args.getValue()[1]));
        assertThat(written.defCodes()).containsExactly("CURRENCY");

        verify(this.hashOps, never()).put(anyString(), any(), any());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
        verify(this.redis, never()).expire(anyString(), anyLong(), any(java.util.concurrent.TimeUnit.class));
        verify(this.redis, never()).keys(anyString());
    }

    @Test
    void interruptedWriteNeverLeavesAValueWithoutTtl() {
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("connection interrupted"));

        assertThatThrownBy(() -> this.store.save(RUN_ID, TASK_ID, List.of("CURRENCY")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("写入会话任务草案失败");

        verify(this.hashOps, never()).put(anyString(), any(), any());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
        verify(this.redis, never()).expire(anyString(), anyLong(), any(java.util.concurrent.TimeUnit.class));
    }

    @Test
    void mergedDraftKeepsDefinitionCandidatesInTheSameSingleCommand() {
        when(this.hashOps.get(this.key, Long.toString(TASK_ID))).thenReturn(
                writeJson(new CreateTaskDraftStore.Draft(List.of("CURRENCY"), 1L)));

        this.store.save(RUN_ID, TASK_ID, List.of("DOC_TYPE"));

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(any(RedisScript.class), anyList(), args.capture());
        CreateTaskDraftStore.Draft merged = parseDraft(String.valueOf(args.getValue()[1]));
        assertThat(merged.defCodes()).containsExactly("CURRENCY", "DOC_TYPE");
        assertThat(args.getValue()[2]).isEqualTo(Long.toString(TTL.toMillis()));
        verify(this.hashOps, never()).put(anyString(), any(), any());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    private CreateTaskDraftStore.Draft parseDraft(String json) {
        try {
            return this.mapper.readValue(json, CreateTaskDraftStore.Draft.class);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String writeJson(Object value) {
        try {
            return this.mapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

}
