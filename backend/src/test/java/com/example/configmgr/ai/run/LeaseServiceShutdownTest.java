package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class LeaseServiceShutdownTest {

    @Test
    void shutdownIsBoundedInterruptsInflightRenewalAndWarns() throws Exception {
        LeaseService service = new LeaseService(mock(StringRedisTemplate.class), new AiProperties());
        ScheduledExecutorService ownExecutor = (ScheduledExecutorService) ReflectionTestUtils.getField(
                service, "ownExecutor");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        ownExecutor.execute(() -> {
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
            try (TestLogCapture logs = TestLogCapture.attachTo(LeaseService.class)) {
                long begin = System.nanoTime();

                service.shutdown();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("自有续租执行器 2 秒有界关闭").isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞续租").isTrue();
                assertThat(ownExecutor.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("lease-renew").contains("ownExecutor").contains("2000"));
            }
        } finally {
            release.countDown();
            ownExecutor.shutdownNow();
        }
    }
}
