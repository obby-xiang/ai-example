package com.example.configmgr.task.config;

import com.example.configmgr.task.service.RedisTaskEventBus;
import jakarta.annotation.PreDestroy;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class TaskEventDispatchContextTest {

    @Test
    void contextClosesNativePoolsAfterDependentDestroyAndLifecycleOwnsActualPools() {
        eventsInstance.clear();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(TaskEventDispatchConfig.class, TestConfig.class);
            context.refresh();

            ThreadPoolExecutor dispatch =
                    context.getBean(TaskEventDispatchConfig.DISPATCH_EXECUTOR_BEAN, ThreadPoolExecutor.class);
            ThreadPoolExecutor subscription =
                    context.getBean(TaskEventDispatchConfig.SUBSCRIPTION_EXECUTOR_BEAN, ThreadPoolExecutor.class);
            assertThat(dispatch.getCorePoolSize()).isEqualTo(2);
            assertThat(dispatch.getMaximumPoolSize()).isEqualTo(4);
            assertThat(dispatch.getQueue()).isInstanceOf(LinkedBlockingQueue.class);
            assertThat(dispatch.getQueue().remainingCapacity()).isEqualTo(256);
            assertThat(dispatch.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(60L);
            assertThat(dispatch.allowsCoreThreadTimeOut()).isFalse();
            assertThat(dispatch.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            assertThat(subscription.getCorePoolSize()).isEqualTo(1);
            assertThat(subscription.getMaximumPoolSize()).isEqualTo(2);
            assertThat(subscription.getQueue().remainingCapacity()).isEqualTo(64);
            assertThat(subscription.getKeepAliveTime(TimeUnit.SECONDS)).isEqualTo(60L);
            assertThat(subscription.allowsCoreThreadTimeOut()).isFalse();
            assertThat(subscription.getRejectedExecutionHandler())
                    .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
            Object lifecycle = context.getBean("taskEventExecutorShutdownLifecycle");
            assertThat(ReflectionTestUtils.getField(lifecycle, "executors"))
                    .as("lifecycle 必须持有两个原生池实例")
                    .isEqualTo(List.of(dispatch, subscription));

            context.close();

            assertThat(eventsInstance).containsExactly("consumer-destroyed:false:false");
            assertThat(dispatch.isShutdown()).isTrue();
            assertThat(subscription.isShutdown()).isTrue();
        }
        assertThat(beanAnnotation(TaskEventDispatchConfig.class, "taskEventDispatchExecutor").destroyMethod())
                .isEmpty();
        assertThat(beanAnnotation(TaskEventDispatchConfig.class, "taskEventSubscriptionExecutor").destroyMethod())
                .isEmpty();
        assertThat(beanAnnotation(TaskEventDispatchConfig.class, "taskEventExecutorShutdownLifecycle").destroyMethod())
                .isEqualTo("close");
        DependsOn dependsOn = RedisTaskEventBus.class.getAnnotation(DependsOn.class);
        assertThat(dependsOn).isNotNull();
        assertThat(dependsOn.value()).contains("taskEventExecutorShutdownLifecycle");
    }

    @Test
    void contextCloseIsIdempotentForPools() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(TaskEventDispatchConfig.class);
            context.refresh();
            ThreadPoolExecutor dispatch =
                    context.getBean(TaskEventDispatchConfig.DISPATCH_EXECUTOR_BEAN, ThreadPoolExecutor.class);
            context.close();
            context.close();
            assertThat(dispatch.isShutdown()).isTrue();
        }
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

        @Bean
        @DependsOn("taskEventExecutorShutdownLifecycle")
        LifecycleConsumer lifecycleConsumer(
                @Qualifier(TaskEventDispatchConfig.DISPATCH_EXECUTOR_BEAN) ThreadPoolExecutor dispatch,
                @Qualifier(TaskEventDispatchConfig.SUBSCRIPTION_EXECUTOR_BEAN) ThreadPoolExecutor subscription,
                @Qualifier("taskEventExecutorShutdownLifecycle") Object lifecycle,
                List<String> events) {
            return new LifecycleConsumer(dispatch, subscription, events);
        }

        @Bean
        List<String> events() {
            return eventsInstance;
        }
    }

    private static final List<String> eventsInstance = Collections.synchronizedList(new ArrayList<>());

    @DependsOn("taskEventExecutorShutdownLifecycle")
    static class LifecycleConsumer {

        private final ThreadPoolExecutor dispatch;

        private final ThreadPoolExecutor subscription;

        private final List<String> events;

        LifecycleConsumer(ThreadPoolExecutor dispatch, ThreadPoolExecutor subscription,
                          List<String> events) {
            this.dispatch = dispatch;
            this.subscription = subscription;
            this.events = events;
        }

        @PreDestroy
        void destroy() {
            this.events.add("consumer-destroyed:" + this.dispatch.isShutdown()
                    + ":" + this.subscription.isShutdown());
        }
    }
}
