package com.example.configmgr.job.service;

import ch.qos.logback.classic.Level;
import com.example.configmgr.common.TestLogCapture;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class JobWatchdogShutdownTest {

    @Test
    void stopIsBoundedInterruptsInflightScanAndWarnsWhenUnterminated() throws Exception {
        CountDownLatch scanStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        JobWatchdog watchdog = watchdog(() -> {
            scanStarted.countDown();
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(10L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                }
            }
        });
        ScheduledExecutorService scheduler = scheduler(watchdog);
        watchdog.start();
        try {
            assertThat(scanStarted.await(5L, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(JobWatchdog.class)) {
                long begin = System.nanoTime();

                watchdog.stop();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("调度器 2 秒总预算（Guava 半预算强停）").isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞扫描").isTrue();
                assertThat(scheduler.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("job-watchdog").contains("scheduler").contains("2000"));
            }
        } finally {
            release.countDown();
            scheduler.shutdownNow();
        }
    }

    @Test
    void cancelRuntimeFailureStillShutsDownSchedulerAndCleansState() {
        assertCancelFailureStillCleans(new IllegalStateException("cancel runtime failure"));
    }

    @Test
    void cancelErrorStillShutsDownSchedulerAndCleansState() {
        assertCancelFailureStillCleans(new AssertionError("cancel error failure"));
    }

    @SuppressWarnings("unchecked")
    private static void assertCancelFailureStillCleans(Throwable failure) {
        JobWatchdog watchdog = watchdog(() -> {
        });
        ScheduledExecutorService scheduler = scheduler(watchdog);
        Set<Long> judgedJobIds = (Set<Long>) ReflectionTestUtils.getField(watchdog, "judgedJobIds");
        Set<Long> failClosedLogged = (Set<Long>) ReflectionTestUtils.getField(watchdog, "failClosedLogged");
        judgedJobIds.add(1L);
        failClosedLogged.add(2L);
        ScheduledFuture<?> scanTask = mock(ScheduledFuture.class);
        doThrow(failure).when(scanTask).cancel(false);
        ReflectionTestUtils.setField(watchdog, "scanTask", scanTask);
        try (TestLogCapture logs = TestLogCapture.attachTo(JobWatchdog.class)) {
            watchdog.stop();

            assertThat(scheduler.isShutdown()).as("取消抛 Error/RuntimeException 后仍须关闭调度器").isTrue();
            assertThat(judgedJobIds).as("判重集合仍须清理").isEmpty();
            assertThat(failClosedLogged).as("fail-closed 告警集合仍须清理").isEmpty();
            assertThat(logs.events(Level.WARN)).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("Job watchdog scan task cancellation failed");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(failure.getClass().getName());
            });
        } finally {
            scheduler.shutdownNow();
        }
    }

    private static JobWatchdog watchdog(ScanBody scanBody) {
        AppProperties properties = new AppProperties();
        properties.getJob().getWatchdog().setScanPeriod(Duration.ofMillis(20));
        return new JobWatchdog(mock(JobRepository.class), mock(JobHeartbeatRegistry.class),
                mock(JobTerminalWriter.class), mock(JobCancellationRegistry.class),
                mock(ValidationIssueRepository.class), properties, Clock.systemUTC()) {
            @Override
            void scan() {
                scanBody.run();
            }
        };
    }

    private static ScheduledExecutorService scheduler(JobWatchdog watchdog) {
        return (ScheduledExecutorService) ReflectionTestUtils.getField(watchdog, "scheduler");
    }

    @FunctionalInterface
    private interface ScanBody {
        void run();
    }
}
