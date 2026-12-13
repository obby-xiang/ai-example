package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.context.BudgetPolicy;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;

/**
 * B2 起将目标 Store、投影与预算接入生产 Spring 上下文；B3/B6 只消费这些 Bean。
 */
@Configuration
public class ConversationFactConfig {

    @Bean
    public ConversationFactStore conversationFactStore(StringRedisTemplate redisTemplate,
                                                       AiProperties properties) {
        return new ConversationFactStore(redisTemplate, properties, Clock.systemUTC());
    }

    @Bean
    public ProjectionBuilder projectionBuilder() {
        return new ProjectionBuilder();
    }

    @Bean
    public BudgetPolicy budgetPolicy() {
        return new BudgetPolicy();
    }
}
