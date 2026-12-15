package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.context.ModelCallPreparer;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ProjectionBuilder;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiChatRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(TenantContextExtension.class)
class ResilientChatServiceMaxTokensWireTest {

    private static final String SESSION = "s-g2-max-tokens";
    private static final String RUN = TestRunIds.of(SESSION, "g2-max-tokens");
    private static final int FROZEN_OUTPUT = 8_192;

    private final InMemoryRunStore store = new InMemoryRunStore() {
        @Override
        public RunSnapshot createWithTurnId(String turnId, String runId, String sessionId, AiContext context,
                                            List<Message> history, MessageJsonCodec codec, Long providerId,
                                            String modelId, RunSnapshot.FrozenParams frozen,
                                            Map<String, Object> requestExtraBody, String clientRequestId,
                                            String requestText, long turnStartedAtMs, String reasoningEffort,
                                            boolean reasoningReplayEnabled) {
            RunSnapshot snapshot = create(runId, sessionId, context, history, codec, providerId, modelId, frozen);
            snapshot.setTurnId(org.apache.commons.lang3.StringUtils.defaultIfBlank(turnId,
                    java.util.UUID.randomUUID().toString()));
            snapshot.setClientRequestId(clientRequestId);
            snapshot.setRequestText(requestText);
            snapshot.setTurnStartedAtMs(turnStartedAtMs);
            snapshot.freezeRequestExtraBody(requestExtraBody);
            snapshot.freezeReasoningPolicies(reasoningEffort, reasoningReplayEnabled);
            save(snapshot);
            return snapshot;
        }
    };
    private final MessageJsonCodec codec = new MessageJsonCodec();
    private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);
    private final AiProperties properties = new AiProperties();
    private final ChatModel chatModel = mock(ChatModel.class);
    private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);
    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);
    private final ContextBuilder contextBuilder = mock(ContextBuilder.class);
    private final AiSessionService sessionService = mock(AiSessionService.class);
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
    private ScheduledExecutorService watchdogExecutor;
    private ConversationFactStore factStore;
    private ResilientChatService service;

    @BeforeEach
    void setUp() {
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "g2-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.service = new ResilientChatService(this.providerRegistry, this.codec, this.store, this.registry,
                this.toolRegistry, this.contextBuilder, this.sessionService, this.properties, this.cancellations,
                this.beacon, this.watchdogExecutor);
        this.factStore = mock(ConversationFactStore.class);
        when(this.factStore.load(SESSION)).thenReturn(ConversationSnapshot.empty(SESSION));
        when(this.factStore.loadTail(SESSION, 1)).thenReturn(ConversationSnapshot.empty(SESSION));
        when(this.factStore.loadTail(eq(SESSION), eq(1))).thenReturn(ConversationSnapshot.empty(SESSION));
        when(this.factStore.listPending(SESSION)).thenReturn(List.of());
        when(this.factStore.findArtifactRefs(eq(SESSION), any())).thenReturn(Map.of());
        ReflectionTestUtils.setField(this.service, "conversationFactStore", this.factStore);
        ReflectionTestUtils.setField(this.service, "projectionBuilder", new ProjectionBuilder());
        ReflectionTestUtils.setField(this.service, "modelCallPreparer", mock(ModelCallPreparer.class));
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> { });
        when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
        when(this.contextBuilder.buildContextMessage(any(AiContext.class))).thenReturn("task-view");
        when(this.sessionService.ensure(SESSION)).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        this.watchdogExecutor.shutdownNow();
    }

    private ProviderRuntime runtime(OpenAiChatOptions options, ChatModel model) {
        return new ProviderRuntime(1L, "test-provider", "test-model", "http://localhost", "/chat/completions",
                "test|runtime", options, null, model, null);
    }

    private void stubTarget(ProviderRuntime runtime) {
        when(this.providerRegistry.target(eq(1L), eq(runtime.modelId())))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(1L, runtime.providerCode(), runtime.baseUrl(),
                                runtime.completionsPath(), runtime.modelId(), "", "fp", false),
                        runtime.modelId(), false)));
        when(this.providerRegistry.target(eq(runtime.modelId())))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(1L, runtime.providerCode(), runtime.baseUrl(),
                                runtime.completionsPath(), runtime.modelId(), "", "fp", false),
                        runtime.modelId(), false)));
    }

    private void seedRun(String runId, OpenAiChatOptions frozenOptions) {
        RunSnapshot snapshot = this.store.seedRun(runId, SESSION);
        snapshot.setModelId("test-model");
        snapshot.setProviderId(1L);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setCreatedAtMs(1_700_000_000_000L);
        snapshot.setTurnStartedAtMs(1_699_999_999_000L);
        snapshot.setContext(AiContext.of("tasks", null, null, null, null).toMap());
        snapshot.freezeParams(new RunSnapshot.FrozenParams(frozenOptions.getTemperature(), frozenOptions.getTopP(),
                frozenOptions.getMaxTokens(), false));
        this.store.save(snapshot);
    }

    private List<Prompt> capturePrompts(int expectedCalls) {
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(this.chatModel, times(expectedCalls)).stream(captor.capture());
        return captor.getAllValues();
    }

    private void assertWireMaxTokens(Prompt prompt) {
        OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
        assertThat(options.getMaxTokens()).isEqualTo(FROZEN_OUTPUT);
    }

    private void runFirstTurn(String runId, AiChatRequest request) {
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(runId);
        FrameWire.attachTo(out);
        this.service.chat(runId, request, out);
    }

    @Test
    void firstTurnWireForces8192AcrossNullOrNon8192ProviderDefaultAndRequestOverride() {
        OpenAiChatOptions nullRuntime = OpenAiChatOptions.builder().model("test-model").build();
        OpenAiChatOptions default4096 = OpenAiChatOptions.builder().model("test-model").maxTokens(4_096).build();
        when(this.chatModel.getDefaultOptions()).thenReturn(default4096);
        when(this.providerRegistry.current()).thenReturn(runtime(nullRuntime, this.chatModel));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", true)));
        runFirstTurn(TestRunIds.of(SESSION, "g2-default"), new AiChatRequest(SESSION, "你好", null, null,
                null, null, null, null, null));
        assertWireMaxTokens(capturePrompts(1).getFirst());

        OpenAiChatOptions global2048 = OpenAiChatOptions.builder().model("test-model").maxTokens(2_048).build();
        when(this.providerRegistry.current()).thenReturn(runtime(global2048, this.chatModel));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", true)));
        runFirstTurn(TestRunIds.of(SESSION, "g2-global"), new AiChatRequest(SESSION, "你好", null, null,
                null, null, null, null, null));
        assertWireMaxTokens(capturePrompts(2).get(1));

        OpenAiChatOptions override512 = OpenAiChatOptions.builder().model("test-model").maxTokens(512).build();
        ProviderRuntime overrideRuntime = runtime(override512, this.chatModel);
        stubTarget(overrideRuntime);
        when(this.providerRegistry.allowUserParams()).thenReturn(true);
        when(this.providerRegistry.forRequest(any(), eq("test-model"), any())).thenReturn(overrideRuntime);
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", true)));
        runFirstTurn(TestRunIds.of(SESSION, "g2-override"), new AiChatRequest(SESSION, "你好", null,
                "test-model", 1L, new AiChatRequest.Params(0.1d, 0.2d, 512), null, null, null));
        assertWireMaxTokens(capturePrompts(3).get(2));

        when(this.chatModel.getDefaultOptions()).thenReturn(null);
        OpenAiChatOptions nullAll = OpenAiChatOptions.builder().model("test-model").build();
        when(this.providerRegistry.current()).thenReturn(runtime(nullAll, this.chatModel));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", true)));
        runFirstTurn(TestRunIds.of(SESSION, "g2-null"), new AiChatRequest(SESSION, "你好", null, null,
                null, null, null, null, null));
        assertWireMaxTokens(capturePrompts(4).get(3));
    }

    @Test
    void retryAndOverflowAttemptsAllWire8192() {
        OpenAiChatOptions options = OpenAiChatOptions.builder().model("test-model").maxTokens(1_024).build();
        when(this.chatModel.getDefaultOptions()).thenReturn(options);
        when(this.providerRegistry.current()).thenReturn(runtime(options, this.chatModel));
        AtomicInteger streamCalls = new AtomicInteger();
        when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            int call = streamCalls.getAndIncrement();
            if (call == 0) {
                return Flux.error(new RuntimeException("context length exceeded"));
            }
            return Flux.just(response("ok", true));
        });
        runFirstTurn(TestRunIds.of(SESSION, "g2-overflow"), new AiChatRequest(SESSION, "你好", null, null,
                null, null, null, null, null));
        List<Prompt> overflowPrompts = capturePrompts(2);
        overflowPrompts.forEach(this::assertWireMaxTokens);

        when(this.chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.just(response("", false)), Flux.just(response("ok", true)));
        runFirstTurn(TestRunIds.of(SESSION, "g2-retry"), new AiChatRequest(SESSION, "你好", null, null,
                null, null, null, null, null));
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(this.chatModel, times(4)).stream(captor.capture());
        captor.getAllValues().subList(2, 4).forEach(this::assertWireMaxTokens);
    }

    @Test
    void resumedTurnFromFrozenNon8192SnapshotStillWires8192() {
        OpenAiChatOptions frozen = OpenAiChatOptions.builder().model("test-model").maxTokens(1_024).build();
        when(this.chatModel.getDefaultOptions()).thenReturn(frozen);
        seedRun(RUN, frozen);
        ProviderRuntime runtime = runtime(frozen, this.chatModel);
        when(this.providerRegistry.target(eq(1L), eq("test-model")))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(1L, "test-provider", "http://localhost",
                                "/chat/completions", "test-model", "", "fp", false),
                        "test-model", false)));
        when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(runtime);
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", true)));
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(RUN);
        FrameWire.attachTo(out);
        out.start(SESSION);

        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("你好")), out);

        assertWireMaxTokens(capturePrompts(1).getFirst());
    }

    @Test
    void toolLoopSecondHopKeepsServiceBoundary8192Options() {
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(new DefaultToolDefinition("tool-a", "desc", "{\"type\":\"object\"}"));
        when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of(callback));
        when(this.providerRegistry.supportsToolCalling(anyLong(), anyString())).thenReturn(true);
        OpenAiChatOptions boundaryInput = OpenAiChatOptions.builder().model("test-model").maxTokens(2_048).build();
        when(this.chatModel.getDefaultOptions()).thenReturn(boundaryInput);
        ProviderRuntime runtime = runtime(boundaryInput, this.chatModel);
        when(this.providerRegistry.current()).thenReturn(runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        when(this.providerRegistry.target(eq(1L), eq("test-model")))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(1L, "test-provider", "http://localhost",
                                "/chat/completions", "test-model", "", "fp", false),
                        "test-model", true)));
        when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any(), any()))
                .thenReturn(runtime);
        seedRun(RUN, boundaryInput);

        OpenAiChatOptions serviceBoundary = (OpenAiChatOptions) this.service.buildResumedPrompt(RUN, SESSION,
                AiContext.empty(), List.of(new UserMessage("你好"))).getOptions();
        assertThat(serviceBoundary.getMaxTokens()).isEqualTo(FROZEN_OUTPUT);

        org.springframework.ai.openai.api.OpenAiApi api = mock(org.springframework.ai.openai.api.OpenAiApi.class);
        ArgumentCaptor<org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest> captor =
                ArgumentCaptor.forClass(org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.class);
        when(api.chatCompletionStream(captor.capture(), any()))
                .thenReturn(Flux.just(toolCallChunk("call-1", "tool-a", "{}")),
                        Flux.just(textChunk("完成")));
        org.springframework.ai.model.tool.ToolCallingManager toolManager =
                mock(org.springframework.ai.model.tool.ToolCallingManager.class);
        when(toolManager.executeToolCalls(any(Prompt.class), any(ChatResponse.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            AssistantMessage assistant = AssistantMessage.builder().content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "tool-a", "{}")))
                    .build();
            ToolResponseMessage toolResponse = ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse("call-1", "tool-a", "ok")))
                    .build();
            java.util.List<Message> history = new java.util.ArrayList<>(prompt.getInstructions());
            history.add(assistant);
            history.add(toolResponse);
            return org.springframework.ai.model.tool.ToolExecutionResult.builder()
                    .conversationHistory(history).build();
        });
        org.springframework.ai.openai.ReasoningAwareOpenAiChatModel reasoningModel =
                new org.springframework.ai.openai.ReasoningAwareOpenAiChatModel(api,
                        OpenAiChatOptions.builder().model("test-model").build(), toolManager,
                        org.springframework.retry.support.RetryTemplate.defaultInstance(),
                        io.micrometer.observation.ObservationRegistry.NOOP, 1L);
        Prompt prompt = new Prompt(List.of(new UserMessage("你好")), serviceBoundary);
        reasoningModel.stream(prompt).collectList().block();

        verify(api, times(2)).chatCompletionStream(any(), any());
        assertThat(captor.getAllValues()).hasSize(2);
        assertThat(captor.getAllValues()).extracting(org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest::maxTokens)
                .containsExactly(FROZEN_OUTPUT, FROZEN_OUTPUT);
    }

    private static ChatResponse response(String text, boolean withUsage) {
        ChatResponseMetadata.Builder metadata = ChatResponseMetadata.builder().model("test-model");
        if (withUsage) {
            metadata.usage(new DefaultUsage(10, 5, 15));
        }
        return new ChatResponse(
                List.of(new Generation(AssistantMessage.builder().content(text).build(),
                        ChatGenerationMetadata.builder().finishReason("stop").build())),
                metadata.build());
    }

    private static org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk toolCallChunk(
            String callId, String name, String arguments) {
        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.ToolCall toolCall =
                new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.ToolCall(callId, "function",
                        new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.ChatCompletionFunction(
                                name, arguments));
        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage delta =
                new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage("",
                        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.Role.ASSISTANT,
                        null, null, List.of(toolCall), null, null, null, null);
        return new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk("cmpl-g2",
                List.of(new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk.ChunkChoice(
                        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason.TOOL_CALLS,
                        0, delta, null)), 1750000000L, "test-model", null, null, "chat.completion.chunk", null);
    }

    private static org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk textChunk(String content) {
        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage delta =
                new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage(content,
                        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.Role.ASSISTANT,
                        null, null, null, null, null, null, null);
        return new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk("cmpl-g2",
                List.of(new org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk.ChunkChoice(
                        org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason.STOP,
                        0, delta, null)), 1750000000L, "test-model", null, null, "chat.completion.chunk", null);
    }
}
