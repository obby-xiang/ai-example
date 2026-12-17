package com.example.configmgr.ai.exec;

import com.alibaba.ttl.threadpool.TtlExecutors;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.session.SessionPurgeRetryRunner;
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;

class AiExecutorConfigContextTest {

    @Test
    void contextClosesPoolsAfterDependentDestroyAndLifecycleOwnsActualBeans() {
        eventsInstance.clear();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(AiExecutorConfig.class, TestConfig.class);
            context.refresh();

            ScheduledExecutorService watchdog =
                    (ScheduledExecutorService) context.getBean("aiStreamWatchdog");
            ScheduledExecutorService cancelPoll =
                    (ScheduledExecutorService) context.getBean("aiCancelPoll");
            ScheduledExecutorService purge =
                    (ScheduledExecutorService) context.getBean("aiSessionPurgeRetryScheduler");
            Object lifecycle = context.getBean("aiScheduledExecutorShutdownLifecycle");
            assertThat(ReflectionTestUtils.getField(lifecycle, "executors"))
                    .as("lifecycle 必须持有现有实际 Bean 实例").isEqualTo(List.of(watchdog, cancelPoll, purge));

            context.close();

            assertThat(eventsInstance).containsExactly("consumer-destroyed:false:false:false");
            assertThat(((ScheduledThreadPoolExecutor) TtlExecutors.unwrap(watchdog)).isShutdown()).isTrue();
            assertThat(((ScheduledThreadPoolExecutor) TtlExecutors.unwrap(cancelPoll)).isShutdown()).isTrue();
            assertThat(((ScheduledThreadPoolExecutor) purge).isShutdown()).isTrue();
        }
        assertThat(beanAnnotation(AiExecutorConfig.class, "aiStreamWatchdog").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(AiExecutorConfig.class, "aiCancelPoll").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(AiExecutorConfig.class, "aiSessionPurgeRetryScheduler").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(AiExecutorConfig.class, "aiScheduledExecutorShutdownLifecycle").destroyMethod())
                .isEqualTo("close");
        assertDependsOn(ResilientChatService.class, "aiScheduledExecutorShutdownLifecycle");
        assertDependsOn(SessionPurgeRetryRunner.class, "aiScheduledExecutorShutdownLifecycle");
    }

    private static void assertDependsOn(Class<?> type, String beanName) {
        DependsOn dependsOn = type.getAnnotation(DependsOn.class);
        assertThat(dependsOn).as(type.getName() + " must depend on " + beanName).isNotNull();
        assertThat(dependsOn.value()).contains(beanName);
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
        AiProperties aiProperties() {
            return new AiProperties();
        }

        @Bean
        List<String> events() {
            return eventsInstance;
        }

        @Bean
        @DependsOn("aiScheduledExecutorShutdownLifecycle")
        LifecycleConsumer lifecycleConsumer(@Qualifier("aiStreamWatchdog") ScheduledExecutorService watchdog,
                                           @Qualifier("aiCancelPoll") ScheduledExecutorService cancelPoll,
                                           @Qualifier("aiSessionPurgeRetryScheduler") ScheduledExecutorService purge,
                                           @Qualifier("aiScheduledExecutorShutdownLifecycle") Object lifecycle,
                                           List<String> events) {
            return new LifecycleConsumer(watchdog, cancelPoll, purge, events);
        }
    }

    private static final List<String> eventsInstance = Collections.synchronizedList(new ArrayList<>());

    @DependsOn("aiScheduledExecutorShutdownLifecycle")
    static class LifecycleConsumer {

        private final ScheduledExecutorService watchdog;

        private final ScheduledExecutorService cancelPoll;

        private final ScheduledExecutorService purge;

        private final List<String> events;

        LifecycleConsumer(ScheduledExecutorService watchdog, ScheduledExecutorService cancelPoll,
                          ScheduledExecutorService purge, List<String> events) {
            this.watchdog = watchdog;
            this.cancelPoll = cancelPoll;
            this.purge = purge;
            this.events = events;
        }

        @PreDestroy
        void destroy() {
            this.events.add("consumer-destroyed:" + this.watchdog.isShutdown() + ":"
                    + this.cancelPoll.isShutdown() + ":" + this.purge.isShutdown());
        }
    }
}
