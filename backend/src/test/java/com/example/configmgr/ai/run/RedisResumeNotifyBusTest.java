package com.example.configmgr.ai.run;

import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.tenant.TenantUser;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisResumeNotifyBusTest {

    private static final TenantUser IDENTITY = new TenantUser(1L, 101L);

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final Executor direct = Runnable::run;
    private final RedisResumeNotifyBus bus = new RedisResumeNotifyBus(this.redis, this.direct,
            new RecoveryShutdownClock(Duration.ofSeconds(5)));

    @Test
    void channelUsesDedicatedIdentityScopedPrefixAndNotWakeChannel() {
        assertThat(ResumeNotifyBus.channel(IDENTITY, "run-1"))
            .isEqualTo("ai:resume-notify:1:101:run-1")
            .doesNotStartWith("ai:wake:");
    }

    @Test
    void publishSendsOnlyRunIdOnDedicatedChannel() {
        this.bus.publish(IDENTITY, "run-1");
        verify(this.redis).convertAndSend("ai:resume-notify:1:101:run-1", "run-1");
    }

    @Test
    void publishFailureOnlyWarnsAndNeverThrows() {
        doThrow(new IllegalStateException("redis down"))
            .when(this.redis).convertAndSend(anyString(), anyString());

        assertThatCode(() -> this.bus.publish(IDENTITY, "run-1")).doesNotThrowAnyException();
    }

    @Test
    void publishSkipsMissingIdentityOrBlankRunId() {
        this.bus.publish(null, "run-1");
        this.bus.publish(IDENTITY, " ");
        verify(this.redis, never()).convertAndSend(anyString(), anyString());
    }

    @Test
    void subscribeReturnsNullWhenConnectionFactoryIsUnavailable() {
        when(this.redis.getConnectionFactory()).thenReturn(null);

        assertThat(this.bus.subscribe(IDENTITY, "run-1", payload -> {
            // no notification expected
        })).isNull();
    }

}
