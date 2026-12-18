package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 心跳 ticker 的生命周期契约：池在构造期创建、首 runner 挂周期任务、末 runner 只取消任务、
 * 销毁时优雅关闭（等在飞 tick 收尾，不打断）。
 *
 * <p>ticker 周期 = {@code max(1s, beatTtl/3)}：本例用 300ms × 3 ⇒ 1s 一拍，门限 10s 足够。
 */
class JobHeartbeatTickerLifecycleTest {

    private static final long JOB_ID = 7L;

    private final FakeJobRedis redis = new FakeJobRedis(Clock.systemUTC());
    private final JobRepository jobRepository = mock(JobRepository.class);

    @BeforeEach
    void jobIsInFlight() {
        JobRepository.CancelState inFlight = mock(JobRepository.CancelState.class);
        when(inFlight.getStatus()).thenReturn(Job.JobStatus.RUNNING);
        when(this.jobRepository.findCancelStateById(anyLong())).thenReturn(Optional.of(inFlight));
    }

    private AppProperties properties() {
        AppProperties properties = new AppProperties();
        properties.getJob().setHeartbeatInterval(Duration.ofMillis(300));
        properties.getJob().getWatchdog().setDeadMultiplier(3);
        return properties;
    }

    @Test
    void stopTickerLetsTheInFlightTickFinishWithoutInterruptingIt() throws Exception {
        CountDownLatch tickStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch tickFinished = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();

        JobHeartbeatRegistry registry = new JobHeartbeatRegistry(this.redis.redis, "redis", properties(),
                this.jobRepository, mock(JobCancellationRegistry.class)) {
            @Override
            void tickOnce() {
                tickStarted.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                } finally {
                    tickFinished.countDown();
                }
            }
        };

        assertThat(registry.isRunnerBegun(JOB_ID)).isTrue();
        assertThat(tickStarted.await(10, TimeUnit.SECONDS)).as("ticker 必须跑出一拍").isTrue();

        CompletableFuture<Void> stopped = CompletableFuture.runAsync(registry::stopTicker);
        assertThatThrownBy(() -> stopped.get(300L, TimeUnit.MILLISECONDS))
                .as("销毁必须等在飞 tick 收尾，而不是把它打断")
                .isInstanceOf(TimeoutException.class);
        assertThat(interrupted).as("优雅停止不得中断在飞的心跳 tick").isFalse();
        assertThat(tickFinished.getCount()).as("在飞 tick 未被释放前不得结束").isEqualTo(1L);

        release.countDown();
        stopped.get(10L, TimeUnit.SECONDS);
        assertThat(tickFinished.getCount()).as("在飞 tick 必须跑完").isEqualTo(0L);
        assertThat(interrupted).as("优雅停止不得中断在飞的心跳 tick").isFalse();
        assertThat(registry.isTickerRunning()).as("销毁后 ticker 不得再报告在跑").isFalse();
    }

    @Test
    void stoppingTheLastRunnerCancelsOnlyThePeriodicTaskAndTheNextRunnerReschedulesIt() throws Exception {
        AtomicInteger ticks = new AtomicInteger();
        CountDownLatch firstTick = new CountDownLatch(1);
        JobHeartbeatRegistry registry = new JobHeartbeatRegistry(this.redis.redis, "redis", properties(),
                this.jobRepository, mock(JobCancellationRegistry.class)) {
            @Override
            void tickOnce() {
                ticks.incrementAndGet();
                firstTick.countDown();
            }
        };
        try {
            assertThat(registry.isRunnerBegun(JOB_ID)).isTrue();
            assertThat(firstTick.await(10, TimeUnit.SECONDS)).as("ticker 必须跑出一拍").isTrue();
            assertThat(registry.isTickerRunning()).isTrue();

            registry.endRunner(JOB_ID);
            assertThat(registry.isTickerRunning()).as("末个 runner 退出后周期任务必须停止").isFalse();
            int ticksAtIdle = ticks.get();
            Thread.sleep(1_500L);
            assertThat(ticks.get()).as("取消周期任务后不得再有心跳 tick").isEqualTo(ticksAtIdle);

            assertThat(registry.isRunnerBegun(JOB_ID)).isTrue();
            assertThat(registry.isTickerRunning()).as("再次登记必须重新调度周期任务").isTrue();
            awaitTicks(ticks, ticksAtIdle + 1);
        } finally {
            registry.stopTicker();
        }
    }

    /**
     * Cluster pipeline 不支持跨 slot/节点时，本实例的心跳续期必须退化为逐条单键 Lua：
     * 异常与畸形结果形状都要为每个 job 依次写 active、beat，键/TTL 与原语义一致。
     */
    @Test
    void pipelineFailureOrShapeMismatchFallsBackToPerKeyGenerationWrites() {
        JobHeartbeatRegistry registry = new JobHeartbeatRegistry(this.redis.redis, "redis", properties(),
                this.jobRepository, mock(JobCancellationRegistry.class));
        String activeKey = JobHeartbeatRegistry.RUNNER_ACTIVE_PREFIX + JOB_ID;
        String beatKey = JobHeartbeatRegistry.BEAT_PREFIX + JOB_ID;
        try {
            assertThat(registry.isRunnerBegun(JOB_ID)).isTrue();

            when(this.redis.redis.executePipelined(any(RedisCallback.class)))
                    .thenThrow(new IllegalStateException("cluster pipeline unsupported"));
            removeBeatKeys(activeKey, beatKey);
            registry.tickOnce();
            assertThat(this.redis.get(activeKey)).as("pipeline 异常后退化为单键 active 写").isNotNull();
            assertThat(this.redis.ttl(activeKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(this.redis.get(beatKey)).as("pipeline 异常后退化为单键 beat 写").isNotNull();
            assertThat(this.redis.ttl(beatKey)).isEqualTo(registry.beatTtl());

            removeBeatKeys(activeKey, beatKey);
            when(this.redis.redis.executePipelined(any(RedisCallback.class))).thenReturn(List.of(1L));
            registry.tickOnce();
            assertThat(this.redis.get(activeKey)).as("畸形结果形状退化为单键 active 写").isNotNull();
            assertThat(this.redis.ttl(activeKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(this.redis.get(beatKey)).as("畸形结果形状退化为单键 beat 写").isNotNull();
            assertThat(this.redis.ttl(beatKey)).isEqualTo(registry.beatTtl());
        } finally {
            registry.stopTicker();
        }
    }

    /**
     * C1：候选构造后 runner 被替换时，退化必须使用候选自带的旧 generation/value；
     * 旧代写被新代 Redis 值拒绝，不得覆盖新 runner，也不得阻止新代后续同代续写。
     */
    @Test
    void pipelineFallbackKeepsGenerationAndValueBoundWhenRunnerIsReplaced() {
        JobHeartbeatRegistry registry = new JobHeartbeatRegistry(this.redis.redis, "redis", properties(),
                this.jobRepository, mock(JobCancellationRegistry.class));
        String activeKey = JobHeartbeatRegistry.RUNNER_ACTIVE_PREFIX + JOB_ID;
        String beatKey = JobHeartbeatRegistry.BEAT_PREFIX + JOB_ID;
        String oldActive = null;
        try {
            assertThat(registry.isRunnerBegun(JOB_ID)).isTrue();
            registry.stopTicker();
            oldActive = this.redis.get(activeKey);
            String oldBeat = this.redis.get(beatKey);
            assertThat(oldActive).isNotNull();
            assertThat(oldBeat).isNotNull();
            String oldPrefix = oldActive.substring(0, oldActive.lastIndexOf('|') + 1);

            when(this.redis.redis.executePipelined(any(RedisCallback.class)))
                    .thenThrow(new IllegalStateException("cluster pipeline unsupported"));
            removeBeatKeys(activeKey, beatKey);
            registry.tickOnce();
            assertThat(this.redis.get(activeKey)).as("稳定同代 fallback 仍按候选 generation 续写")
                    .startsWith(oldPrefix);
            assertThat(this.redis.get(beatKey)).startsWith(oldPrefix);
            assertThat(this.redis.ttl(activeKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(this.redis.ttl(beatKey)).isEqualTo(registry.beatTtl());

            String[] newValues = new String[2];
            AtomicBoolean replaced = new AtomicBoolean();
            when(this.redis.redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> {
                if (replaced.compareAndSet(false, true)) {
                    assertThat(registry.isRunnerBegun(JOB_ID)).isTrue();
                    newValues[0] = this.redis.get(activeKey);
                    newValues[1] = this.redis.get(beatKey);
                }
                throw new IllegalStateException("pipeline failed after generation replacement");
            });
            registry.tickOnce();
            assertThat(newValues[0]).as("替换阶段必须写入新代 active").isNotNull().isNotEqualTo(oldActive);
            assertThat(newValues[1]).isNotNull().isNotEqualTo(oldBeat);
            assertThat(this.redis.get(activeKey))
                    .as("旧候选不得以新 prefix + 旧 value 覆盖新 runner")
                    .isEqualTo(newValues[0]);
            assertThat(this.redis.get(beatKey)).isEqualTo(newValues[1]);
            assertThat(this.redis.ttl(activeKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(this.redis.ttl(beatKey)).isEqualTo(registry.beatTtl());

            String newActivePrefix = newValues[0].substring(0, newValues[0].lastIndexOf('|') + 1);
            when(this.redis.redis.executePipelined(any(RedisCallback.class)))
                    .thenThrow(new IllegalStateException("cluster pipeline unsupported again"));
            registry.tickOnce();
            assertThat(this.redis.get(activeKey)).as("新代后续同代 fallback 仍可续写")
                    .startsWith(newActivePrefix);
            assertThat(this.redis.get(beatKey)).startsWith(newActivePrefix);
            assertThat(this.redis.ttl(activeKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(this.redis.ttl(beatKey)).isEqualTo(registry.beatTtl());
        } finally {
            registry.stopTicker();
        }
    }

    /**
     * C2：候选构造后真实 endRunner 结束 runner，再进入 fallback；旧候选不得把已结束的
     * active/beat 复活为活跃值。同代正常 fallback 对照仍可续写。
     */
    @Test
    void pipelineFallbackDoesNotReviveRunnerAfterEndRunner() {
        JobHeartbeatRegistry registry = new JobHeartbeatRegistry(this.redis.redis, "redis", properties(),
                this.jobRepository, mock(JobCancellationRegistry.class));
        String activeKey = JobHeartbeatRegistry.RUNNER_ACTIVE_PREFIX + JOB_ID;
        String beatKey = JobHeartbeatRegistry.BEAT_PREFIX + JOB_ID;
        try {
            assertThat(registry.isRunnerBegun(JOB_ID)).isTrue();
            registry.stopTicker();
            String oldActive = this.redis.get(activeKey);
            String oldBeat = this.redis.get(beatKey);
            assertThat(oldActive).isNotNull();
            assertThat(oldBeat).isNotNull();
            String oldPrefix = oldActive.substring(0, oldActive.lastIndexOf('|') + 1);

            AtomicInteger pipelineCalls = new AtomicInteger();
            when(this.redis.redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> {
                if (pipelineCalls.getAndIncrement() == 0) {
                    throw new IllegalStateException("heartbeat pipeline unsupported");
                }
                return List.of(1L);
            });
            removeBeatKeys(activeKey, beatKey);
            registry.tickOnce();
            assertThat(this.redis.get(activeKey)).as("同代正常 fallback 仍续写 active").startsWith(oldPrefix);
            assertThat(this.redis.get(beatKey)).startsWith(oldPrefix);
            assertThat(this.redis.ttl(activeKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(this.redis.ttl(beatKey)).isEqualTo(registry.beatTtl());
            assertThat(pipelineCalls.get()).as("同代续期仍进入 host index pipeline").isEqualTo(2);

            AtomicInteger endCalls = new AtomicInteger();
            AtomicBoolean ended = new AtomicBoolean();
            when(this.redis.redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> {
                endCalls.incrementAndGet();
                if (ended.compareAndSet(false, true)) {
                    registry.endRunner(JOB_ID);
                }
                throw new IllegalStateException("heartbeat pipeline failed after endRunner");
            });
            registry.tickOnce();
            String endedActive = this.redis.get(activeKey);
            String endedBeat = this.redis.get(beatKey);
            assertThat(endedActive).as("旧候选不得复活结束后的 active")
                    .isNotNull().startsWith("REVOKED|-1|").isNotEqualTo(oldActive);
            assertThat(endedBeat).as("旧候选不得复活结束后的 beat")
                    .isNotNull().startsWith("REVOKED|-1|").isNotEqualTo(oldBeat);
            assertThat(this.redis.ttl(activeKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(this.redis.ttl(beatKey)).isEqualTo(registry.runnerActiveTtl());
            assertThat(registry.readSharedBeat(JOB_ID, 1_000L).state())
                    .isEqualTo(JobHeartbeatRegistry.SharedBeatState.ABSENT);
            assertThat(endCalls.get()).as("旧候选不得进入 host index pipeline").isEqualTo(1);
        } finally {
            registry.stopTicker();
        }
    }

    private void removeBeatKeys(String activeKey, String beatKey) {
        this.redis.strings.remove(activeKey);
        this.redis.strings.remove(beatKey);
        this.redis.deadlines.remove(activeKey);
        this.redis.deadlines.remove(beatKey);
        this.redis.ttls.remove(activeKey);
        this.redis.ttls.remove(beatKey);
    }

    private static void awaitTicks(AtomicInteger ticks, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline && ticks.get() < expected) {
            Thread.sleep(20L);
        }
        assertThat(ticks.get()).as("重新调度后 ticker 必须继续跑").isGreaterThanOrEqualTo(expected);
    }

    /**
     * 首/末 runner 竞态（复审 Important-1）：登记已经写入活跃集合、排期尚未发生时，末个 runner
     * 退出并取消周期任务。排期决策必须原子地看到空集合，否则会留下没有 runner 的永久周期任务。
     *
     * <p>交错由 {@link LatchingRunnerSet} 受控钉死：`beginRunner` 卡在 `activeRunners.add` 内，
     * 主线程完成 `endRunner`（集合变空、取消决策已执行）后再放行，排期只可能发生在「空集合」之后。
     */
    @Test
    void lastRunnerLeavingBetweenRegistrationAndSchedulingLeavesNoPeriodicTask() throws Exception {
        AtomicInteger ticks = new AtomicInteger();
        JobHeartbeatRegistry registry = new JobHeartbeatRegistry(this.redis.redis, "redis", properties(),
                this.jobRepository, mock(JobCancellationRegistry.class)) {
            @Override
            void tickOnce() {
                ticks.incrementAndGet();
            }
        };
        LatchingRunnerSet runners = new LatchingRunnerSet(JOB_ID);
        ReflectionTestUtils.setField(registry, "activeRunners", runners);

        CompletableFuture<Boolean> begin = CompletableFuture.supplyAsync(() -> registry.isRunnerBegun(JOB_ID));
        assertThat(runners.awaitRegistration()).as("beginRunner 必须先把 runner 登记进活跃集合").isTrue();
        registry.endRunner(JOB_ID);
        assertThat(runners).as("末个 runner 退出后活跃集合必须为空").isEmpty();
        runners.releaseRegistration();
        assertThat(begin.get(10, TimeUnit.SECONDS)).isTrue();

        assertThat(registry.isTickerRunning()).as("无 runner 时不得留下周期任务").isFalse();
        Thread.sleep(1_500L);
        assertThat(ticks.get()).as("无 runner 时不得再有心跳 tick").isZero();

        assertThat(registry.isRunnerBegun(8L)).as("后续真实 runner 必须能重新排期").isTrue();
        assertThat(registry.isTickerRunning()).isTrue();
        registry.endRunner(8L);
        assertThat(registry.isTickerRunning()).as("末个 runner 再次退出后周期任务必须停止").isFalse();
        registry.stopTicker();
    }

    /**
     * 只在目标作业首次登记时卡住 {@code add} 的活跃集合：委托全部状态给真实的并发集合，使
     * {@code endRunner} 的移除、空集判定与随后的取消决策都是真实代码路径。
     */
    private static final class LatchingRunnerSet extends AbstractSet<Long> {

        private final Set<Long> delegate = ConcurrentHashMap.newKeySet();
        private final Long latchingJobId;
        private final AtomicBoolean latchUsed = new AtomicBoolean();
        private final CountDownLatch registered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        private LatchingRunnerSet(Long latchingJobId) {
            this.latchingJobId = latchingJobId;
        }

        @Override
        public boolean add(Long jobId) {
            boolean added = this.delegate.add(jobId);
            if (this.latchingJobId.equals(jobId) && this.latchUsed.compareAndSet(false, true)) {
                this.registered.countDown();
                awaitRelease();
            }
            return added;
        }

        @Override
        public boolean remove(Object jobId) {
            return this.delegate.remove(jobId);
        }

        @Override
        public boolean contains(Object jobId) {
            return this.delegate.contains(jobId);
        }

        @Override
        public Iterator<Long> iterator() {
            return this.delegate.iterator();
        }

        @Override
        public int size() {
            return this.delegate.size();
        }

        private boolean awaitRegistration() throws InterruptedException {
            return this.registered.await(10, TimeUnit.SECONDS);
        }

        private void releaseRegistration() {
            this.release.countDown();
        }

        private void awaitRelease() {
            try {
                this.release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
