package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.context.BudgetPolicy;
import com.example.configmgr.ai.context.ContextEstimator;
import com.example.configmgr.ai.context.ModelCallPreparer;
import com.example.configmgr.ai.context.SummaryResult;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.SummaryView;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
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
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(TenantContextExtension.class)
class B7RuntimePrepareWiringTest {

    private static final String SESSION = "s-b7c";
    private static final String RUN = TestRunIds.of(SESSION, "b7c");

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
    private final ProviderRuntime runtime = new ProviderRuntime(1L, "test-provider", "test-model",
            "http://localhost", "/chat/completions", "test|runtime",
            org.springframework.ai.openai.OpenAiChatOptions.builder().maxTokens(8_192).build(), null,
            this.chatModel, null);
    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);
    private final ContextBuilder contextBuilder = mock(ContextBuilder.class);
    private final AiSessionService sessionService = mock(AiSessionService.class);
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
    private final ModelCallPreparer preparer = mock(ModelCallPreparer.class);
    private ConversationFactStore factStore;
    private ScheduledExecutorService watchdogExecutor;
    private ResilientChatService service;

    @BeforeEach
    void setUp() {
        when(this.providerRegistry.current()).thenReturn(this.runtime);
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(this.runtime));
        when(this.providerRegistry.target(org.mockito.ArgumentMatchers.eq(1L),
                org.mockito.ArgumentMatchers.eq(this.runtime.modelId())))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(1L, this.runtime.providerCode(),
                                this.runtime.baseUrl(), this.runtime.completionsPath(), this.runtime.modelId(),
                                "", "fp", false),
                        this.runtime.modelId(), false)));
        when(this.providerRegistry.forFrozenRequest(any(), org.mockito.ArgumentMatchers.eq(this.runtime.modelId()),
                any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any()))
                .thenReturn(this.runtime);
        this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "b7c-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.service = new ResilientChatService(this.providerRegistry, this.codec, this.store, this.registry,
                this.toolRegistry, this.contextBuilder, this.sessionService, this.properties, this.cancellations,
                this.beacon, this.watchdogExecutor);
        this.factStore = mock(ConversationFactStore.class);
        when(this.factStore.load(SESSION)).thenReturn(ConversationSnapshot.empty(SESSION));
        when(this.factStore.loadTail(SESSION, 1)).thenReturn(ConversationSnapshot.empty(SESSION));
        when(this.factStore.listPending(SESSION)).thenReturn(List.of());
        when(this.factStore.findArtifactRefs(org.mockito.ArgumentMatchers.eq(SESSION), any()))
                .thenReturn(Map.of());
        ReflectionTestUtils.setField(this.service, "conversationFactStore", this.factStore);
        ReflectionTestUtils.setField(this.service, "projectionBuilder",
                new com.example.configmgr.ai.projection.ProjectionBuilder());
        ReflectionTestUtils.setField(this.service, "modelCallPreparer", this.preparer);
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> { });
        when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
        when(this.contextBuilder.buildContextMessage(any(AiContext.class))).thenReturn("task-view");
        seedRun(RUN);
    }

    private void seedRun(String runId) {
        RunSnapshot snapshot = this.store.seedRun(runId, SESSION);
        snapshot.setModelId(this.runtime.modelId());
        snapshot.setProviderId(1L);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setCreatedAtMs(1_700_000_000_000L);
        snapshot.setTurnStartedAtMs(1_699_999_999_000L);
        snapshot.setContext(AiContext.of("tasks", null, null, null, null).toMap());
        this.store.save(snapshot);
    }

    @SuppressWarnings("unchecked")
    private Map<String, BudgetPolicy.UsageAnchor> latestAnchors() {
        return (Map<String, BudgetPolicy.UsageAnchor>) ReflectionTestUtils.getField(this.service,
                "latestUsageAnchors");
    }

    private int expectedCurrentPromptTokens(String currentUserMessage) {
        ModelProjection projection = this.service.buildProjection(SESSION, AiContext.empty(), false,
                currentUserMessage, this.runtime);
        int total = 0;
        for (Message message : ResilientChatService.toSpringMessages(projection.messages())) {
            total += ContextEstimator.estimateMessage(message);
        }
        return total;
    }

    @AfterEach
    void tearDown() {
        this.watchdogExecutor.shutdownNow();
    }

    private static ChatResponse response(String text, Integer prompt, Integer completion) {
        return new ChatResponse(
                List.of(new Generation(AssistantMessage.builder().content(text).build(),
                        ChatGenerationMetadata.builder().finishReason("stop").build())),
                ChatResponseMetadata.builder().model("test-model")
                        .usage(new DefaultUsage(prompt, completion, prompt + completion)).build());
    }

    private ModelCallPreparer.PreparedModelCall prepared(String text) {
        return prepared(text, 10);
    }

    private ModelCallPreparer.PreparedModelCall prepared(String text, int estimatedPromptTokens) {
        return new ModelCallPreparer.PreparedModelCall(
                new ModelProjection("", List.of(new ProjectionMessage("system", text)), List.of()),
                List.of(new SystemMessage(text)), 128_000, estimatedPromptTokens, null, "PLANNED", false, "none", null);
    }

    private ModelCallPreparer.PreparedModelCall preparedWithLevel(String level, boolean compacted) {
        SummaryResult summaryResult = compacted
                ? new SummaryResult("五段摘要", "test-model", 100L, 20L, 0L, false, "OK") : null;
        return new ModelCallPreparer.PreparedModelCall(
                new ModelProjection("", List.of(new ProjectionMessage("system", "PREPARED-BY-HOOK")), List.of()),
                List.of(new SystemMessage("PREPARED-BY-HOOK")), 128_000, 10, null,
                compacted ? "PLANNED" : "NOT_WORTH", compacted, level, summaryResult);
    }

    private Map<String, Object> resumedDoneContext(String level, boolean compacted) {
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(preparedWithLevel(level, compacted));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", 42000, 900)));
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(RUN);
        FrameWire wire = FrameWire.attachTo(out);
        out.start(SESSION);

        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("你好")), out);

        Map<String, Object> done = FrameContract.oneOfType(wire.frames(), "done");
        @SuppressWarnings("unchecked")
        Map<String, Object> context = (Map<String, Object>) done.get("context");
        return context;
    }

    private Map<String, Object> firstTurnDoneContext(String runSuffix, String level, boolean compacted) {
        when(this.sessionService.ensure(SESSION)).thenReturn(true);
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(preparedWithLevel(level, compacted));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", 42000, 900)));
        String runId = TestRunIds.of(SESSION, runSuffix);
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(runId);
        FrameWire wire = FrameWire.attachTo(out);

        this.service.chat(runId, new AiChatRequest(SESSION, "你好", null, null, null, null, null, null, null), out);

        Map<String, Object> done = FrameContract.oneOfType(wire.frames(), "done");
        @SuppressWarnings("unchecked")
        Map<String, Object> context = (Map<String, Object>) done.get("context");
        return context;
    }

    @SuppressWarnings("unchecked")
    private static void assertDoneContextScalars(Map<String, Object> context, String expectedLevel) {
        assertThat(context).containsKeys("usedTokens", "level", "est", "circuit", "budget",
                "summaryVersion", "summaryCoveredSeq");
        assertThat(context.get("level")).isEqualTo(expectedLevel);
        Map<String, Object> budget = (Map<String, Object>) context.get("budget");
        assertThat(budget).containsKeys("P", "q", "h", "m", "needsRecalibration");
    }

    @Test
    void resumedDoneLevelFollowsPreparedAuto() {
        assertDoneContextScalars(resumedDoneContext("AUTO", true), "AUTO");
    }

    @Test
    void resumedDoneLevelFollowsPreparedOverflow() {
        assertDoneContextScalars(resumedDoneContext("OVERFLOW", true), "OVERFLOW");
    }

    @Test
    void resumedDoneLevelIsNoneWhenNotCompacted() {
        assertDoneContextScalars(resumedDoneContext("none", false), "none");
    }

    @Test
    void firstTurnDoneLevelFollowsPreparedAuto() {
        assertDoneContextScalars(firstTurnDoneContext("level-auto", "AUTO", true), "AUTO");
    }

    @Test
    void firstTurnDoneLevelFollowsPreparedOverflow() {
        assertDoneContextScalars(firstTurnDoneContext("level-overflow", "OVERFLOW", true), "OVERFLOW");
    }

    @Test
    void firstTurnDoneLevelIsNoneWhenNotCompacted() {
        assertDoneContextScalars(firstTurnDoneContext("level-none", "none", false), "none");
    }

    @Test
    void doneLevelComesFromPreparedNotExistingActiveSummary() {
        SummaryView active = new SummaryView("sum-old", 3L, 4L, "hash-old", "test-model", "v1",
                SummaryView.ACTIVE, 10L, 5L, java.time.Instant.now(), "PLANNED", "旧摘要");
        ConversationSnapshot withActive = new ConversationSnapshot(SESSION, 1L, 101L,
                java.time.Instant.now(), java.time.Instant.now(), java.time.Instant.now(),
                "ACTIVE", 1, 5L, List.of(), active, List.of(), false);
        when(this.factStore.loadTail(SESSION, 1)).thenReturn(withActive);

        Map<String, Object> context = resumedDoneContext("none", false);

        assertThat(context.get("level")).as("level 由本次 prepare 驱动，不由既有 ACTIVE 摘要反推").isEqualTo("none");
        assertThat(context).containsEntry("summaryId", "sum-old")
                .containsEntry("summaryVersion", "3").containsEntry("summaryCoveredSeq", "4");
    }

    @Test
    void resumedAttemptInvokesUnifiedPrepareAndDoneContextHasNewScalars() {
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(prepared("PREPARED-BY-HOOK"));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", 42000, 900)));
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(RUN);
        FrameWire wire = FrameWire.attachTo(out);
        out.start(SESSION);

        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("你好")), out);

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(this.chatModel).stream(promptCaptor.capture());
        assertThat(promptCaptor.getValue().getInstructions()).extracting(Message::getText)
                .contains("PREPARED-BY-HOOK");
        verify(this.preparer, times(1)).prepareModelCall(any(ModelCallPreparer.PrepareRequest.class));
        List<Map<String, Object>> frames = wire.frames();
        FrameContract.assertConformant(frames);
        Map<String, Object> done = FrameContract.oneOfType(frames, "done");
        @SuppressWarnings("unchecked")
        Map<String, Object> context = (Map<String, Object>) done.get("context");
        assertThat(context).containsKeys("budget", "summaryVersion", "summaryCoveredSeq");
        @SuppressWarnings("unchecked")
        Map<String, Object> budget = (Map<String, Object>) context.get("budget");
        assertThat(budget).containsKeys("P", "q", "h", "m", "needsRecalibration");
    }

    @Test
    void firstTurnNewTurnPromptDeltaUsesCurrentCompleteProjectionMinusAnchor() {
        latestAnchors().put(SESSION, new BudgetPolicy.UsageAnchor(1L));
        when(this.sessionService.ensure(SESSION)).thenReturn(true);
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(prepared("PREPARED-BY-HOOK"));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", 42000, 900)));
        String runId = TestRunIds.of(SESSION, "first-turn-delta");
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(runId);
        String userMessage = "新增用户输入";

        this.service.chat(runId, new AiChatRequest(SESSION, userMessage, null, null, null, null, null, null, null),
                out);

        ArgumentCaptor<ModelCallPreparer.PrepareRequest> requestCaptor =
                ArgumentCaptor.forClass(ModelCallPreparer.PrepareRequest.class);
        verify(this.preparer).prepareModelCall(requestCaptor.capture());
        int expectedDelta = expectedCurrentPromptTokens(userMessage) - 1;
        assertThat(expectedDelta).isPositive();
        assertThat(requestCaptor.getValue().promptDeltaTokens()).isEqualTo(expectedDelta);
    }

    @Test
    void resumedAttemptPromptDeltaCanBeNegativeFromCurrentProjectionMinusAnchor() {
        int oldAnchoredProjection = 1_000_000;
        latestAnchors().put(SESSION, new BudgetPolicy.UsageAnchor((long) oldAnchoredProjection));
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(prepared("PREPARED-BY-HOOK"));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", 42000, 900)));
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(RUN);
        out.start(SESSION);

        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("你好")), out);

        ArgumentCaptor<ModelCallPreparer.PrepareRequest> requestCaptor =
                ArgumentCaptor.forClass(ModelCallPreparer.PrepareRequest.class);
        verify(this.preparer, times(1)).prepareModelCall(requestCaptor.capture());
        int expectedDelta = expectedCurrentPromptTokens(null) - oldAnchoredProjection;
        assertThat(expectedDelta).isNegative();
        assertThat(requestCaptor.getValue().promptDeltaTokens()).isEqualTo(expectedDelta);
    }

    @Test
    void resumedSecondTurnPromptDeltaUsesStoredAnchorProjectionEstimate() {
        int storedEstimate = 10;
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(prepared("PREPARED-BY-HOOK", storedEstimate));
        when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("ok", 42000, 900)));
        SseChatEmitter firstOut = TestRunRegistryFactory.create(this.store, null).of(RUN);
        firstOut.start(SESSION);
        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("第一轮")), firstOut);

        String secondRun = TestRunIds.of(SESSION, "b7c-resume-second");
        seedRun(secondRun);
        SseChatEmitter secondOut = TestRunRegistryFactory.create(this.store, null).of(secondRun);
        secondOut.start(SESSION);
        this.service.driveResumed(secondRun, SESSION, AiContext.empty(), List.of(new UserMessage("第二轮")),
                secondOut);

        ArgumentCaptor<ModelCallPreparer.PrepareRequest> requestCaptor =
                ArgumentCaptor.forClass(ModelCallPreparer.PrepareRequest.class);
        verify(this.preparer, times(2)).prepareModelCall(requestCaptor.capture());
        int expectedDelta = expectedCurrentPromptTokens(null) - storedEstimate;
        assertThat(expectedDelta).isPositive();
        assertThat(requestCaptor.getAllValues().get(1).promptDeltaTokens()).isEqualTo(expectedDelta);
    }

    @Test
    void normalRetryPromptDeltaIsRecomputedAgainstPreviousAttemptUsageAndEstimate() {
        int previousEstimate = 10;
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(prepared("PREPARED-BY-HOOK", previousEstimate));
        when(this.chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.just(response("", 42000, 100)), Flux.just(response("ok", 42000, 900)));
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(RUN);
        out.start(SESSION);

        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("你好")), out);

        ArgumentCaptor<ModelCallPreparer.PrepareRequest> requestCaptor =
                ArgumentCaptor.forClass(ModelCallPreparer.PrepareRequest.class);
        verify(this.preparer, times(2)).prepareModelCall(requestCaptor.capture());
        int currentPrompt = expectedCurrentPromptTokens(null);
        assertThat(requestCaptor.getAllValues().get(0).promptDeltaTokens()).isEqualTo(currentPrompt);
        assertThat(requestCaptor.getAllValues().get(1).promptDeltaTokens())
                .isEqualTo(currentPrompt - previousEstimate)
                .isPositive();
    }

    @Test
    void normalRetryPromptDeltaCanBeNegativeFromStoredAnchorProjectionEstimate() {
        int previousEstimate = 10_000_000;
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(prepared("PREPARED-BY-HOOK", previousEstimate));
        when(this.chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.just(response("", 42000, 100)), Flux.just(response("ok", 42000, 900)));
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(RUN);
        out.start(SESSION);

        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("你好")), out);

        ArgumentCaptor<ModelCallPreparer.PrepareRequest> requestCaptor =
                ArgumentCaptor.forClass(ModelCallPreparer.PrepareRequest.class);
        verify(this.preparer, times(2)).prepareModelCall(requestCaptor.capture());
        int expectedDelta = expectedCurrentPromptTokens(null) - previousEstimate;
        assertThat(expectedDelta).isNegative();
        assertThat(requestCaptor.getAllValues().get(1).promptDeltaTokens()).isEqualTo(expectedDelta);
    }

    @Test
    void providerOverflowInvokesOverflowPrepareOnceAndRetriesExtraAttempt() {
        AtomicInteger streamCalls = new AtomicInteger();
        when(this.preparer.prepareModelCall(any(ModelCallPreparer.PrepareRequest.class)))
                .thenReturn(prepared("PREPARED-BY-HOOK"));
        when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            if (streamCalls.getAndIncrement() == 0) {
                return Flux.error(new RuntimeException("context length exceeded"));
            }
            return Flux.just(response("ok", 42000, 900));
        });
        SseChatEmitter out = TestRunRegistryFactory.create(this.store, null).of(RUN);
        out.start(SESSION);

        this.service.driveResumed(RUN, SESSION, AiContext.empty(), List.of(new UserMessage("你好")), out);

        ArgumentCaptor<ModelCallPreparer.PrepareRequest> requestCaptor =
                ArgumentCaptor.forClass(ModelCallPreparer.PrepareRequest.class);
        verify(this.preparer, times(2)).prepareModelCall(requestCaptor.capture());
        assertThat(requestCaptor.getAllValues().get(0).overflow()).isFalse();
        assertThat(requestCaptor.getAllValues().get(1).overflow()).isTrue();
        verify(this.chatModel, times(2)).stream(any(Prompt.class));
    }
}
