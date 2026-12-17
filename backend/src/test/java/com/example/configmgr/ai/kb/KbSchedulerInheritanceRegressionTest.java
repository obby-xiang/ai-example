package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;

class KbSchedulerInheritanceRegressionTest {

    @Test
    void kbSchedulerUsesNativeExecutorAndSpringConcurrentTaskSchedulerAdapter() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(KbSchedulerConfig.class, TestConfig.class);
            context.refresh();

            Object nativeExecutor = context.getBean("kbRefreshExecutor");
            Object adapter = context.getBean("kbRefreshScheduler");
            assertThat(nativeExecutor).isInstanceOf(ScheduledThreadPoolExecutor.class);
            assertThat(nativeExecutor.getClass()).isEqualTo(ScheduledThreadPoolExecutor.class);
            assertThat(ThreadPoolTaskScheduler.class.isAssignableFrom(nativeExecutor.getClass())).isFalse();
            assertThat(adapter).isInstanceOf(ConcurrentTaskScheduler.class);
            assertThat(ThreadPoolTaskScheduler.class.isAssignableFrom(adapter.getClass())).isFalse();
            ConcurrentTaskScheduler scheduler = (ConcurrentTaskScheduler) adapter;
            assertThat(scheduler.getConcurrentExecutor()).isSameAs(nativeExecutor);
            Object lifecycle = context.getBean("kbRefreshExecutorShutdownLifecycle");
            assertThat(ReflectionTestUtils.getField(lifecycle, "executors"))
                    .isEqualTo(List.of(nativeExecutor));
        }
    }

    @Configuration
    static class TestConfig {

        @Bean("aiTaskDecorator")
        TaskDecorator aiTaskDecorator() {
            return runnable -> runnable;
        }
    }
}
