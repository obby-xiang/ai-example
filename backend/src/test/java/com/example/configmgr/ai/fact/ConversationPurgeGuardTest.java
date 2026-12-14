package com.example.configmgr.ai.fact;

import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationPurgeGuardTest {

    private static final String CID = "s-b4-guard";

    private static final Duration TTL = Duration.ofHours(1);

    private final FakeFactRedis redis = new FakeFactRedis();

    private final ConversationPurgeGuard guard = new ConversationPurgeGuard(this.redis.redis);

    @Test
    void acquireRejectsUppercaseStatesOtherThanPurgingOrPurged() {
        for (String state : new String[]{"BROKEN", "ACTIVE", "DONE", "PURGINGX"}) {
            this.redis.strings.put(ConversationFactStore.guardKey(CID), state + ":7:1");
            ConversationPurgeGuard.AcquireResult result = this.guard.acquire(CID, 7L, 1L, TTL);
            assertThat(result.code()).as(state).isEqualTo(-2);
            assertThat(result.isProceed()).as(state).isFalse();
            assertThat(this.guard.parse(state + ":7:1").corrupt()).as(state).isTrue();
        }
    }

    @Test
    void acquireResumesOnlyMatchingPurging() {
        this.redis.strings.put(ConversationFactStore.guardKey(CID), "PURGING:7:1");

        assertThat(this.guard.acquire(CID, 7L, 1L, TTL).code()).isEqualTo(1);
        assertThat(this.guard.acquire(CID, 8L, 1L, TTL).code()).isEqualTo(-1);
        assertThat(this.guard.acquire(CID, 7L, 2L, TTL).code()).isEqualTo(-1);
    }

    @Test
    void acquireTreatsOnlyMatchingPurgedAsAlreadyPurged() {
        this.redis.strings.put(ConversationFactStore.guardKey(CID), "PURGED:7:1");

        assertThat(this.guard.acquire(CID, 7L, 1L, TTL).isAlreadyPurged()).isTrue();
        assertThat(this.guard.acquire(CID, 8L, 1L, TTL).code()).isEqualTo(-2);
        assertThat(this.guard.acquire(CID, 7L, 2L, TTL).code()).isEqualTo(-2);
    }

    @Test
    void parseRejectsMalformedAndUnknownStates() {
        for (String raw : new String[]{"not-a-guard", "PURGING:x:1", "PURGING:7", "BROKEN:7:1",
                "ACTIVE:7:1", "PURGING:7:1:2"}) {
            assertThat(this.guard.parse(raw).corrupt()).as(raw).isTrue();
        }
        assertThat(this.guard.parse("PURGING:7:1").corrupt()).isFalse();
        assertThat(this.guard.parse("PURGED:7:1").corrupt()).isFalse();
    }

    @Test
    void isArmedRequiresMatchingTenantAndPurgeState() {
        this.redis.strings.put(ConversationFactStore.guardKey(CID), "PURGING:7:1");
        assertThat(this.guard.isArmed(CID, 1L)).isTrue();
        assertThat(this.guard.isArmed(CID, 2L)).isFalse();

        this.redis.strings.put(ConversationFactStore.guardKey(CID), "PURGED:7:1");
        assertThat(this.guard.isArmed(CID, 1L)).isTrue();

        this.redis.strings.remove(ConversationFactStore.guardKey(CID));
        assertThat(this.guard.isArmed(CID, 1L)).isFalse();
    }

    @Test
    void isArmedFailsClosedWhenGuardIsCorrupt() {
        this.redis.strings.put(ConversationFactStore.guardKey(CID), "BROKEN:7:1");

        assertThatThrownBy(() -> this.guard.isArmed(CID, 1L))
                .isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void acquireAcceptsNonDigitFenceAsCorrupt() {
        this.redis.strings.put(ConversationFactStore.guardKey(CID), "PURGING:x:1");

        assertThat(this.guard.acquire(CID, 7L, 1L, TTL).code()).isEqualTo(-2);
    }
}
