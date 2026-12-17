package com.example.configmgr.ai.kb;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class CachedKbSourceCloseTest {

    @Test
    void closeWaitsTwoSecondsInterruptsInflightRenewalAndWarnsWhenUnterminated() throws Exception {
        CachedKbSource source = new CachedKbSource(new FakeKbSource(),
                new KbCache(new InMemoryKbCacheStore()), new AiProperties().getKb());
        ScheduledExecutorService scheduler = (ScheduledExecutorService) ReflectionTestUtils.getField(
                source, "leaseScheduler");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        scheduler.execute(() -> {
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
            try (TestLogCapture logs = TestLogCapture.attachTo(CachedKbSource.class)) {
                long begin = System.nanoTime();

                source.close();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("固定 2 秒总预算（Guava 半预算强停）").isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞续约").isTrue();
                assertThat(scheduler.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("kb-cache-lease").contains("leaseScheduler").contains("2000"));
            }
            source.close();
            assertThat(scheduler.isShutdown()).isTrue();
        } finally {
            release.countDown();
            scheduler.shutdownNow();
        }
    }
}
