package com.example.configmgr.ai.session;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.run.RunStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 唯一用户活动入口的 Spring 装配。
 *
 * <p>{@link RedisSessionClock} 与 {@link SessionDueIndex} 由
 * {@link ConversationPurgeConfig} 共享定义，本类只装配 {@link SessionActivityService}，
 * 不创建第二套时钟或 due 索引。
 */
@Configuration
public class SessionActivityConfig {

    @Bean
    public SessionActivityService sessionActivityService(ConversationFactStore facts,
                                                         SessionDueIndex due,
                                                         RedisSessionClock redisSessionClock,
                                                         RunStore runs) {
        return new SessionActivityService(facts, due, redisSessionClock, runs);
    }
}
