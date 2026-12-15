package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RedisConversationEventStore;
import com.example.configmgr.ai.run.RunIds;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SCAN 根治方案第 2 次修订：ConversationPurgeService 的 count 判定表、guard TTL 支配、
 * 跨调用游标（前 100 均终态、第 101 个活动 run）与删除预算/最终完成真实 Redis 证据。
 */
class ScanFixPurgeServiceRealRedisTest {

    private static final String PORT_PROPERTY = "ai.test.redis.port";

    private static final String FORBIDDEN_PORT = "6379";

    private static final Instant NOW = Instant.parse("2026-12-14T10:00:00Z");

    private final Clock factClock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final AiProperties properties = new AiProperties();

    private LettuceConnectionFactory factory;

    private StringRedisTemplate redis;

    private ConversationFactStore facts;

    private RunStore runs;

    private ConversationPurgeGuard guard;

    private RecoveryCoordinator recovery;

    private SessionDueIndex due;

    private RedisSessionClock clock;

    private ConversationPurgeService service;

    private String cid;

    private RequestContextUtils.SafeCloseable identity;

    private final List<String> cleanupKeys = new ArrayList<>();

    private final List<String> runIds = new ArrayList<>();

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
        this.facts = new ConversationFactStore(this.redis, this.properties, this.factClock);
        this.runs = new RunStore(this.redis, this.properties);
        this.guard = new ConversationPurgeGuard(this.redis);
        this.recovery = mock(RecoveryCoordinator.class);
        this.due = mock(SessionDueIndex.class);
        this.clock = mock(RedisSessionClock.class);
        when(this.clock.now()).thenReturn(NOW);
        when(this.clock.nowMillis()).thenReturn(NOW.toEpochMilli());
        when(this.due.remove(anyString())).thenReturn(true);
        this.service = new ConversationPurgeService(this.redis, this.facts, this.guard, this.runs,
                this.recovery, this.due, this.clock);
        this.cid = "scan-purge-" + UUID.randomUUID();
        this.cleanupKeys.addAll(List.of(
                ConversationFactStore.metaKey(this.cid),
                ConversationFactStore.turnsKey(this.cid),
                ConversationFactStore.summaryKey(this.cid),
                ConversationFactStore.feedbackKey(this.cid),
                ConversationFactStore.pendingKey(this.cid),
                ConversationFactStore.artifactRefsKey(this.cid),
                ConversationFactStore.guardKey(this.cid),
                ConversationFactStore.throttleKey(this.cid),
                ConversationFactStore.runsKey(this.cid),
                ConversationFactStore.runCountKey(this.cid),
                ConversationFactStore.purgeScanCursorKey(this.cid),
                ConversationFactStore.compactionLeaseKey(this.cid),
                ConversationFactStore.compactionLeaseFenceKey(this.cid),
                LeaseService.epochKeyFor(ConversationFactStore.compactionLeaseKey(this.cid)),
                RedisConversationEventStore.eventsKey(this.cid),
                RedisConversationEventStore.snapshotKey(this.cid),
                RedisConversationEventStore.eventTrimKey(this.cid),
                ClaimCoordinator.claimKey(this.cid),
                ClaimCoordinator.claimFenceKey(this.cid),
                ClaimCoordinator.claimEpochKey(this.cid)));
    }

    @AfterEach
    void tearDown() {
        for (String runId : this.runIds) {
            this.cleanupKeys.addAll(List.of(
                    this.runs.runKey(runId), this.runs.runStateKey(runId),
                    this.runs.pendingKey(runId), this.runs.claimKey(runId),
                    this.runs.ledgerKey(runId), this.runs.idemKey(runId),
                    this.runs.runLeaseKey(runId), this.runs.fenceKey(runId),
                    this.runs.reqKey(runId), this.runs.decidedKey(runId),
                    this.runs.runLeaseEpochKey(runId),
                    RedisConversationEventStore.ackKey(this.cid, runId),
                    RedisConversationEventStore.terminalAttemptKey(this.cid, runId),
                    RedisConversationEventStore.terminalReceiptKey(this.cid, runId)));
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
    void missingInvalidNegativeAndZeroPlusNonemptyCountFailClosedPreservingState() {
        this.facts.create(this.cid, NOW);
        this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, this.cid);
        TenantUser owner = new TenantUser(1L, 101L);
        Instant expiresAt = NOW.plus(Duration.ofHours(1));

        this.redis.delete(ConversationFactStore.runCountKey(this.cid));
        ConversationPurgeService.PurgeOutcome missing =
                this.service.purge(this.cid, owner, 1L, expiresAt, true);
        assertThat(missing.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isTrue();
        assertThat(this.redis.hasKey(ConversationFactStore.guardKey(this.cid))).isFalse();
        assertThat(this.redis.hasKey(ConversationFactStore.runCountKey(this.cid))).isFalse();

        for (String invalid : List.of("-1", "abc")) {
            this.redis.opsForValue().set(ConversationFactStore.runCountKey(this.cid), invalid);
            ConversationPurgeService.PurgeOutcome outcome =
                    this.service.purge(this.cid, owner, 1L, expiresAt, true);
            assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
            assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isTrue();
            assertThat(this.redis.opsForValue().get(ConversationFactStore.runCountKey(this.cid)))
                    .isEqualTo(invalid);
            assertThat(this.redis.hasKey(ConversationFactStore.guardKey(this.cid))).isFalse();
        }

        this.redis.opsForValue().set(ConversationFactStore.runCountKey(this.cid), "0");
        String runId = RunIds.newRunId(this.cid);
        this.runIds.add(runId);
        this.redis.opsForZSet().add(ConversationFactStore.runsKey(this.cid), runId, 1.0);
        ConversationPurgeService.PurgeOutcome zeroNonEmpty =
                this.service.purge(this.cid, owner, 1L, expiresAt, true);
        assertThat(zeroNonEmpty.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isTrue();
        assertThat(this.redis.opsForZSet().score(ConversationFactStore.runsKey(this.cid), runId))
                .isNotNull();
    }

    @Test
    void zeroRunPurgeCompletesKeepsCountForPurgedGuardWindowAndRedeleteIsIdempotent() {
        this.facts.create(this.cid, NOW);
        this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, this.cid);
        TenantUser owner = new TenantUser(1L, 101L);
        Instant expiresAt = NOW.plus(Duration.ofHours(1));

        ConversationPurgeService.PurgeOutcome first =
                this.service.purge(this.cid, owner, 1L, expiresAt, true);

        assertThat(first.status()).as("outcome=%s", first)
                .isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isFalse();
        assertThat(this.guard.state(this.cid).state()).isEqualTo("PURGED");
        assertThat(this.redis.opsForValue().get(ConversationFactStore.runCountKey(this.cid))).isEqualTo("0");
        long countTtl = ttlMillis(ConversationFactStore.runCountKey(this.cid));
        long guardTtl = ttlMillis(ConversationFactStore.guardKey(this.cid));
        assertThat(countTtl).isPositive().isGreaterThanOrEqualTo(guardTtl - 2_000L);

        ConversationPurgeService.PurgeOutcome again =
                this.service.purge(this.cid, owner, 1L, expiresAt, true);

        assertThat(again.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(this.redis.opsForValue().get(ConversationFactStore.runCountKey(this.cid))).isEqualTo("0");
        assertThat(ttlMillis(ConversationFactStore.runCountKey(this.cid))).isPositive();
    }

    @Test
    void closeActiveCursorReaches101stActiveAfterHundredTerminalCandidatesAndPurgeCompletes() {
        this.facts.create(this.cid, NOW);
        this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, this.cid);
        TenantUser owner = new TenantUser(1L, 101L);
        Instant expiresAt = NOW.plus(Duration.ofHours(1));
        for (int index = 0; index < 101; index++) {
            String runId = RunIds.newRunId(this.cid);
            this.runIds.add(runId);
            RunSnapshot snapshot = this.runs.create(runId, this.cid, AiContext.empty(), List.of(),
                    new MessageJsonCodec(), 1L, "model",
                    new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId,
                    "请求文本", 1_000L);
            if (index < 100) {
                snapshot.setStatus(RunSnapshot.DONE);
                this.runs.save(snapshot);
            }
        }
        String activeRunId = this.runIds.getLast();
        AtomicInteger expiries = new AtomicInteger();
        when(this.recovery.expire(this.cid, activeRunId)).thenAnswer(invocation -> {
            expiries.incrementAndGet();
            RunSnapshot current = this.runs.get(activeRunId);
            current.setStatus(RunSnapshot.EXPIRED);
            this.runs.save(current);
            return RecoveryExecutionResult.of("EXPIRED", null, this.cid, activeRunId);
        });

        ConversationPurgeService.PurgeOutcome outcome =
                this.service.purge(this.cid, owner, 1L, expiresAt, true);
        assertThat(outcome.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(outcome.phase()).isEqualTo("ACTIVE_RUN_LIMIT");

        int calls = 1;
        while (outcome.status() == ConversationPurgeService.PurgeOutcome.Status.RETRY && calls < 8) {
            outcome = this.service.purge(this.cid, owner, 1L, expiresAt, true);
            calls++;
        }

        assertThat(outcome.status()).as("outcome=%s", outcome)
                .isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(expiries).hasValue(1);
        assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isFalse();
        assertThat(this.redis.opsForValue().get(ConversationFactStore.runCountKey(this.cid))).isEqualTo("0");
        assertThat(this.redis.opsForZSet().zCard(ConversationFactStore.runsKey(this.cid))).isZero();
        assertThat(this.redis.hasKey(ConversationFactStore.purgeScanCursorKey(this.cid))).isFalse();
        assertThat(this.runs.getForPurge(activeRunId, 1L)).isNull();
        for (String runId : this.runIds) {
            this.redis.delete(List.of(this.runs.runKey(runId), this.runs.runStateKey(runId),
                    this.runs.pendingKey(runId), this.runs.claimKey(runId),
                    this.runs.ledgerKey(runId), this.runs.idemKey(runId),
                    this.runs.runLeaseKey(runId), this.runs.fenceKey(runId),
                    this.runs.reqKey(runId), this.runs.decidedKey(runId),
                    this.runs.runLeaseEpochKey(runId)));
        }
    }

    @Test
    void failedPurgeRetryPreservesDueGuardAndDiscoveryTtlThenCompletes() {
        this.facts.create(this.cid, NOW);
        String runId = RunIds.newRunId(this.cid);
        this.runIds.add(runId);
        RunSnapshot snapshot = this.runs.create(runId, this.cid, AiContext.empty(), List.of(),
                new MessageJsonCodec(), 1L, "model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), "client-" + runId,
                "请求文本", 1_000L);
        snapshot.setStatus(RunSnapshot.DONE);
        this.runs.save(snapshot);
        this.redis.opsForHash().put(ConversationFactStore.metaKey(this.cid), "activeRunId", runId);
        this.redis.opsForZSet().add(SessionDueIndex.DUE_KEY, this.cid, NOW.toEpochMilli());
        when(this.due.remove(this.cid)).thenAnswer(invocation ->
                this.redis.opsForZSet().remove(SessionDueIndex.DUE_KEY, this.cid) != null);
        TenantUser owner = new TenantUser(1L, 101L);
        Instant expiresAt = NOW.plus(Duration.ofHours(1));

        ConversationPurgeService.PurgeOutcome failed =
                this.service.purge(this.cid, owner, 1L, expiresAt, true);

        assertThat(failed.status()).isEqualTo(ConversationPurgeService.PurgeOutcome.Status.RETRY);
        assertThat(failed.phase()).isEqualTo("runKeys");
        assertThat(this.guard.state(this.cid).state()).isEqualTo("PURGING");
        assertThat(this.redis.opsForZSet().score(SessionDueIndex.DUE_KEY, this.cid))
                .as("失败重试必须保留 due").isNotNull();
        assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isTrue();
        assertThat(this.redis.opsForValue().get(ConversationFactStore.runCountKey(this.cid))).isEqualTo("0");
        long guardTtl = ttlMillis(ConversationFactStore.guardKey(this.cid));
        assertThat(ttlMillis(ConversationFactStore.runCountKey(this.cid)))
                .as("guard 建立后 count TTL 不短于 guard 清理窗口")
                .isGreaterThanOrEqualTo(guardTtl - 2_000L);

        this.redis.opsForHash().delete(ConversationFactStore.metaKey(this.cid), "activeRunId");
        ConversationPurgeService.PurgeOutcome completed =
                this.service.purge(this.cid, owner, 1L, expiresAt, true);

        assertThat(completed.status()).as("outcome=%s", completed)
                .isEqualTo(ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        assertThat(this.guard.state(this.cid).state()).isEqualTo("PURGED");
        assertThat(this.redis.opsForZSet().score(SessionDueIndex.DUE_KEY, this.cid)).isNull();
        assertThat(this.redis.hasKey(ConversationFactStore.metaKey(this.cid))).isFalse();
    }

    private long ttlMillis(String key) {
        Long ttl = this.redis.getExpire(key, TimeUnit.MILLISECONDS);
        return ttl == null ? -2L : ttl;
    }
}
