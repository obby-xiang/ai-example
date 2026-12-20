package com.example.configmgr.ai.recovery;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.TestLogCapture;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RecoveryWorkQueueRedisIntegrationTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");
    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6391"));
    private static final long TENANT = 990_001L;
    private static final AtomicInteger USER_SEQ = new AtomicInteger(1);

    private final AiProperties properties = new AiProperties();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private RecoveryWorkStore store;
    private final List<RedisRecoveryWorkQueue> queues = new ArrayList<>();
    private final List<ScheduledThreadPoolExecutor> schedulerPools = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.factory = new LettuceConnectionFactory(HOST, PORT);
        this.factory.setDatabase(15);
        this.factory.afterPropertiesSet();
        boolean reachable;
        try (RedisConnection connection = this.factory.getConnection()) {
            reachable = "PONG".equals(connection.ping());
        } catch (RuntimeException ex) {
            reachable = false;
        }
        assumeTrue(reachable, "Redis " + HOST + ":" + PORT + " is not available");
        this.redis = new StringRedisTemplate(this.factory);
        this.redis.afterPropertiesSet();
        cleanupAll();
        this.store = new RecoveryWorkStore(this.redis);
    }

    @AfterEach
    void tearDown() {
        for (RedisRecoveryWorkQueue queue : this.queues) {
            queue.stop();
        }
        for (ScheduledThreadPoolExecutor pool : this.schedulerPools) {
            pool.shutdownNow();
        }
        cleanupAll();
        if (this.factory != null) {
            this.factory.destroy();
        }
    }

    private void cleanupAll() {
        if (this.redis == null) {
            return;
        }
        Set<String> keys = this.redis.keys("ai:recovery:*");
        if (keys != null && !keys.isEmpty()) {
            this.redis.delete(keys);
        }
        Set<String> locks = this.redis.keys("ai:lock:recovery-work-scan*");
        if (locks != null && !locks.isEmpty()) {
            this.redis.delete(locks);
        }
    }

    private TenantUser nextIdentity() {
        return new TenantUser(TENANT, 100 + USER_SEQ.incrementAndGet());
    }

    private static String runId(String suffix) {
        return "it-" + suffix + "-" + UUID.randomUUID();
    }

    private RedisRecoveryWorkQueue queue(TenantUser identity, Executor executor, TaskSchedulerLike schedulerLike,
                                         LeaseService leases, RunStore runStore) {
        RecoveryShutdownClock clock = new RecoveryShutdownClock(Duration.ofSeconds(5));
        RedisRecoveryWorkQueue queue = new RedisRecoveryWorkQueue(this.redis, this.properties,
                runStore == null ? new RunStore(this.redis, this.properties, leases) : runStore,
                executor, schedulerLike == null ? null : schedulerLike.scheduler(), clock);
        this.queues.add(queue);
        return queue;
    }

    private interface TaskSchedulerLike {
        org.springframework.scheduling.TaskScheduler scheduler();
    }

    private ConcurrentTaskScheduler realScheduler() {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "it-recovery-scan");
            thread.setDaemon(true);
            return thread;
        });
        pool.setRemoveOnCancelPolicy(true);
        this.schedulerPools.add(pool);
        return new ConcurrentTaskScheduler(pool);
    }

    private static org.springframework.scheduling.TaskScheduler noopScheduler() {
        return new org.springframework.scheduling.TaskScheduler() {
            @Override
            public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task,
                                                                    org.springframework.scheduling.Trigger trigger) {
                return noopFuture();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> schedule(Runnable task, java.time.Instant startTime) {
                return noopFuture();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(
                    Runnable task, java.time.Instant startTime, Duration period) {
                return noopFuture();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
                return noopFuture();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(
                    Runnable task, java.time.Instant startTime, Duration delay) {
                return noopFuture();
            }

            @Override
            public java.util.concurrent.ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
                return noopFuture();
            }
        };
    }

    private static java.util.concurrent.ScheduledFuture<?> noopFuture() {
        return new java.util.concurrent.ScheduledFuture<>() {
            @Override
            public long getDelay(TimeUnit unit) {
                return 0;
            }

            @Override
            public int compareTo(java.util.concurrent.Delayed other) {
                return 0;
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return true;
            }

            @Override
            public boolean isCancelled() {
                return true;
            }

            @Override
            public boolean isDone() {
                return true;
            }

            @Override
            public Object get() {
                return null;
            }

            @Override
            public Object get(long timeout, TimeUnit unit) {
                return null;
            }
        };
    }

    private RecoveryChain confirm(long dueAt, int attempt, long generation, String owner, int dispatch, int lease) {
        return RecoveryChain.confirmRetry(dueAt, attempt, new RecoveryChain.ConfirmRetryState("cycle-" + generation,
                generation, owner, dispatch, lease, null, null, false, false));
    }

    private RecoveryChain park(String toolCallId, long dueAt, int attempt) {
        return RecoveryChain.parkExpiry(toolCallId, "navigate_to", 120, dueAt, attempt, 0);
    }

    @Test
    void readyCapacityIsStrictAt1024ConcurrentLastSlotAndExistingMemberUpdateExempt() throws Exception {
        TenantUser first = nextIdentity();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 1023; i++) {
            RecoveryWorkStore.ReadyReserveResult result = this.store.reserveReady(new TenantUser(TENANT, i),
                    "fill-" + i, now + i);
            assertThat(result.status()).isEqualTo(RecoveryWorkStore.ReadyReserveStatus.RESERVED_NEW);
        }
        assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY)).isEqualTo(1023L);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            AtomicReference<RecoveryWorkStore.ReadyReserveResult> left = new AtomicReference<>();
            AtomicReference<RecoveryWorkStore.ReadyReserveResult> right = new AtomicReference<>();
            pool.submit(() -> {
                awaitQuietly(start);
                left.set(this.store.reserveReady(new TenantUser(TENANT, 5001), "race-a", now));
            });
            pool.submit(() -> {
                awaitQuietly(start);
                right.set(this.store.reserveReady(new TenantUser(TENANT, 5002), "race-b", now));
            });
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            List<RecoveryWorkStore.ReadyReserveStatus> statuses = List.of(left.get().status(), right.get().status());
            assertThat(statuses).containsExactlyInAnyOrder(RecoveryWorkStore.ReadyReserveStatus.RESERVED_NEW,
                    RecoveryWorkStore.ReadyReserveStatus.FULL);
            assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY)).isEqualTo(1024L);

            RecoveryWorkStore.ReadyReserveResult existing =
                    this.store.reserveReady(new TenantUser(TENANT, 0), "fill-0", now + 10_000);
            assertThat(existing.status()).isEqualTo(RecoveryWorkStore.ReadyReserveStatus.EXISTING);
            assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY)).isEqualTo(1024L);

            RecoveryWorkQueue queue = queue(first, Runnable::run, null, null, new RunStore(this.redis, this.properties));
            String rejectedRun = runId("capacity-full");
            RecoveryOfferResult rejected = queue.offer(first, rejectedRun,
                    park("call-" + rejectedRun, now - 100, 0));
            assertThat(rejected.status()).isEqualTo(RecoveryOfferResult.Status.REJECTED_CAPACITY_FULL);
            assertThat(this.redis.hasKey(this.store.payloadKey(first.tenantId(), first.userId(), rejectedRun)))
                    .isFalse();

            String existingRun = "fill-0";
            TenantUser existingIdentity = new TenantUser(TENANT, 0);
            RecoveryOfferResult updatedExisting = queue.offer(existingIdentity, existingRun,
                    park("call-fill-0", now - 100, 0));
            assertThat(updatedExisting.isAccepted()).isTrue();
            assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY)).isEqualTo(1024L);

            this.redis.opsForZSet().remove(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(existingIdentity, existingRun));
            assertThat(this.store.reserveReady(new TenantUser(TENANT, 6001), "filler-slot", now + 5))
                    .extracting(RecoveryWorkStore.ReadyReserveResult::status)
                    .isEqualTo(RecoveryWorkStore.ReadyReserveStatus.RESERVED_NEW);
            RecoveryOfferResult missingMember = queue.offer(existingIdentity, existingRun,
                    park("call-fill-0-2", now - 100, 1));
            assertThat(missingMember.status()).isEqualTo(RecoveryOfferResult.Status.REJECTED_CAPACITY_FULL);
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(existingIdentity, existingRun))).isNull();

            this.redis.opsForZSet().remove(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(new TenantUser(TENANT, 6001), "filler-slot"));
            RecoveryOfferResult reReserved = queue.offer(existingIdentity, existingRun,
                    park("call-fill-0-3", now - 100, 2));
            assertThat(reReserved.isAccepted()).isTrue();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(existingIdentity, existingRun))).isNotNull();
            assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY)).isEqualTo(1024L);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void claimExpiryTakeoverRejectsOldOwnerAndCompleteRemovesOnlyTargetChainUntilLast() {
        TenantUser identity = nextIdentity();
        String runId = runId("takeover");
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        RecoveryOfferResult c = queue.offer(identity, runId, confirm(now - 500, 2, 41L, "NONE", 1, 0));
        RecoveryOfferResult p1 = queue.offer(identity, runId, park("call-1", now - 500, 1));
        RecoveryOfferResult n1 = queue.offer(identity, runId, RecoveryChain.notifyVerify(identity.tenantId(),
                identity.userId(), runId, "inst-x", 7L, now - 500, 1, 0, false));
        RecoveryOfferResult p2 = queue.offer(identity, runId, park("call-2", now + 60_000, 1));
        assertThat(List.of(c, p1, n1, p2)).allMatch(RecoveryOfferResult::isAccepted);

        RunClaimResult claimedA = queue.claimRun(identity, runId, "owner-a");
        assertThat(claimedA.isClaimed()).isTrue();
        assertThat(claimedA.chains()).hasSize(3);
        ClaimToken tokenA = claimedA.token();
        assertThat(tokenA.epoch()).isEqualTo(1L);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isCloseTo((double) tokenA.claimUntilMs(),
                org.assertj.core.data.Offset.offset(1.0));

        this.redis.opsForHash().put(this.store.claimKey(identity.tenantId(), identity.userId(), runId),
                "claimUntil", String.valueOf(System.currentTimeMillis() - 1));
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, RunKeyScope.indexMember(identity, runId),
                System.currentTimeMillis() - 1);
        RunClaimResult claimedB = queue.claimRun(identity, runId, "owner-b");
        assertThat(claimedB.isClaimed()).isTrue();
        ClaimToken tokenB = claimedB.token();
        assertThat(tokenB.epoch()).isEqualTo(2L);

        assertThat(queue.complete(tokenA, RecoveryChain.CONFIRM_CHAIN_KEY, 41L, 1L).applied()).isFalse();
        assertThat(queue.handoff(tokenA, RecoveryChain.CONFIRM_CHAIN_KEY, 41L, 1L).applied()).isFalse();
        assertThat(queue.retry(tokenA, confirm(now, 3, 41L, "DISPATCH", 2, 0)).applied()).isFalse();

        Map<Object, Object> before = this.redis.opsForHash().entries(
                this.store.payloadKey(identity.tenantId(), identity.userId(), runId));
        assertThat(queue.handoff(tokenB, "park:call-1", 1L, 1L).applied()).isTrue();
        Map<Object, Object> after = this.redis.opsForHash().entries(
                this.store.payloadKey(identity.tenantId(), identity.userId(), runId));
        assertThat(after).doesNotContainKey("park:call-1");
        assertThat(after.keySet()).containsAll(List.of("confirm", "park:call-2", "notify:inst-x:7"));
        RecoveryChain confirmChain = decode(after.get("confirm"));
        RecoveryChain confirmBefore = decode(before.get("confirm"));
        assertThat(confirmChain.attempt()).isEqualTo(confirmBefore.attempt());
        assertThat(confirmChain.dueAtMs()).isEqualTo(confirmBefore.dueAtMs());
        assertThat(confirmChain.confirm().dispatchAttempts()).isEqualTo(1);
        assertThat(confirmChain.confirm().owner()).isEqualTo("NONE");
        assertThat(confirmChain.businessGeneration()).isEqualTo(41L);
        RecoveryChain notifyChain = decode(after.get("notify:inst-x:7"));
        assertThat(notifyChain.notifyState().owner()).isEqualTo("inst-x");
        assertThat(notifyChain.notifyState().epoch()).isEqualTo(7L);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNotNull();

        assertThat(queue.complete(tokenB, RecoveryChain.CONFIRM_CHAIN_KEY, 41L, 1L).applied()).isTrue();
        assertThat(queue.complete(tokenB, "park:call-2", 1L, 1L).applied()).isTrue();
        assertThat(queue.complete(tokenB, "notify:inst-x:7", 7L, 1L).applied()).isTrue();
        for (String key : this.store.keys(identity.tenantId(), identity.userId(), runId)) {
            assertThat(this.redis.hasKey(key)).isFalse();
        }
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
    }

    private static RecoveryChain decode(Object raw) {
        try {
            return RecoveryChain.fromJson(String.valueOf(raw));
        } catch (Exception ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void cancelByChainCurrentRemovesOnlyCurrentTargetAndKeepsOtherChainsReady() {
        TenantUser identity = nextIdentity();
        String runId = runId("cancel-current");
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        assertThat(queue.offer(identity, runId, confirm(now - 100, 0, 42L, "NONE", 0, 0)).isAccepted()).isTrue();
        assertThat(queue.offer(identity, runId, park("call-other", now + 5_000, 0)).isAccepted()).isTrue();
        assertThat(queue.isCurrentChainCancelled(identity, runId, RecoveryChain.CONFIRM_CHAIN_KEY)).isTrue();
        assertThat(this.redis.opsForHash().hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(),
                runId), "confirm")).isFalse();
        assertThat(this.redis.opsForHash().hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(),
                runId), "park:call-other")).isTrue();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNotNull();
        assertThat(queue.isCurrentChainCancelled(identity, runId, RecoveryChain.CONFIRM_CHAIN_KEY)).isFalse();
    }

    @Test
    void rearmNewGenerationAndCancelByChainInvalidateOldClaimTransitions() {
        TenantUser identity = nextIdentity();
        String runId = runId("generation");
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        assertThat(queue.offer(identity, runId, confirm(now - 100, 1, 11L, "NONE", 0, 0)).isAccepted()).isTrue();
        RunClaimResult claimed = queue.claimRun(identity, runId, "owner-a");
        assertThat(claimed.isClaimed()).isTrue();
        ClaimToken oldToken = claimed.token();

        assertThat(queue.offer(identity, runId, confirm(now, 0, 22L, "NONE", 0, 0)).isAccepted()).isTrue();
        assertThat(queue.retry(oldToken, confirm(now + 1_000, 2, 11L, "DISPATCH", 1, 0)).applied()).isFalse();
        assertThat(queue.complete(oldToken, RecoveryChain.CONFIRM_CHAIN_KEY, 11L, 2L).applied()).isFalse();
        RecoveryChain current = decode(this.redis.opsForHash().get(
                this.store.payloadKey(identity.tenantId(), identity.userId(), runId), "confirm"));
        assertThat(current.businessGeneration()).isEqualTo(22L);
        assertThat(current.confirm().generation()).isEqualTo(22L);

        // cancel wrong business generation keeps chain; matching generation removes target only
        RecoveryChain other = park("call-cancel", now + 5_000, 0);
        assertThat(queue.offer(identity, runId, other).isAccepted()).isTrue();
        assertThat(queue.isChainCancelled(identity, runId, "park:call-cancel", 2L)).isFalse();
        assertThat(this.redis.opsForHash().hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(),
                runId), "park:call-cancel")).isTrue();
        assertThat(queue.isChainCancelled(identity, runId, "park:call-cancel", RecoveryChain.STATIC_GENERATION))
                .isTrue();
        assertThat(this.redis.opsForHash().hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(),
                runId), "park:call-cancel")).isFalse();
        assertThat(this.redis.opsForHash().hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(),
                runId), "confirm")).isTrue();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNotNull();

        this.redis.opsForHash().put(this.store.claimKey(identity.tenantId(), identity.userId(), runId),
                "claimUntil", String.valueOf(System.currentTimeMillis() - 1));
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, RunKeyScope.indexMember(identity, runId),
                System.currentTimeMillis() - 1);
        RunClaimResult newClaim = queue.claimRun(identity, runId, "owner-b");
        assertThat(newClaim.isClaimed()).isTrue();
        assertThat(queue.complete(newClaim.token(), RecoveryChain.CONFIRM_CHAIN_KEY, 22L, 2L).applied()).isTrue();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
    }

    @Test
    void limitsMaxChainsPayload64KAndSingleClaimBatch4() {
        TenantUser identity = nextIdentity();
        String runId = runId("limits");
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        for (int i = 0; i < RecoveryWorkStore.MAX_CHAINS_PER_RUN; i++) {
            assertThat(queue.offer(identity, runId, park("call-" + i, now - 100, 0)).isAccepted()).isTrue();
        }
        RecoveryOfferResult seventeenth = queue.offer(identity, runId, park("call-16", now - 100, 0));
        assertThat(seventeenth.status()).isEqualTo(RecoveryOfferResult.Status.REJECTED_CHAINS);

        RunClaimResult claimed = queue.claimRun(identity, runId, "owner-a");
        assertThat(claimed.isClaimed()).isTrue();
        assertThat(claimed.chains()).hasSize(RecoveryWorkStore.MAX_BATCH_CHAINS);
        assertThat(queue.isClaimReleased(claimed.token())).isTrue();
        RunClaimResult second = queue.claimRun(identity, runId, "owner-b");
        assertThat(second.isClaimed()).isTrue();
        assertThat(second.chains()).hasSize(4);
        queue.isClaimReleased(second.token());
        RunClaimResult third = queue.claimRun(identity, runId, "owner-c");
        assertThat(third.isClaimed()).isTrue();
        assertThat(third.chains()).hasSize(4);
        queue.isClaimReleased(third.token());
        RunClaimResult fourth = queue.claimRun(identity, runId, "owner-d");
        assertThat(fourth.isClaimed()).isTrue();
        assertThat(fourth.chains()).hasSize(4);
        queue.isClaimReleased(fourth.token());

        TenantUser hugeIdentity = nextIdentity();
        String hugeRun = runId("payload");
        RecoveryChain huge = RecoveryChain.parkExpiry("call-huge", "x".repeat(70_000), 120, now - 100, 0, 0);
        RecoveryOfferResult hugeResult = queue.offer(hugeIdentity, hugeRun, huge);
        assertThat(hugeResult.status()).isEqualTo(RecoveryOfferResult.Status.REJECTED_PAYLOAD);
        assertThat(this.redis.hasKey(this.store.payloadKey(hugeIdentity.tenantId(), hugeIdentity.userId(),
                hugeRun))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(hugeIdentity, hugeRun))).isNull();
    }

    @Test
    void reconcileRemovesGhostAndReoffersOrphanWithoutResettingAttempt() {
        TenantUser identity = nextIdentity();
        String ghostRun = runId("ghost");
        this.store.reserveReady(identity, ghostRun, System.currentTimeMillis() - 100);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, ghostRun))).isNotNull();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        queue.start();
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, ghostRun))).isNull();

        TenantUser orphanIdentity = nextIdentity();
        String orphanRun = runId("orphan");
        long now = System.currentTimeMillis();
        long futureDue = now + 10_000;
        assertThat(queue.offer(orphanIdentity, orphanRun, park("call-orphan", futureDue, 7)).isAccepted())
                .isTrue();
        this.redis.opsForZSet().remove(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(orphanIdentity, orphanRun));
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(orphanIdentity, orphanRun))).isNull();
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(orphanIdentity, orphanRun))).isCloseTo((double) futureDue,
                org.assertj.core.data.Offset.offset(2.0));
        RecoveryChain chain = decode(this.redis.opsForHash().get(
                this.store.payloadKey(orphanIdentity.tenantId(), orphanIdentity.userId(), orphanRun),
                "park:call-orphan"));
        assertThat(chain.attempt()).isEqualTo(7);
        assertThat(chain.dueAtMs()).isEqualTo(futureDue);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(orphanIdentity, orphanRun))).isNotNull();
    }

    @Test
    void reconcileRepairsWrongScoreStaleIndexAndRespectsCapacityWithoutLoss() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        FaultyWorkStore faulty = new FaultyWorkStore(this.redis);
        RedisRecoveryWorkQueue queue = queueWithStore(faulty, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        queue.start();
        String wrongRun = runId("wrong-score");
        long due = now + 30_000;
        assertThat(queue.offer(identity, wrongRun, park("call-wrong", due, 3)).isAccepted()).isTrue();
        String member = RunKeyScope.indexMember(identity, wrongRun);
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, member, now - 5_000);
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, member))
                .isCloseTo((double) due, org.assertj.core.data.Offset.offset(2.0));

        String staleRun = runId("stale-index");
        this.store.isWorkIndexAdded(identity, staleRun);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, staleRun))).isNotNull();
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, staleRun))).isNull();

        String cappedRun = runId("capped-orphan");
        long cappedDue = now + 20_000;
        assertThat(queue.offer(identity, cappedRun, park("call-capped", cappedDue, 1)).isAccepted()).isTrue();
        String cappedMember = RunKeyScope.indexMember(identity, cappedRun);
        this.redis.opsForZSet().remove(RecoveryWorkStore.READY_KEY, cappedMember);
        faulty.forceFull = true;
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, cappedMember)).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY, cappedMember)).isNotNull();
        assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), cappedRun)))
                .isTrue();
        faulty.forceFull = false;
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, cappedMember))
                .isCloseTo((double) cappedDue, org.assertj.core.data.Offset.offset(2.0));
    }

    @Test
    void rollbackReserveOnlyRemovesOwnReservationWhenWorkAbsentAndScoreMatches() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));

        String sharedRun = runId("rollback-shared");
        RecoveryWorkStore.ReadyReserveResult reservedA = this.store.reserveReady(identity, sharedRun, now + 5_000);
        assertThat(reservedA.isReservedNewMember()).isTrue();
        assertThat(queue.offer(identity, sharedRun, park("call-b", now - 100, 0)).isAccepted()).isTrue();
        Double scoreB = this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, sharedRun));
        assertThat(scoreB).isNotNull();
        queue.rollbackReserve(identity, sharedRun, now + 5_000, true);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, sharedRun))).isEqualTo(scoreB);
        assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), sharedRun)))
                .isTrue();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, sharedRun))).isNotNull();

        String lonelyRun = runId("rollback-lonely");
        assertThat(this.store.reserveReady(identity, lonelyRun, now + 100).isReservedNewMember()).isTrue();
        assertThat(this.store.isWorkIndexAdded(identity, lonelyRun)).isTrue();
        queue.rollbackReserve(identity, lonelyRun, now + 100, true);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, lonelyRun))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, lonelyRun))).isNull();

        String movedRun = runId("rollback-score-moved");
        assertThat(this.store.reserveReady(identity, movedRun, now + 100).isReservedNewMember()).isTrue();
        assertThat(this.store.isReadyUpdated(identity, movedRun, now + 200)).isTrue();
        queue.rollbackReserve(identity, movedRun, now + 100, true);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, movedRun))).isEqualTo((double) (now + 200));

        String existingRun = runId("rollback-not-new");
        assertThat(this.store.reserveReady(identity, existingRun, now + 300).isReservedNewMember()).isTrue();
        queue.rollbackReserve(identity, existingRun, now + 300, false);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, existingRun))).isEqualTo((double) (now + 300));
    }

    @Test
    void rollbackAndCleanupSkipOnWorkReadFailureAndRestoreConcurrentOffer() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        FaultyWorkStore faulty = new FaultyWorkStore(this.redis);
        RedisRecoveryWorkQueue queue = queueWithStore(faulty, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        queue.start();
        String uncertainRun = runId("uncertain");
        faulty.failRead = true;
        assertThat(faulty.reserveReady(identity, uncertainRun, now + 400).isReservedNewMember()).isTrue();
        queue.rollbackReserve(identity, uncertainRun, now + 400, true);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, uncertainRun))).isEqualTo((double) (now + 400));
        queue.cleanupAfterLastRemoved(identity, uncertainRun);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, uncertainRun))).isEqualTo((double) (now + 400));
        faulty.failRead = false;

        String ghostRun = runId("ghost-fail-read");
        assertThat(this.store.reserveReady(identity, ghostRun, now - 100).isReservedNewMember()).isTrue();
        faulty.failRead = true;
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, ghostRun))).isNotNull();
        faulty.failRead = false;
        queue.reconcileOnce();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, ghostRun))).isNull();

        String concurrentRun = runId("cleanup-concurrent");
        assertThat(faulty.reserveReady(identity, concurrentRun, now + 50).isReservedNewMember()).isTrue();
        assertThat(faulty.isWorkIndexAdded(identity, concurrentRun)).isTrue();
        faulty.afterCasRemoveReady = () -> assertThat(queue.offer(identity, concurrentRun,
                park("call-concurrent", now + 5_000, 0)).isAccepted()).isTrue();
        queue.cleanupAfterLastRemoved(identity, concurrentRun);
        faulty.afterCasRemoveReady = null;
        String concurrentMember = RunKeyScope.indexMember(identity, concurrentRun);
        assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), concurrentRun)))
                .isTrue();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, concurrentMember))
                .isCloseTo((double) (now + 5_000), org.assertj.core.data.Offset.offset(5.0));
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY, concurrentMember)).isNotNull();
    }

    @Test
    void rollbackReserveRestoresConcurrentOfferInterleavedAfterAbsentRead() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        FaultyWorkStore faulty = new FaultyWorkStore(this.redis);
        RedisRecoveryWorkQueue queue = queueWithStore(faulty, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        String runId = runId("rollback-interleave");
        long reservedScore = now + 5_000;
        assertThat(faulty.reserveReady(identity, runId, reservedScore).isReservedNewMember()).isTrue();
        faulty.afterReadWorkAbsent = () -> assertThat(queue.offer(identity, runId,
                park("call-interleave", reservedScore, 0)).isAccepted()).isTrue();

        queue.rollbackReserve(identity, runId, reservedScore, true);
        faulty.afterReadWorkAbsent = null;

        String member = RunKeyScope.indexMember(identity, runId);
        assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runId))).isTrue();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, member))
                .isCloseTo((double) reservedScore, org.assertj.core.data.Offset.offset(2.0));
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY, member)).isNotNull();
    }

    @Test
    void verifyClaimReturnsFalseOnMismatchAndThrowsUnavailableOnRedisFailure() {
        TenantUser identity = nextIdentity();
        String runId = runId("verify-claim");
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        assertThat(queue.offer(identity, runId, park("call-verify", now - 100, 0)).isAccepted()).isTrue();
        RunClaimResult claimed = queue.claimRun(identity, runId, "owner-a");
        assertThat(claimed.isClaimed()).isTrue();
        ClaimToken token = claimed.token();
        RecoveryChain chain = claimed.chains().getFirst();
        assertThat(queue.isClaimVerified(token, chain.chainKey(), chain.businessGeneration(), chain.payloadRevision()))
                .isTrue();
        assertThat(queue.isClaimVerified(new ClaimToken(identity, runId, "owner-other", token.epoch(),
                token.claimUntilMs()), chain.chainKey(), chain.businessGeneration(), chain.payloadRevision()))
                .isFalse();
        assertThat(queue.isClaimVerified(token, chain.chainKey(), chain.businessGeneration(),
                chain.payloadRevision() + 1L)).isFalse();

        StringRedisTemplate failing = new StringRedisTemplate() {
            @Override
            public <T> T execute(org.springframework.data.redis.core.script.RedisScript<T> script,
                                 java.util.List<String> keys, Object... args) {
                throw new IllegalStateException("redis verify read down");
            }
        };
        RecoveryWorkStore broken = new RecoveryWorkStore(failing);
        assertThatThrownBy(() -> broken.isClaimVerified(identity, runId, token.owner(), token.epoch(),
                chain.chainKey(), chain.businessGeneration(), chain.payloadRevision()))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to verify recovery work claim state");
    }

    @Test
    void handlerExceptionRetriesBoundedByBudgetThenCompletesAndRemovesWork() {
        this.properties.getPark().setMaxDispatchRetries(2);
        this.properties.getPark().setDispatchRetryDelay(Duration.ofMillis(10));
        this.properties.getPark().setDispatchRetryMaxDelay(Duration.ofMillis(10));
        TenantUser identity = nextIdentity();
        String runId = runId("handler-park-error");
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        AtomicInteger calls = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> {
            calls.incrementAndGet();
            throw new IllegalStateException("deterministic park handler failure");
        });
        assertThat(queue.offer(identity, runId, park("call-park-error", now - 100, 0)).isAccepted()).isTrue();
        String payloadKey = this.store.payloadKey(identity.tenantId(), identity.userId(), runId);
        String claimKey = this.store.claimKey(identity.tenantId(), identity.userId(), runId);
        try (TestLogCapture logs = TestLogCapture.attachTo(RedisRecoveryWorkQueue.class)) {
            queue.scanOnce();
            assertThat(calls.get()).isEqualTo(1);
            RecoveryChain retried = decode(this.redis.opsForHash().get(payloadKey, "park:call-park-error"));
            assertThat(retried.attempt()).isEqualTo(1);
            assertThat(retried.park().retryAttempt()).isEqualTo(1);
            assertThat(retried.dueAtMs()).isGreaterThanOrEqualTo(now);
            assertThat(this.redis.opsForHash().get(claimKey, "owner")).isEqualTo("");
            forceDue(identity, runId, "park:call-park-error");

            queue.scanOnce();
            assertThat(calls.get()).isEqualTo(2);
            RecoveryChain retriedAgain = decode(this.redis.opsForHash().get(payloadKey, "park:call-park-error"));
            assertThat(retriedAgain.attempt()).isEqualTo(2);
            assertThat(retriedAgain.park().retryAttempt()).isEqualTo(2);
            assertThat(this.redis.opsForHash().get(claimKey, "owner")).isEqualTo("");
            forceDue(identity, runId, "park:call-park-error");

            queue.scanOnce();
            assertThat(calls.get()).isEqualTo(3);
            assertThat(this.redis.hasKey(payloadKey)).as("耗尽后 work 删除，不形成无限毒链").isFalse();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(identity, runId))).isNull();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                    RunKeyScope.indexMember(identity, runId))).isNull();
            assertThat(logs.messages(Level.ERROR)).anySatisfy(message -> assertThat(message)
                    .contains("after bounded retries")
                    .contains("chain completed")
                    .contains("PARK_EXPIRY"));
        }
    }

    @Test
    void handlerExceptionForStartupAndNotifyUsesOwnBoundedAttemptBudget() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        AtomicInteger startupCalls = new AtomicInteger();
        AtomicInteger notifyCalls = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.STARTUP_FOLLOW_UP, context -> {
            startupCalls.incrementAndGet();
            throw new IllegalStateException("startup handler failure");
        });
        queue.registerHandler(RecoveryChainType.NOTIFY_VERIFY, context -> {
            notifyCalls.incrementAndGet();
            throw new IllegalStateException("notify handler failure");
        });
        String startupRun = runId("handler-startup-error");
        assertThat(queue.offer(identity, startupRun, RecoveryChain.startupFollowUp(now - 100, 0, false)).isAccepted())
                .isTrue();
        String notifyRun = runId("handler-notify-error");
        assertThat(queue.offer(identity, notifyRun, RecoveryChain.notifyVerify(identity.tenantId(), identity.userId(),
                notifyRun, "inst-a", 7L, now - 100, 0, 0, false)).isAccepted()).isTrue();
        try (TestLogCapture logs = TestLogCapture.attachTo(RedisRecoveryWorkQueue.class)) {
            for (int i = 0; i < 7; i++) {
                forceDue(identity, startupRun, RecoveryChain.STARTUP_CHAIN_KEY);
                forceDue(identity, notifyRun, RecoveryChain.notifyChainKey("inst-a", 7L));
                queue.scanOnce();
            }
            assertThat(startupCalls.get()).as("startup attempt 0..6 后耗尽").isEqualTo(7);
            assertThat(notifyCalls.get()).as("notify attempt 0..6 后耗尽").isEqualTo(7);
            assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), startupRun)))
                    .isFalse();
            assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), notifyRun)))
                    .isFalse();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(identity, startupRun))).isNull();
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(identity, notifyRun))).isNull();
            assertThat(logs.messages(Level.ERROR)).anySatisfy(message -> assertThat(message)
                    .contains("after bounded retries")
                    .contains("STARTUP_FOLLOW_UP"));
            assertThat(logs.messages(Level.ERROR)).anySatisfy(message -> assertThat(message)
                    .contains("after bounded retries")
                    .contains("NOTIFY_VERIFY"));
        }
    }

    @Test
    void interruptedHandlerPreservesClaimAndWorkForTakeover() {
        TenantUser identity = nextIdentity();
        String runId = runId("handler-interrupt");
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        AtomicInteger calls = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> {
            calls.incrementAndGet();
            throw new InterruptedException("interrupted handler");
        });
        assertThat(queue.offer(identity, runId, park("call-interrupt", now - 100, 0)).isAccepted()).isTrue();
        try {
            queue.scanOnce();
        } finally {
            Thread.interrupted();
        }
        assertThat(calls.get()).isEqualTo(1);
        String payloadKey = this.store.payloadKey(identity.tenantId(), identity.userId(), runId);
        String claimKey = this.store.claimKey(identity.tenantId(), identity.userId(), runId);
        assertThat(this.redis.hasKey(payloadKey)).isTrue();
        String retainedOwner = String.valueOf(this.redis.opsForHash().get(claimKey, "owner"));
        assertThat(retainedOwner).isNotBlank().isNotEqualTo("null");
        RecoveryChain untouched = decode(this.redis.opsForHash().get(payloadKey, "park:call-interrupt"));
        assertThat(untouched.attempt()).isZero();
        assertThat(untouched.park().retryAttempt()).isZero();

        this.redis.opsForHash().put(claimKey, "claimUntil", String.valueOf(System.currentTimeMillis() - 1));
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, RunKeyScope.indexMember(identity, runId),
                System.currentTimeMillis() - 1);
        RunClaimResult takeover = queue.claimRun(identity, runId, "owner-takeover");
        assertThat(takeover.isClaimed()).isTrue();
        assertThat(takeover.token().epoch()).isGreaterThan(1L);
    }

    @Test
    void scanPage32CursorEventuallyProcessesWorkBeyondFirst32ActiveClaims() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        queue.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> context.complete());
        queue.start();
        assertThat(queue.isScanOwner()).isTrue();
        List<String> runs = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            String runId = runId("page-" + i);
            runs.add(runId);
            assertThat(queue.offer(identity, runId, park("call-" + i, now - 10_000 - i, 0)).isAccepted()).isTrue();
        }
        for (int i = 0; i < 32; i++) {
            RunClaimResult blocker = this.queue(identity, Runnable::run, null, null,
                    new RunStore(this.redis, this.properties)).claimRun(identity, runs.get(i), "blocker-" + i);
            assertThat(blocker.isClaimed()).isTrue();
        }
        boolean processed = false;
        for (int tick = 0; tick < 12 && !processed; tick++) {
            queue.scanOnce();
            processed = true;
            for (int i = 32; i < 40; i++) {
                if (this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runs.get(i)))) {
                    processed = false;
                }
            }
        }
        assertThat(processed).as("超过 32 个 work 且前 32 个被活跃 claim 占住时后续 work 最终被扫描").isTrue();
        for (int i = 0; i < 32; i++) {
            assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runs.get(i))))
                    .isTrue();
        }
    }

    @Test
    void twoInstanceScanElectionNonOwnerTickDoesNotScanAndTakeoverAfterOwnerStops() {
        LeaseService leasesA = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-a");
        LeaseService leasesB = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-b");
        RunStore storeA = new RunStore(this.redis, this.properties, leasesA);
        RunStore storeB = new RunStore(this.redis, this.properties, leasesB);
        RedisRecoveryWorkQueue queueA = queue(null, Runnable::run, () -> noopScheduler(), leasesA, storeA);
        RedisRecoveryWorkQueue queueB = queue(null, Runnable::run, () -> noopScheduler(), leasesB, storeB);
        AtomicInteger handled = new AtomicInteger();
        RecoveryWorkHandler handler = context -> {
            handled.incrementAndGet();
            context.complete();
        };
        queueA.registerHandler(RecoveryChainType.PARK_EXPIRY, handler);
        queueB.registerHandler(RecoveryChainType.PARK_EXPIRY, handler);
        queueA.start();
        queueB.start();
        assertThat(queueA.isScanOwner()).isTrue();
        assertThat(queueB.isScanOwner()).isFalse();

        TenantUser identity = nextIdentity();
        String runId = runId("election");
        long now = System.currentTimeMillis();
        assertThat(queueA.offer(identity, runId, park("call-election", now - 100, 0)).isAccepted()).isTrue();
        queueB.scanTick();
        assertThat(handled.get()).isZero();
        assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runId))).isTrue();

        queueA.scanTick();
        assertThat(handled.get()).isEqualTo(1);
        assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runId))).isFalse();

        queueA.stop();
        assertThat(queueB.isScanOwner()).isFalse();
        queueB.electionTick();
        assertThat(queueB.isScanOwner()).isTrue();
    }

    @Test
    void executorRejectionLogsWarnPreservesWorkAndNextScanRecovers() throws Exception {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("it-recovery-work-");
        executor.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        ExecutorService fillPool = Executors.newFixedThreadPool(4);
        CountDownLatch started = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < 36; i++) {
                try {
                    executor.execute(() -> {
                        started.countDown();
                        awaitQuietly(release);
                    });
                } catch (RejectedExecutionException ex) {
                    // expected once filled
                }
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            TenantUser identity = nextIdentity();
            String runId = runId("saturated");
            RedisRecoveryWorkQueue queue = queue(identity, executor, null, null,
                    new RunStore(this.redis, this.properties));
            queue.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> context.complete());
            queue.start();
            long now = System.currentTimeMillis();
            assertThat(queue.offer(identity, runId, park("call-sat", now - 100, 0)).isAccepted()).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(RedisRecoveryWorkQueue.class)) {
                queue.scanOnce();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("bounded executor")
                        .contains(runId)
                        .contains("PARK_EXPIRY")
                        .contains("queue="));
            }
            assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runId)))
                    .as("拒绝不得当作已完成删除 work").isTrue();
            assertThat(this.redis.opsForHash().get(this.store.claimKey(identity.tenantId(), identity.userId(), runId),
                    "owner")).isEqualTo("");
            release.countDown();
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline && executor.getActiveCount() > 0) {
                Thread.sleep(20L);
            }
            queue.scanOnce();
            long recoverDeadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < recoverDeadline
                    && this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runId))) {
                Thread.sleep(20L);
            }
            assertThat(this.redis.hasKey(this.store.payloadKey(identity.tenantId(), identity.userId(), runId)))
                    .as("后续扫描恢复并完成").isFalse();
        } finally {
            release.countDown();
            fillPool.shutdownNow();
            executor.shutdown();
        }
    }

    @Test
    void stopWithInflightHandlerPreservesClaimForTakeoverAndTtlOnlyRenewsOnActivity() throws Exception {
        TenantUser identity = nextIdentity();
        String runId = runId("shutdown");
        ExecutorService handlerPool = Executors.newSingleThreadExecutor();
        CountDownLatch handlerEntered = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        RunStore runStore = new RunStore(this.redis, this.properties);
        RecoveryShutdownClock clock = new RecoveryShutdownClock(Duration.ofMillis(300));
        RedisRecoveryWorkQueue queue = new RedisRecoveryWorkQueue(this.redis, this.properties, runStore,
                handlerPool, null, clock);
        this.queues.add(queue);
        queue.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> {
            handlerEntered.countDown();
            releaseHandler.await(5, TimeUnit.SECONDS);
            context.complete();
        });
        queue.start();
        long now = System.currentTimeMillis();
        assertThat(queue.offer(identity, runId, park("call-stop", now - 100, 0)).isAccepted()).isTrue();
        String payloadKey = this.store.payloadKey(identity.tenantId(), identity.userId(), runId);
        String claimKey = this.store.claimKey(identity.tenantId(), identity.userId(), runId);
        queue.scanOnce();
        assertThat(handlerEntered.await(5, TimeUnit.SECONDS)).isTrue();
        this.redis.expire(payloadKey, 20, TimeUnit.SECONDS);
        this.redis.expire(claimKey, 20, TimeUnit.SECONDS);
        Long ttlBefore = this.redis.getExpire(payloadKey, TimeUnit.SECONDS);
        assertThat(ttlBefore).isLessThanOrEqualTo(20L);
        this.store.readWork(identity, runId);
        this.store.listChainGenerations(identity, runId);
        Long ttlAfterReads = this.redis.getExpire(payloadKey, TimeUnit.SECONDS);
        assertThat(ttlAfterReads).as("扫描/读操作不续期").isLessThanOrEqualTo(ttlBefore);

        long begin = System.nanoTime();
        queue.stop();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
        assertThat(elapsedMs).isBetween(200L, 2_000L);
        assertThat(this.redis.hasKey(payloadKey)).isTrue();
        String owner = String.valueOf(this.redis.opsForHash().get(claimKey, "owner"));
        assertThat(owner).isNotBlank().isNotEqualTo("null");

        this.redis.opsForHash().put(claimKey, "claimUntil", String.valueOf(System.currentTimeMillis() - 1));
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, RunKeyScope.indexMember(identity, runId),
                System.currentTimeMillis() - 1);
        RedisRecoveryWorkQueue takeover = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        takeover.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> context.complete());
        RunClaimResult claimed = takeover.claimRun(identity, runId, "owner-takeover");
        assertThat(claimed.isClaimed()).isTrue();
        assertThat(claimed.token().epoch()).isGreaterThan(1L);
        RecoveryChain claimedChain = claimed.chains().getFirst();
        assertThat(takeover.retry(claimed.token(),
                claimedChain.withDueAt(System.currentTimeMillis() + 60_000, claimedChain.attempt() + 1))
                .applied()).isTrue();
        Long renewedTtl = this.redis.getExpire(payloadKey, TimeUnit.SECONDS);
        assertThat(renewedTtl).as("真实 retry 写入续期 15 分钟 TTL").isGreaterThan(600L);
        releaseHandler.countDown();
        handlerPool.shutdownNow();
    }

    @Test
    void globalIndexTtlSetOnWriteRenewsOnActivityAndNotRenewedByReads() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        queue.start();
        String runId = runId("ttl-write");
        assertThat(queue.offer(identity, runId, park("call-ttl", now - 100, 0)).isAccepted()).isTrue();
        assertThat(this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS)).isBetween(880L, 900L);
        assertThat(this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS))
                .isBetween(880L, 900L);

        this.redis.expire(RecoveryWorkStore.READY_KEY, 20, TimeUnit.SECONDS);
        this.redis.expire(RecoveryWorkStore.WORK_INDEX_KEY, 20, TimeUnit.SECONDS);
        Long readyBefore = this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS);
        Long indexBefore = this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS);
        this.store.pageReady(0L, null, 32);
        this.store.pageWorkIndex(null, 64);
        this.store.readyScore(identity, runId);
        this.store.readWork(identity, runId);
        queue.reconcileOnce();
        assertThat(this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS))
                .as("分页/ZSCORE/对账读取不续期 ready").isLessThanOrEqualTo(readyBefore);
        assertThat(this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS))
                .as("分页/ZSCORE/对账读取不续期 work-index").isLessThanOrEqualTo(indexBefore);

        this.redis.expire(RecoveryWorkStore.READY_KEY, 20, TimeUnit.SECONDS);
        this.redis.expire(RecoveryWorkStore.WORK_INDEX_KEY, 20, TimeUnit.SECONDS);
        String runId2 = runId("ttl-write-offer");
        assertThat(queue.offer(identity, runId2, park("call-ttl-2", now + 5_000, 0)).isAccepted()).isTrue();
        assertThat(this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS)).isGreaterThan(600L);
        assertThat(this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS)).isGreaterThan(600L);

        this.redis.expire(RecoveryWorkStore.READY_KEY, 20, TimeUnit.SECONDS);
        this.redis.expire(RecoveryWorkStore.WORK_INDEX_KEY, 20, TimeUnit.SECONDS);
        RunClaimResult claimed = queue.claimRun(identity, runId, "owner-ttl");
        assertThat(claimed.isClaimed()).isTrue();
        assertThat(this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS))
                .as("claim 写活动续期 ready").isGreaterThan(600L);
        assertThat(this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS))
                .as("claim 写活动续期 work-index").isGreaterThan(600L);

        ClaimToken token = claimed.token();
        RecoveryChain chain = claimed.chains().getFirst();
        this.redis.expire(RecoveryWorkStore.READY_KEY, 20, TimeUnit.SECONDS);
        this.redis.expire(RecoveryWorkStore.WORK_INDEX_KEY, 20, TimeUnit.SECONDS);
        RecoveryChain retried = chain.withDueAt(now + 1_000, chain.attempt() + 1);
        assertThat(queue.retry(token, retried).applied()).isTrue();
        assertThat(this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS))
                .as("retry 写活动续期 ready").isGreaterThan(600L);
        assertThat(this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS))
                .as("retry 写活动续期 work-index").isGreaterThan(600L);

        assertThat(queue.offer(identity, runId, park("call-ttl-extra", now + 5_000, 0)).isAccepted()).isTrue();
        this.redis.expire(RecoveryWorkStore.READY_KEY, 20, TimeUnit.SECONDS);
        this.redis.expire(RecoveryWorkStore.WORK_INDEX_KEY, 20, TimeUnit.SECONDS);
        assertThat(queue.complete(token, chain.chainKey(), chain.businessGeneration(), chain.payloadRevision())
                .applied()).isTrue();
        assertThat(this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS))
                .as("非最后链迁移续期 ready").isGreaterThan(600L);
        assertThat(this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS))
                .as("非最后链迁移续期 work-index").isGreaterThan(600L);
    }

    @Test
    void globalIndexTtlExpiresStaleMembersAndRebuildsFromPayloadScanPreservingAttempt() throws Exception {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        queue.start();
        String runId = runId("ttl-rebuild");
        long due = now + 20_000;
        assertThat(queue.offer(identity, runId, park("call-rebuild", due, 7)).isAccepted()).isTrue();
        String payloadKey = this.store.payloadKey(identity.tenantId(), identity.userId(), runId);
        String member = RunKeyScope.indexMember(identity, runId);

        this.redis.expire(RecoveryWorkStore.READY_KEY, 1, TimeUnit.SECONDS);
        this.redis.expire(RecoveryWorkStore.WORK_INDEX_KEY, 1, TimeUnit.SECONDS);
        Thread.sleep(1_200L);
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, member)).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY, member)).isNull();
        assertThat(this.redis.hasKey(payloadKey)).isTrue();

        queue.reconcileOnce();

        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, member))
                .isCloseTo((double) due, org.assertj.core.data.Offset.offset(2.0));
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY, member)).isNotNull();
        RecoveryChain rebuilt = decode(this.redis.opsForHash().get(payloadKey, "park:call-rebuild"));
        assertThat(rebuilt.attempt()).as("payload 扫描重建不丢 attempt").isEqualTo(7);
        assertThat(this.redis.getExpire(RecoveryWorkStore.READY_KEY, TimeUnit.SECONDS)).isGreaterThan(600L);
        assertThat(this.redis.getExpire(RecoveryWorkStore.WORK_INDEX_KEY, TimeUnit.SECONDS)).isGreaterThan(600L);

        for (String key : this.store.keys(identity.tenantId(), identity.userId(), runId)) {
            this.redis.expire(key, 1, TimeUnit.SECONDS);
        }
        this.redis.expire(RecoveryWorkStore.READY_KEY, 1, TimeUnit.SECONDS);
        this.redis.expire(RecoveryWorkStore.WORK_INDEX_KEY, 1, TimeUnit.SECONDS);
        Thread.sleep(1_200L);
        assertThat(this.redis.hasKey(payloadKey)).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, member)).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY, member)).isNull();
    }

    @Test
    void payloadScanRebuildRespectsReadyCapacityWithoutLosingAttempts() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        FaultyWorkStore faulty = new FaultyWorkStore(this.redis);
        faulty.assumedExistsPrefix = "ready-filler-";
        RedisRecoveryWorkQueue queue = queueWithStore(faulty, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        queue.start();
        List<String> runs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String runId = runId("cap-rebuild-" + i);
            runs.add(runId);
            assertThat(queue.offer(identity, runId, park("call-cap-" + i, now + 10_000 + i, 5)).isAccepted())
                    .isTrue();
        }
        this.redis.delete(RecoveryWorkStore.READY_KEY);
        this.redis.delete(RecoveryWorkStore.WORK_INDEX_KEY);
        TenantUser fillerIdentity = new TenantUser(TENANT, 8800);
        List<String> fillerMembers = new ArrayList<>();
        for (int i = 0; i < RecoveryWorkStore.MAX_READY_MEMBERS - 2; i++) {
            String fillerMember = RunKeyScope.indexMember(fillerIdentity, "ready-filler-" + i);
            fillerMembers.add(fillerMember);
            this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, fillerMember, now + 60_000);
        }
        assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY)).isEqualTo(1022L);

        queue.reconcileOnce();

        assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY))
                .as("payload 扫描重建不得突破 ready 1024 上限").isEqualTo(1024L);
        assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.WORK_INDEX_KEY)).isEqualTo(3L);
        long withReady = 0;
        for (int i = 0; i < runs.size(); i++) {
            String runId = runs.get(i);
            String member = RunKeyScope.indexMember(identity, runId);
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY, member)).isNotNull();
            RecoveryChain chain = decode(this.redis.opsForHash().get(
                    this.store.payloadKey(identity.tenantId(), identity.userId(), runId), "park:call-cap-" + i));
            assertThat(chain.attempt()).as("重建保留原 attempt").isEqualTo(5);
            if (this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY, member) != null) {
                withReady++;
            }
        }
        assertThat(withReady).isEqualTo(2L);

        this.redis.opsForZSet().remove(RecoveryWorkStore.READY_KEY, fillerMembers.getFirst());
        queue.reconcileOnce();

        for (String runId : runs) {
            assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                    RunKeyScope.indexMember(identity, runId))).isNotNull();
        }
        assertThat(this.redis.opsForZSet().zCard(RecoveryWorkStore.READY_KEY)).isEqualTo(1024L);
    }

    @Test
    void onlyElectedScanOwnerReconcilesAndOwnershipLossOrStopFailsOver() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        LeaseService leasesA = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-a");
        LeaseService leasesB = new LeaseService(this.redis, this.properties, new FakeRenewScheduler(), "inst-b");
        CountingStore storeA = new CountingStore(this.redis);
        CountingStore storeB = new CountingStore(this.redis);
        RedisRecoveryWorkQueue queueA = queueWithStore(storeA, Runnable::run, () -> noopScheduler(), leasesA,
                new RunStore(this.redis, this.properties, leasesA));
        RedisRecoveryWorkQueue queueB = queueWithStore(storeB, Runnable::run, () -> noopScheduler(), leasesB,
                new RunStore(this.redis, this.properties, leasesB));
        String runId = runId("owner-reconcile");
        assertThat(queueA.offer(identity, runId, park("call-owner", now + 10_000, 0)).isAccepted()).isTrue();

        queueA.onApplicationReady();
        queueB.onApplicationReady();

        assertThat(queueA.isScanOwner()).isTrue();
        assertThat(queueB.isScanOwner()).isFalse();
        assertThat(storeA.pageReadyCalls.get()).isPositive();
        assertThat(storeA.pageWorkIndexCalls.get()).isPositive();
        assertThat(storeA.readWorkCalls.get()).isPositive();
        assertThat(storeB.pageReadyCalls.get()).isZero();
        assertThat(storeB.pageWorkIndexCalls.get()).isZero();
        assertThat(storeB.readWorkCalls.get()).isZero();

        queueB.reconcileOnce();
        assertThat(storeB.pageReadyCalls.get()).isZero();
        assertThat(storeB.pageWorkIndexCalls.get()).isZero();
        assertThat(storeB.readWorkCalls.get()).isZero();

        this.redis.delete(RedisRecoveryWorkQueue.SCAN_LEASE_KEY);
        int aReadyBeforeLoss = storeA.pageReadyCalls.get();
        queueA.reconcileOnce();
        assertThat(queueA.isScanOwner()).as("失权后立即跳过对账").isFalse();
        assertThat(storeA.pageReadyCalls.get()).isEqualTo(aReadyBeforeLoss);

        queueB.electionTick();
        assertThat(queueB.isScanOwner()).isTrue();
        int bReadyBefore = storeB.pageReadyCalls.get();
        int bIndexBefore = storeB.pageWorkIndexCalls.get();
        queueB.reconcileOnce();
        assertThat(storeB.pageReadyCalls.get()).isGreaterThan(bReadyBefore);
        assertThat(storeB.pageWorkIndexCalls.get()).isGreaterThan(bIndexBefore);

        queueB.stop();
        queueA.electionTick();
        assertThat(queueA.isScanOwner()).as("owner 停止后另一实例选举接管").isTrue();
        int aReadyAfterTakeover = storeA.pageReadyCalls.get();
        queueA.reconcileOnce();
        assertThat(storeA.pageReadyCalls.get()).isGreaterThan(aReadyAfterTakeover);
    }

    @Test
    void undecodablePayloadIsDiscardedWithErrorAndDoesNotFormPoisonChain() {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        AtomicInteger handled = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> {
            handled.incrementAndGet();
            context.complete();
        });
        String runId = runId("corrupt-payload");
        String chainKey = "park:call-corrupt";
        assertThat(queue.offer(identity, runId, park("call-corrupt", now - 100, 0)).isAccepted()).isTrue();
        String payloadKey = this.store.payloadKey(identity.tenantId(), identity.userId(), runId);
        this.redis.opsForHash().put(payloadKey, chainKey, "{not-valid-json");

        try (TestLogCapture logs = TestLogCapture.attachTo(RedisRecoveryWorkQueue.class)) {
            queue.scanOnce();
            assertThat(handled.get()).as("损坏 payload 不得进入 handler").isZero();
            assertThat(logs.messages(Level.ERROR)).anySatisfy(message -> assertThat(message)
                    .contains("discarded undecodable chain")
                    .contains(runId)
                    .contains(chainKey));
        }

        assertThat(this.redis.hasKey(payloadKey)).isFalse();
        assertThat(this.redis.hasKey(this.store.dueKey(identity.tenantId(), identity.userId(), runId))).isFalse();
        assertThat(this.redis.hasKey(this.store.claimKey(identity.tenantId(), identity.userId(), runId))).isFalse();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.READY_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        assertThat(this.redis.opsForZSet().score(RecoveryWorkStore.WORK_INDEX_KEY,
                RunKeyScope.indexMember(identity, runId))).isNull();
        queue.scanOnce();
        queue.scanOnce();
        assertThat(handled.get()).isZero();
        assertThat(this.redis.hasKey(payloadKey)).isFalse();
    }

    @Test
    void notifyChainMissingIdentityIsDiscardedWhileValidChainsContinue() throws Exception {
        TenantUser identity = nextIdentity();
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        AtomicInteger parkHandled = new AtomicInteger();
        AtomicInteger notifyHandled = new AtomicInteger();
        queue.registerHandler(RecoveryChainType.PARK_EXPIRY, context -> {
            parkHandled.incrementAndGet();
            context.complete();
        });
        queue.registerHandler(RecoveryChainType.NOTIFY_VERIFY, context -> {
            notifyHandled.incrementAndGet();
            context.complete();
        });
        String runId = runId("missing-notify-identity");
        assertThat(queue.offer(identity, runId, park("call-valid", now - 100, 0)).isAccepted()).isTrue();
        String notifyKey = RecoveryChain.notifyChainKey("inst-x", 7L);
        RecoveryChain validNotify = RecoveryChain.notifyVerify(identity.tenantId(), identity.userId(), runId,
                "inst-x", 7L, now - 100, 0, 0, false);
        ObjectNode malformed = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(validNotify.toJson());
        ((ObjectNode) malformed.get("notifyState")).remove("tenantId");
        ((ObjectNode) malformed.get("notifyState")).remove("userId");
        String payloadKey = this.store.payloadKey(identity.tenantId(), identity.userId(), runId);
        this.redis.opsForHash().put(payloadKey, notifyKey, malformed.toString());
        this.redis.opsForZSet().add(this.store.dueKey(identity.tenantId(), identity.userId(), runId), notifyKey,
                (double) (now - 100));

        try (TestLogCapture logs = TestLogCapture.attachTo(RedisRecoveryWorkQueue.class)) {
            queue.scanOnce();

            assertThat(parkHandled.get()).as("同批有效链必须继续处理").isEqualTo(1);
            assertThat(notifyHandled.get()).as("缺身份 notifyState 不得进入 handler").isZero();
            assertThat(logs.messages(Level.ERROR)).anySatisfy(message -> assertThat(message)
                    .contains("discarded undecodable chain").contains(notifyKey));
        }
        assertThat(this.redis.opsForHash().hasKey(payloadKey, notifyKey))
                .as("缺身份 notify 链必须被丢弃而不残留").isFalse();
    }

    @Test
    void explicitZeroAndNegativeNotifyIdentityIsHandledNormally() {
        TenantUser identity = new TenantUser(0L, -7L);
        long now = System.currentTimeMillis();
        RedisRecoveryWorkQueue queue = queue(identity, Runnable::run, null, null,
                new RunStore(this.redis, this.properties));
        AtomicReference<RecoveryChain.NotifyVerifyState> seen = new AtomicReference<>();
        queue.registerHandler(RecoveryChainType.NOTIFY_VERIFY, context -> {
            seen.set(context.chain().notifyState());
            context.complete();
        });
        String runId = runId("zero-negative-notify");
        assertThat(queue.offer(identity, runId, RecoveryChain.notifyVerify(0L, -7L, runId, "inst-z", 5L,
                now - 100, 0, 0, false)).isAccepted()).isTrue();

        queue.scanOnce();

        assertThat(seen.get()).as("显式 0/负数身份 notify 链必须正常处理").isNotNull();
        assertThat(seen.get().tenantId()).isEqualTo(0L);
        assertThat(seen.get().userId()).isEqualTo(-7L);
        assertThat(seen.get().runId()).isEqualTo(runId);
    }

    private RedisRecoveryWorkQueue queueWithStore(RecoveryWorkStore customStore, Executor executor,
                                                  TaskSchedulerLike schedulerLike, LeaseService leases,
                                                  RunStore runStore) {
        RecoveryShutdownClock clock = new RecoveryShutdownClock(Duration.ofSeconds(5));
        RedisRecoveryWorkQueue queue = new RedisRecoveryWorkQueue(this.redis, this.properties,
                runStore == null ? new RunStore(this.redis, this.properties, leases) : runStore,
                executor, schedulerLike == null ? null : schedulerLike.scheduler(), clock, customStore);
        this.queues.add(queue);
        return queue;
    }

    private void forceDue(TenantUser identity, String runId, String chainKey) {
        long past = System.currentTimeMillis() - 1_000L;
        this.redis.opsForZSet().add(this.store.dueKey(identity.tenantId(), identity.userId(), runId), chainKey, past);
        this.redis.opsForZSet().add(RecoveryWorkStore.READY_KEY, RunKeyScope.indexMember(identity, runId), past);
    }

    private static final class FaultyWorkStore extends RecoveryWorkStore {

        private volatile boolean failRead;
        private volatile boolean forceFull;
        private volatile String assumedExistsPrefix;
        private volatile Runnable afterCasRemoveReady;
        private volatile Runnable afterReadWorkAbsent;

        private FaultyWorkStore(StringRedisTemplate redis) {
            super(redis);
        }

        @Override
        public ReadyReserveResult reserveReady(TenantUser identity, String runId, long score) {
            if (this.forceFull) {
                return ReadyReserveResult.full();
            }
            return super.reserveReady(identity, runId, score);
        }

        @Override
        public WorkReadResult readWork(TenantUser identity, String runId) {
            if (this.failRead) {
                return WorkReadResult.error();
            }
            String prefix = this.assumedExistsPrefix;
            if (prefix != null && runId != null && runId.startsWith(prefix)) {
                return new WorkReadResult(WorkReadStatus.EXISTS, System.currentTimeMillis() + 60_000L, 0L, 1);
            }
            WorkReadResult result = super.readWork(identity, runId);
            Runnable hook = this.afterReadWorkAbsent;
            if (hook != null && !result.hasExistingWork() && !result.isFailed()) {
                this.afterReadWorkAbsent = null;
                hook.run();
            }
            return result;
        }

        @Override
        public boolean isReadyCasRemoved(TenantUser identity, String runId, long expectedScore) {
            boolean removed = super.isReadyCasRemoved(identity, runId, expectedScore);
            Runnable hook = this.afterCasRemoveReady;
            if (hook != null) {
                this.afterCasRemoveReady = null;
                hook.run();
            }
            return removed;
        }

    }

    private static final class CountingStore extends RecoveryWorkStore {

        private final AtomicInteger pageReadyCalls = new AtomicInteger();
        private final AtomicInteger pageWorkIndexCalls = new AtomicInteger();
        private final AtomicInteger readWorkCalls = new AtomicInteger();

        private CountingStore(StringRedisTemplate redis) {
            super(redis);
        }

        @Override
        public ReadyPage pageReady(long cursorScore, String cursorMember, int pageSize) {
            this.pageReadyCalls.incrementAndGet();
            return super.pageReady(cursorScore, cursorMember, pageSize);
        }

        @Override
        public ReadyPage pageWorkIndex(String cursorMember, int pageSize) {
            this.pageWorkIndexCalls.incrementAndGet();
            return super.pageWorkIndex(cursorMember, pageSize);
        }

        @Override
        public WorkReadResult readWork(TenantUser identity, String runId) {
            this.readWorkCalls.incrementAndGet();
            return super.readWork(identity, runId);
        }

    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

}
