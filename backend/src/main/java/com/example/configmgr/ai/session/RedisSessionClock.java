package com.example.configmgr.ai.session;

import com.example.configmgr.common.AiStateUnavailableException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 会话生命周期的唯一时间源：所有到期判断读取 Redis {@code TIME}，不使用实例本地时钟。
 *
 * <p>多实例时钟偏差会让“刚续期就过期”或“过期仍可续”同时出现；Redis TIME 与共享
 * Redis 同源，是本方案唯一可用的统一时钟。读取失败必须失败关闭，不能回退本地时间。
 */
public final class RedisSessionClock {

    private final LongSupplier millisSource;

    public RedisSessionClock(StringRedisTemplate redis) {
        this(redisMillisSource(Objects.requireNonNull(redis, "redis")));
    }

    /**
     * 测试接缝：只允许同包测试注入确定性毫秒源，生产装配必须使用 Redis 构造器。
     */
    RedisSessionClock(LongSupplier millisSource) {
        this.millisSource = Objects.requireNonNull(millisSource, "millisSource");
    }

    public long nowMillis() {
        long millis;
        try {
            millis = this.millisSource.getAsLong();
        } catch (AiStateUnavailableException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("Redis TIME unavailable", ex);
        }
        if (millis <= 0L) {
            throw new AiStateUnavailableException("Redis TIME returned no usable millis");
        }
        return millis;
    }

    public Instant now() {
        return Instant.ofEpochMilli(nowMillis());
    }

    private static LongSupplier redisMillisSource(StringRedisTemplate redis) {
        return () -> {
            Long millis;
            try {
                millis = redis.execute((RedisCallback<Long>) connection ->
                        connection.serverCommands().time(TimeUnit.MILLISECONDS));
            } catch (RuntimeException ex) {
                throw new AiStateUnavailableException("Redis TIME failed", ex);
            }
            if (millis == null || millis <= 0L) {
                throw new AiStateUnavailableException("Redis TIME returned no usable millis");
            }
            return millis;
        };
    }
}
