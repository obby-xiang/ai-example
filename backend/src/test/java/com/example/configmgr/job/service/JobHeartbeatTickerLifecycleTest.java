package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.AbstractSet;
import java.util.Iterator;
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

        assertThat(registry.beginRunner(JOB_ID)).isTrue();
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
            assertThat(registry.beginRunner(JOB_ID)).isTrue();
            assertThat(firstTick.await(10, TimeUnit.SECONDS)).as("ticker 必须跑出一拍").isTrue();
            assertThat(registry.isTickerRunning()).isTrue();

            registry.endRunner(JOB_ID);
            assertThat(registry.isTickerRunning()).as("末个 runner 退出后周期任务必须停止").isFalse();
            int ticksAtIdle = ticks.get();
            Thread.sleep(1_500L);
            assertThat(ticks.get()).as("取消周期任务后不得再有心跳 tick").isEqualTo(ticksAtIdle);

            assertThat(registry.beginRunner(JOB_ID)).isTrue();
            assertThat(registry.isTickerRunning()).as("再次登记必须重新调度周期任务").isTrue();
            awaitTicks(ticks, ticksAtIdle + 1);
        } finally {
            registry.stopTicker();
        }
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

        CompletableFuture<Boolean> begin = CompletableFuture.supplyAsync(() -> registry.beginRunner(JOB_ID));
        assertThat(runners.awaitRegistration()).as("beginRunner 必须先把 runner 登记进活跃集合").isTrue();
        registry.endRunner(JOB_ID);
        assertThat(runners).as("末个 runner 退出后活跃集合必须为空").isEmpty();
        runners.releaseRegistration();
        assertThat(begin.get(10, TimeUnit.SECONDS)).isTrue();

        assertThat(registry.isTickerRunning()).as("无 runner 时不得留下周期任务").isFalse();
        Thread.sleep(1_500L);
        assertThat(ticks.get()).as("无 runner 时不得再有心跳 tick").isZero();

        assertThat(registry.beginRunner(8L)).as("后续真实 runner 必须能重新排期").isTrue();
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
