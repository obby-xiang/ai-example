package com.example.configmgr.ai.exec;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.kb.KbSchedulerConfig;
import com.example.configmgr.ai.kb.KbService;
import com.example.configmgr.ai.kb.KbSource;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.session.AiSessionPurgeService;
import com.example.configmgr.ai.session.SessionPurgePendingStore;
import com.example.configmgr.ai.session.SessionPurgeRetryRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SchedulerInjectionContextTest {

    @Test
    void contextResolvesDedicatedPurgeAndKbSchedulers() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(AiExecutorConfig.class, SessionPurgeRetryRunner.class, KbService.class,
                    KbSchedulerConfig.class, TestDependencies.class);
            context.refresh();

            ScheduledExecutorService purge = (ScheduledExecutorService) ReflectionTestUtils.getField(
                    context.getBean(SessionPurgeRetryRunner.class), "scheduler");
            KbService kbService = context.getBean(KbService.class);
            Object taskExecutor = ReflectionTestUtils.getField(kbService, "taskExecutor");
            Object taskScheduler = ReflectionTestUtils.getField(kbService, "taskScheduler");
            Object kbAdapter = context.getBean("kbRefreshScheduler");
            assertThat(purge).isSameAs(context.getBean("aiSessionPurgeRetryScheduler"));
            assertThat(purge).isNotSameAs(context.getBean("aiStreamWatchdog"));
            assertThat(purge).isNotSameAs(context.getBean("aiCancelPoll"));
            assertThat(kbAdapter).isInstanceOf(ConcurrentTaskScheduler.class);
            assertThat(taskExecutor).isSameAs(taskScheduler).isSameAs(kbAdapter);
            assertThat(((ConcurrentTaskScheduler) kbAdapter).getConcurrentExecutor())
                    .isSameAs(context.getBean("kbRefreshExecutor"));
            assertThat(ReflectionTestUtils.getField(kbService, "ownedExecutor")).isNull();
        }
    }

    @Configuration
    static class TestDependencies {

        @Bean
        SessionPurgePendingStore pendingStore() {
            return mock(SessionPurgePendingStore.class);
        }

        @Bean
        AiSessionPurgeService purgeService() {
            return mock(AiSessionPurgeService.class);
        }

        @Bean
        LeaseService leases() {
            return mock(LeaseService.class);
        }

        @Bean
        AiProperties properties() {
            AiProperties properties = new AiProperties();
            properties.getKb().setEnabled(false);
            return properties;
        }

        @Bean
        KbSource kbSource() {
            return mock(KbSource.class);
        }
    }
}
