package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ResumeBeanWiringCycleTest {

    @Test
    void productionWiringBeansRefreshWithoutCircularDependencyAndListenerResolvesResumeServiceLazily() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(ProductionWiringConfig.class);
            DefaultListableBeanFactory beanFactory = (DefaultListableBeanFactory) context.getBeanFactory();
            beanFactory.setAllowCircularReferences(false);
            context.refresh();

            ResumeService resumeService = context.getBean(ResumeService.class);
            ResumeNotifyListener listener = context.getBean(ResumeNotifyListener.class);
            assertThat(resumeService).isNotNull();
            assertThat(listener).isNotNull();
            assertThat(context.getBean(LeaseService.class)).isNotNull();
            assertThat(Arrays.stream(ResumeNotifyListener.class.getDeclaredFields()).map(Field::getName))
                    .doesNotContain("resumeService")
                    .contains("resumeServiceProvider");

            ObjectProvider<?> provider = (ObjectProvider<?>) ReflectionTestUtils.getField(listener,
                    "resumeServiceProvider");
            assertThat(provider).isNotNull();
            assertThat(provider.getIfAvailable()).isSameAs(resumeService);
        }
    }

    @Configuration
    @Import({ LeaseService.class, RunStore.class, ResilientChatService.class, ResumeService.class,
            ResumeNotifyListener.class })
    static class ProductionWiringConfig {

        @Bean
        StringRedisTemplate stringRedisTemplate() {
            return mock(StringRedisTemplate.class);
        }

        @Bean
        AiProperties aiProperties() {
            return new AiProperties();
        }

        @Bean
        ResumeNotifyBus resumeNotifyBus() {
            return mock(ResumeNotifyBus.class);
        }

        @Bean
        ResumeNotifyTruth resumeNotifyTruth() {
            return mock(ResumeNotifyTruth.class);
        }

        @Bean
        ResumeNotifyTrigger resumeNotifyTrigger() {
            return mock(ResumeNotifyTrigger.class);
        }

        @Bean
        RecoveryWorkQueue recoveryWorkQueue() {
            return mock(RecoveryWorkQueue.class);
        }

        @Bean
        AiProviderRegistry aiProviderRegistry() {
            return mock(AiProviderRegistry.class);
        }

        @Bean
        ChatMemory chatMemory() {
            return mock(ChatMemory.class);
        }

        @Bean
        ChatMemoryRepository chatMemoryRepository() {
            return mock(ChatMemoryRepository.class);
        }

        @Bean
        MessageJsonCodec messageJsonCodec() {
            return mock(MessageJsonCodec.class);
        }

        @Bean
        RunRegistry runRegistry() {
            return mock(RunRegistry.class);
        }

        @Bean
        ToolRegistry toolRegistry() {
            return mock(ToolRegistry.class);
        }

        @Bean
        ContextBuilder contextBuilder() {
            return mock(ContextBuilder.class);
        }

        @Bean
        AiSessionService aiSessionService() {
            return mock(AiSessionService.class);
        }

        @Bean
        CancellationRegistry cancellationRegistry() {
            return mock(CancellationRegistry.class);
        }

        @Bean
        ToolActivityBeacon toolActivityBeacon() {
            return mock(ToolActivityBeacon.class);
        }

        @Bean
        SpToolCallingManager spToolCallingManager() {
            return mock(SpToolCallingManager.class);
        }

        @Bean
        ToolResultLimiter toolResultLimiter(AiProperties properties) {
            return new ToolResultLimiter(properties);
        }

        @Bean
        ThreadPoolTaskExecutor aiRunExecutor() {
            return mock(ThreadPoolTaskExecutor.class);
        }

        @Bean
        ScheduledExecutorService aiStreamWatchdog() {
            return mock(ScheduledExecutorService.class);
        }

        @Bean
        ScheduledExecutorService aiCancelPoll() {
            return mock(ScheduledExecutorService.class);
        }

        @Bean
        Object aiModelExecutorShutdownLifecycle() {
            return new Object();
        }

        @Bean
        Object aiScheduledExecutorShutdownLifecycle() {
            return new Object();
        }
    }
}
