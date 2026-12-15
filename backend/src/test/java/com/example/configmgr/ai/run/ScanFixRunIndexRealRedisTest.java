package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.PurgeResult;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SCAN 根治方案第 2 次修订：会话槽 runs ZSET / run-count 原子簿记、TTL 支配、
 * previousTerminalRun 跨调用游标与 purge 判定表在隔离真实 Redis（禁 6379）上的直接证据。
 */
class ScanFixRunIndexRealRedisTest {

    private static final String PORT_PROPERTY = "ai.test.redis.port";

    private static final String FORBIDDEN_PORT = "6379";

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final AiProperties properties = new AiProperties();

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private RequestContextUtils.SafeCloseable identity;

    private ConversationFactStore facts;

    private RunStore store;

    private RedisConversationEventStore events;

    private String cid;

    private final List<String> cleanupKeys = new ArrayList<>();

    private final List<String> cleanupRuns = new ArrayList<>();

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
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.facts = new ConversationFactStore(this.redis, this.properties, this.clock);
        this.store = new RunStore(this.redis, this.properties);
        this.events = new RedisConversationEventStore(this.redis, this.clock);
        this.cid = "scan-fix-" + UUID.randomUUID();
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
                ConversationFactStore.compactionLeaseFenceKey(this.cid),
                LeaseService.epochKeyFor(ConversationFactStore.compactionLeaseKey(this.cid)),
                RedisConversationEventStore.eventsKey(this.cid),
                RedisConversationEventStore.snapshotKey(this.cid),
                RedisConversationEventStore.eventTrimKey(this.cid),
                runsKey(), runCountKey(), cursorKey(),
                ClaimCoordinator.claimKey(this.cid),
                ClaimCoordinator.claimFenceKey(this.cid),
                ClaimCoordinator.claimEpochKey(this.cid)));
    }

    @AfterEach
    void tearDown() {
        for (String runId : this.cleanupRuns) {
            this.cleanupKeys.addAll(runKeys(runId));
        }
        if (this.redis != null && !this.cleanupKeys.isEmpty()) {
            this.redis.delete(this.cleanupKeys);
        }
        if (this.redis != null) {
            this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, this.cid);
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
    void sessionCreateMaterializesZeroRunCountWithoutEmptyZsetAndZeroRunActivityUsesB0Ttl() {
        this.facts.create(this.cid, NOW);

        assertThat(this.redis.opsForValue().get(runCountKey()))
                .as("会话创建与 meta 同一原子边界物化 run-count=0").isEqualTo("0");
        assertThat(this.redis.hasKey(runsKey())).as("零 run 只允许 count 键存在，不建空 ZSET").isFalse();
        long metaTtl = ttlMillis(ConversationFactStore.metaKey(this.cid));
        long countTtl = ttlMillis(runCountKey());
        assertThat(countTtl).isPositive().isBetween(metaTtl - 2_000L, metaTtl + 2_000L);

        Instant later = NOW.plusSeconds(10);
        this.facts.touchActivity(this.cid, later, later);

        assertThat(this.redis.opsForValue().get(runCountKey())).isEqualTo("0");
        assertThat(this.redis.hasKey(runsKey())).as("活动续期不得重建空 runs ZSET").isFalse();
        long b0 = this.properties.getEffectiveSessionTtl().plusMillis(5L * 60L * 1000L).toMillis();
        long renewed = ttlMillis(runCountKey());
        assertThat(renewed).as("无 guard 零 run 会话按 meta B0 expiresAt+5min 档续期")
                .isBetween(b0 - 5_000L, b0 + 5_000L);
    }

    @Test
    void runCreateAddsMemberAndCountAndDeleteRejectsInvalidCountThenDecrementsOnce() {
        this.facts.create(this.cid, NOW);
        String runId = RunIds.newRunId(this.cid);
        trackRun(runId);
        RunSnapshot snapshot = createRun(runId);

        assertThat(this.redis.opsForValue().get(runCountKey())).isEqualTo("1");
        assertThat(this.redis.opsForZSet().zCard(runsKey())).isEqualTo(1L);
        assertThat(this.redis.opsForZSet().score(runsKey(), runId)).isNotNull();
        long countTtl = ttlMillis(runCountKey());
        long runsTtl = ttlMillis(runsKey());
        assertThat(countTtl).isPositive().isGreaterThanOrEqualTo(ttlMillis(this.store.runKey(runId)));
        assertThat(runsTtl).isPositive().isGreaterThanOrEqualTo(ttlMillis(this.store.runStateKey(runId)));

        this.store.save(snapshot);
        assertThat(this.redis.opsForValue().get(runCountKey()))
                .as("普通保存只更新既有 member/score/TTL，不改变 count").isEqualTo("1");
        assertThat(this.redis.opsForZSet().zCard(runsKey())).isEqualTo(1L);

        this.redis.opsForValue().set(runCountKey(), "0");
        assertThatThrownBy(() -> this.store.deleteRun(runId))
                .as("count=0 且 member 存在时禁止先产生负 count 再报错")
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForValue().get(runCountKey())).isEqualTo("0");
        assertThat(this.redis.hasKey(this.store.runKey(runId))).isTrue();
        assertThat(this.redis.opsForZSet().score(runsKey(), runId)).isNotNull();

        this.redis.opsForValue().set(runCountKey(), "1");
        this.store.deleteRun(runId);
        assertThat(this.redis.opsForValue().get(runCountKey())).isEqualTo("0");
        assertThat(this.redis.opsForZSet().zCard(runsKey())).isZero();
        assertThat(this.redis.hasKey(this.store.runKey(runId))).isFalse();

        this.store.deleteRun(runId);
        assertThat(this.redis.opsForValue().get(runCountKey()))
                .as("重复删除不得再次 DECR").isEqualTo("0");

        String missingCountRun = RunIds.newRunId(this.cid);
        trackRun(missingCountRun);
        createRun(missingCountRun);
        this.redis.delete(runCountKey());
        assertThatThrownBy(() -> this.store.deleteRun(missingCountRun))
                .as("count 缺失必须 fail-closed").isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.hasKey(this.store.runKey(missingCountRun))).isTrue();
        assertThat(this.redis.opsForZSet().score(runsKey(), missingCountRun)).isNotNull();
    }

    @Test
    void deleteRejectsNegativeNonNumericAndCountZcardMismatch() {
        this.facts.create(this.cid, NOW);
        String runId = RunIds.newRunId(this.cid);
        trackRun(runId);
        createRun(runId);

        for (String invalid : List.of("-1", "abc", "2")) {
            this.redis.opsForValue().set(runCountKey(), invalid);
            assertThatThrownBy(() -> this.store.deleteRun(runId))
                    .as("count=%s 必须 fail-closed", invalid)
                    .isInstanceOf(AiStateUnavailableException.class);
            assertThat(this.redis.opsForValue().get(runCountKey())).isEqualTo(invalid);
            assertThat(this.redis.hasKey(this.store.runKey(runId))).isTrue();
        }
    }

    @Test
    void activityWithRunsExtendsDiscoveryToCoverTerminalKeysWithoutExtendingTerminalRun() {
        this.facts.create(this.cid, NOW);
        String runId = RunIds.newRunId(this.cid);
        trackRun(runId);
        RunSnapshot snapshot = createRun(runId);
        snapshot.setStatus(RunSnapshot.DONE);
        this.store.save(snapshot);
        long terminalRunBefore = ttlMillis(this.store.runKey(runId));

        Instant later = NOW.plusSeconds(60);
        this.facts.touchActivity(this.cid, later, later);

        long countTtl = ttlMillis(runCountKey());
        long runsTtl = ttlMillis(runsKey());
        assertThat(countTtl).isPositive().isGreaterThanOrEqualTo(ttlMillis(this.store.runKey(runId)));
        assertThat(runsTtl).isPositive().isGreaterThanOrEqualTo(ttlMillis(this.store.runKey(runId)));
        assertThat(ttlMillis(this.store.runKey(runId)))
                .as("真实活动不得延长终态 run 记录").isLessThanOrEqualTo(terminalRunBefore);
        assertThat(ttlMillis(this.store.runStateKey(runId)))
                .as("真实活动不得延长终态 runState").isLessThanOrEqualTo(terminalRunBefore);
    }

    @Test
    void previousTerminalRunUsesCrossCallCursorFor101stCandidateAndInvalidatesOnHeadChange() {
        this.facts.create(this.cid, NOW);
        this.redis.opsForHash().put(ConversationFactStore.metaKey(this.cid), "version", "5");
        List<String> runs = new ArrayList<>();
        for (int index = 0; index < 101; index++) {
            String runId = RunIds.newRunId(this.cid);
            runs.add(runId);
            trackRun(runId);
        }
        // 倒序列表中目标在最后（第 101 个）：score 从 101 递减到 1。
        for (int index = 0; index < runs.size(); index++) {
            this.redis.opsForZSet().add(runsKey(), runs.get(index), 101.0 - index);
        }
        this.redis.opsForValue().set(runCountKey(), "101");
        String target = runs.getLast();
        Map<String, String> receipt = new LinkedHashMap<>();
        receipt.put("terminalOutcome", "DONE");
        receipt.put("eventSeq", "7");
        receipt.put("coveredSeq", "7");
        receipt.put("version", "1");
        receipt.put("factEpoch", "5");
        receipt.put("factVersion", "5");
        this.redis.opsForHash().putAll(
                RedisConversationEventStore.terminalReceiptKey(this.cid, target), receipt);
        ConversationEventStore.ConversationHead head = new ConversationEventStore.ConversationHead(
                1L, 7L, "", "IDLE", 5L, 5L);

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                this.events, "previousTerminalRun", this.cid, head))
                .as("第 101 个候选不得被固定首页永久遮蔽；首调用预算耗尽须失败关闭")
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.hasKey(cursorKey())).isTrue();

        Object found = ReflectionTestUtils.invokeMethod(this.events, "previousTerminalRun", this.cid, head);
        assertThat(found).isEqualTo(target);
        assertThat(this.redis.hasKey(cursorKey())).as("完整遍历命中后清理游标").isFalse();

        // 游标失效：再次制造跨调用游标后改变 headVersion，本次失败关闭并删除游标；
        // 下一次带新 head 的调用从最新端显式重扫直至命中。
        this.redis.opsForHash().put(ConversationFactStore.metaKey(this.cid), "version", "6");
        this.redis.opsForZSet().add(runsKey(), target, 0.5);
        this.redis.opsForValue().set(runCountKey(), "101");
        ConversationEventStore.ConversationHead newHead = new ConversationEventStore.ConversationHead(
                1L, 7L, "", "IDLE", 5L, 6L);
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                this.events, "previousTerminalRun", this.cid, head))
                .as("headVersion 变化令游标/期望代次失效且本次失败关闭")
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.hasKey(cursorKey())).as("失效游标必须删除").isFalse();

        // 新 head 首调用重新从最新端扫一页（目标仍在第 101+ 位），第二次命中。
        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(
                this.events, "previousTerminalRun", this.cid, newHead))
                .isInstanceOf(AiStateUnavailableException.class);
        Object restartFound = ReflectionTestUtils.invokeMethod(
                this.events, "previousTerminalRun", this.cid, newHead);
        assertThat(restartFound).isEqualTo(target);
    }

    @Test
    void metaGoneWithResidualAckAndRunIndexDoesNotCompleteAndPreservesIndex() {
        this.facts.create(this.cid, NOW);
        String runId = RunIds.newRunId(this.cid);
        trackRun(runId);
        this.redis.delete(ConversationFactStore.metaKey(this.cid));
        this.redis.opsForValue().set(ConversationFactStore.guardKey(this.cid), "PURGING:7:1");
        this.redis.opsForZSet().add(runsKey(), runId, 1.0);
        this.redis.opsForValue().set(runCountKey(), "1");
        this.redis.opsForHash().put(RedisConversationEventStore.ackKey(this.cid, runId), "evt-1", "1|fp|1|1");

        try (RequestContextUtils.SafeCloseable system =
                     RequestContextUtils.useContext(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.facts.delete(this.cid, 7L);

            assertThat(result.completed()).isFalse();
            assertThat(result.phase()).isNotEqualTo("DONE");
            assertThat(this.redis.opsForValue().get(runCountKey())).isEqualTo("1");
            assertThat(this.redis.opsForZSet().score(runsKey(), runId)).isNotNull();
            assertThat(this.redis.hasKey(RedisConversationEventStore.ackKey(this.cid, runId))).isTrue();
        }
    }

    @Test
    void metaGoneWithMissingCountFailsClosedInsteadOfCompleted() {
        this.facts.create(this.cid, NOW);
        this.redis.delete(ConversationFactStore.metaKey(this.cid));
        this.redis.delete(runCountKey());
        this.redis.opsForValue().set(ConversationFactStore.guardKey(this.cid), "PURGING:7:1");

        try (RequestContextUtils.SafeCloseable system =
                     RequestContextUtils.useContext(1L, TenantUser.SYSTEM_USER_ID)) {
            PurgeResult result = this.facts.delete(this.cid, 7L);

            assertThat(result.completed()).isFalse();
            assertThat(result.phase()).isNotEqualTo("DONE");
            assertThat(this.redis.hasKey(ConversationFactStore.guardKey(this.cid))).isTrue();
        }
    }

    @Test
    void concurrentCreateAndDeleteKeepRunCountAndZsetConsistent() throws Exception {
        this.facts.create(this.cid, NOW);
        String runId = RunIds.newRunId(this.cid);
        trackRun(runId);
        ExecutorService creators = Executors.newFixedThreadPool(2);
        CountDownLatch createReady = new CountDownLatch(2);
        CountDownLatch createGo = new CountDownLatch(1);
        Callable<Boolean> createTask = () -> {
            try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(1L, 101L)) {
                RunStore workerStore = new RunStore(this.redis, this.properties);
                createReady.countDown();
                createGo.await(5, TimeUnit.SECONDS);
                try {
                    workerStore.create(runId, this.cid, AiContext.empty(), List.of(), new MessageJsonCodec(), 1L,
                            "model", new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId,
                            "请求文本", 1_000L);
                    return true;
                } catch (IllegalStateException alreadyExists) {
                    return false;
                }
            }
        };
        try {
            Future<Boolean> first = creators.submit(createTask);
            Future<Boolean> second = creators.submit(createTask);
            assertThat(createReady.await(5, TimeUnit.SECONDS)).isTrue();
            createGo.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        } finally {
            creators.shutdownNow();
        }
        assertThat(this.redis.opsForValue().get(runCountKey())).isEqualTo("1");
        assertThat(this.redis.opsForZSet().zCard(runsKey())).isEqualTo(1L);
        assertThat(this.redis.opsForZSet().score(runsKey(), runId)).isNotNull();

        assertThatThrownBy(() -> createRun(runId)).isInstanceOf(IllegalStateException.class);
        assertThat(this.redis.opsForValue().get(runCountKey()))
                .as("创建重放/未知回包重试不得再次 INCR").isEqualTo("1");
        assertThat(this.redis.opsForZSet().zCard(runsKey())).isEqualTo(1L);

        ExecutorService deleters = Executors.newFixedThreadPool(2);
        CountDownLatch deleteReady = new CountDownLatch(2);
        CountDownLatch deleteGo = new CountDownLatch(1);
        Callable<Boolean> deleteTask = () -> {
            try (RequestContextUtils.SafeCloseable scope = RequestContextUtils.useContext(1L, 101L)) {
                RunStore workerStore = new RunStore(this.redis, this.properties);
                deleteReady.countDown();
                deleteGo.await(5, TimeUnit.SECONDS);
                workerStore.deleteRun(runId, 1L, 101L);
                return true;
            }
        };
        try {
            Future<Boolean> first = deleters.submit(deleteTask);
            Future<Boolean> second = deleters.submit(deleteTask);
            assertThat(deleteReady.await(5, TimeUnit.SECONDS)).isTrue();
            deleteGo.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactly(true, true);
        } finally {
            deleters.shutdownNow();
        }
        assertThat(this.redis.opsForValue().get(runCountKey())).as("并发删除不得产生负 count").isEqualTo("0");
        assertThat(this.redis.opsForZSet().zCard(runsKey())).isZero();
        assertThat(this.redis.hasKey(this.store.runKey(runId))).isFalse();
    }

    @Test
    void guardAlignmentCoversDiscoveryTtlForRunsAndCountWithoutRebuildingEmptyZset() {
        this.facts.create(this.cid, NOW);
        String runId = RunIds.newRunId(this.cid);
        trackRun(runId);
        createRun(runId);
        String guardKey = ConversationFactStore.guardKey(this.cid);
        this.redis.opsForValue().set(guardKey, "PURGING:1:1", Duration.ofHours(2));
        this.redis.expire(runCountKey(), Duration.ofSeconds(30));
        this.redis.expire(runsKey(), Duration.ofSeconds(30));

        this.store.alignRunDiscoveryTtlToGuard(this.cid);

        long guardTtl = ttlMillis(guardKey);
        assertThat(ttlMillis(runCountKey())).isGreaterThanOrEqualTo(guardTtl - 2_000L);
        assertThat(ttlMillis(runsKey())).isGreaterThanOrEqualTo(guardTtl - 2_000L);

        this.store.deleteRun(runId);
        assertThat(this.redis.hasKey(runsKey())).isFalse();
        this.redis.expire(runCountKey(), Duration.ofSeconds(30));

        this.store.alignRunDiscoveryTtlToGuard(this.cid);

        assertThat(ttlMillis(runCountKey())).isGreaterThanOrEqualTo(ttlMillis(guardKey) - 2_000L);
        assertThat(this.redis.hasKey(runsKey())).as("count=0 对齐不得重建空 runs ZSET").isFalse();
    }

    private RunSnapshot createRun(String runId) {
        RunSnapshot snapshot = this.store.create(runId, this.cid, AiContext.empty(), List.of(),
                new MessageJsonCodec(), 1L, "model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId,
                "请求文本", 1_000L);
        trackRun(runId);
        return snapshot;
    }

    private void trackRun(String runId) {
        this.cleanupRuns.add(runId);
    }

    private String runsKey() {
        return ConversationFactStore.baseKey(this.cid) + ":runs";
    }

    private String runCountKey() {
        return ConversationFactStore.baseKey(this.cid) + ":run-count";
    }

    private String cursorKey() {
        return ConversationFactStore.baseKey(this.cid) + ":purge-scan-cursor";
    }

    private List<String> runKeys(String runId) {
        String conversationId = RunIds.conversationIdOf(runId);
        ReturnKeys keys = new ReturnKeys();
        keys.add(this.store.runKey(runId));
        keys.add(this.store.runStateKey(runId));
        keys.add(this.store.pendingKey(runId));
        keys.add(this.store.claimKey(runId));
        keys.add(this.store.ledgerKey(runId));
        keys.add(this.store.idemKey(runId));
        keys.add(this.store.runLeaseKey(runId));
        keys.add(this.store.fenceKey(runId));
        keys.add(this.store.reqKey(runId));
        keys.add(this.store.decidedKey(runId));
        keys.add(this.store.runLeaseEpochKey(runId));
        keys.add(RedisConversationEventStore.ackKey(conversationId, runId));
        keys.add(RedisConversationEventStore.terminalAttemptKey(conversationId, runId));
        keys.add(RedisConversationEventStore.terminalReceiptKey(conversationId, runId));
        return keys.values;
    }

    private long ttlMillis(String key) {
        Long ttl = this.redis.getExpire(key, TimeUnit.MILLISECONDS);
        return ttl == null ? -2L : ttl;
    }

    private static final class ReturnKeys {
        private final List<String> values = new ArrayList<>();

        private void add(String key) {
            if (key != null) {
                this.values.add(key);
            }
        }
    }
}
