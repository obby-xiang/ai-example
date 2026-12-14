package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunExecutionContext;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * B3d 轨道 D：首轮必须携带真实 turnId 的 RunExecutionContext，不能在入口把 clientRequestId
 * 冒充为 turnId，也不能在 RCS 入口预检后降级为 runId-only 旧 chat 路径。
 */
class RunExecutionContextFirstTurnTest {

    private static final String SESSION_ID = "1001";

    private static final String CLIENT_REQUEST_ID = "client-request-id-1";

    private static final String RUN_ID = "1001.00000000-0000-3000-8000-000000000001";

    private static final ClaimToken TOKEN = new ClaimToken("owner-d", 1L, Instant.now().plusSeconds(60));

    @Test
    void controllerContextUsesRealTurnIdNotClientRequestId() {
        ConversationFactStore facts = mock(ConversationFactStore.class);
        ClaimCoordinator claims = mock(ClaimCoordinator.class);
        ResilientChatService service = mock(ResilientChatService.class);
        RunRegistry registry = mock(RunRegistry.class);
        SseChatEmitter emitter = mock(SseChatEmitter.class);
        when(registry.of(anyString())).thenReturn(emitter);
        when(claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(TOKEN));
        when(claims.release(anyString(), any(ClaimToken.class))).thenReturn(true);

        AtomicReference<RunExecutionContext> captured = new AtomicReference<>();
        doAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return null;
        }).when(service).chatWithContext(any(RunExecutionContext.class), any(AiChatRequest.class),
                any(SseChatEmitter.class));

        AiController controller = controller(service, facts, claims, registry);
        ResponseEntity<?> response = controller.chat(new AiChatRequest(SESSION_ID, "你好", null, null, null,
                null, CLIENT_REQUEST_ID, null, null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().turnId())
                .as("RunExecutionContext.turnId 必须是真实 turn identity，不是 clientRequestId")
                .isNotEqualTo(CLIENT_REQUEST_ID);
        assertThat(UUID.fromString(captured.get().turnId()))
                .as("真实 turnId 必须是 RunStore 可接受的 canonical UUID")
                .isNotNull();
    }

    @Test
    void firstTurnRcsMustNotDegradeContextToRunIdOnlyChat() {
        RunStore store = mock(RunStore.class);
        when(store.isWritePermitted(RUN_ID, TOKEN, "chat drive")).thenReturn(true);
        ResilientChatService service = spy(new ResilientChatService(
                mock(com.example.configmgr.ai.config.AiProviderRegistry.class),
                new MessageJsonCodec(),
                store,
                mock(RunRegistry.class),
                mock(ToolRegistry.class),
                mock(ContextBuilder.class),
                mock(AiSessionService.class),
                new AiProperties(),
                mock(CancellationRegistry.class),
                mock(ToolActivityBeacon.class),
                mock(ScheduledExecutorService.class),
                mock(ScheduledExecutorService.class)));
        doThrow(new AssertionError("chatWithContext 仍降级为 runId-only chat"))
                .when(service).chat(anyString(), any(AiChatRequest.class), any(SseChatEmitter.class));

        RunExecutionContext context = new RunExecutionContext(SESSION_ID, RUN_ID,
                "00000000-0000-3000-8000-000000000002", TOKEN);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.chatWithContext(context,
                        new AiChatRequest(SESSION_ID, "你好", null, null, null, null, CLIENT_REQUEST_ID, null, null),
                        mock(SseChatEmitter.class)))
                .as("未配置 provider 时允许在后续解析失败，但不得先退回旧 chat 路径")
                .isInstanceOf(NullPointerException.class);
        org.mockito.Mockito.verify(service, org.mockito.Mockito.never())
                .chat(anyString(), any(AiChatRequest.class), any(SseChatEmitter.class));
        org.mockito.Mockito.verify(store).registerExecutionContext(context);
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never())
                .clearExecutionContext(RUN_ID, TOKEN);
    }

    private static AiController controller(ResilientChatService service, ConversationFactStore facts,
                                           ClaimCoordinator claims, RunRegistry registry) {
        AiAvailability availability = mock(AiAvailability.class);
        when(availability.isAvailable()).thenReturn(true);
        when(availability.code()).thenReturn("AI_AVAILABLE");
        RedisAvailability redis = mock(RedisAvailability.class);
        when(redis.isAvailable()).thenReturn(true);
        AiController controller = new AiController(availability, provider(service),
                mock(ChatMemory.class), mock(ChatMemoryRepository.class),
                mock(ConfirmGate.class), mock(RunStore.class), registry, mock(CancellationRegistry.class),
                redis, directExecutor(), new AiProperties(), mock(Environment.class), mock(JobWatchdog.class));
        ReflectionTestUtils.setField(controller, "conversationFactStore", facts);
        ReflectionTestUtils.setField(controller, "claimCoordinator", claims);
        ReflectionTestUtils.setField(controller, "inputSanitizer", new InputSanitizer());
        return controller;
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
