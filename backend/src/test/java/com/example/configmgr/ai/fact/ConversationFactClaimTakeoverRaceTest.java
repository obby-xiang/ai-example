package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B3d 轨道 A：claim 接管发生在 <b>Java 预检之后、同槽 Lua 执行之前</b> 时，事实写口必须由 Lua 拒绝。
 *
 * <p>与 {@link ConversationFactPendingClaimGateTest} 的分工：那一个的接管发生在调用<b>之前</b>
 * （Java 预检即失败），只证明 Java 侧复核；本类用 {@link FakeFactRedis#beforeScript} 把接管精确插在
 * 两次 Redis 交互之间，证明"预检已通过、脚本里的期望值已过期"这一拍同样写不进去。
 */
class ConversationFactClaimTakeoverRaceTest {

    private static final String CONVERSATION = "conv-a-claim-race";

    private static final String RUN_ID = "conv-a-claim-race.run";

    private static final String TURN_ID = "turn-a-claim-race";

    private static final Duration CLAIM_TTL = Duration.ofMinutes(1);

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private final FakeFactRedis fake = new FakeFactRedis();

    private ConversationFactStore store;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.store = new ConversationFactStore(this.fake.redis, new AiProperties(),
                Clock.fixed(NOW, ZoneOffset.UTC));
        this.store.create(CONVERSATION, NOW);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void takeoverBetweenPrecheckAndLuaRejectsReplaceTurnWithoutRewritingFact() {
        ClaimToken token = claim("owner-turn", 5L);
        long firstEpoch = this.store.currentEpoch(CONVERSATION);

        this.store.replaceTurn(CONVERSATION, turn(firstEpoch, "DONE"), token);
        long epochAfterFirstBeat = this.store.currentEpoch(CONVERSATION);
        String factAfterFirstBeat = storedFact();

        // Java 预检读到的仍是旧 claim；脚本入口处才被接管 —— Lua 的 claim 期望值必须失配。
        this.fake.beforeScript = () -> setClaim("9|owner-turn-over");

        assertThatThrownBy(() -> this.store.replaceTurn(CONVERSATION,
                turn(epochAfterFirstBeat, "FAILED"), token))
                .as("预检通过后 claim 被接管：Lua 必须拒绝替换 turn")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("conversation claim lost");

        assertThat(storedFact()).as("拒写后 turn 事实必须逐字不变").isEqualTo(factAfterFirstBeat);
        assertThat(this.store.currentEpoch(CONVERSATION)).as("拒写不得推进 epoch")
                .isEqualTo(epochAfterFirstBeat);
    }

    @Test
    void takeoverBetweenPrecheckAndLuaRejectsPendingCardWriteWithoutTouchingHashOrTtl() {
        ClaimToken token = claim("owner-card", 5L);
        long epoch = this.store.currentEpoch(CONVERSATION);
        long afterPut = this.store.putPending(CONVERSATION, card("card-race-1", "call-race-1"), epoch, token);
        String pendingKey = ConversationFactStore.pendingKey(CONVERSATION);
        Map<String, String> storedAfterPut = new java.util.LinkedHashMap<>(this.fake.hash(pendingKey));
        Duration ttlAfterPut = this.fake.ttls.get(pendingKey);

        this.fake.beforeScript = () -> setClaim("9|owner-card-over");

        assertThatThrownBy(() -> this.store.putPending(CONVERSATION,
                card("card-race-2", "call-race-2"), afterPut, token))
                .as("预检通过后 claim 被接管：Lua 必须拒绝写卡")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("conversation claim lost");

        assertThat(this.fake.hash(pendingKey)).as("拒写不得写入新卡").doesNotContainKey("card-race-2");
        assertThat(new java.util.LinkedHashMap<>(this.fake.hash(pendingKey)))
                .as("拒写不得改动既有卡").isEqualTo(storedAfterPut);
        assertThat(this.fake.ttls.get(pendingKey)).as("拒写不得改动挂起键 TTL").isEqualTo(ttlAfterPut);
        assertThat(this.store.currentEpoch(CONVERSATION)).as("拒写不得推进 epoch").isEqualTo(afterPut);
    }

    @Test
    void takeoverBetweenPrecheckAndLuaRejectsCardCloseWithoutClosingCard() {
        ClaimToken token = claim("owner-close", 5L);
        long epoch = this.store.currentEpoch(CONVERSATION);
        long afterPut = this.store.putPending(CONVERSATION, card("card-close-1", "call-close-1"), epoch, token);
        String pendingKey = ConversationFactStore.pendingKey(CONVERSATION);
        String cardAfterPut = this.fake.hash(pendingKey).get("card-close-1");

        this.fake.beforeScript = () -> setClaim("9|owner-close-over");

        assertThatThrownBy(() -> this.store.closeCard(CONVERSATION, "card-close-1",
                PendingStatus.APPROVED, afterPut, token))
                .as("预检通过后 claim 被接管：Lua 必须拒绝关闭卡")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("conversation claim lost");

        assertThat(this.fake.hash(pendingKey).get("card-close-1"))
                .as("拒写后卡原文必须逐字不变").isEqualTo(cardAfterPut);
        assertThat(this.store.currentEpoch(CONVERSATION)).as("拒写不得推进 epoch").isEqualTo(afterPut);
        assertThat(this.store.listPendingFacts(CONVERSATION).getFirst().status())
                .as("卡必须仍是 PENDING").isEqualTo(PendingStatus.PENDING);
    }

    @Test
    void takeoverBetweenPrecheckAndLuaRejectsVersionedCardCloseWithoutClosingCard() {
        ClaimToken token = claim("owner-close-versioned", 5L);
        long epoch = this.store.currentEpoch(CONVERSATION);
        PendingCardFact stored = card("card-close-v1", "call-close-v1");
        long afterPut = this.store.putPending(CONVERSATION, stored, epoch, token);
        String pendingKey = ConversationFactStore.pendingKey(CONVERSATION);
        String cardAfterPut = this.fake.hash(pendingKey).get("card-close-v1");

        this.fake.beforeScript = () -> setClaim("9|owner-versioned-over");

        assertThatThrownBy(() -> this.store.closeCard(CONVERSATION, "card-close-v1",
                PendingStatus.REJECTED, afterPut, stored.version(), token))
                .as("预检通过后 claim 被接管：版本化关闭同样必须被 Lua 拒绝")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("conversation claim lost");

        assertThat(this.fake.hash(pendingKey).get("card-close-v1"))
                .as("拒写后卡原文必须逐字不变").isEqualTo(cardAfterPut);
        assertThat(this.store.currentEpoch(CONVERSATION)).as("拒写不得推进 epoch").isEqualTo(afterPut);
    }

    private String storedFact() {
        return this.fake.hash(ConversationFactStore.turnKey(CONVERSATION, TURN_ID)).get("fact");
    }

    private ClaimToken claim(String owner, long fence) {
        setClaim(fence + "|" + owner);
        return new ClaimToken(owner, fence, NOW.plus(CLAIM_TTL));
    }

    private void setClaim(String value) {
        this.fake.redis.opsForValue().set(ClaimCoordinator.claimKey(CONVERSATION), value);
    }

    private static TurnFact turn(long epoch, String status) {
        return new TurnFact(TURN_ID, 0L, epoch, "req-a-claim-race", NOW, status, List.of());
    }

    private static PendingCardFact card(String cardId, String toolCallId) {
        return new PendingCardFact(cardId, "TOOL", RUN_ID, TURN_ID, 1, 1, PendingStatus.PENDING,
                null, toolCallId, NOW.toEpochMilli());
    }
}
