package com.example.configmgr.ai.session;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * 会话 TTL 的唯一计算口径：{@code expiresAt = lastUserActivityAt + 24h} 滑动，
 * 不叠加 {@code createdAt + 固定天数} 上限；数据键只在到期点后加清理宽限。
 *
 * <p>本类只做时间计算，不写 Redis；到期判断统一通过 {@link RedisSessionClock} 读取 Redis TIME。
 */
public final class SessionTtlPolicy {

    public static final Duration MAX_SESSION_TTL = Duration.ofHours(24);

    public static final Duration META_GRACE = Duration.ofMinutes(5);

    public static final Duration CONTENT_GRACE = Duration.ofMinutes(30);

    private final RedisSessionClock clock;

    private final Duration sessionTtl;

    public SessionTtlPolicy(RedisSessionClock clock, Duration configuredSessionTtl) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sessionTtl = effectiveSessionTtl(configuredSessionTtl);
    }

    /**
     * 配置值只允许缩短 24h 口子，不允许超过 24h；非法配置失败关闭。
     */
    public static Duration effectiveSessionTtl(Duration configured) {
        if (configured == null || configured.isZero() || configured.isNegative()) {
            throw new IllegalArgumentException("session TTL must be > 0");
        }
        return configured.compareTo(MAX_SESSION_TTL) > 0 ? MAX_SESSION_TTL : configured;
    }

    public Duration sessionTtl() {
        return this.sessionTtl;
    }

    public Instant nextDeadline(Instant lastUserActivityAt) {
        Objects.requireNonNull(lastUserActivityAt, "lastUserActivityAt");
        return lastUserActivityAt.plus(this.sessionTtl);
    }

    public boolean isExpired(Instant expiresAt) {
        Objects.requireNonNull(expiresAt, "expiresAt");
        return !this.clock.now().isBefore(expiresAt);
    }

    /**
     * 指定键档位的剩余 TTL。调用方必须先确认未到期；到期后返回非正值，不得直接写回 Redis。
     */
    public long ttlMillis(Instant expiresAt, Tier tier) {
        Objects.requireNonNull(expiresAt, "expiresAt");
        Objects.requireNonNull(tier, "tier");
        return expiresAt.toEpochMilli() + tier.grace().toMillis() - this.clock.nowMillis();
    }

    /**
     * TTL 宽限档位：元数据/turn 只加 5 分钟；内容类键加 30 分钟。
     */
    public enum Tier {

        META(META_GRACE),

        CONTENT(CONTENT_GRACE);

        private final Duration grace;

        Tier(Duration grace) {
            this.grace = grace;
        }

        public Duration grace() {
            return this.grace;
        }
    }
}
