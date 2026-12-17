package com.example.configmgr.ai.gate;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class SpToolCallingManagerShutdownTest {

    @Test
    void fallbackToolTimeoutExecutorIsBoundedInterruptsInflightTaskAndWarns() throws Exception {
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(
                mock(RunStore.class), mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), new ToolActivityBeacon(), mock(CancellationRegistry.class),
                new ToolResultLimiter(new AiProperties()), List.of());
        ExecutorService executor = (ExecutorService) ReflectionTestUtils.getField(manager, "toolTimeoutExecutor");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        executor.execute(() -> {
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
            try (TestLogCapture logs = TestLogCapture.attachTo(SpToolCallingManager.class)) {
                long begin = System.nanoTime();

                manager.shutdown();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("回退工具超时池 2 秒总预算（Guava 半预算强停）")
                        .isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞工具调用").isTrue();
                assertThat(executor.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("aiToolTimeoutExecutor").contains("toolTimeoutExecutor").contains("2000"));
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void injectedToolTimeoutExecutorIsNeverClosed() {
        ExecutorService injected = mock(ExecutorService.class);
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(
                mock(RunStore.class), mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), new ToolActivityBeacon(), mock(CancellationRegistry.class),
                new ToolResultLimiter(new AiProperties()), List.of(), null, null, null, null,
                new AiProperties(), injected);

        manager.shutdown();

        verify(injected, never()).shutdown();
        verify(injected, never()).shutdownNow();
    }
}
