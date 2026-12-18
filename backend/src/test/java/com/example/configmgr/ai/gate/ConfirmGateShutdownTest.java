package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.recovery.RecoveryChain;
import com.example.configmgr.ai.recovery.RecoveryShutdownClock;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.recovery.RecoveryWorkShutdownLifecycle;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ConfirmGateShutdownTest {

    @Test
    void confirmGateIsLightweightAndDoesNotOwnSchedulers() {
        ConfirmGate gate = new ConfirmGate(mock(RunStore.class), mock(RunRegistry.class), new AiProperties(),
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class), List.of());
        assertThat(gate.pendingGates()).isZero();
        for (java.lang.reflect.Field field : ConfirmGate.class.getDeclaredFields()) {
            assertThat(field.getName()).as("时间型重试已迁移到共享 recovery work，不再保留本地重试池字段")
                    .doesNotContain("retryExecutor");
        }
    }

    @Test
    void recoveryWorkShutdownLifecycleUsesSingleMonotonicFiveSecondBudget() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        pool.execute(() -> {
            started.countDown();
            boolean done = false;
            while (!done) {
                try {
                    done = release.await(10L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ex) {
                    interrupted.set(true);
                }
            }
        });
        try {
            assertThat(started.await(5L, TimeUnit.SECONDS)).isTrue();
            RecoveryShutdownClock clock = new RecoveryShutdownClock(Duration.ofSeconds(5));
            RecoveryWorkShutdownLifecycle lifecycle = new RecoveryWorkShutdownLifecycle(List.of(pool), clock);
            long begin = System.nanoTime();
            lifecycle.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            assertThat(elapsedMs).isBetween(2_000L, 6_000L);
            assertThat(interrupted).isTrue();
            assertThat(pool.isShutdown()).isTrue();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
