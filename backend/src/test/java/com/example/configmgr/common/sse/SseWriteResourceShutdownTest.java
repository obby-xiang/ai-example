package com.example.configmgr.common.sse;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import com.example.configmgr.common.LogRateLimits;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class SseWriteResourceShutdownTest {

    @Test
    void unterminatedPoolsAreBoundedInterruptedAndWarnWithPoolRoleAndBudget() throws Exception {
        SseWriteResource resource = new SseWriteResource();
        CountDownLatch writerStarted = new CountDownLatch(1);
        CountDownLatch schedulerStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean writerInterrupted = new AtomicBoolean();
        AtomicBoolean schedulerInterrupted = new AtomicBoolean();
        resource.writerPool().execute(() -> {
            writerStarted.countDown();
            awaitIgnoringInterrupts(release, writerInterrupted);
        });
        resource.timeoutScheduler().execute(() -> {
            schedulerStarted.countDown();
            awaitIgnoringInterrupts(release, schedulerInterrupted);
        });
        try {
            assertThat(writerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(schedulerStarted.await(5, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(SseWriteResource.class)) {
                long started = System.nanoTime();

                resource.close();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertThat(elapsedMs).as("保留 writer 2s + scheduler 1s 的原预算").isBetween(2_500L, 6_000L);
                assertThat(writerInterrupted).as("写池在预算后半段被强制中断").isTrue();
                assertThat(schedulerInterrupted).as("超时调度器在预算后半段被强制中断").isTrue();
                assertThat(resource.writerPool().isShutdown()).isTrue();
                assertThat(resource.timeoutScheduler().isShutdown()).isTrue();
                List<String> warnings = logs.messages(Level.WARN);
                assertThat(warnings).anySatisfy(message -> assertThat(message)
                        .contains("writerPool").contains("2000"));
                assertThat(warnings).anySatisfy(message -> assertThat(message)
                        .contains("timeoutScheduler").contains("1000"));
            }
        } finally {
            release.countDown();
            resource.writerPool().shutdownNow();
            resource.timeoutScheduler().shutdownNow();
        }
    }

    @Test
    void firstReleaseRuntimeExceptionIsLoggedAndSecondPoolStillClosed() {
        assertWriterFailureStillClosesScheduler(new IllegalStateException("writer runtime failure"));
    }

    @Test
    void firstReleaseErrorIsLoggedAndSecondPoolStillClosed() {
        assertWriterFailureStillClosesScheduler(new AssertionError("writer error failure"));
    }

    @Test
    void bothReleaseFailuresKeepOriginalThrowableWithSuppressed() {
        LogRateLimits.clear();
        IllegalStateException first = new IllegalStateException("writer failure");
        UnsupportedOperationException second = new UnsupportedOperationException("scheduler failure");
        SseWriteResource resource = new SseWriteResource() {
            @Override
            void shutdownWriterPool() {
                throw first;
            }

            @Override
            void shutdownTimeoutScheduler() {
                throw second;
            }
        };
        try (TestLogCapture logs = TestLogCapture.attachTo(SseWriteResource.class)) {
            resource.close();

            assertThat(logs.events(Level.WARN)).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("SSE write resource close failed");
                IThrowableProxy throwable = event.getThrowableProxy();
                assertThat(throwable).isNotNull();
                assertThat(throwable.getClassName()).isEqualTo(IllegalStateException.class.getName());
                assertThat(throwable.getSuppressed()).isNotNull().hasSize(1);
                assertThat(throwable.getSuppressed()[0].getClassName())
                        .isEqualTo(UnsupportedOperationException.class.getName());
            });
        } finally {
            LogRateLimits.clear();
            resource.writerPool().shutdownNow();
            resource.timeoutScheduler().shutdownNow();
        }
    }

    private static void assertWriterFailureStillClosesScheduler(Throwable failure) {
        LogRateLimits.clear();
        SseWriteResource resource = new SseWriteResource() {
            @Override
            void shutdownWriterPool() {
                if (failure instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw (Error) failure;
            }
        };
        try (TestLogCapture logs = TestLogCapture.attachTo(SseWriteResource.class)) {
            resource.close();

            assertThat(resource.timeoutScheduler().isShutdown()).as("第一项失败不得阻断第二项释放").isTrue();
            List<ILoggingEvent> warnings = logs.events(Level.WARN);
            assertThat(warnings).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("SSE write resource close failed");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getClassName()).isEqualTo(failure.getClass().getName());
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo(failure.getMessage());
            });
        } finally {
            LogRateLimits.clear();
            resource.writerPool().shutdownNow();
            resource.timeoutScheduler().shutdownNow();
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch release, AtomicBoolean interrupted) {
        boolean released = false;
        while (!released) {
            try {
                released = release.await(10L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                interrupted.set(true);
            }
        }
    }
}
