package com.example.configmgr.ai.kb;

import jakarta.annotation.PreDestroy;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class KbSchedulerConfigContextTest {

    @Test
    void contextClosesNativePoolAfterDependentDestroyAndLifecycleOwnsActualPool() {
        eventsInstance.clear();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(KbSchedulerConfig.class, TestConfig.class);
            context.refresh();

            ScheduledThreadPoolExecutor executor =
                    context.getBean("kbRefreshExecutor", ScheduledThreadPoolExecutor.class);
            ConcurrentTaskScheduler scheduler =
                    context.getBean("kbRefreshScheduler", ConcurrentTaskScheduler.class);
            assertThat(scheduler.getConcurrentExecutor()).isSameAs(executor);
            assertThat(executor.getCorePoolSize()).isEqualTo(1);
            assertThat(executor.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(60L);
            assertThat(executor.allowsCoreThreadTimeOut()).isTrue();
            assertThat(executor.getRemoveOnCancelPolicy()).isTrue();
            assertThat(executor.getExecuteExistingDelayedTasksAfterShutdownPolicy()).isFalse();
            assertThat(executor.getContinueExistingPeriodicTasksAfterShutdownPolicy()).isFalse();
            Object lifecycle = context.getBean("kbRefreshExecutorShutdownLifecycle");
            assertThat(ReflectionTestUtils.getField(lifecycle, "executors"))
                    .as("lifecycle 必须持有 kbRefreshExecutor 原生池")
                    .isEqualTo(List.of(executor));

            context.close();

            assertThat(eventsInstance).containsExactly("consumer-destroyed:false");
            assertThat(executor.isShutdown()).isTrue();
        }
        assertThat(beanAnnotation(KbSchedulerConfig.class, "kbRefreshExecutor").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(KbSchedulerConfig.class, "kbRefreshScheduler").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(KbSchedulerConfig.class, "kbRefreshExecutorShutdownLifecycle").destroyMethod())
                .isEqualTo("close");
        assertThat(KbService.class.getAnnotation(DependsOn.class)).isNotNull();
        assertThat(KbService.class.getAnnotation(DependsOn.class).value())
                .contains("kbRefreshExecutorShutdownLifecycle");
    }

    private static Bean beanAnnotation(Class<?> type, String methodName) {
        return Arrays.stream(type.getDeclaredMethods())
                .filter(method -> method.getName().equals(methodName))
                .findFirst()
                .orElseThrow()
                .getAnnotation(Bean.class);
    }

    @Configuration
    static class TestConfig {

        @Bean("aiTaskDecorator")
        TaskDecorator aiTaskDecorator() {
            return runnable -> runnable;
        }

        @Bean
        List<String> events() {
            return eventsInstance;
        }

        @Bean
        @DependsOn("kbRefreshExecutorShutdownLifecycle")
        LifecycleConsumer lifecycleConsumer(
                @Qualifier("kbRefreshExecutor") ScheduledThreadPoolExecutor kbRefreshExecutor,
                @Qualifier("kbRefreshExecutorShutdownLifecycle") Object lifecycle,
                List<String> events) {
            return new LifecycleConsumer(kbRefreshExecutor, events);
        }
    }

    private static final List<String> eventsInstance = Collections.synchronizedList(new ArrayList<>());

    @DependsOn("kbRefreshExecutorShutdownLifecycle")
    static class LifecycleConsumer {

        private final ScheduledThreadPoolExecutor kbRefreshExecutor;

        private final List<String> events;

        LifecycleConsumer(ScheduledThreadPoolExecutor kbRefreshExecutor, List<String> events) {
            this.kbRefreshExecutor = kbRefreshExecutor;
            this.events = events;
        }

        @PreDestroy
        void destroy() {
            this.events.add("consumer-destroyed:" + this.kbRefreshExecutor.isShutdown());
        }
    }
}
