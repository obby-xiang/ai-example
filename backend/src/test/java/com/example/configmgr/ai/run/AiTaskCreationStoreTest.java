package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiTaskCreationStoreTest {

    private final List<String> keys = new ArrayList<>();

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redis;

    private ScheduledExecutorService executor;

    private AiTaskCreationStore store;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.connectionFactory = new LettuceConnectionFactory("127.0.0.1", 6379);
        this.connectionFactory.setDatabase(15);
        this.connectionFactory.afterPropertiesSet();
        this.redis = new StringRedisTemplate(this.connectionFactory);
        this.redis.afterPropertiesSet();
        ScheduledThreadPoolExecutor scheduled = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "ai-task-creation-test-");
            thread.setDaemon(true);
            return thread;
        });
        scheduled.setRemoveOnCancelPolicy(true);
        this.executor = scheduled;
        ConcurrentTaskScheduler scheduler = new ConcurrentTaskScheduler(this.executor);
        this.store = new AiTaskCreationStore(this.redis, new AiProperties(), scheduler, this.executor,
                Duration.ofMillis(600), Duration.ofMillis(100), Duration.ofSeconds(2), 50L);
    }

    @AfterEach
    void tearDown() {
        if (this.store != null) {
            this.store.destroy();
        }
        for (String key : this.keys) {
            this.redis.delete(key);
        }
        this.keys.clear();
        if (this.identity != null) {
            this.identity.close();
        }
        if (this.connectionFactory != null) {
            this.connectionFactory.destroy();
        }
    }

    @Test
    void loadOrStartCreatesSlotWithContentTtlAndCanonicalFields() {
        String slot = runSlot("load");
        long expectedTtlSeconds = new AiProperties().getEffectiveSessionContentTtl().getSeconds();

        AiTaskCreationStore.SlotView view = this.store.loadOrStart(slot, "key-1", "", "owner-1");

        assertThat(view.status()).isEqualTo(AiTaskCreationStore.Status.STARTED);
        assertThat(view.key()).isEqualTo("key-1");
        assertThat(view.target()).isEmpty();
        assertThat(view.taskId()).isEmpty();
        assertThat(view.owner()).isEqualTo("owner-1");
        assertThat(view.epoch()).isEqualTo(1L);
        Map<Object, Object> hash = this.redis.opsForHash().entries(slot);
        assertThat(hash).containsEntry("key", "key-1")
                .containsEntry("target", "")
                .containsEntry("owner", "owner-1")
                .containsEntry("epoch", "1");
        Long ttl = this.redis.getExpire(slot, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isPositive().isBetween(expectedTtlSeconds - 30, expectedTtlSeconds);

        AiTaskCreationStore.SlotView busy = this.store.loadOrStart(slot, "key-1", "", "owner-2");
        assertThat(busy.status()).isEqualTo(AiTaskCreationStore.Status.BUSY);
        assertThat(busy.owner()).isEqualTo("owner-1");
        assertThat(this.redis.opsForHash().get(slot, "owner")).isEqualTo("owner-1");
    }

    @Test
    void takeoverRequiresLeaseExpiryAndOnlyOneConcurrentWinner() throws Exception {
        String slot = runSlot("takeover");
        this.store.loadOrStart(slot, "key-1", "", "owner-1");
        AiTaskCreationStore.SlotView expired = forceLeaseExpiry(slot);
        assertThat(expired.status()).isEqualTo(AiTaskCreationStore.Status.EXPIRED);

        this.redis.opsForHash().put(slot, "leaseUntil", "0");
        AiTaskCreationStore.SlotView expected = this.store.readSlot(slot);
        assertThat(expected.status()).isEqualTo(AiTaskCreationStore.Status.EXPIRED);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<AiTaskCreationStore.TakeoverResult>> futures = new ArrayList<>();
            futures.add(pool.submit(() -> {
                start.await();
                return this.store.takeover(slot, expected, "owner-a", "key-a", "");
            }));
            futures.add(pool.submit(() -> {
                start.await();
                return this.store.takeover(slot, expected, "owner-b", "key-b", "");
            }));
            start.countDown();
            int winners = 0;
            for (Future<AiTaskCreationStore.TakeoverResult> future : futures) {
                if (future.get(5, TimeUnit.SECONDS).takenOver()) {
                    winners++;
                }
            }
            assertThat(winners).as("过期并发接管只有一个赢家").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        AiTaskCreationStore.SlotView afterTakeover = this.store.readSlot(slot);
        assertThat(afterTakeover.epoch()).isEqualTo(2L);
        assertThat(afterTakeover.owner()).isIn("owner-a", "owner-b");
        assertThat(this.store.isTaskIdBound(slot, "owner-1", 1L, 42L, "key-1"))
                .as("旧 owner 迟到 bind 必须失败").isFalse();
        assertThat(this.store.isAborted(slot, "owner-1", 1L, null, "key-1", ""))
                .as("旧 owner 迟到 abort 必须失败").isFalse();
        assertThat(this.store.readSlot(slot).owner()).isEqualTo(afterTakeover.owner());
    }

    @Test
    void bindAndAbortRespectOwnershipAndPendingRules() {
        String unboundSlot = runSlot("abort-unbound");
        this.store.loadOrStart(unboundSlot, "key-1", "", "owner-1");
        assertThat(this.store.isAborted(unboundSlot, "other-owner", 1L, null, "key-1", ""))
                .as("错误 owner 不得清槽").isFalse();
        assertThat(this.redis.hasKey(unboundSlot)).isTrue();
        assertThat(this.store.isUnboundAborted(unboundSlot, "owner-1", 1L, "key-1", ""))
                .as("未绑定槽持有者可清槽").isTrue();
        assertThat(this.redis.hasKey(unboundSlot)).isFalse();

        String slot = runSlot("bind-abort");
        this.store.loadOrStart(slot, "key-1", "", "owner-1");
        assertThat(this.store.isTaskIdBound(slot, "owner-1", 1L, 42L, "key-1")).isTrue();
        Map<Object, Object> canonical = this.redis.opsForHash().entries(slot);
        assertThat(canonical).containsEntry("key", "key-1")
                .containsEntry("target", "42")
                .containsEntry("taskId", "42");
        assertThat(this.store.isTaskIdBound(slot, "owner-1", 1L, 42L, "key-1"))
                .as("同 owner 重复 bind 幂等").isTrue();
        assertThat(this.store.isUnboundAborted(slot, "owner-1", 1L, "key-1", ""))
                .as("已绑定槽不得按未绑定 abort").isFalse();
        assertThat(this.store.isAborted(slot, "owner-1", 1L, 42L, "key-1", "42"))
                .as("当前尝试拥有 canonical 且确定回滚时可清槽").isTrue();
        assertThat(this.redis.hasKey(slot)).isFalse();

        String pendingSlot = runSlot("bind-pending");
        this.store.loadOrStart(pendingSlot, "key-1", "", "owner-1");
        this.store.isTaskIdBound(pendingSlot, "owner-1", 1L, 42L, "key-1");
        AiTaskCreationStore.SlotView expired = forceLeaseExpiry(pendingSlot);
        AiTaskCreationStore.TakeoverResult taken = this.store.takeover(pendingSlot, expired, "owner-2",
                "key-2", "43");
        assertThat(taken.takenOver()).isTrue();
        assertThat(taken.view().key()).isEqualTo("key-1");
        assertThat(taken.view().target()).isEqualTo("42");
        assertThat(taken.view().taskId()).isEqualTo("42");
        assertThat(taken.view().pendingKey()).isEqualTo("key-2");
        assertThat(taken.view().pendingTarget()).isEqualTo("43");
        assertThat(this.store.isAborted(pendingSlot, "owner-2", 2L, 42L, "key-1", "42"))
                .as("pending 尚未提升前禁止 abort 清除既有 canonical").isFalse();
        assertThat(this.store.isPendingClearedAndReleased(pendingSlot, "owner-1", 1L))
                .as("旧 epoch 不得清理新 pending").isFalse();
        assertThat(this.redis.opsForHash().entries(pendingSlot)).containsEntry("pendingKey", "key-2")
                .containsEntry("taskId", "42");
        assertThat(this.store.isPendingClearedAndReleased(pendingSlot, "owner-2", 2L)).isTrue();
        Map<Object, Object> cleared = this.redis.opsForHash().entries(pendingSlot);
        assertThat(cleared).containsEntry("key", "key-1")
                .containsEntry("target", "42")
                .containsEntry("taskId", "42")
                .doesNotContainKeys("pendingKey", "pendingTarget", "owner", "leaseUntil");

        AiTaskCreationStore.SlotView afterClear = this.store.readSlot(pendingSlot);
        assertThat(afterClear.status()).isEqualTo(AiTaskCreationStore.Status.BOUND_EXPIRED);
        assertThat(afterClear.leaseUntil()).isZero();
        AiTaskCreationStore.TakeoverResult second = this.store.takeover(pendingSlot, afterClear, "owner-3",
                "key-3", "43");
        assertThat(second.takenOver()).isTrue();
        assertThat(second.view().epoch()).isEqualTo(3L);
        assertThat(this.store.isTaskIdBound(pendingSlot, "owner-3", 3L, 42L, "key-3")).isTrue();
        Map<Object, Object> promoted = this.redis.opsForHash().entries(pendingSlot);
        assertThat(promoted).containsEntry("key", "key-3")
                .containsEntry("target", "42")
                .containsEntry("taskId", "42")
                .containsEntry("owner", "owner-3")
                .containsEntry("epoch", "3")
                .doesNotContainKeys("pendingKey", "pendingTarget");
    }

    @Test
    void renewExtendsLeaseWithoutExtendingContentTtlAndScheduledLeaseKeepsOwnership() throws Exception {
        String slot = runSlot("renew");
        AiTaskCreationStore.SlotView created = this.store.loadOrStart(slot, "key-1", "", "owner-1");
        long originalLease = created.leaseUntil();
        this.redis.expire(slot, Duration.ofSeconds(120));
        Thread.sleep(30);

        assertThat(this.store.isOwnerLeaseRenewed(slot, "owner-1", 1L)).isTrue();
        AiTaskCreationStore.SlotView renewed = this.store.readSlot(slot);
        assertThat(renewed.leaseUntil()).isGreaterThan(originalLease);
        Long contentTtl = this.redis.getExpire(slot, TimeUnit.SECONDS);
        assertThat(contentTtl).as("owner 续期只延长 leaseUntil，不把内容键续回 26h")
                .isNotNull().isPositive().isLessThanOrEqualTo(120L);
        assertThat(this.store.isOwnerLeaseRenewed(slot, "owner-2", 1L)).isFalse();
        assertThat(this.store.isOwnerLeaseRenewed(slot, "owner-1", 2L)).isFalse();

        String leaseSlot = runSlot("lease-renew");
        AiTaskCreationStore.SlotView leaseView = this.store.loadOrStart(leaseSlot, "key-1", "", "owner-1");
        AiTaskCreationStore.LeaseHandle handle = this.store.startLease(leaseSlot, "owner-1", leaseView.epoch());
        try {
            Thread.sleep(700L);
            AiTaskCreationStore.SlotView after = this.store.readSlot(leaseSlot);
            assertThat(after.status()).as("续租期间不得被接管").isEqualTo(AiTaskCreationStore.Status.BUSY);
            assertThat(after.leaseUntil()).isGreaterThan(leaseView.leaseUntil());
            assertThat(after.owner()).isEqualTo("owner-1");
        } finally {
            handle.close();
        }
    }

    @Test
    void keySlotAndRunSlotAreScopedByIdentityAndFailClosed() {
        String keySlot = AiTaskCreationStore.keySlotKey("idem-key");
        assertThat(keySlot).isEqualTo("ai:task:create:key:{1:101:key:idem-key}");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            assertThat(AiTaskCreationStore.keySlotKey("idem-key"))
                    .isEqualTo("ai:task:create:key:{2:202:key:idem-key}");
            assertThat(AiTaskCreationStore.runSlotKey("r1")).isEqualTo("ai:task:create:{2:202:run:r1}");
        }
        assertThatThrownBy(() -> AiTaskCreationStore.keySlotKey(" "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AiTaskCreationStore.keySlotKey("bad{key"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> {
            try {
                java.lang.reflect.Method clear = RequestContextUtils.class.getDeclaredMethod("clearContext");
                clear.setAccessible(true);
                try (AutoCloseable ignored = (AutoCloseable) clear.invoke(null)) {
                    AiTaskCreationStore.keySlotKey("idem-key");
                }
            } catch (Exception ex) {
                if (ex instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new IllegalStateException(ex);
            }
        }).isInstanceOf(RuntimeException.class);
    }

    @Test
    void waitBudgetIsBoundedAndBackoffHonoursExpiredDeadline() {
        assertThatThrownBy(() -> this.store.ensureWaitBudget(System.nanoTime() - 1L))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThatThrownBy(() -> this.store.waitBeforeRetry(0, System.nanoTime() - 1L))
                .isInstanceOf(AiStateUnavailableException.class);
        long deadline = this.store.newWaitDeadlineNanos();
        assertThat(deadline).isGreaterThan(System.nanoTime());
    }

    @Test
    void invalidNumericFieldsFailClosedWithCause() {
        AiTaskCreationStore.SlotView invalidTaskId = new AiTaskCreationStore.SlotView(
                AiTaskCreationStore.Status.BOUND_ACTIVE, "BOUND_ACTIVE", "key-1", "42", "not-number", "owner-1",
                1L, 1L, "", "");
        assertThatThrownBy(invalidTaskId::taskIdAsLong)
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("taskId")
                .hasCauseInstanceOf(NumberFormatException.class);

        String slot = runSlot("invalid-numeric");
        this.store.loadOrStart(slot, "key-1", "", "owner-1");
        this.redis.opsForHash().put(slot, "epoch", "not-a-number");
        assertThatThrownBy(() -> this.store.readSlot(slot))
                .isInstanceOf(AiStateUnavailableException.class)
                .hasMessageContaining("epoch")
                .hasCauseInstanceOf(NumberFormatException.class);
    }

    @Test
    void activeLeaseHandlesAreCappedAndRejectedExplicitly() {
        ScheduledThreadPoolExecutor capExecutor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "ai-task-creation-capacity-test-");
            thread.setDaemon(true);
            return thread;
        });
        capExecutor.setRemoveOnCancelPolicy(true);
        AiTaskCreationStore capStore = new AiTaskCreationStore(this.redis, new AiProperties(),
                new ConcurrentTaskScheduler(capExecutor), capExecutor, Duration.ofSeconds(15),
                Duration.ofHours(1), Duration.ofSeconds(1), 50L);
        List<AiTaskCreationStore.LeaseHandle> handles = new ArrayList<>();
        try {
            for (int index = 0; index < AiTaskCreationStore.MAX_ACTIVE_LEASE_HANDLES; index++) {
                handles.add(capStore.startLease("slot-capacity", "owner-" + index, 1L));
            }
            assertThatThrownBy(() -> capStore.startLease("slot-capacity", "owner-overflow", 1L))
                    .isInstanceOf(AiStateUnavailableException.class)
                    .hasMessageContaining("capacity");
            AiTaskCreationStore.LeaseHandle first = handles.removeFirst();
            first.close();
            handles.add(capStore.startLease("slot-capacity", "owner-replacement", 1L));
        } finally {
            for (AiTaskCreationStore.LeaseHandle handle : handles) {
                handle.close();
            }
            capStore.destroy();
        }
    }

    private String runSlot(String prefix) {
        String slot = AiTaskCreationStore.runSlotKey(prefix + "-" + UUID.randomUUID());
        this.keys.add(slot);
        return slot;
    }

    private AiTaskCreationStore.SlotView forceLeaseExpiry(String slot) {
        this.redis.opsForHash().put(slot, "leaseUntil", "0");
        return this.store.readSlot(slot);
    }
}
