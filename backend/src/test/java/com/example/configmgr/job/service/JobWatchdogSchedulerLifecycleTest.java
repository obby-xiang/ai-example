package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 看门狗调度器的生命周期契约：{@code start} 只挂周期任务；{@code stop} 优雅关闭（等在飞扫描收尾、
 * 不打断）并保持幂等。
 */
class JobWatchdogSchedulerLifecycleTest {

    private final AppProperties properties = scanEvery200Millis();

    private static AppProperties scanEvery200Millis() {
        AppProperties properties = new AppProperties();
        properties.getJob().getWatchdog().setScanPeriod(Duration.ofMillis(200));
        return properties;
    }

    private JobWatchdog watchdog(ScanBody scanBody) {
        return new JobWatchdog(mock(JobRepository.class), mock(JobHeartbeatRegistry.class),
                mock(JobTerminalWriter.class), mock(JobCancellationRegistry.class),
                mock(ValidationIssueRepository.class), this.properties, Clock.systemUTC()) {
            @Override
            void scan() {
                scanBody.run();
            }
        };
    }

    @FunctionalInterface
    private interface ScanBody {
        void run();
    }

    @Test
    void stopLetsTheInFlightScanFinishWithoutInterruptingIt() throws Exception {
        CountDownLatch scanStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch scanFinished = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        JobWatchdog watchdog = watchdog(() -> {
            scanStarted.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            } finally {
                scanFinished.countDown();
            }
        });

        watchdog.start();
        assertThat(scanStarted.await(10, TimeUnit.SECONDS)).as("看门狗必须跑出一拍").isTrue();

        CompletableFuture<Void> stopped = CompletableFuture.runAsync(watchdog::stop);
        assertThatThrownBy(() -> stopped.get(300L, TimeUnit.MILLISECONDS))
                .as("停止必须等在飞扫描收尾，而不是把它打断")
                .isInstanceOf(TimeoutException.class);
        assertThat(interrupted).as("优雅停止不得中断在飞的扫描").isFalse();
        assertThat(scanFinished.getCount()).as("在飞扫描未被释放前不得结束").isEqualTo(1L);

        release.countDown();
        stopped.get(10L, TimeUnit.SECONDS);
        assertThat(scanFinished.getCount()).as("在飞扫描必须跑完").isEqualTo(0L);
        assertThat(interrupted).as("优雅停止不得中断在飞的扫描").isFalse();
    }

    @Test
    void startSchedulesPeriodicScansAndStopIsIdempotent() throws Exception {
        AtomicInteger scans = new AtomicInteger();
        CountDownLatch twoScans = new CountDownLatch(2);
        JobWatchdog watchdog = watchdog(() -> {
            scans.incrementAndGet();
            twoScans.countDown();
        });

        watchdog.start();
        assertThat(twoScans.await(10, TimeUnit.SECONDS)).as("扫描必须按周期反复执行").isTrue();

        watchdog.stop();
        watchdog.stop();

        int scansAtStop = scans.get();
        Thread.sleep(1_000L);
        assertThat(scans.get()).as("停止后不得再扫描").isEqualTo(scansAtStop);
    }
}
