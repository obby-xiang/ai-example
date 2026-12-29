package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.session.AiSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionActivityRenewalConversationVersionTest {

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final String SESSION = "1001";

    private static final String DATA_KEY = "data-key";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private final SessionActivityRenewal renewal = new SessionActivityRenewal(this.redis, new AiProperties());

    private void stubAnchor(String raw) {
        when(this.redis.hasKey(anyString())).thenReturn(false);
        when(this.redis.opsForValue()).thenReturn(this.values);
        when(this.values.get(AiSessionService.keyFor(SESSION, TENANT, USER))).thenReturn(raw);
    }

    @Test
    void oldVersionStopsBeforeThrottleSetNx() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":0}");

        assertThat(this.renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.SKIPPED);

        verify(this.values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void invalidVersionStopsBeforeThrottleSetNx() {
        stubAnchor("{\"sessionId\":\"1001\"}");

        assertThat(this.renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.SKIPPED);

        verify(this.values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void unavailableVersionStopsBeforeThrottleSetNx() {
        when(this.redis.hasKey(anyString())).thenThrow(new IllegalStateException("redis down"));

        assertThat(this.renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.SKIPPED);

        verify(this.values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void notFoundVersionStopsBeforeThrottleSetNx() {
        stubAnchor(null);

        assertThat(this.renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.SKIPPED);

        verify(this.values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void invalidSessionIdFailsBeforeAnyRenewalWrite() {
        assertThat(this.renewal.renewActivity(TENANT, USER, "not-a-number", "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.FAILED);

        verify(this.values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void purgingStopsBeforeThrottleSetNx() {
        when(this.redis.hasKey(anyString())).thenReturn(true);

        assertThat(this.renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.SKIPPED);

        verify(this.values, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void currentVersionPassesTheGateToThrottleSetNx() {
        stubAnchor("{\"sessionId\":\"1001\",\"conversationVersion\":1}");
        when(this.values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);

        assertThat(this.renewal.renewActivity(TENANT, USER, SESSION, "run-a", DATA_KEY))
                .isEqualTo(SessionActivityRenewal.Result.SKIPPED);

        verify(this.values).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

}
