package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Redis 上的 B1 摘要发布/精确重放契约；仅允许连接一次性隔离实例（禁 6379），
 * 未提供 {@code -Dai.test.redis.port} 时明确 NOT_RUN（跳过，不伪造 PASS）。
 */
class ConversationFactStoreSummaryRealRedisTest {

    private static final String PORT_PROPERTY = "ai.test.redis.port";

    private static final String FORBIDDEN_PORT = "6379";

    private static final long TENANT = 1L;

    private static final long USER = 101L;

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RequestContextUtils.SafeCloseable identity;

    private ConversationFactStore facts;

    private String cid;

    private final List<String> cleanupKeys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        String port = System.getProperty(PORT_PROPERTY);
        Assumptions.assumeTrue(port != null && !port.isBlank(),
                "NOT_RUN: 未提供 -D" + PORT_PROPERTY + "（隔离 Redis 端口）");
        assertThat(port.trim()).as("禁止连接共享 6379").isNotEqualTo(FORBIDDEN_PORT);
        RedisStandaloneConfiguration configuration = new RedisStandaloneConfiguration("127.0.0.1",
                Integer.parseInt(port.trim()));
        this.factory = new LettuceConnectionFactory(configuration);
        this.factory.afterPropertiesSet();
        this.factory.start();
        this.redis = new StringRedisTemplate(this.factory);
        this.redis.afterPropertiesSet();
        this.identity = RequestContextUtils.useContext(TENANT, USER);
        this.facts = new ConversationFactStore(this.redis, new AiProperties(), this.clock);
        this.cid = "summary-real-" + UUID.randomUUID();
        this.facts.create(this.cid, NOW);
        this.cleanupKeys.addAll(List.of(
                ConversationFactStore.metaKey(this.cid),
                ConversationFactStore.turnsKey(this.cid),
                ConversationFactStore.summaryKey(this.cid),
                ConversationFactStore.feedbackKey(this.cid),
                ConversationFactStore.pendingKey(this.cid),
                ConversationFactStore.artifactRefsKey(this.cid),
                ConversationFactStore.guardKey(this.cid),
                ConversationFactStore.throttleKey(this.cid),
                ConversationFactStore.compactionLeaseKey(this.cid),
                ConversationFactStore.compactionLeaseFenceKey(this.cid)));
    }

    @AfterEach
    void tearDown() {
        if (this.redis != null) {
            this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, this.cid);
            Long remaining = this.redis.opsForZSet().zCard(SessionDueIndex.DUE_KEY);
            if (remaining != null && remaining == 0L) {
                this.redis.delete(SessionDueIndex.DUE_KEY);
            }
            if (!this.cleanupKeys.isEmpty()) {
                this.redis.delete(this.cleanupKeys);
            }
        }
        if (this.factory != null) {
            this.factory.destroy();
            this.factory = null;
        }
        if (this.identity != null) {
            this.identity.close();
            this.identity = null;
        }
    }

    @Test
    void nanosecondCreatedAtReplayIsIdempotentAndDoesNotAdvanceVersionOrEpoch() {
        Instant createdAt = Instant.parse("2026-12-14T10:00:00.123456789Z");
        this.redis.opsForValue().set(ConversationFactStore.compactionLeaseKey(this.cid), "1|summary-owner",
                Duration.ofMinutes(1));
        this.redis.opsForValue().set(ConversationFactStore.compactionLeaseFenceKey(this.cid), "1",
                Duration.ofMinutes(1));
        ClaimToken token = new ClaimToken("summary-owner", 1L, NOW.plusSeconds(60));
        long epochBefore = this.facts.currentEpoch(this.cid);
        SummaryView view = new SummaryView("s-nano", 1L, 1L, "hash-s-nano", "deepseek", "v1",
                SummaryView.ACTIVE, 10L, 20L, createdAt, "AUTO", "nano-summary");
        ConversationFactStore.SummaryPublishResult first = this.facts.publishSummary(this.cid, view, 0L,
                epochBefore, token);
        assertThat(first.replayed()).isFalse();
        assertThat(first.nextVersion()).isEqualTo(1L);
        assertThat(first.nextEpoch()).isEqualTo(epochBefore + 1L);

        String activeBefore = String.valueOf(this.redis.opsForHash().get(
                ConversationFactStore.summaryKey(this.cid), "activeId"));
        Object storedBefore = this.redis.opsForHash().get(ConversationFactStore.summaryKey(this.cid), "v:s-nano");
        long epochAfterFirst = this.facts.currentEpoch(this.cid);
        long versionAfterFirst = this.facts.currentFactVersion(this.cid);

        ConversationFactStore.SummaryPublishResult replay = this.facts.publishSummary(this.cid, view, 0L,
                epochBefore, token);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.nextVersion()).isEqualTo(1L);
        assertThat(replay.nextEpoch()).isEqualTo(epochAfterFirst);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.summaryKey(this.cid), "activeId"))
                .isEqualTo(activeBefore);
        assertThat(this.redis.opsForHash().get(ConversationFactStore.summaryKey(this.cid), "v:s-nano"))
                .isEqualTo(storedBefore);
        assertThat(this.facts.currentEpoch(this.cid)).isEqualTo(epochAfterFirst);
        assertThat(this.facts.currentFactVersion(this.cid)).isEqualTo(versionAfterFirst);
        ConversationSnapshot loaded = this.facts.load(this.cid);
        assertThat(loaded.summaryView().summaryId()).isEqualTo("s-nano");
        assertThat(loaded.summaryView().version()).isEqualTo(1L);
        assertThat(loaded.summaryView().createdAt()).isEqualTo(createdAt.truncatedTo(ChronoUnit.MILLIS));
    }
}
