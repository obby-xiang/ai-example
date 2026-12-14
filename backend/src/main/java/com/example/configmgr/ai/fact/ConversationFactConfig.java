package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.context.BudgetPolicy;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.resultview.ToolResultViewProvider;
import com.example.configmgr.ai.run.AiSseDeliveryResource;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ConversationEventStreamService;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryViewMapper;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionDueIndex;
import com.example.configmgr.ai.web.HistoryResultViewResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Clock;
import java.util.List;

/**
 * B2 起将目标 Store、投影与预算接入生产 Spring 上下文；B3/B6 只消费这些 Bean。
 */
@Configuration
public class ConversationFactConfig {

    @Bean
    public ConversationFactStore conversationFactStore(StringRedisTemplate redisTemplate,
                                                       AiProperties properties,
                                                       SessionDueIndex due) {
        return new ConversationFactStore(redisTemplate, properties, Clock.systemUTC(), due);
    }

    @Bean
    public ProjectionBuilder projectionBuilder() {
        return new ProjectionBuilder();
    }

    @Bean
    public BudgetPolicy budgetPolicy() {
        return new BudgetPolicy();
    }

    @Bean
    public RecoveryViewMapper recoveryViewMapper() {
        return new RecoveryViewMapper();
    }

    @Bean
    public HistoryResultViewResolver historyResultViewResolver(List<ToolResultViewProvider> providers) {
        return new HistoryResultViewResolver(providers);
    }

    @Bean
    public ClaimCoordinator claimCoordinator(LeaseService leases, ConversationFactStore facts) {
        return new ClaimCoordinator(leases, facts, System::currentTimeMillis);
    }

    @Bean
    public com.example.configmgr.ai.run.ConversationEventStore conversationEventStore(
            StringRedisTemplate redisTemplate) {
        return new com.example.configmgr.ai.run.RedisConversationEventStore(redisTemplate, Clock.systemUTC());
    }

    @Bean
    public ConversationEventStreamService conversationEventStreamService(
            com.example.configmgr.ai.run.ConversationEventStore events, AiSseDeliveryResource delivery) {
        return new ConversationEventStreamService(events, delivery.attachKeepaliveScheduler());
    }

    @Bean
    public com.example.configmgr.ai.run.TerminalCommit terminalCommit(StringRedisTemplate redisTemplate) {
        return new com.example.configmgr.ai.run.TerminalCommit(redisTemplate, Clock.systemUTC());
    }

    @Bean
    public com.example.configmgr.ai.run.ConversationSnapshotProjector conversationSnapshotProjector(
            ConversationFactStore facts,
            com.example.configmgr.ai.run.ConversationEventStore events,
            RecoveryViewMapper mapper,
            HistoryResultViewResolver resultViewResolver) {
        return new com.example.configmgr.ai.run.ConversationSnapshotProjector(facts, events, mapper,
                resultViewResolver);
    }

    @Bean
    public com.example.configmgr.ai.run.ConversationTerminalKernel conversationTerminalKernel(
            com.example.configmgr.ai.run.TerminalCommit terminalCommit, ConversationFactStore facts,
            com.example.configmgr.ai.run.ConversationEventStore events,
            com.example.configmgr.ai.run.ConversationSnapshotProjector projector,
            RecoveryViewMapper mapper,
            HistoryResultViewResolver resultViewResolver) {
        return new com.example.configmgr.ai.run.ConversationTerminalKernel(terminalCommit, facts, events,
                projector, mapper, resultViewResolver);
    }

    @Bean
    public RecoveryCoordinator recoveryCoordinator(ConversationFactStore facts, RunStore runs,
                                                   RecoveryViewMapper mapper,
                                                   HistoryResultViewResolver resultViewResolver,
                                                   ClaimCoordinator claims, @Lazy SpToolCallingManager tools,
                                                   @Lazy ResilientChatService chat) {
        return new RecoveryCoordinator(facts, runs, mapper, resultViewResolver, claims, tools, chat);
    }
}
