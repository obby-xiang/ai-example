package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.TestLogCapture;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.NonNull;

import java.lang.reflect.Method;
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

    private final IllegalStateException unreadableCause = new IllegalStateException("snapshot unreadable");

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
        when(this.runStore.snapshotOwner("run-unreadable")).thenReturn(
                RunStore.SnapshotOwner.unreadable(this.unreadableCause));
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
                .hasMessageContaining("Cannot parse session task draft content")
                .hasCauseInstanceOf(Exception.class);

        this.fake.goDown();
        assertThatThrownBy(() -> this.store.read("run-2", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to read session task draft")
                .hasCauseInstanceOf(RuntimeException.class);
        this.fake.heal();

        assertThatThrownBy(() -> this.store.read("run-unreadable", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot resolve session ownership from run snapshot")
                .satisfies(error -> assertThat(error.getCause()).isSameAs(this.unreadableCause));
        assertThat(this.store.read("run-missing", TASK_ID)).isNull();
    }

    @Test
    void realRunStoreRedisFailureAndCorruptSnapshotPropagateCauseThroughRead() {
        RunStore realRunStore = new RunStore(this.fake.redis, new AiProperties());
        CreateTaskDraftStore realStore = storeWithRealRunStore(realRunStore);

        this.fake.goDown();
        assertThatThrownBy(() -> realStore.read("run-redis-down", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot resolve session ownership from run snapshot")
                .satisfies(error -> assertThat(error.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Redis"));
        this.fake.heal();

        this.fake.strings.put(realRunStore.runKey("run-corrupt"), "{broken");
        assertThatThrownBy(() -> realStore.read("run-corrupt", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot resolve session ownership from run snapshot")
                .satisfies(error -> assertThat(error.getCause()).isInstanceOf(JsonProcessingException.class));
    }

    @Test
    void realRunStoreStructuralUnreadableCarriesExplicitIllegalStateCause() {
        RunStore realRunStore = new RunStore(this.fake.redis, new AiProperties());
        CreateTaskDraftStore realStore = storeWithRealRunStore(realRunStore);
        this.fake.strings.put(realRunStore.runKey("run-array"), "[]");
        this.fake.strings.put(realRunStore.runKey("run-number-session"), "{\"sessionId\":123}");

        assertThatThrownBy(() -> realStore.read("run-array", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(error -> assertThat(error.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("top-level JSON is not an object"));
        assertThatThrownBy(() -> realStore.read("run-number-session", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(error -> assertThat(error.getCause())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("sessionId must be a string or null"));
    }

    @Test
    void realRunStoreBlankAttributedSessionFailsClosedWithWarning() {
        RunStore realRunStore = new RunStore(this.fake.redis, new AiProperties());
        CreateTaskDraftStore realStore = storeWithRealRunStore(realRunStore);
        this.fake.strings.put(realRunStore.runKey("run-blank-session"), "{\"sessionId\":\"   \"}");

        try (TestLogCapture capture = TestLogCapture.attachTo(CreateTaskDraftStore.class)) {
            assertThatThrownBy(() -> realStore.read("run-blank-session", TASK_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("sessionId is blank");
            assertThat(capture.messages(Level.WARN))
                    .anySatisfy(message -> assertThat(message)
                            .contains("blank sessionId")
                            .contains("run-blank-session"));
        }
    }

    @Test
    void strictReadHelpersDeclareNonNullContracts() throws Exception {
        Method redisForRead = CreateTaskDraftStore.class.getDeclaredMethod("redisForRead");
        assertThat(redisForRead.isAnnotationPresent(NonNull.class)).as("redisForRead return").isTrue();

        Method sessionIdForRead = CreateTaskDraftStore.class.getDeclaredMethod("sessionIdForRead", String.class);
        assertThat(sessionIdForRead.getParameters()[0].isAnnotationPresent(NonNull.class))
                .as("sessionIdForRead runId").isTrue();
    }

    @Test
    void emptyDraftIsReturnedAsExistingCandidateWithoutDefaultSelection() {
        String key = CreateTaskDraftStore.sessionKey(SESSION_ID);
        this.fake.hashTables.computeIfAbsent(key, ignored -> new java.util.HashMap<>())
                .put(Long.toString(TASK_ID), "{\"defCodes\":[],\"atMs\":1}");

        CreateTaskDraftStore.Draft draft = this.store.read("run-2", TASK_ID);

        assertThat(draft).isNotNull();
        assertThat(draft.defCodes()).isEmpty();
    }

    @Test
    void readFailsClosedWhenRedisOrRunStoreUnavailableOrFailing() {
        ObjectProvider<StringRedisTemplate> healthyRedis = mock(ObjectProvider.class);
        when(healthyRedis.getIfAvailable()).thenReturn(this.fake.redis);
        ObjectProvider<RunStore> healthyRuns = mock(ObjectProvider.class);
        when(healthyRuns.getIfAvailable()).thenReturn(this.runStore);
        RuntimeException redisProviderFailure = new IllegalStateException("redis provider down");
        ObjectProvider<StringRedisTemplate> failingRedis = mock(ObjectProvider.class);
        when(failingRedis.getIfAvailable()).thenThrow(redisProviderFailure);
        CreateTaskDraftStore redisFailing = new CreateTaskDraftStore(failingRedis, new AiProperties(), healthyRuns);

        assertThatThrownBy(() -> redisFailing.read("run-1", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(error -> assertThat(error.getCause()).isSameAs(redisProviderFailure));

        ObjectProvider<StringRedisTemplate> missingRedis = mock(ObjectProvider.class);
        when(missingRedis.getIfAvailable()).thenReturn(null);
        CreateTaskDraftStore redisMissing = new CreateTaskDraftStore(missingRedis, new AiProperties(), healthyRuns);

        assertThatThrownBy(() -> redisMissing.read("run-1", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("StringRedisTemplate");

        RuntimeException runStoreProviderFailure = new IllegalStateException("run store provider down");
        ObjectProvider<RunStore> failingRuns = mock(ObjectProvider.class);
        when(failingRuns.getIfAvailable()).thenThrow(runStoreProviderFailure);
        CreateTaskDraftStore runStoreFailing = new CreateTaskDraftStore(healthyRedis, new AiProperties(), failingRuns);

        assertThatThrownBy(() -> runStoreFailing.read("run-1", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(error -> assertThat(error.getCause()).isSameAs(runStoreProviderFailure));

        ObjectProvider<RunStore> missingRuns = mock(ObjectProvider.class);
        when(missingRuns.getIfAvailable()).thenReturn(null);
        CreateTaskDraftStore runStoreMissing = new CreateTaskDraftStore(healthyRedis, new AiProperties(), missingRuns);

        assertThatThrownBy(() -> runStoreMissing.read("run-1", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RunStore");

        RuntimeException snapshotFailure = new IllegalStateException("run snapshot read down");
        RunStore failingSnapshot = mock(RunStore.class);
        when(failingSnapshot.snapshotOwner("run-1")).thenThrow(snapshotFailure);
        ObjectProvider<RunStore> snapshotRuns = mock(ObjectProvider.class);
        when(snapshotRuns.getIfAvailable()).thenReturn(failingSnapshot);
        CreateTaskDraftStore snapshotFailing = new CreateTaskDraftStore(healthyRedis, new AiProperties(), snapshotRuns);

        assertThatThrownBy(() -> snapshotFailing.read("run-1", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(error -> assertThat(error.getCause()).isSameAs(snapshotFailure));
    }

    @Test
    void readRejectsJsonNullDraftContent() {
        String key = CreateTaskDraftStore.sessionKey(SESSION_ID);
        this.fake.hashTables.computeIfAbsent(key, ignored -> new java.util.HashMap<>())
                .put(Long.toString(TASK_ID), "null");

        assertThatThrownBy(() -> this.store.read("run-2", TASK_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot parse session task draft content");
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
        when(missingTtl.getEffectiveSessionContentTtl()).thenReturn(null);
        assertThatThrownBy(() -> new CreateTaskDraftStore(redisProvider, missingTtl, runStoreProvider))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("session TTL");
    }

    private CreateTaskDraftStore storeWithRealRunStore(RunStore realRunStore) {
        ObjectProvider<StringRedisTemplate> redisProvider = mock(ObjectProvider.class);
        when(redisProvider.getIfAvailable()).thenReturn(this.fake.redis);
        ObjectProvider<RunStore> runStoreProvider = mock(ObjectProvider.class);
        when(runStoreProvider.getIfAvailable()).thenReturn(realRunStore);
        return new CreateTaskDraftStore(redisProvider, new AiProperties(), runStoreProvider);
    }

    private static RunStore.SnapshotOwner owner(String sessionId) {
        return new RunStore.SnapshotOwner(RunStore.SnapshotOwner.State.ATTRIBUTED, sessionId);
    }

}
