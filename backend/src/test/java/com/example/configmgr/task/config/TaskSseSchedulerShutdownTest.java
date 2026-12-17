package com.example.configmgr.task.config;

import ch.qos.logback.classic.Level;
import com.alibaba.ttl.threadpool.TtlExecutors;
import com.example.configmgr.common.TestLogCapture;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class TaskSseSchedulerShutdownTest {

    @Test
    void lifecycleCloseIsBoundedInterruptsInflightTaskAndWarnsWhenUnterminated() throws Exception {
        TaskSseSchedulerConfig.TaskEventSchedulerLifecycle lifecycle =
                new TaskSseSchedulerConfig().taskEventSchedulerLifecycle();
        ScheduledThreadPoolExecutor raw =
                (ScheduledThreadPoolExecutor) TtlExecutors.unwrap(lifecycle.scheduler());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        raw.execute(() -> {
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
            try (TestLogCapture logs = TestLogCapture.attachTo(TaskSseSchedulerConfig.class)) {
                long begin = System.nanoTime();

                lifecycle.close();

                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                assertThat(elapsedMs).as("任务事件调度器 2 秒总预算（Guava 半预算强停）")
                        .isBetween(1_500L, 4_500L);
                assertThat(interrupted).as("超时后强制中断在飞任务").isTrue();
                assertThat(raw.isShutdown()).isTrue();
                assertThat(logs.messages(Level.WARN)).anySatisfy(message -> assertThat(message)
                        .contains("task-sse-event").contains("scheduler").contains("2000"));
            }
        } finally {
            release.countDown();
            raw.shutdownNow();
        }
    }
}
