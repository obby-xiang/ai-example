package com.example.configmgr.ai.gate;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class ConfirmGateShutdownTest {

    @Test
    void fallbackRetryExecutorIsBoundedInterruptsInflightRetryAndWarns() throws Exception {
        ConfirmGate gate = new ConfirmGate(mock(RunStore.class), mock(RunRegistry.class), new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of());
        ScheduledExecutorService retryExecutor = (ScheduledExecutorService) ReflectionTestUtils.getField(
                gate, "retryExecutor");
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
            try (TestLogCapture logs = TestLogCapture.attachTo(ConfirmGate.class)) {
                long begin = System.nanoTime();

                gate.shutdown();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("回退重试调度器 1 秒总预算（Guava 半预算强停）")
                        .isBetween(700L, 3_000L);
                assertThat(interrupted).as("超时后强制中断在飞重试").isTrue();
                assertThat(retryExecutor.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("confirm-gate-retry").contains("retryExecutor").contains("1000"));
            }
        } finally {
            release.countDown();
            retryExecutor.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void injectedRetryExecutorIsNeverClosed() {
        ScheduledExecutorService injected = mock(ScheduledExecutorService.class);
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        ConfirmGate gate = new ConfirmGate(mock(RunStore.class), mock(RunRegistry.class), new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of(), provider,
                mock(Executor.class), mock(LeaseService.class), injected);

        gate.shutdown();

        verify(injected, never()).shutdown();
        verify(injected, never()).shutdownNow();
    }
}
