package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class StartupResumeRunnerShutdownTest {

    @Test
    void destroyRuntimeSweepIsBoundedInterruptsInflightSweepAndWarns() throws Exception {
        AiProperties properties = new AiProperties();
        properties.getResume().setOnStartup(true);
        StartupResumeRunner runner = new StartupResumeRunner(mock(ResumeService.class), mock(RunStore.class),
                properties, mock(AiAvailability.class));
        ScheduledExecutorService sweepExecutor = (ScheduledExecutorService) ReflectionTestUtils.getField(
                runner, "sweepExecutor");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        sweepExecutor.execute(() -> {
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
            try (TestLogCapture logs = TestLogCapture.attachTo(StartupResumeRunner.class)) {
                long begin = System.nanoTime();

                runner.destroyRuntimeSweep();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("自有扫描执行器 2 秒有界关闭").isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞扫描").isTrue();
                assertThat(sweepExecutor.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("startup-resume-sweep").contains("sweepExecutor").contains("2000"));
            }
        } finally {
            release.countDown();
            sweepExecutor.shutdownNow();
        }
    }

    @Test
    void sharedRecoveryWorkQueueIsNeverClosedByRunnerShutdown() {
        AiProperties properties = new AiProperties();
        properties.getResume().setOnStartup(false);
        properties.getResume().setRuntimeSweepEnabled(false);
        StartupResumeRunner runner = new StartupResumeRunner(mock(ResumeService.class), mock(RunStore.class),
                properties, mock(AiAvailability.class));
        com.example.configmgr.ai.recovery.RecoveryWorkQueue queue =
                mock(com.example.configmgr.ai.recovery.RecoveryWorkQueue.class);
        runner.setRecoveryWorkQueueForTest(queue);

        runner.destroyRuntimeSweep();

        verify(queue, never()).stop();
    }
}
