package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationFactStoreSummaryTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC);

    private static final String CID = "s-summary";

    private static final String LEASE_OWNER = "compaction-owner";

    private final FakeFactRedis redis = new FakeFactRedis();

    private final ConversationFactStore store = new ConversationFactStore(this.redis.redis, new AiProperties(), CLOCK);

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store.create(CID, CLOCK.instant());
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private ClaimToken lease(long fence, String owner) {
        this.redis.strings.put(ConversationFactStore.compactionLeaseKey(CID), fence + "|" + owner);
        this.redis.strings.put(ConversationFactStore.compactionLeaseFenceKey(CID), String.valueOf(fence));
        return new ClaimToken(owner, fence, CLOCK.instant().plusSeconds(60));
    }

    private static SummaryView view(String id, long version, long seq, String content) {
        return view(id, version, seq, content, "AUTO");
    }

    private static SummaryView view(String id, long version, long seq, String content, String reason) {
        return new SummaryView(id, version, seq, "hash-" + id, "deepseek", "v1", SummaryView.ACTIVE,
                10L, 20L, CLOCK.instant(), reason, content);
    }

    @Test
    void summaryPublishCasVersionEpochFence() {
        long epoch = this.store.currentEpoch(CID);
        SummaryView v1 = view("s1", 1L, 1L, "summary-1");
        ConversationFactStore.SummaryPublishResult result = this.store.publishSummary(CID, v1, 0L, epoch,
                lease(1L, LEASE_OWNER));
        assertThat(result.nextVersion()).isEqualTo(1L);
        assertThat(result.nextEpoch()).isEqualTo(epoch + 1L);
        assertThat(result.replayed()).isFalse();
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID)).get("activeId")).isEqualTo("s1");
        assertThat(this.redis.ttls.get(ConversationFactStore.summaryKey(CID)))
                .isEqualTo(Duration.ofHours(24).plusMinutes(30));
        assertThat(this.store.load(CID).summaryView().summaryId()).isEqualTo("s1");

        assertThatThrownBy(() -> this.store.publishSummary(CID, view("s2", 2L, 2L, "summary-2"),
                1L, this.store.currentEpoch(CID), new ClaimToken("other", 1L, CLOCK.instant())))
                .isInstanceOf(FactAccessException.class);
        assertThatThrownBy(() -> this.store.publishSummary(CID, view("s2", 2L, 2L, "summary-2"),
                9L, this.store.currentEpoch(CID), lease(1L, LEASE_OWNER)))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.VERSION_MISMATCH));
    }

    @Test
    void summaryPublishIdempotentReplayUsesOriginalExpectedVersionAndEpoch() {
        long epoch = this.store.currentEpoch(CID);
        ClaimToken token = lease(1L, LEASE_OWNER);
        SummaryView v1 = view("s1", 1L, 1L, "summary-1");
        this.store.publishSummary(CID, v1, 0L, epoch, token);
        String active = this.redis.hash(ConversationFactStore.summaryKey(CID)).get("activeId");
        String epochAfter = this.redis.hash(ConversationFactStore.metaKey(CID)).get("epoch");
        String versionAfter = this.redis.hash(ConversationFactStore.metaKey(CID)).get("version");
        Duration ttl = this.redis.ttls.get(ConversationFactStore.summaryKey(CID));

        ConversationFactStore.SummaryPublishResult replay = this.store.publishSummary(CID, v1, 0L, epoch, token);

        assertThat(replay.replayed()).isTrue();
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID)).get("activeId")).isEqualTo(active);
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CID)).get("epoch")).isEqualTo(epochAfter);
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CID)).get("version")).isEqualTo(versionAfter);
        assertThat(this.redis.ttls.get(ConversationFactStore.summaryKey(CID))).isEqualTo(ttl);
    }

    @Test
    void summaryPublishSupersededReplayDoesNotReactivate() {
        long epoch = this.store.currentEpoch(CID);
        ClaimToken token = lease(1L, LEASE_OWNER);
        SummaryView v1 = view("s1", 1L, 1L, "summary-1");
        this.store.publishSummary(CID, v1, 0L, epoch, token);
        long epoch2 = this.store.currentEpoch(CID);
        this.store.publishSummary(CID, view("s2", 2L, 2L, "summary-2"), 1L, epoch2, token);
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID)).get("v:s1")).contains("SUPERSEDED");
        String active = this.redis.hash(ConversationFactStore.summaryKey(CID)).get("activeId");
        String metaEpoch = this.redis.hash(ConversationFactStore.metaKey(CID)).get("epoch");
        String metaVersion = this.redis.hash(ConversationFactStore.metaKey(CID)).get("version");
        Duration ttl = this.redis.ttls.get(ConversationFactStore.summaryKey(CID));

        ConversationFactStore.SummaryPublishResult replay = this.store.publishSummary(CID, v1, 0L, epoch, token);

        assertThat(replay.replayed()).isTrue();
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID)).get("activeId")).isEqualTo(active);
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID)).get("v:s1")).contains("SUPERSEDED");
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CID)).get("epoch")).isEqualTo(metaEpoch);
        assertThat(this.redis.hash(ConversationFactStore.metaKey(CID)).get("version")).isEqualTo(metaVersion);
        assertThat(this.redis.ttls.get(ConversationFactStore.summaryKey(CID))).isEqualTo(ttl);
    }

    @Test
    void readSummaryViewUsesBoundedHgetsNotHGetAll() {
        long epoch = this.store.currentEpoch(CID);
        this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1"), 0L, epoch, lease(1L, LEASE_OWNER));
        this.redis.entryKeysRead.clear();

        assertThat(this.store.load(CID).summaryView().summaryId()).isEqualTo("s1");

        assertThat(this.redis.entryKeysRead).doesNotContain(ConversationFactStore.summaryKey(CID));
    }

    @Test
    void summaryPublishRejectsIllegalReasonAndReplayComparesReason() {
        long epoch = this.store.currentEpoch(CID);
        ClaimToken token = lease(1L, LEASE_OWNER);
        assertThatThrownBy(() -> this.store.publishSummary(CID,
                view("bad", 1L, 1L, "bad", "INVALID"), 0L, epoch, token))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID))).doesNotContainKey("activeId");

        this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1", "AUTO"), 0L, epoch, token);
        assertThat(this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1", "AUTO"),
                0L, epoch, token).replayed()).isTrue();
        assertThatThrownBy(() -> this.store.publishSummary(CID,
                view("s1", 1L, 1L, "summary-1", "MANUAL"), 0L, epoch, token))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void summaryPublishImmutableFieldDiffConflictsAndIllegalStoredStatusFailsClosed() {
        long epoch = this.store.currentEpoch(CID);
        ClaimToken token = lease(1L, LEASE_OWNER);
        this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1"), 0L, epoch, token);
        assertThatThrownBy(() -> this.store.publishSummary(CID, view("s1", 1L, 1L, "different"),
                0L, epoch, token))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));

        String key = ConversationFactStore.summaryKey(CID);
        this.redis.hash(key).put("v:s1", this.redis.hash(key).get("v:s1").replace("ACTIVE", "FAILED"));
        assertThatThrownBy(() -> this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1"),
                0L, epoch, token))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void summaryPublishFailureKeepsActiveAndNoFailedVersion() {
        long epoch = this.store.currentEpoch(CID);
        this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1"), 0L, epoch, lease(1L, LEASE_OWNER));
        String before = this.redis.hash(ConversationFactStore.summaryKey(CID)).get("activeId");

        assertThatThrownBy(() -> this.store.publishSummary(CID, view("s2", 2L, 2L, "summary-2"),
                1L, this.store.currentEpoch(CID), new ClaimToken("stale", 9L, CLOCK.instant())))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.STALE_EPOCH));
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID)).get("activeId")).isEqualTo(before);
        assertThat(this.redis.hash(ConversationFactStore.summaryKey(CID))).doesNotContainKey("v:s2");
    }

    @Test
    void summaryCoveredSeqMustStrictlyAdvance() {
        long epoch = this.store.currentEpoch(CID);
        ClaimToken token = lease(1L, LEASE_OWNER);
        this.store.publishSummary(CID, view("s1", 1L, 5L, "summary-1"), 0L, epoch, token);
        assertThatThrownBy(() -> this.store.publishSummary(CID, view("s2", 2L, 5L, "summary-2"),
                1L, this.store.currentEpoch(CID), token))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void loadAndLoadTailIncludeActiveSummaryAndFailClosedOnCorrupt() {
        long epoch = this.store.currentEpoch(CID);
        this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1"), 0L, epoch, lease(1L, LEASE_OWNER));
        assertThat(this.store.load(CID).summaryView().summaryId()).isEqualTo("s1");
        assertThat(this.store.loadTail(CID, 10).summaryView().summaryId()).isEqualTo("s1");

        this.redis.hash(ConversationFactStore.summaryKey(CID)).put("v:s1", "{corrupt");
        assertThatThrownBy(() -> this.store.load(CID)).isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
        assertThatThrownBy(() -> this.store.loadTail(CID, 10)).isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
    }

    @Test
    void readSummaryViewRejectsIllegalStoredReason() {
        long epoch = this.store.currentEpoch(CID);
        this.store.publishSummary(CID, view("s1", 1L, 1L, "summary-1"), 0L, epoch, lease(1L, LEASE_OWNER));
        String key = ConversationFactStore.summaryKey(CID);
        this.redis.hash(key).put("v:s1", this.redis.hash(key).get("v:s1").replace("\"AUTO\"", "\"INVALID\""));

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
        assertThatThrownBy(() -> this.store.loadTail(CID, 10))
                .isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
    }
}
