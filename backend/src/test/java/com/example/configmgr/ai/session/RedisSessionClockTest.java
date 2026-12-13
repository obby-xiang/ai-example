package com.example.configmgr.ai.session;

import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisServerCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings({"unchecked", "rawtypes"})
class RedisSessionClockTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @Test
    void redisTimeDrivesNowInMilliseconds() {
        RedisConnection connection = mock(RedisConnection.class);
        RedisServerCommands server = mock(RedisServerCommands.class);
        when(connection.serverCommands()).thenReturn(server);
        when(server.time(TimeUnit.MILLISECONDS)).thenReturn(1_797_175_456_148L);
        when(this.redis.execute(any(RedisCallback.class))).thenAnswer(invocation -> {
            RedisCallback<?> callback = invocation.getArgument(0);
            return callback.doInRedis(connection);
        });

        RedisSessionClock clock = new RedisSessionClock(this.redis);

        assertThat(clock.nowMillis()).isEqualTo(1_797_175_456_148L);
        assertThat(clock.now()).isEqualTo(Instant.ofEpochMilli(1_797_175_456_148L));
        verify(server, atLeastOnce()).time(TimeUnit.MILLISECONDS);
    }

    @Test
    void missingRedisTimeFailsClosed() {
        RedisConnection connection = mock(RedisConnection.class);
        RedisServerCommands server = mock(RedisServerCommands.class);
        when(connection.serverCommands()).thenReturn(server);
        when(server.time(TimeUnit.MILLISECONDS)).thenReturn(null);
        when(this.redis.execute(any(RedisCallback.class))).thenAnswer(invocation -> {
            RedisCallback<?> callback = invocation.getArgument(0);
            return callback.doInRedis(connection);
        });

        RedisSessionClock clock = new RedisSessionClock(this.redis);

        assertThatThrownBy(clock::nowMillis)
                .as("Redis TIME 没有返回值时必须失败关闭，不能回退本地时钟")
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void zeroRedisTimeFailsClosed() {
        RedisSessionClock clock = clockReturning(0L);

        assertThatThrownBy(clock::nowMillis)
                .as("Redis TIME 返回 0 时必须失败关闭")
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void negativeRedisTimeFailsClosed() {
        RedisSessionClock clock = clockReturning(-1L);

        assertThatThrownBy(clock::nowMillis)
                .as("Redis TIME 返回负数时必须失败关闭")
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void redisFailureFailsClosedWithoutLocalFallback() {
        when(this.redis.execute(any(RedisCallback.class)))
                .thenThrow(new IllegalStateException("redis unavailable"));

        RedisSessionClock clock = new RedisSessionClock(this.redis);

        assertThatThrownBy(clock::now)
                .as("Redis 不可用时不得用实例本地时钟继续判到期")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void testSeamUsesSuppliedMillis() {
        RedisSessionClock clock = new RedisSessionClock(() -> 42L);

        assertThat(clock.nowMillis()).isEqualTo(42L);
        assertThat(clock.now()).isEqualTo(Instant.ofEpochMilli(42L));
    }

    private RedisSessionClock clockReturning(Long millis) {
        RedisConnection connection = mock(RedisConnection.class);
        RedisServerCommands server = mock(RedisServerCommands.class);
        when(connection.serverCommands()).thenReturn(server);
        when(server.time(TimeUnit.MILLISECONDS)).thenReturn(millis);
        when(this.redis.execute(any(RedisCallback.class))).thenAnswer(invocation -> {
            RedisCallback<?> callback = invocation.getArgument(0);
            return callback.doInRedis(connection);
        });
        return new RedisSessionClock(this.redis);
    }
}
