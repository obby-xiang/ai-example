package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class CancelledRunFinalizerShutdownTest {

    @Test
    @SuppressWarnings("unchecked")
    void fallbackRetryExecutorIsBoundedInterruptsInflightRetryWarnsAndCleansState() throws Exception {
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        CancelledRunFinalizer finalizer = new CancelledRunFinalizer(provider, (Executor) Runnable::run,
                new AiProperties());
        ScheduledExecutorService retryExecutor = (ScheduledExecutorService) ReflectionTestUtils.getField(
                finalizer, "retryExecutor");
        Set<String> inFlight = (Set<String>) ReflectionTestUtils.getField(finalizer, "inFlight");
        Map<String, Object> attempts = (Map<String, Object>) ReflectionTestUtils.getField(finalizer, "attempts");
        inFlight.add("run-in-flight");
        attempts.put("run-in-flight", new Object());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        retryExecutor.execute(() -> {
            started.countDown();
            boolean released = false;
            while (!released) {
                try {
                    released = release.await(10L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                }
            }
        });
        try {
            assertThat(started.await(5L, TimeUnit.SECONDS)).isTrue();
            try (TestLogCapture logs = TestLogCapture.attachTo(CancelledRunFinalizer.class)) {
                long begin = System.nanoTime();

                finalizer.shutdown();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("回退重试调度器 2 秒有界关闭").isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞重试").isTrue();
                assertThat(retryExecutor.isShutdown()).isTrue();
                assertThat(inFlight).isEmpty();
                assertThat(attempts).isEmpty();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("cancel-finalize-retry").contains("retryExecutor").contains("2000"));
            }
        } finally {
            release.countDown();
            retryExecutor.shutdownNow();
        }
    }

    @Test
    void injectedRetryExecutorIsNeverClosed() {
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        ScheduledExecutorService injected = mock(ScheduledExecutorService.class);
        CancelledRunFinalizer finalizer = new CancelledRunFinalizer(provider, (Executor) Runnable::run,
                new AiProperties(), injected);

        finalizer.shutdown();

        verify(injected, never()).shutdown();
        verify(injected, never()).shutdownNow();
    }
}
