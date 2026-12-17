package com.example.configmgr.common;

import ch.qos.logback.classic.Level;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExecutorShutdownLifecycleTest {

    @Test
    void closesExecutorsInListOrder() throws Exception {
        ExecutorService first = terminatedExecutor();
        ExecutorService second = terminatedExecutor();
        ExecutorService third = terminatedExecutor();
        ExecutorShutdownLifecycle lifecycle = new ExecutorShutdownLifecycle(
                List.of(first, second, third), Duration.ofSeconds(2));

        lifecycle.close();

        InOrder order = inOrder(first, second, third);
        order.verify(first).shutdown();
        order.verify(second).shutdown();
        order.verify(third).shutdown();
    }

    @Test
    void sharedBudgetIsNotPerPoolAndZeroRemainingStillClosesRemainingPools() throws Exception {
        ExecutorService blocking = singleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        blocking.execute(() -> {
            started.countDown();
            awaitIgnoringInterrupts(release, interrupted);
        });
        ExecutorService second = neverTerminatingExecutor();
        ExecutorService third = neverTerminatingExecutor();
        ExecutorShutdownLifecycle lifecycle = new ExecutorShutdownLifecycle(
                List.of(blocking, second, third), Duration.ofMillis(500));
        try {
            assertThat(started.await(5L, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(ExecutorShutdownLifecycle.class)) {
                long begin = System.nanoTime();

                lifecycle.close();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("整个 lifecycle 共享 500ms，不退化为 3×500ms")
                        .isBetween(350L, 1_200L);
                assertThat(interrupted).as("首池耗尽预算后被强制中断").isTrue();
                assertThat(blocking.isShutdown()).isTrue();
                verify(second).shutdown();
                verify(second).shutdownNow();
                verify(third).shutdown();
                verify(third).shutdownNow();
                List<String> warnings = logs.messages(Level.WARN);
                assertThat(warnings).hasSize(3);
                assertThat(warnings).anySatisfy(message -> assertThat(message)
                        .contains("poolIndex=0").contains("remainingBudgetMs="));
                assertThat(warnings).anySatisfy(message -> assertThat(message)
                        .contains("poolIndex=2").contains("remainingBudgetMs=0"));
            }
        } finally {
            release.countDown();
            blocking.shutdownNow();
            blocking.awaitTermination(2L, TimeUnit.SECONDS);
        }
    }

    @Test
    void naturalCompletionWithinBudgetEndsWithoutForcedShutdownOrWarn() throws Exception {
        ExecutorService executor = singleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        executor.execute(() -> {
            started.countDown();
            try {
                Thread.sleep(80L);
            } catch (InterruptedException ex) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            } finally {
                finished.countDown();
            }
        });
        ExecutorShutdownLifecycle lifecycle = new ExecutorShutdownLifecycle(
                List.of(executor), Duration.ofSeconds(2));
        try {
            assertThat(started.await(5L, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(ExecutorShutdownLifecycle.class)) {
                long begin = System.nanoTime();

                lifecycle.close();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("预算内自然收尾应立即返回").isLessThan(1_000L);
                assertThat(finished.getCount()).isZero();
                assertThat(interrupted).isFalse();
                assertThat(executor.isTerminated()).isTrue();
                assertThat(logs.messages(Level.WARN)).isEmpty();
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void firstRuntimeFailureStillReleasesRemainingAndSuppressesLaterFailures() throws Exception {
        IllegalStateException primary = new IllegalStateException("first pool shutdown failure");
        UnsupportedOperationException secondary = new UnsupportedOperationException("second pool failure");
        assertFirstFailureStillReleases(primary, secondary);
    }

    @Test
    void firstErrorStillReleasesRemainingAndSuppressesLaterFailures() throws Exception {
        AssertionError primary = new AssertionError("first pool error failure");
        UnsupportedOperationException secondary = new UnsupportedOperationException("second pool failure");
        assertFirstFailureStillReleases(primary, secondary);
    }

    private static void assertFirstFailureStillReleases(Throwable primary, Throwable secondary) throws Exception {
        ExecutorService first = mock(ExecutorService.class);
        ExecutorService second = mock(ExecutorService.class);
        ExecutorService third = terminatedExecutor();
        doThrow(primary).when(first).shutdown();
        doThrow(secondary).when(second).shutdown();
        ExecutorShutdownLifecycle lifecycle = new ExecutorShutdownLifecycle(
                List.of(first, second, third), Duration.ofSeconds(2));

        assertThatThrownBy(lifecycle::close).isSameAs(primary);

        assertThat(primary.getSuppressed()).containsExactly(secondary);
        verify(third).shutdown();
        verify(third).awaitTermination(anyLong(), any(TimeUnit.class));
    }

    @Test
    void closeIsIdempotent() throws Exception {
        ExecutorService executor = terminatedExecutor();
        ExecutorShutdownLifecycle lifecycle = new ExecutorShutdownLifecycle(
                List.of(executor), Duration.ofSeconds(2));

        lifecycle.close();
        lifecycle.close();

        verify(executor, times(1)).shutdown();
        verify(executor, never()).shutdownNow();
    }

    @Test
    void closerInterruptFlagIsRestoredWhenInterruptedDuringWait() throws Exception {
        ExecutorService blocking = singleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean taskInterrupted = new AtomicBoolean();
        blocking.execute(() -> {
            started.countDown();
            awaitIgnoringInterrupts(release, taskInterrupted);
        });
        ExecutorShutdownLifecycle lifecycle = new ExecutorShutdownLifecycle(
                List.of(blocking), Duration.ofSeconds(2));
        AtomicBoolean closerInterrupted = new AtomicBoolean();
        Thread closer = new Thread(() -> {
            lifecycle.close();
            closerInterrupted.set(Thread.currentThread().isInterrupted());
        }, "lifecycle-closer-test");
        try {
            assertThat(started.await(5L, TimeUnit.SECONDS)).isTrue();
            closer.start();
            Thread.sleep(150L);
            closer.interrupt();
            closer.join(3_000L);

            assertThat(closer.isAlive()).as("中断应使有界关闭尽快返回").isFalse();
            assertThat(closerInterrupted).as("Guava 关闭流程必须恢复调用线程的中断标记").isTrue();
            assertThat(blocking.isShutdown()).isTrue();
        } finally {
            release.countDown();
            blocking.shutdownNow();
            closer.join(1_000L);
        }
    }

    private static ExecutorService terminatedExecutor() throws Exception {
        ExecutorService executor = mock(ExecutorService.class);
        when(executor.awaitTermination(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(executor.isTerminated()).thenReturn(true);
        return executor;
    }

    private static ExecutorService neverTerminatingExecutor() throws Exception {
        ExecutorService executor = mock(ExecutorService.class);
        when(executor.awaitTermination(anyLong(), any(TimeUnit.class))).thenReturn(false);
        when(executor.isTerminated()).thenReturn(false);
        return executor;
    }

    private static ExecutorService singleThreadExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "executor-lifecycle-test");
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void awaitIgnoringInterrupts(CountDownLatch release, AtomicBoolean interrupted) {
        boolean released = false;
        List<Throwable> ignored = new ArrayList<>();
        while (!released) {
            try {
                released = release.await(10L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                ignored.add(ex);
                interrupted.set(true);
            }
        }
    }
}
