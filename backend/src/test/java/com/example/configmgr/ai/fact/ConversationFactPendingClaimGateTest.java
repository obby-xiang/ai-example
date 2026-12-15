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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B3d 轨道 D 修复：挂起卡事实写口必须与执行链共用同一张会话 claim。
 *
 * <p>{@code putPending} 的 claim 重载
 * （{@code (conversationId, card, expectedEpoch, ClaimToken)}）与 {@code append}/{@code replaceTurn}
 * 同口径：Java 侧期望值比对 + Lua 同槽校验；claim 丢失/被接管时不得写卡、不得推进 epoch、
 * 不得改动既有卡与其 TTL。
 */
class ConversationFactPendingClaimGateTest {

    private static final String CONVERSATION = "conv-d-pending-claim";

    private static final String RUN_ID = "conv-d-pending-claim.run";

    private static final String TURN_ID = "turn-d-pending";

    private static final Duration CLAIM_TTL = Duration.ofSeconds(60);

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
    void claimOverloadRejectsSecondBeatAfterTakeoverWithoutWritingCardOrAdvancingEpoch() {
        ClaimToken token = claim("owner-card", 5L);
        long epoch = this.store.currentEpoch(CONVERSATION);

        long afterPut = this.store.putPending(CONVERSATION, card("card-1", "call-1"), epoch, token);
        assertThat(afterPut).as("有效 claim 下挂起卡可写并推进 epoch").isEqualTo(epoch + 1L);

        List<PendingCardFact> written = this.store.listPendingFacts(CONVERSATION);
        assertThat(written).extracting(PendingCardFact::cardId).containsExactly("card-1");
        assertThat(written.getFirst().version()).as("正常路径保持卡版本").isEqualTo(1);
        String pendingKey = ConversationFactStore.pendingKey(CONVERSATION);
        Duration ttlAfterPut = this.fake.ttls.get(pendingKey);
        assertThat(ttlAfterPut).as("正常路径必须给挂起键设置 TTL").isNotNull();
        Map<String, String> storedAfterPut = new LinkedHashMap<>(this.fake.hash(pendingKey));

        claim("owner-other", 7L);
        long epochBeforeSecondBeat = this.store.currentEpoch(CONVERSATION);

        assertThatThrownBy(() -> this.store.putPending(CONVERSATION, card("card-2", "call-2"),
                epochBeforeSecondBeat, token))
                .as("claim 被接管后旧 token 的第二拍写卡必须拒绝")
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("conversation claim lost");

        assertThat(this.store.currentEpoch(CONVERSATION))
                .as("拒写不得推进 epoch").isEqualTo(epochBeforeSecondBeat);
        assertThat(this.fake.hash(pendingKey)).as("拒写不得写入新卡").doesNotContainKey("card-2");
        assertThat(new LinkedHashMap<>(this.fake.hash(pendingKey)))
                .as("拒写不得改动既有卡原文").isEqualTo(storedAfterPut);
        assertThat(this.fake.ttls.get(pendingKey)).as("拒写不得改动挂起键 TTL").isEqualTo(ttlAfterPut);
        assertThat(this.store.listPendingFacts(CONVERSATION).getFirst().version())
                .as("拒写不改变既有卡版本").isEqualTo(1);
    }

    private ClaimToken claim(String owner, long fence) {
        this.fake.redis.opsForValue().set(ClaimCoordinator.claimKey(CONVERSATION), fence + "|" + owner);
        return new ClaimToken(owner, fence, NOW.plus(CLAIM_TTL));
    }

    private static PendingCardFact card(String cardId, String toolCallId) {
        return new PendingCardFact(cardId, "TOOL", RUN_ID, TURN_ID, 1, 1, PendingStatus.PENDING,
                null, toolCallId, NOW.toEpochMilli());
    }
}
