package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
}
