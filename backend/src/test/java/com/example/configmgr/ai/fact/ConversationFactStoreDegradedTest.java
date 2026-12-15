package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

class ConversationFactStoreDegradedTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-14T00:00:00Z"), ZoneOffset.UTC);

    private static final String CID = "conv-degraded";

    private final FakeFactRedis redis = new FakeFactRedis();

    private RequestContextUtils.SafeCloseable identity;

    private ConversationFactStore store;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store = new ConversationFactStore(this.redis.redis, new AiProperties(), CLOCK);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    private void createWithTurns(String conversationId, int count) {
        this.store.create(conversationId, CLOCK.instant());
        for (int i = 0; i < count; i++) {
            long epoch = this.store.currentEpoch(conversationId);
            TurnFact turn = new TurnFact("turn-" + i, 0L, epoch, "req-" + i, CLOCK.instant(), "DONE",
                    List.of(new MessageFact("m-" + i, 1L, "assistant", "FINAL",
                            List.of(new PartFact("p-" + i, 1, "text", "reply-" + i)), Map.of())));
            this.store.append(conversationId, turn);
        }
    }

    @Test
    void loadMarksDegradedWhenIndexedTurnHashIsMissingButReturnsExistingContent() {
        createWithTurns(CID, 2);
        this.redis.hashes.remove(ConversationFactStore.turnKey(CID, "turn-0"));

        ConversationSnapshot snapshot = this.store.load(CID);

        assertThat(snapshot.exists()).isTrue();
        assertThat(snapshot.degraded()).isTrue();
        assertThat(snapshot.turns()).extracting(TurnFact::turnId).containsExactly("turn-1");
    }

    @Test
    void loadMarksDegradedWhenIndexedTurnHashLacksFactField() {
        createWithTurns(CID, 2);
        this.redis.hashes.get(ConversationFactStore.turnKey(CID, "turn-0")).remove("fact");

        ConversationSnapshot snapshot = this.store.load(CID);

        assertThat(snapshot.degraded()).isTrue();
        assertThat(snapshot.turns()).extracting(TurnFact::turnId).containsExactly("turn-1");
    }

    @Test
    void loadCompleteHistoryIsNotDegraded() {
        createWithTurns(CID, 2);

        ConversationSnapshot snapshot = this.store.load(CID);

        assertThat(snapshot.degraded()).isFalse();
        assertThat(snapshot.turns()).extracting(TurnFact::turnId)
                .containsExactly("turn-0", "turn-1");
    }

    @Test
    void loadTailMarksDegradedWhenTailTurnHashIsMissing() {
        createWithTurns(CID, 3);
        this.redis.hashes.remove(ConversationFactStore.turnKey(CID, "turn-1"));

        ConversationSnapshot snapshot = this.store.loadTail(CID, 5);

        assertThat(snapshot.degraded()).isTrue();
        assertThat(snapshot.turns()).extracting(TurnFact::turnId)
                .containsExactly("turn-0", "turn-2");
    }

    @Test
    void loadTailCompleteHistoryIsNotDegraded() {
        createWithTurns(CID, 3);

        ConversationSnapshot snapshot = this.store.loadTail(CID, 2);

        assertThat(snapshot.degraded()).isFalse();
        assertThat(snapshot.turns()).hasSize(2);
    }

    @Test
    void loadTailFailsClosedWhenRequiredTurnHashIsMissing() {
        createWithTurns(CID, 3);
        this.redis.hashes.remove(ConversationFactStore.turnKey(CID, "turn-0"));

        assertThatThrownBy(() -> this.store.loadTail(CID, 1, Set.of("turn-0")))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("required")
                .hasMessageContaining("turn-0");
    }

    @Test
    void loadTailFailsClosedWhenRequiredTurnIdIsAbsentFromStore() {
        createWithTurns(CID, 2);

        assertThatThrownBy(() -> this.store.loadTail(CID, 1, Set.of("turn-absent")))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("required")
                .hasMessageContaining("turn-absent");
    }

    @Test
    void loadTailFailsClosedWhenRequiredTurnFactFieldIsMissing() {
        createWithTurns(CID, 2);
        this.redis.hashes.get(ConversationFactStore.turnKey(CID, "turn-0")).remove("fact");

        assertThatThrownBy(() -> this.store.loadTail(CID, 1, Set.of("turn-0")))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("required")
                .hasMessageContaining("turn-0");
    }

    @Test
    void loadTailMarksDegradedWhenNonRequiredTailTurnIsMissingWhileRequiredTurnPresent() {
        createWithTurns(CID, 3);
        this.redis.hashes.remove(ConversationFactStore.turnKey(CID, "turn-1"));

        ConversationSnapshot snapshot = this.store.loadTail(CID, 3, Set.of("turn-0"));

        assertThat(snapshot.degraded()).isTrue();
        assertThat(snapshot.turns()).extracting(TurnFact::turnId)
                .containsExactly("turn-0", "turn-2");
    }

    @Test
    void versionConflictStillFailsInsteadOfReturningDegradedSnapshot() {
        createWithTurns(CID, 2);
        String meta = ConversationFactStore.metaKey(CID);
        long version = Long.parseLong(this.redis.hashes.get(meta).get("version"));
        this.redis.beforeZCard = () -> this.redis.hashes.get(meta).put("version", Long.toString(version + 1));

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.CONFLICT));
    }

    @Test
    void zeroTurnsConversationIsValidEmptyHistoryNotDegraded() {
        this.store.create(CID, CLOCK.instant());

        ConversationSnapshot snapshot = this.store.load(CID);

        assertThat(snapshot.exists()).isTrue();
        assertThat(snapshot.turns()).isEmpty();
        assertThat(snapshot.degraded()).isFalse();
    }

    @Test
    void loadFailsClosedWhenMetaEntriesReturnsNull() {
        createWithTurns(CID, 1);
        HashOperations<String, Object, Object> hashOps = this.redis.redis.opsForHash();
        doReturn(null).when(hashOps).entries(ConversationFactStore.metaKey(CID));

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("meta");
    }

    @Test
    void loadTailFailsClosedWhenMetaEntriesReturnsNull() {
        createWithTurns(CID, 1);
        HashOperations<String, Object, Object> hashOps = this.redis.redis.opsForHash();
        doReturn(null).when(hashOps).entries(ConversationFactStore.metaKey(CID));

        assertThatThrownBy(() -> this.store.loadTail(CID, 1))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("meta");
    }

    @Test
    void loadAndLoadTailKeepAbsentSemanticsWhenMetaEntriesIsEmptyMap() {
        HashOperations<String, Object, Object> hashOps = this.redis.redis.opsForHash();
        doReturn(Map.of()).when(hashOps).entries(ConversationFactStore.metaKey(CID));

        assertThat(this.store.load(CID).exists()).isFalse();
        assertThat(this.store.loadTail(CID, 1).exists()).isFalse();
    }

    @Test
    void loadFailsClosedWhenTurnCardinalityIsNull() {
        createWithTurns(CID, 1);
        when(this.redis.redis.opsForZSet().zCard(ConversationFactStore.turnsKey(CID))).thenReturn(null);

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("cardinality");
    }

    @Test
    void loadFailsClosedWhenIndexRangeReturnsNull() {
        createWithTurns(CID, 1);
        when(this.redis.redis.opsForZSet().range(ConversationFactStore.turnsKey(CID), 0L, 63L))
                .thenReturn(null);

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("range");
    }

    @Test
    void loadFailsClosedWhenExpectedNonEmptyPageIsEmpty() {
        createWithTurns(CID, 1);
        when(this.redis.redis.opsForZSet().range(ConversationFactStore.turnsKey(CID), 0L, 63L))
                .thenReturn(Set.of());

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("incomplete page");
    }

    @Test
    void loadFailsClosedWhenExpectedPageIsShort() {
        createWithTurns(CID, 2);
        when(this.redis.redis.opsForZSet().range(ConversationFactStore.turnsKey(CID), 0L, 63L))
                .thenReturn(Set.of("turn-0"));

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("incomplete page");
    }

    @Test
    void loadFailsClosedWhenPipelineReturnsNull() {
        createWithTurns(CID, 1);
        doReturn(null).when(this.redis.redis).executePipelined(any(RedisCallback.class));

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("pipeline");
    }

    @Test
    void loadFailsClosedWhenPipelineResultIsShort() {
        createWithTurns(CID, 2);
        doReturn(List.of(List.of())).when(this.redis.redis).executePipelined(any(RedisCallback.class));

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("pipeline");
    }

    @Test
    void loadFailsClosedWhenPipelineItemIsMalformed() {
        createWithTurns(CID, 1);
        doReturn(List.of("not-a-list")).when(this.redis.redis).executePipelined(any(RedisCallback.class));
        assertThatThrownBy(() -> this.store.load(CID)).isInstanceOf(AiStateUnavailableException.class);

        doReturn(List.of(List.of())).when(this.redis.redis).executePipelined(any(RedisCallback.class));
        assertThatThrownBy(() -> this.store.load(CID)).isInstanceOf(AiStateUnavailableException.class);
    }

    @Test
    void loadFailsClosedWhenTurnFactJsonIsCorrupt() {
        createWithTurns(CID, 1);
        this.redis.hashes.get(ConversationFactStore.turnKey(CID, "turn-0")).put("fact", "{corrupt");

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("unreadable");
    }

    @Test
    void loadFailsClosedWhenTurnSeqIsMalformed() {
        createWithTurns(CID, 1);
        this.redis.hashes.get(ConversationFactStore.turnKey(CID, "turn-0")).put("turnSeq", "not-a-number");

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("unreadable");
    }

    @Test
    void loadFailsClosedWhenRedisReadThrows() {
        createWithTurns(CID, 1);
        when(this.redis.redis.opsForZSet().zCard(ConversationFactStore.turnsKey(CID)))
                .thenThrow(new DataAccessResourceFailureException("redis down"));

        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void loadForeignOwnerRemainsInvisibleAndNotDegraded() {
        createWithTurns(CID, 1);
        this.redis.hashes.remove(ConversationFactStore.turnKey(CID, "turn-0"));

        try (RequestContextUtils.SafeCloseable other = RequestContextUtils.useContext(2L, 202L)) {
            ConversationSnapshot snapshot = this.store.load(CID);

            assertThat(snapshot.exists()).isFalse();
            assertThat(snapshot.turns()).isEmpty();
            assertThat(snapshot.degraded()).isFalse();
        }
    }

    @Test
    void loadFailsClosedOnPurgingAndExpiredGuards() {
        createWithTurns(CID, 1);
        this.redis.strings.put(ConversationFactStore.guardKey(CID), "PURGING:1:1");
        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.PURGING));

        this.redis.strings.put(ConversationFactStore.guardKey(CID), "PURGED:1:1");
        assertThatThrownBy(() -> this.store.load(CID))
                .isInstanceOfSatisfying(FactAccessException.class,
                        ex -> assertThat(ex.reason()).isEqualTo(FactAccessException.Reason.EXPIRED));
    }

    @Test
    void loadTailFailsClosedWhenReverseRangeReturnsNull() {
        createWithTurns(CID, 2);
        when(this.redis.redis.opsForZSet().reverseRange(ConversationFactStore.turnsKey(CID), 0L, 1L))
                .thenReturn(null);

        assertThatThrownBy(() -> this.store.loadTail(CID, 2))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("reverse range");
    }

    @Test
    void loadTailFailsClosedWhenPipelineIsShortOrCorrupt() {
        createWithTurns(CID, 2);
        doReturn(List.of(List.of())).when(this.redis.redis).executePipelined(any(RedisCallback.class));
        assertThatThrownBy(() -> this.store.loadTail(CID, 2))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("pipeline");

        this.redis.hashes.get(ConversationFactStore.turnKey(CID, "turn-0")).put("fact", "{corrupt");
        doReturn(null).when(this.redis.redis).executePipelined(any(RedisCallback.class));
        assertThatThrownBy(() -> this.store.loadTail(CID, 2))
                .isInstanceOf(AiStateUnavailableException.class);
    }
}
