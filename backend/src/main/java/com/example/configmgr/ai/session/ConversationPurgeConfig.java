package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RunStore;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.ScheduledExecutorService;

/**
 * B4 会话销毁唯一链的 Spring 装配：guard、service 与到期 sweeper。
 *
 * <p>sweeper 复用既有 {@code aiSessionPurgeRetryScheduler}；显式 DELETE 与 sweeper 共用同一个
 * {@link ConversationPurgeService}，不存在第二套删除语义。
 */
@Configuration
public class ConversationPurgeConfig {

    @Bean
    @ConditionalOnMissingBean
    public RedisSessionClock redisSessionClock(StringRedisTemplate redisTemplate) {
        return new RedisSessionClock(redisTemplate);
    }

    @Bean
    @ConditionalOnMissingBean
    public SessionDueIndex sessionDueIndex(StringRedisTemplate redisTemplate, RedisSessionClock clock) {
        return new SessionDueIndex(redisTemplate, clock);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConversationPurgeGuard conversationPurgeGuard(StringRedisTemplate redisTemplate) {
        return new ConversationPurgeGuard(redisTemplate);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConversationPurgeService conversationPurgeService(StringRedisTemplate redisTemplate,
                                                             ConversationFactStore facts,
                                                             ConversationPurgeGuard guard,
                                                             RunStore runs,
                                                             RecoveryCoordinator recovery,
                                                             SessionDueIndex due,
                                                             RedisSessionClock clock) {
        return new ConversationPurgeService(redisTemplate, facts, guard, runs, recovery, due, clock);
    }

    @Bean
    @ConditionalOnMissingBean
    public ConversationPurgeSweeper conversationPurgeSweeper(SessionDueIndex due,
                                                             ConversationFactStore facts,
                                                             ConversationPurgeService purgeService,
                                                             LeaseService leases,
                                                             AiProperties properties,
                                                             @Qualifier("aiSessionPurgeRetryScheduler")
                                                             ScheduledExecutorService scheduler) {
        return new ConversationPurgeSweeper(due, facts, purgeService, leases, properties, scheduler);
    }
}
