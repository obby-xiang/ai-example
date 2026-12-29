package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisContextStateStoreConversationVersionTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "1001";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final HashOperations<String, Object, Object> hashes = mock(HashOperations.class);

    @SuppressWarnings("unchecked")
    private final ListOperations<String, String> lists = mock(ListOperations.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private final SessionActivityRenewal activityRenewal = mock(SessionActivityRenewal.class);

    private final RedisContextStateStore store = new RedisContextStateStore(this.redis, new AiProperties());

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(TENANT, USER);
        when(this.redis.opsForHash()).thenReturn(this.hashes);
        when(this.redis.opsForList()).thenReturn(this.lists);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private void stubAnchor(String raw) {
        when(this.redis.hasKey(anyString())).thenReturn(false);
        when(this.redis.opsForValue()).thenReturn(this.values);
        when(this.values.get(AiSessionService.keyFor(SESSION, TENANT, USER))).thenReturn(raw);
    }

    private Map<Object, Object> contextFields() {
        ContextState state = ContextState.EMPTY.withUsage(42, 6, 2, false, 1_000L, "m", 1, 2, 3);
        Map<Object, Object> raw = new LinkedHashMap<>();
        state.toFields().forEach((field, value) -> raw.put(field, value));
        return raw;
    }

    @Test
    void oldVersionReadStrictKeepsProjectionAndSkipsDirectExpire() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");
        when(this.hashes.entries(anyString())).thenReturn(contextFields());

        ContextState state = this.store.readStrict(SESSION);

        assertThat(state.usedTokens()).isEqualTo(42);
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void invalidVersionReadStrictFailsInvalidWithZeroWrites() {
        stubAnchor("{\"sessionId\":\"1001\"}");
        when(this.hashes.entries(anyString())).thenReturn(contextFields());

        assertThatThrownBy(() -> this.store.readStrict(SESSION))
                .isInstanceOfSatisfying(AiConversationVersionException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
                    assertThat(ex.httpStatus().value()).isEqualTo(503);
                });
        verify(this.hashes, never()).entries(anyString());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void unavailableVersionReadStrictFailsRedisUnavailableWithZeroWrites() {
        when(this.redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
        when(this.hashes.entries(anyString())).thenReturn(contextFields());

        assertThatThrownBy(() -> this.store.readStrict(SESSION))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.hashes, never()).entries(anyString());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void currentVersionReadStrictDirectExpireIsKept() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":1}");
        when(this.hashes.entries(anyString())).thenReturn(contextFields());

        this.store.readStrict(SESSION);

        verify(this.redis).expire(eq("ai:ctx:1:101:" + SESSION), any(Duration.class));
    }

    @Test
    void notFoundReadStrictKeepsProjectionAndSkipsDirectExpire() {
        stubAnchor(null);
        when(this.hashes.entries(anyString())).thenReturn(contextFields());

        ContextState state = this.store.readStrict(SESSION);

        assertThat(state.usedTokens()).isEqualTo(42);
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void invalidSessionIdReadStrictFailsUnifiedValidation() {
        when(this.redis.hasKey(anyString())).thenReturn(false);
        when(this.hashes.entries(anyString())).thenReturn(contextFields());

        assertThatThrownBy(() -> this.store.readStrict("not-a-number"))
                .isInstanceOf(CodedIllegalArgumentException.class);
    }

    @Test
    void oldVersionReadEventsKeepsProjectionAndSkipsActivityRenewal() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");
        this.store.setActivityRenewal(this.activityRenewal);
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        List<Map<String, Object>> events = this.store.events(SESSION);

        assertThat(events).containsExactly(Map.of("eventId", "e-1"));
        verify(this.activityRenewal, never()).isActivityRenewed(
                anyLong(), anyLong(), anyString(), any(), anyString());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void oldVersionReadEventsWithoutRenewalKeepsProjectionAndSkipsDirectExpire() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        List<Map<String, Object>> events = this.store.events(SESSION);

        assertThat(events).containsExactly(Map.of("eventId", "e-1"));
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void invalidVersionReadEventsFailsInvalidBeforeListReadAndRenewal() {
        stubAnchor("{\"sessionId\":\"1001\"}");
        this.store.setActivityRenewal(this.activityRenewal);
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        assertThatThrownBy(() -> this.store.events(SESSION))
                .isInstanceOfSatisfying(AiConversationVersionException.class, ex ->
                        assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID));
        verify(this.lists, never()).range(anyString(), anyLong(), anyLong());
        verify(this.activityRenewal, never()).isActivityRenewed(
                anyLong(), anyLong(), anyString(), any(), anyString());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void unavailableVersionReadEventsFailsRedisUnavailableBeforeListReadAndRenewal() {
        when(this.redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));
        this.store.setActivityRenewal(this.activityRenewal);
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        assertThatThrownBy(() -> this.store.events(SESSION))
                .isInstanceOf(AiStateUnavailableException.class);
        verify(this.lists, never()).range(anyString(), anyLong(), anyLong());
        verify(this.activityRenewal, never()).isActivityRenewed(
                anyLong(), anyLong(), anyString(), any(), anyString());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void invalidSessionIdReadEventsFailsUnifiedValidationAndDoesNotRenew() {
        this.store.setActivityRenewal(this.activityRenewal);
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        assertThatThrownBy(() -> this.store.events("not-a-number"))
                .isInstanceOf(CodedIllegalArgumentException.class);

        verify(this.activityRenewal, never()).isActivityRenewed(
                anyLong(), anyLong(), anyString(), any(), anyString());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void notFoundReadEventsSkipsActivityRenewalAndDirectExpire() {
        stubAnchor(null);
        this.store.setActivityRenewal(this.activityRenewal);
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        List<Map<String, Object>> events = this.store.events(SESSION);

        assertThat(events).containsExactly(Map.of("eventId", "e-1"));
        verify(this.activityRenewal, never()).isActivityRenewed(
                anyLong(), anyLong(), anyString(), any(), anyString());
        verify(this.redis, never()).expire(anyString(), any(Duration.class));
    }

    @Test
    void currentVersionReadEventsUsesActivityRenewal() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":1}");
        this.store.setActivityRenewal(this.activityRenewal);
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        this.store.events(SESSION);

        verify(this.activityRenewal).isActivityRenewed(TENANT, USER, SESSION, null, "ai:ctx:events:1:101:" + SESSION);
    }

    @Test
    void currentVersionReadEventsWithoutRenewalUsesDirectExpire() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":1}");
        when(this.lists.range(anyString(), anyLong(), anyLong())).thenReturn(List.of("{\"eventId\":\"e-1\"}"));

        this.store.events(SESSION);

        verify(this.redis).expire(eq("ai:ctx:events:1:101:" + SESSION), any(Duration.class));
    }

}
