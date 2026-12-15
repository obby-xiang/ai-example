package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunExecutionContext;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 失败事实写入必须在最外层所有权内完成：RCS 抛错后 context 仍保留，
 * AiController 先写失败事实/终帧，再 clear context 并 release claim；
 * 注册失败时不得退化为 lease-only 写入。
 */
class AiControllerFailureOwnershipOrderTest {

    private static final String SESSION = "1001";

    private static final String RUN_ID = TestRunIds.of(SESSION, "failure-ownership");

    private static final ClaimToken TOKEN = new ClaimToken("owner-f", 1L, Instant.now().plusSeconds(60));

    private final AtomicBoolean failRegistration = new AtomicBoolean();

    private final InMemoryRunStore store = new InMemoryRunStore(true) {
        @Override
        public boolean isWritePermitted(String runId, ClaimToken claim, String action) {
            return true;
        }

        @Override
        public RunExecutionContext registerExecutionContext(RunExecutionContext context) {
            if (failRegistration.get()) {
                throw new AiStateUnavailableException("register failed");
            }
            return super.registerExecutionContext(context);
        }
    };

    private final ConversationFactStore facts = mock(ConversationFactStore.class);

    private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiSessionService sessions = mock(AiSessionService.class);

    private final AiProperties properties = new AiProperties();

    private final AtomicBoolean contextPresentAtFactWrite = new AtomicBoolean();

    private ResilientChatService service;

    private AiController controller;

    @BeforeEach
    void setUp() {
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setTurnId(UUID.randomUUID().toString());
        snapshot.setStatus(RunSnapshot.RUNNING);
        this.store.save(snapshot);

        when(this.registry.of(anyString())).thenReturn(this.emitter);
        when(this.sessions.ensure(SESSION)).thenThrow(new RuntimeException("prepare failed"));
        when(this.claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

        this.service = spy(new ResilientChatService(
                mock(AiProviderRegistry.class), new MessageJsonCodec(), this.store, this.registry,
                mock(ToolRegistry.class), mock(ContextBuilder.class), this.sessions, this.properties,
                mock(CancellationRegistry.class), mock(ToolActivityBeacon.class),
                mock(ScheduledExecutorService.class), mock(ScheduledExecutorService.class)));
        doReturn(List.of(new UserMessage("失败正文"))).when(this.service)
                .failureHistory(any(RunSnapshot.class), any(), any(), any(), any());

        when(this.facts.loadTail(SESSION, 1)).thenReturn(new ConversationSnapshot(SESSION, 1L, 101L,
                Instant.now(), Instant.now(), Instant.now(), "ACTIVE", 1, 4L, List.of(), null, List.of(), false));
        when(this.facts.replaceTurn(eq(SESSION), any(TurnFact.class), eq(TOKEN))).thenAnswer(invocation -> {
            this.contextPresentAtFactWrite.set(this.store.contextFor(RUN_ID) != null);
            return 5L;
        });

        this.controller = controller();
    }

    @AfterEach
    void tearDown() {
        this.store.clearExecutionContext(RUN_ID, TOKEN);
    }

    @Test
    void failureFactsWrittenWhileContextStillOwnedThenClearAndReleaseOnce() {
        invokeRunChatTurn();

        assertThat(this.contextPresentAtFactWrite)
                .as("失败事实写入时 execution context 必须仍然注册")
                .isTrue();
        verify(this.facts).replaceTurn(eq(SESSION), any(TurnFact.class), eq(TOKEN));
        verify(this.facts, never()).replaceTurn(eq(SESSION), any(TurnFact.class));
        assertThat(this.store.contextFor(RUN_ID)).as("失败事实/终帧完成后必须清除 context").isNull();
        verify(this.claims).release(SESSION, TOKEN);
    }

    @Test
    void registrationFailureNeverFallsBackToLeaseOnlyFactWrite() {
        this.failRegistration.set(true);

        invokeRunChatTurn();

        verify(this.facts, never()).loadTail(anyString(), anyInt());
        verify(this.facts, never()).replaceTurn(eq(SESSION), any(TurnFact.class), any());
        verify(this.facts, never()).replaceTurn(eq(SESSION), any(TurnFact.class));
        assertThat(this.store.contextFor(RUN_ID)).isNull();
        verify(this.claims).release(SESSION, TOKEN);
    }

    private void invokeRunChatTurn() {
        AiChatRequest request = new AiChatRequest(SESSION, "你好", null, null, null, null,
                "client-failure", null, null);
        ReflectionTestUtils.invokeMethod(this.controller, "runChatTurn", this.service, request, this.emitter,
                Locale.CHINA, RUN_ID, TOKEN);
    }

    private AiController controller() {
        AiAvailability availability = mock(AiAvailability.class);
        when(availability.isAvailable()).thenReturn(true);
        when(availability.code()).thenReturn("AI_AVAILABLE");
        RedisAvailability redis = mock(RedisAvailability.class);
        when(redis.isAvailable()).thenReturn(true);
        AiController result = new AiController(availability, provider(this.service),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class),
                mock(ConfirmGate.class), this.store, this.registry, mock(CancellationRegistry.class),
                redis, directExecutor(), this.properties, mock(Environment.class), mock(JobWatchdog.class));
        ReflectionTestUtils.setField(result, "conversationFactStore", this.facts);
        ReflectionTestUtils.setField(result, "claimCoordinator", this.claims);
        ReflectionTestUtils.setField(result, "inputSanitizer", new InputSanitizer());
        return result;
    }

    private static ThreadPoolTaskExecutor directExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
            @Override
            public void execute(Runnable task) {
                task.run();
            }
        };
        executor.initialize();
        return executor;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }
}
