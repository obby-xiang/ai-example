package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class CreateTaskDraftStoreTest {

    private static final String SESSION_ID = "sess-draft";

    private static final long TASK_ID = 42L;

    private final FakeLeaseRedis fake = new FakeLeaseRedis();

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final RunStore runStore = mock(RunStore.class);

    private CreateTaskDraftStore store;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(this.fake.redis);
        ObjectProvider<RunStore> runStoreProvider = mock(ObjectProvider.class);
        when(runStoreProvider.getIfAvailable()).thenReturn(this.runStore);
        when(this.runStore.snapshotOwner("run-1")).thenReturn(owner(SESSION_ID));
        when(this.runStore.snapshotOwner("run-2")).thenReturn(owner(SESSION_ID));
        when(this.runStore.snapshotOwner("run-3")).thenReturn(owner(SESSION_ID));
        when(this.runStore.snapshotOwner("run-missing")).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.MISSING, null));
        when(this.runStore.snapshotOwner("run-unreadable")).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.UNREADABLE, null));
        this.store = new CreateTaskDraftStore(redisProvider, new AiProperties(), runStoreProvider);
    }

    @AfterEach
    void releaseIdentity() {
        if (this.identity != null) {
            this.identity.close();
            this.identity = null;
        }
    }

    @Test
    void sameSessionReadsAndWritesByTaskIdAcrossRuns() {
        this.store.save("run-1", TASK_ID, List.of("CURRENCY"));
        this.store.save("run-2", TASK_ID + 1, List.of("FX_RATE"));

        CreateTaskDraftStore.Draft first = this.store.read("run-2", TASK_ID);
        assertThat(first).isNotNull();
        assertThat(first.defCodes()).containsExactly("CURRENCY");

        CreateTaskDraftStore.Draft second = this.store.read("run-1", TASK_ID + 1);
        assertThat(second).isNotNull();
        assertThat(second.defCodes()).containsExactly("FX_RATE");

        assertThat(this.store.read("run-3", TASK_ID + 99)).isNull();
        assertThat(this.fake.expiry(CreateTaskDraftStore.sessionKey(SESSION_ID))).isEqualTo(Duration.ofHours(26));
    }

    @Test
    void emptyDefinitionsNeverOverwriteTheNonEmptyCandidate() {
        this.store.save("run-1", TASK_ID, List.of("CURRENCY"));

        this.store.save("run-2", TASK_ID, List.of());
        CreateTaskDraftStore.Draft afterEmpty = this.store.read("run-3", TASK_ID);
        assertThat(afterEmpty.defCodes()).containsExactly("CURRENCY");
    }

    @Test
    void identityScopesKeepTheSameSessionAndTaskApart() {
        String keyA;
        try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(1L, 101L)) {
            keyA = CreateTaskDraftStore.sessionKey(SESSION_ID);
            this.store.save("run-1", TASK_ID, List.of("CURRENCY"));
        }
        String keyB;
        try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(2L, 201L)) {
            keyB = CreateTaskDraftStore.sessionKey(SESSION_ID);
            assertThat(this.store.read("run-1", TASK_ID)).isNull();
            this.store.save("run-1", TASK_ID, List.of("FX_RATE"));
        }
        assertThat(keyA).isNotEqualTo(keyB);

        try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(1L, 101L)) {
            assertThat(this.store.read("run-2", TASK_ID).defCodes()).containsExactly("CURRENCY");
        }
        try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(2L, 201L)) {
            assertThat(this.store.read("run-2", TASK_ID).defCodes()).containsExactly("FX_RATE");
        }
    }

    @Test
    void corruptContentAndReadFailuresSurfaceAsInternalFailures() {
        this.store.save("run-1", TASK_ID, List.of("CURRENCY"));
        String key = CreateTaskDraftStore.sessionKey(SESSION_ID);
        this.fake.hashTables.get(key).put(Long.toString(TASK_ID), "{broken");

        assertThatThrownBy(() -> this.store.read("run-2", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可解析");

        this.fake.goDown();
        assertThatThrownBy(() -> this.store.read("run-2", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("读取会话任务草案失败");
        this.fake.heal();

        assertThatThrownBy(() -> this.store.read("run-unreadable", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法解析轮次快照的会话归属");
        assertThat(this.store.read("run-missing", TASK_ID)).isNull();
    }

    @Test
    void draftJsonFieldNamesRemainStable() throws Exception {
        String json = this.mapper.writeValueAsString(new CreateTaskDraftStore.Draft(List.of("CURRENCY"), 1234L));
        com.fasterxml.jackson.databind.JsonNode node = this.mapper.readTree(json);
        java.util.List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        assertThat(names).as("Draft JSON 字段名固定为 defCodes/atMs").containsExactly("defCodes", "atMs");
        assertThat(node.path("defCodes").isArray()).isTrue();
        assertThat(node.path("defCodes").get(0).asText()).isEqualTo("CURRENCY");
        assertThat(node.path("atMs").asLong()).isEqualTo(1234L);

        CreateTaskDraftStore.Draft parsed = this.mapper.readValue(
                "{\"defCodes\":[\"FX_RATE\"],\"atMs\":99}", CreateTaskDraftStore.Draft.class);
        assertThat(parsed.defCodes()).containsExactly("FX_RATE");
        assertThat(parsed.atMs()).isEqualTo(99L);
    }

    @Test
    void constructorRejectsMissingPropertiesAndSessionTtl() {
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        ObjectProvider<RunStore> runStoreProvider = mock(ObjectProvider.class);

        assertThatThrownBy(() -> new CreateTaskDraftStore(redisProvider, null, runStoreProvider))
                .isInstanceOf(NullPointerException.class)
                .hasMessage("properties");

        AiProperties missingTtl = mock(AiProperties.class);
        when(missingTtl.getEffectiveSessionTtl()).thenReturn(null);
        assertThatThrownBy(() -> new CreateTaskDraftStore(redisProvider, missingTtl, runStoreProvider))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("session TTL");
    }

    private static RunStore.SnapshotOwner owner(String sessionId) {
        return new RunStore.SnapshotOwner(RunStore.SnapshotOwner.State.ATTRIBUTED, sessionId);
    }

}
