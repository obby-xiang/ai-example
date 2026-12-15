package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

/**
 * 测试用真实 {@link ResilientChatService} 工厂：吸收旧 ChatMemory 参数并自动装配 B1 fake。
 */
public final class TestChatServices {

    private TestChatServices() {
    }

    public static ResilientChatService create(AiProviderRegistry providers, ChatMemory ignoredMemory,
                                              MessageJsonCodec codec, RunStore store, RunRegistry registry,
                                              ToolRegistry tools, ContextBuilder contextBuilder,
                                              AiSessionService sessions, AiProperties properties,
                                              CancellationRegistry cancellations, ToolActivityBeacon beacon,
                                              ScheduledExecutorService watchdog) {
        ResilientChatService service = new ResilientChatService(providers, codec, store, registry, tools,
                contextBuilder, sessions, properties, cancellations, beacon, watchdog);
        return wireB1(service);
    }

    public static ResilientChatService create(AiProviderRegistry providers, ChatMemory ignoredMemory,
                                              ChatMemoryRepository ignoredRepository, MessageJsonCodec codec,
                                              RunStore store, RunRegistry registry, ToolRegistry tools,
                                              ContextBuilder contextBuilder, AiSessionService sessions,
                                              AiProperties properties, CancellationRegistry cancellations,
                                              ToolActivityBeacon beacon, ScheduledExecutorService watchdog) {
        ResilientChatService service = new ResilientChatService(providers, codec, store, registry, tools,
                contextBuilder, sessions, properties, cancellations, beacon, watchdog);
        return wireB1(service);
    }

    public static ResilientChatService create(AiProviderRegistry providers, ChatMemory ignoredMemory,
                                              ChatMemoryRepository ignoredRepository, MessageJsonCodec codec,
                                              RunStore store, RunRegistry registry, ToolRegistry tools,
                                              ContextBuilder contextBuilder, AiSessionService sessions,
                                              AiProperties properties, CancellationRegistry cancellations,
                                              ToolActivityBeacon beacon, ScheduledExecutorService watchdog,
                                              ScheduledExecutorService cancelPoll) {
        ResilientChatService service = new ResilientChatService(providers, codec, store, registry, tools,
                contextBuilder, sessions, properties, cancellations, beacon, watchdog, cancelPoll);
        return wireB1(service);
    }

    public static ResilientChatService wireB1(ResilientChatService service) {
        B1TestFactStore facts = new B1TestFactStore();
        ReflectionTestUtils.setField(service, "conversationFactStore", facts);
        ReflectionTestUtils.setField(service, "projectionBuilder", new ProjectionBuilder());
        RunStore store = (RunStore) ReflectionTestUtils.getField(service, "store");
        ConversationTerminalKernel kernel = new ConversationTerminalKernel(null, facts, null, null, null) {
            @Override
            public Result tryCommit(RunSnapshot run, ClaimToken claim, String status, TurnFact finalTurn,
                                    String runLeaseOwner) {
                return tryCommit(run, claim, status, finalTurn, runLeaseOwner, java.util.Map.of());
            }

            @Override
            public Result tryCommit(RunSnapshot run, ClaimToken claim, String status, TurnFact finalTurn,
                                    String runLeaseOwner,
                                    java.util.Map<String, com.example.configmgr.ai.fact.PendingStatus> cardOverrides) {
                if (run == null || store == null || run.getRunId() == null
                        || !store.isWritePermitted(run.getRunId(), claim, "terminal commit")) {
                    return Result.unavailable();
                }
                if (finalTurn != null) {
                    facts.create(run.getSessionId(), java.time.Instant.now());
                    facts.replaceTurn(run.getSessionId(), finalTurn, claim);
                }
                run.setStatus(status);
                if (RunSnapshot.CANCELLED.equals(status)) {
                    run.setCancelled(true);
                }
                return store.isStatusSavedUnlessCancelled(run) ? Result.success() : Result.unavailable();
            }
        };
        ReflectionTestUtils.setField(service, "terminalKernel", kernel);
        return service;
    }

    public static B1TestFactStore factsOf(ResilientChatService service) {
        return (B1TestFactStore) ReflectionTestUtils.getField(service, "conversationFactStore");
    }

    public static void seedHistory(ResilientChatService service, String sessionId,
                                   List<org.springframework.ai.chat.messages.Message> history) {
        factsOf(service).seedHistory(sessionId, "seed-" + sessionId, history);
    }
}
