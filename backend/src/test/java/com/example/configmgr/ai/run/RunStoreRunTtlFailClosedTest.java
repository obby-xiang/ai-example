package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings({"unchecked", "rawtypes"})
class RunStoreRunTtlFailClosedTest {

    private static final String CID = "conv-ttl-fail-closed";

    private static final String RUN = TestRunIds.of(CID, "ttl-fail-closed");

    private final Map<String, String> strings = new HashMap<>();

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private final HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);

    private final AiProperties properties = new AiProperties();

    private final RunStore store = new RunStore(this.redis, this.properties);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.redis.opsForValue()).thenReturn(this.valueOps);
        when(this.redis.opsForHash()).thenReturn(this.hashOps);
        when(this.valueOps.get(anyString())).thenAnswer(invocation -> this.strings.get(invocation.getArgument(0)));
        doAnswer(invocation -> {
            this.strings.put(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(this.valueOps).set(anyString(), anyString(), any(Duration.class));
        doAnswer(invocation -> {
            RedisScript<?> script = invocation.getArgument(0);
            if (script.getScriptAsString().contains("RENEW_SAME_SLOT")) {
                return null;
            }
            return 1L;
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void missingCreatedAtSnapshotUsesNonExtendingRunRecordTtlInsteadOfNowFallback() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN);
        snapshot.setSessionId(CID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setCreatedAtMs(0L);

        this.store.save(snapshot);

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(this.redis).execute(
                org.mockito.ArgumentMatchers.argThat((RedisScript<?> script) -> script.getScriptAsString()
                        .contains("TERMINAL_SET_IF_NOT_CANCELLED")),
                anyList(), args.capture());
        assertThat(String.valueOf(args.getValue()[1]))
                .as("createdAtMs<=0 禁止按当前时间伪造 65min runDeadline TTL")
                .isEqualTo("1");
    }

    @Test
    void activityRenewalThrowsWhenCreatedAtMissing() throws Exception {
        stubActiveRun(snapshotJson(RunSnapshot.RUNNING, 0L));

        assertThatThrownBy(() -> this.store.renewActiveRunRecordForActivity(CID, Instant.now()))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void activityRenewalThrowsWhenRunJsonCorrupt() {
        stubActiveRun("{not-json");

        assertThatThrownBy(() -> this.store.renewActiveRunRecordForActivity(CID, Instant.now()))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void activityRenewalThrowsWhenRunRecordMissing() {
        stubActiveRun(null);

        assertThatThrownBy(() -> this.store.renewActiveRunRecordForActivity(CID, Instant.now()))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void activityRenewalThrowsWhenRenewScriptReturnsNull() throws Exception {
        stubActiveRun(snapshotJson(RunSnapshot.RUNNING, System.currentTimeMillis() - 60_000L));
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(null);

        assertThatThrownBy(() -> this.store.renewActiveRunRecordForActivity(CID, Instant.now()))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void activityRenewalThrowsWhenRenewScriptReportsSingleKeyFailure() throws Exception {
        stubActiveRun(snapshotJson(RunSnapshot.RUNNING, System.currentTimeMillis() - 60_000L));
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(-11L, 0L));

        assertThatThrownBy(() -> this.store.renewActiveRunRecordForActivity(CID, Instant.now()))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void activityRenewalUsesAtomicLuaThatRechecksActiveRunAndTerminalState() throws Exception {
        stubActiveRun(snapshotJson(RunSnapshot.RUNNING, System.currentTimeMillis() - 60_000L));
        doAnswer(invocation -> {
            RedisScript<?> script = invocation.getArgument(0);
            if (script.getScriptAsString().contains("ACTIVE_RUN_ACTIVITY_RENEW")) {
                return List.of(2L, 0L);
            }
            return null;
        }).when(this.redis).execute(any(RedisScript.class), anyList(), any(Object[].class));

        this.store.renewActiveRunRecordForActivity(CID, Instant.now());

        ArgumentCaptor<RedisScript> script = ArgumentCaptor.forClass(RedisScript.class);
        ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
        verify(this.redis).execute(script.capture(), keys.capture(), any(Object[].class));
        assertThat(script.getValue().getScriptAsString())
                .contains("ACTIVE_RUN_ACTIVITY_RENEW")
                .contains("activeRunId")
                .contains("EXPIRED");
        assertThat(keys.getValue()).containsExactly(ConversationFactStore.metaKey(CID),
                this.store.runKey(RUN), this.store.runStateKey(RUN));
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    private void stubActiveRun(String runJson) {
        when(this.hashOps.get(ConversationFactStore.metaKey(CID), "activeRunId")).thenReturn(RUN);
        if (runJson != null) {
            this.strings.put(this.store.runKey(RUN), runJson);
        }
    }

    private static String snapshotJson(String status, long createdAtMs) throws Exception {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN);
        snapshot.setSessionId(CID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(status);
        snapshot.setCreatedAtMs(createdAtMs);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);
    }
}
