package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.ExecutorShutdownLifecycle;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 真实 Spring 装配：默认禁止循环引用的上下文里，RunStore / LeaseService / listener / truth 必须能一起创建。
 */
class ResumeNotifyAssemblyContextTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
            .withBean(AiProperties.class, AiProperties::new)
            .withBean("aiResumeTrigger", Executor.class, () -> (Executor) Runnable::run)
            .withBean("recoveryWorkQueue", com.example.configmgr.ai.recovery.RecoveryWorkQueue.class,
                    () -> mock(com.example.configmgr.ai.recovery.RecoveryWorkQueue.class))
            .withBean("recoveryNotifyExecutor", Executor.class, () -> (Executor) Runnable::run)
            .withBean("recoveryWorkShutdownLifecycle", com.example.configmgr.ai.recovery.RecoveryWorkShutdownLifecycle.class,
                    () -> new com.example.configmgr.ai.recovery.RecoveryWorkShutdownLifecycle(List.of(),
                            new com.example.configmgr.ai.recovery.RecoveryShutdownClock(Duration.ofSeconds(5))))
            .withBean("aiModelExecutorShutdownLifecycle", ExecutorShutdownLifecycle.class,
                    () -> new ExecutorShutdownLifecycle(List.of(), Duration.ofSeconds(2)))
            .withUserConfiguration(AssemblyConfig.class);

    @Test
    void runStoreLeaseServiceListenerAndTruthAssembleWithoutCircularReference() {
        this.runner.run(context -> {
            assertThat(context).hasNotFailed();
            RunStore store = context.getBean(RunStore.class);
            LeaseService leases = context.getBean(LeaseService.class);
            ResumeNotifyListener listener = context.getBean(ResumeNotifyListener.class);
            RedisResumeNotifyTruth truth = context.getBean(RedisResumeNotifyTruth.class);
            assertThat(store).isNotNull();
            assertThat(leases).isNotNull();
            assertThat(listener).isNotNull();
            assertThat(truth).isNotNull();
            assertThat(store.leaseService()).isSameAs(leases);
            assertThat(leases.instanceId()).isEqualTo(store.instanceId());
            assertThat(listener.activeRegistrations()).isZero();
            assertThat(org.springframework.test.util.ReflectionTestUtils.getField(listener,
                    "recoveryWorkQueue")).as("失租复核使用共享 recovery work").isNotNull();
        });
    }

    @Configuration
    @Import({RunStore.class, LeaseService.class, RedisResumeNotifyTruth.class, ResumeNotifyListener.class,
            RedisResumeNotifyBus.class, ResumeNotifyTriggerAdapter.class})
    static class AssemblyConfig {
    }

}
