package com.example.configmgr.ai.session;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionTtlPolicyTest {

    private static final Instant NOW = Instant.parse("2026-12-13T00:00:00Z");

    private final RedisSessionClock clock = new RedisSessionClock(NOW::toEpochMilli);

    @Test
    void nextDeadlineIsActivityPlus24h() {
        SessionTtlPolicy policy = new SessionTtlPolicy(this.clock, Duration.ofHours(24));

        assertThat(policy.nextDeadline(NOW))
                .isEqualTo(NOW.plus(Duration.ofHours(24)));
    }

    @Test
    void nextDeadlineSlidesAcrossDaysWithoutCreatedAtCap() {
        SessionTtlPolicy policy = new SessionTtlPolicy(this.clock, Duration.ofHours(24));
        Instant thirdDayActivity = NOW.plus(Duration.ofDays(3));

        assertThat(policy.nextDeadline(thirdDayActivity))
                .isEqualTo(thirdDayActivity.plus(Duration.ofHours(24)));
    }

    @Test
    void configuredTtlAbove24hIsClamped() {
        SessionTtlPolicy policy = new SessionTtlPolicy(this.clock, Duration.ofHours(48));

        assertThat(policy.sessionTtl()).isEqualTo(Duration.ofHours(24));
        assertThat(policy.nextDeadline(NOW)).isEqualTo(NOW.plus(Duration.ofHours(24)));
    }

    @Test
    void configuredTtlBelow24hIsHonored() {
        SessionTtlPolicy policy = new SessionTtlPolicy(this.clock, Duration.ofHours(6));

        assertThat(policy.sessionTtl()).isEqualTo(Duration.ofHours(6));
        assertThat(policy.nextDeadline(NOW)).isEqualTo(NOW.plus(Duration.ofHours(6)));
    }

    @Test
    void invalidConfiguredTtlIsRejected() {
        assertThatThrownBy(() -> new SessionTtlPolicy(this.clock, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionTtlPolicy(this.clock, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SessionTtlPolicy(this.clock, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ttlTiersUseFiveAndThirtyMinutes() {
        SessionTtlPolicy policy = new SessionTtlPolicy(this.clock, Duration.ofHours(24));
        Instant expiresAt = NOW.plus(Duration.ofMinutes(10));

        assertThat(policy.ttlMillis(expiresAt, SessionTtlPolicy.Tier.META))
                .isEqualTo(Duration.ofMinutes(15).toMillis());
        assertThat(policy.ttlMillis(expiresAt, SessionTtlPolicy.Tier.CONTENT))
                .isEqualTo(Duration.ofMinutes(40).toMillis());
    }

    @Test
    void expiresAtBoundaryIsExpired() {
        SessionTtlPolicy policy = new SessionTtlPolicy(this.clock, Duration.ofHours(24));

        assertThat(policy.isExpired(NOW)).isTrue();
        assertThat(policy.isExpired(NOW.plusMillis(1))).isFalse();
    }

    @Test
    void ttlMillisStaysNonPositiveForExpiredDeadline() {
        SessionTtlPolicy policy = new SessionTtlPolicy(this.clock, Duration.ofHours(24));

        assertThat(policy.ttlMillis(NOW.minus(Duration.ofMinutes(10)), SessionTtlPolicy.Tier.META))
                .isLessThanOrEqualTo(0L);
    }
}
