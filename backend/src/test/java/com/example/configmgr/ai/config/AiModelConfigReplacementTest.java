package com.example.configmgr.ai.config;

import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancelledRunFinalizer;
import com.example.configmgr.ai.run.ResumeNotifyListener;
import com.example.configmgr.ai.run.StartupResumeRunner;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.advisor.api.BaseChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiModelConfigReplacementTest {

    @Test
    void replacementBeansAreHeldByIdentityAndClosedExactlyOnceByLifecycle() {
        eventsInstance.clear();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(ReplacementConfig.class, AiModelConfig.class);
            context.refresh();

            ExecutorService toolTimeout =
                    context.getBean("aiToolTimeoutExecutor", ExecutorService.class);
            ScheduledExecutorService resumeLeaseRetry =
                    context.getBean("aiResumeLeaseRetryScheduler", ScheduledExecutorService.class);
            ScheduledExecutorService cancelFinalizeRetry =
                    context.getBean("aiCancelFinalizeRetryScheduler", ScheduledExecutorService.class);
            assertThat(toolTimeout).isSameAs(ReplacementConfig.TOOL_TIMEOUT);
            assertThat(resumeLeaseRetry).isSameAs(ReplacementConfig.RESUME_LEASE_RETRY);
            assertThat(cancelFinalizeRetry).isSameAs(ReplacementConfig.CANCEL_FINALIZE_RETRY);

            Object lifecycle = context.getBean("aiModelExecutorShutdownLifecycle");
            assertThat(ReflectionTestUtils.getField(lifecycle, "executors"))
                    .as("lifecycle 必须持有条件替代后的同一实例")
                    .isEqualTo(List.of(toolTimeout, resumeLeaseRetry, cancelFinalizeRetry));

            context.close();

            assertThat(eventsInstance).as("消费者 @PreDestroy 必须先于 lifecycle 关闭三个池")
                    .containsExactly("consumer-destroyed:false:false:false:0:0:0");
            verify(ReplacementConfig.TOOL_TIMEOUT, times(1)).shutdown();
            verify(ReplacementConfig.TOOL_TIMEOUT, never()).shutdownNow();
            verify(ReplacementConfig.RESUME_LEASE_RETRY, times(1)).shutdown();
            verify(ReplacementConfig.RESUME_LEASE_RETRY, never()).shutdownNow();
            verify(ReplacementConfig.CANCEL_FINALIZE_RETRY, times(1)).shutdown();
            verify(ReplacementConfig.CANCEL_FINALIZE_RETRY, never()).shutdownNow();
            assertThat(ReplacementConfig.TOOL_TIMEOUT_SHUTDOWNS.get()).isEqualTo(1);
            assertThat(ReplacementConfig.RESUME_LEASE_SHUTDOWNS.get()).isEqualTo(1);
            assertThat(ReplacementConfig.CANCEL_FINALIZE_SHUTDOWNS.get()).isEqualTo(1);
        }
        assertThat(beanAnnotation(AiModelConfig.class, "aiToolTimeoutExecutor").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(AiModelConfig.class, "aiResumeLeaseRetryScheduler").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(AiModelConfig.class, "aiCancelFinalizeRetryScheduler").destroyMethod()).isEmpty();
        assertThat(beanAnnotation(AiModelConfig.class, "aiModelExecutorShutdownLifecycle").destroyMethod())
                .isEqualTo("close");
        for (Class<?> consumer : List.of(SpToolCallingManager.class, ConfirmGate.class, CancelledRunFinalizer.class,
                ResumeNotifyListener.class, StartupResumeRunner.class)) {
            DependsOn dependsOn = consumer.getAnnotation(DependsOn.class);
            assertThat(dependsOn).as(consumer.getName() + " must depend on aiModelExecutorShutdownLifecycle")
                    .isNotNull();
            assertThat(dependsOn.value()).contains("aiModelExecutorShutdownLifecycle");
        }
    }

    private static Bean beanAnnotation(Class<?> type, String methodName) {
        return Arrays.stream(type.getDeclaredMethods())
                .filter(method -> method.getName().equals(methodName))
                .findFirst()
                .orElseThrow()
                .getAnnotation(Bean.class);
    }

    private static final List<String> eventsInstance = Collections.synchronizedList(new ArrayList<>());

    @Configuration
    static class ReplacementConfig {

        static final AtomicInteger TOOL_TIMEOUT_SHUTDOWNS = new AtomicInteger();

        static final AtomicInteger RESUME_LEASE_SHUTDOWNS = new AtomicInteger();

        static final AtomicInteger CANCEL_FINALIZE_SHUTDOWNS = new AtomicInteger();

        static final ExecutorService TOOL_TIMEOUT = countingExecutor(TOOL_TIMEOUT_SHUTDOWNS);

        static final ScheduledExecutorService RESUME_LEASE_RETRY =
                countingScheduledExecutor(RESUME_LEASE_SHUTDOWNS);

        static final ScheduledExecutorService CANCEL_FINALIZE_RETRY =
                countingScheduledExecutor(CANCEL_FINALIZE_SHUTDOWNS);

        @Bean
        MessageJsonCodec messageJsonCodec() {
            return new MessageJsonCodec();
        }

        @Bean
        ChatMemoryRepository chatMemoryRepository() {
            return mock(ChatMemoryRepository.class);
        }

        @Bean
        ChatMemory chatMemory() {
            return mock(ChatMemory.class);
        }

        @Bean
        BaseChatMemoryAdvisor messageChatMemoryAdvisor() {
            return mock(BaseChatMemoryAdvisor.class);
        }

        @Bean
        AiConfigService aiConfigService() {
            return mock(AiConfigService.class);
        }

        @Bean(name = "aiToolTimeoutExecutor", destroyMethod = "")
        ExecutorService aiToolTimeoutExecutor() {
            return TOOL_TIMEOUT;
        }

        @Bean(name = "aiResumeLeaseRetryScheduler", destroyMethod = "")
        ScheduledExecutorService aiResumeLeaseRetryScheduler() {
            return RESUME_LEASE_RETRY;
        }

        @Bean(name = "aiCancelFinalizeRetryScheduler", destroyMethod = "")
        ScheduledExecutorService aiCancelFinalizeRetryScheduler() {
            return CANCEL_FINALIZE_RETRY;
        }

        @Bean
        List<String> events() {
            return eventsInstance;
        }

        @Bean
        @DependsOn("aiModelExecutorShutdownLifecycle")
        LifecycleConsumer lifecycleConsumer(
                @Qualifier("aiToolTimeoutExecutor") ExecutorService toolTimeout,
                @Qualifier("aiResumeLeaseRetryScheduler") ScheduledExecutorService resumeLeaseRetry,
                @Qualifier("aiCancelFinalizeRetryScheduler") ScheduledExecutorService cancelFinalizeRetry,
                @Qualifier("aiModelExecutorShutdownLifecycle") Object lifecycle,
                List<String> events) {
            return new LifecycleConsumer(toolTimeout, resumeLeaseRetry, cancelFinalizeRetry, events);
        }

        private static ExecutorService countingExecutor(AtomicInteger shutdowns) {
            ExecutorService executor = mock(ExecutorService.class);
            doAnswer(invocation -> {
                shutdowns.incrementAndGet();
                return null;
            }).when(executor).shutdown();
            stubTerminated(executor, shutdowns);
            return executor;
        }

        private static ScheduledExecutorService countingScheduledExecutor(AtomicInteger shutdowns) {
            ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
            doAnswer(invocation -> {
                shutdowns.incrementAndGet();
                return null;
            }).when(executor).shutdown();
            stubTerminated(executor, shutdowns);
            return executor;
        }

        private static void stubTerminated(ExecutorService executor, AtomicInteger shutdowns) {
            try {
                when(executor.awaitTermination(anyLong(), any(TimeUnit.class))).thenReturn(true);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            when(executor.isTerminated()).thenReturn(true);
            when(executor.isShutdown()).thenAnswer(invocation -> shutdowns.get() > 0);
        }
    }

    @DependsOn("aiModelExecutorShutdownLifecycle")
    static class LifecycleConsumer {

        private final ExecutorService toolTimeout;

        private final ScheduledExecutorService resumeLeaseRetry;

        private final ScheduledExecutorService cancelFinalizeRetry;

        private final List<String> events;

        LifecycleConsumer(ExecutorService toolTimeout, ScheduledExecutorService resumeLeaseRetry,
                          ScheduledExecutorService cancelFinalizeRetry, List<String> events) {
            this.toolTimeout = toolTimeout;
            this.resumeLeaseRetry = resumeLeaseRetry;
            this.cancelFinalizeRetry = cancelFinalizeRetry;
            this.events = events;
        }

        @jakarta.annotation.PreDestroy
        void destroy() {
            this.events.add("consumer-destroyed:" + this.toolTimeout.isShutdown() + ":"
                    + this.resumeLeaseRetry.isShutdown() + ":" + this.cancelFinalizeRetry.isShutdown()
                    + ":" + ReplacementConfig.TOOL_TIMEOUT_SHUTDOWNS.get()
                    + ":" + ReplacementConfig.RESUME_LEASE_SHUTDOWNS.get()
                    + ":" + ReplacementConfig.CANCEL_FINALIZE_SHUTDOWNS.get());
        }
    }
}
