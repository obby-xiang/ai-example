package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolCategory;
import com.example.configmgr.ai.tool.ToolChannel;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tool.ToolRisk;
import com.example.configmgr.ai.tool.ToolScope;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.ReasoningAwareOpenAiChatModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.retry.support.RetryTemplate;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 国际化最终验收 §10 缺口 B：真实官方 Reactor 工具循环（{@link ReasoningAwareOpenAiChatModel}）
 * + mock {@code OpenAiApi} + 真实 {@link SpToolCallingManager}，分别以首轮 ChatClient/toolContext
 * 形态与续跑 Prompt/toolContext 形态执行两跳工具调用，断言执行信封 EN/ZH 贯穿同步预检与工具主体，
 * 并在正常、工具异常、超时取消、park 出口恢复 Reactor 上游线程与工具超时线程预置的完整上下文。
 */
class OfficialReactorToolLanguageLoopTest {

    private static final String HOOK_KEY = "locale-acceptance-reactor-preload";

    private static final String RUN_ID = "run-reactor-language-loop";

    private static final String SESSION_ID = "s-reactor-language-loop";

    private static final String CONFIRM_TOOL = "start_export";

    private static final String READ_TOOL = "check_job_status";

    private static final String FRONTEND_TOOL = "navigate_to";

    private static final TenantUser RECORD_IDENTITY = new TenantUser(9001L, 7L);

    private static final TenantUser PRELOADED_REACTOR_IDENTITY = new TenantUser(700L, 70L);

    private static final TenantUser PRELOADED_TIMEOUT_IDENTITY = new TenantUser(701L, 71L);

    private static final AiContext TASK_CONTEXT = AiContext.of("export", "EXPORT", "EXPORT", 7L, null);

    private InMemoryRunStore store;

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final AiProperties properties = new AiProperties();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private final AtomicReference<Observation> preflightSeen = new AtomicReference<>();

    private final AtomicReference<Observation> reactorAfterSeen = new AtomicReference<>();

    private final AtomicReference<Observation> secondHopSeen = new AtomicReference<>();

    private final List<String> apiCallThreads = Collections.synchronizedList(new ArrayList<>());

    private final List<ChatCompletionRequest> apiRequests = Collections.synchronizedList(new ArrayList<>());

    private final AtomicReference<RequestContext> reactorPreload = new AtomicReference<>();

    private final AtomicReference<RequestContextUtils.SafeCloseable> timeoutPreloadedScope = new AtomicReference<>();

    private ProbeTools tools;

    private ToolRegistry toolRegistry;

    private ExecutorService timeoutPool;

    private SpToolCallingManager manager;

    private RunSnapshot snapshot;

    @BeforeEach
    void setUp() throws Exception {
        this.store = spy(new InMemoryRunStore());
        doNothing().when(this.store).completeExecution(anyString(), any(PendingToolCall.class), anyLong(), anyString());
        this.timeoutPool = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ai-tool-timeout-reactor-probe");
            thread.setDaemon(true);
            return thread;
        });
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(RUN_ID))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
        });
        when(this.preflight.prepareExport(anyString(), anyString(), anyString(), any(AiContext.class)))
                .thenAnswer(invocation -> invocation.getArgument(2));
        when(this.preflight.inspect(eq(CONFIRM_TOOL), anyString(), any(AiContext.class), any(), any(), anyBoolean())).thenAnswer(invocation -> {
            this.preflightSeen.set(observe());
            return failingReport();
        });
        this.tools = new ProbeTools();
        this.toolRegistry = new ToolRegistry(this.tools);
        this.toolRegistry.init();
        seedSnapshot();
        this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, this.toolRegistry,
                this.codec, this.beacon, this.cancellations, this.limiter, List.of(), this.preflight, null, null, null,
                this.properties, this.timeoutPool);
        Schedulers.onScheduleHook(HOOK_KEY, runnable -> () -> {
            RequestContext preload = this.reactorPreload.get();
            if (preload == null) {
                runnable.run();
                return;
            }
            try (RequestContextUtils.SafeCloseable ignored =
                         RequestContextUtils.useContext(preload.identity(), preload.language())) {
                runnable.run();
            }
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        Schedulers.resetOnScheduleHook(HOOK_KEY);
        RequestContextUtils.SafeCloseable scope = this.timeoutPreloadedScope.getAndSet(null);
        if (scope != null) {
            this.timeoutPool.submit(scope::close).get(5, TimeUnit.SECONDS);
        }
        this.timeoutPool.shutdownNow();
    }

    @Test
    void firstTurnChatClientToolContextCarriesEnvelopeLanguageAndRestoresReactorAndTimeoutContext() throws Exception {
        assertChatClientLoopCreatesEnvelopeClosure(RequestContext.EN, RequestContext.ZH);
    }

    @Test
    void firstTurnChatClientDefaultsZhEnvelopeAndRestoresPreloadedEnglishReactorAndTimeoutContext() throws Exception {
        assertChatClientLoopCreatesEnvelopeClosure(RequestContext.ZH, RequestContext.EN);
    }

    @Test
    void resumePromptToolContextCarriesEnvelopeLanguageAndRestoresReactorAndTimeoutContext() throws Exception {
        assertResumePromptLoopCreatesEnvelopeClosure(RequestContext.EN, RequestContext.ZH);
    }

    @Test
    void resumePromptDefaultsZhEnvelopeAndRestoresPreloadedEnglishReactorAndTimeoutContext() throws Exception {
        assertResumePromptLoopCreatesEnvelopeClosure(RequestContext.ZH, RequestContext.EN);
    }

    @Test
    void toolExceptionRestoresReactorAndTimeoutContext() throws Exception {
        runExitScenario(RequestContext.EN, RequestContext.ZH, body -> {
            throw new IllegalStateException("probe tool boom");
        });
    }

    @Test
    void toolTimeoutCancellationRestoresReactorAndTimeoutContext() throws Exception {
        this.properties.getTool().setExecTimeout(Duration.ofMillis(80L));
        AtomicBoolean interrupted = new AtomicBoolean();
        runExitScenario(RequestContext.ZH, RequestContext.EN, body -> {
            try {
                Thread.sleep(5_000L);
            }
            catch (InterruptedException ex) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("probe tool interrupted", ex);
            }
        });
        assertThat(interrupted).isTrue();
    }

    @Test
    void parkExitRestoresReactorAndTimeoutContext() throws Exception {
        String envelopeLanguage = RequestContext.EN;
        String preloadLanguage = RequestContext.ZH;
        useSnapshotLanguage(envelopeLanguage);
        this.reactorPreload.set(new RequestContext(PRELOADED_REACTOR_IDENTITY, preloadLanguage));
        preloadTimeoutWorker(PRELOADED_TIMEOUT_IDENTITY, preloadLanguage);
        when(this.gate.awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class)))
                .thenThrow(new RunParkedException(RUN_ID, "call-nav-1", "FRONTEND"));
        OpenAiApi api = stubApi(Flux.just(toolCallChunk("call-nav-1", FRONTEND_TOOL, "{\"page\":\"export\"}")));
        ReasoningAwareOpenAiChatModel model = model(api);
        SpToolCallingManager.TurnTextCapture turnText = new SpToolCallingManager.TurnTextCapture();
        try (RequestContextUtils.SafeCloseable recordScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, envelopeLanguage)) {
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .model("deepseek-flash")
                    .toolCallbacks(this.toolRegistry.forContext(TASK_CONTEXT))
                    .toolContext(toolContext(turnText))
                    .build();
            Prompt prompt = new Prompt(List.of(new UserMessage("打开导出页面")), options);
            List<ChatResponse> responses = model.stream(prompt)
                    .doOnComplete(() -> this.reactorAfterSeen.set(observe()))
                    .doOnError(ex -> this.reactorAfterSeen.set(observe()))
                    .collectList()
                    .block();
            assertThat(responses).isNotNull();
            assertThat(turnText.parked()).isNotNull();
        }
        assertThat(this.apiRequests).hasSize(1);
        assertThat(this.tools.bodySeen.get()).isNull();
        assertRestoredAfterExit(envelopeLanguage, preloadLanguage);
    }

    private void assertChatClientLoopCreatesEnvelopeClosure(String envelopeLanguage,
                                                            String preloadLanguage) throws Exception {
        useSnapshotLanguage(envelopeLanguage);
        this.reactorPreload.set(new RequestContext(PRELOADED_REACTOR_IDENTITY, preloadLanguage));
        preloadTimeoutWorker(PRELOADED_TIMEOUT_IDENTITY, preloadLanguage);
        OpenAiApi api = stubApi(Flux.just(toolCallChunk("call-confirm-1", CONFIRM_TOOL, "{\"taskId\":7}")),
                Flux.just(toolCallChunk("call-read-1", READ_TOOL, "{\"taskId\":7}")),
                Flux.just(textChunk("已完成")));
        ReasoningAwareOpenAiChatModel model = model(api);
        ChatClient client = ChatClient.builder(model).build();
        try (RequestContextUtils.SafeCloseable recordScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, envelopeLanguage)) {
            ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromSnapshot(this.snapshot, 0L);
            assertThat(envelope).isNotNull();
            Map<String, Object> toolContext = new LinkedHashMap<>();
            toolContext.put("runId", RUN_ID);
            toolContext.put("sessionId", SESSION_ID);
            toolContext.put(SpToolCallingManager.TOOL_CONTEXT_TURN_TEXT, new SpToolCallingManager.TurnTextCapture());
            toolContext.put(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, envelope);
            List<ChatResponse> responses = client.prompt()
                    .user("请检查任务")
                    .toolContext(toolContext)
                    .toolCallbacks(this.toolRegistry.forContext(TASK_CONTEXT))
                    .stream()
                    .chatResponse()
                    .doOnComplete(() -> this.reactorAfterSeen.set(observe()))
                    .doOnError(ex -> this.reactorAfterSeen.set(observe()))
                    .collectList()
                    .block();
            assertThat(responses).isNotNull();
            assertThat(responses).isNotEmpty();
        }
        verify(api, times(3)).chatCompletionStream(any(), any());
        assertLoopClosure(envelopeLanguage, preloadLanguage);
    }

    private void assertResumePromptLoopCreatesEnvelopeClosure(String envelopeLanguage,
                                                              String preloadLanguage) throws Exception {
        useSnapshotLanguage(envelopeLanguage);
        this.reactorPreload.set(new RequestContext(PRELOADED_REACTOR_IDENTITY, preloadLanguage));
        preloadTimeoutWorker(PRELOADED_TIMEOUT_IDENTITY, preloadLanguage);
        OpenAiApi api = stubApi(Flux.just(toolCallChunk("call-confirm-1", CONFIRM_TOOL, "{\"taskId\":7}")),
                Flux.just(toolCallChunk("call-read-1", READ_TOOL, "{\"taskId\":7}")),
                Flux.just(textChunk("已完成")));
        ReasoningAwareOpenAiChatModel model = model(api);
        AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);
        ProviderRuntime runtime = new ProviderRuntime(7L, "deepseek", "deepseek-flash", "http://placeholder",
                "/chat/completions", "7|fp", OpenAiChatOptions.builder().model("deepseek-flash").build(), null,
                model, mock(ChatClient.class));
        when(providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        java.util.concurrent.ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "reactor-loop-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        ResilientChatService chatService = new ResilientChatService(providerRegistry, mock(ChatMemory.class),
                this.codec, this.store, this.registry, this.toolRegistry, mock(ContextBuilder.class),
                mock(AiSessionService.class), this.properties, this.cancellations, this.beacon, watchdog);
        try {
            Prompt resumePrompt;
            try (RequestContextUtils.SafeCloseable recordScope =
                         RequestContextUtils.useContext(RECORD_IDENTITY, envelopeLanguage)) {
                resumePrompt = chatService.buildResumedPrompt(RUN_ID, SESSION_ID, TASK_CONTEXT,
                        List.of(new UserMessage("继续执行")));
                assertThat(resumePrompt.getOptions()).isInstanceOf(OpenAiChatOptions.class);
                OpenAiChatOptions resumedOptions = (OpenAiChatOptions) resumePrompt.getOptions();
                assertThat(resumedOptions.getToolContext()).containsKey(ToolExecutionEnvelope.TOOL_CONTEXT_KEY);
                assertThat(ToolExecutionEnvelope.fromToolContext(resumedOptions.getToolContext()))
                        .isNotNull()
                        .extracting(ToolExecutionEnvelope::language)
                        .isEqualTo(envelopeLanguage);
                List<ChatResponse> responses = model.stream(resumePrompt)
                        .doOnComplete(() -> this.reactorAfterSeen.set(observe()))
                        .doOnError(ex -> this.reactorAfterSeen.set(observe()))
                        .collectList()
                        .block();
                assertThat(responses).isNotNull();
                assertThat(responses).isNotEmpty();
            }
        }
        finally {
            watchdog.shutdownNow();
        }
        verify(api, times(3)).chatCompletionStream(any(), any());
        assertLoopClosure(envelopeLanguage, preloadLanguage);
    }

    private void runExitScenario(String envelopeLanguage, String preloadLanguage,
                                 Consumer<String> bodyBehavior) throws Exception {
        useSnapshotLanguage(envelopeLanguage);
        this.reactorPreload.set(new RequestContext(PRELOADED_REACTOR_IDENTITY, preloadLanguage));
        preloadTimeoutWorker(PRELOADED_TIMEOUT_IDENTITY, preloadLanguage);
        this.tools.bodyBehavior.set(bodyBehavior);
        OpenAiApi api = stubApi(Flux.just(toolCallChunk("call-read-1", READ_TOOL, "{\"taskId\":7}")),
                Flux.just(textChunk("已完成")));
        ReasoningAwareOpenAiChatModel model = model(api);
        try (RequestContextUtils.SafeCloseable recordScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, envelopeLanguage)) {
            ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromSnapshot(this.snapshot, 0L);
            Map<String, Object> toolContext = new LinkedHashMap<>();
            toolContext.put("runId", RUN_ID);
            toolContext.put("sessionId", SESSION_ID);
            toolContext.put(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, envelope);
            OpenAiChatOptions options = OpenAiChatOptions.builder()
                    .model("deepseek-flash")
                    .toolCallbacks(this.toolRegistry.forContext(TASK_CONTEXT))
                    .toolContext(toolContext)
                    .build();
            Prompt prompt = new Prompt(List.of(new UserMessage("检查任务")), options);
            List<ChatResponse> responses = model.stream(prompt)
                    .doOnComplete(() -> this.reactorAfterSeen.set(observe()))
                    .doOnError(ex -> this.reactorAfterSeen.set(observe()))
                    .collectList()
                    .block();
            assertThat(responses).isNotNull();
        }
        verify(api, times(2)).chatCompletionStream(any(), any());
        assertThat(this.tools.bodySeen.get()).isNotNull();
        assertThat(this.tools.bodySeen.get().language()).isEqualTo(envelopeLanguage);
        assertThat(this.tools.bodySeen.get().identity()).isEqualTo(RECORD_IDENTITY);
        assertRestoredAfterExit(envelopeLanguage, preloadLanguage);
    }

    private void assertLoopClosure(String envelopeLanguage, String preloadLanguage) throws Exception {
        Observation preflightObs = this.preflightSeen.get();
        assertThat(preflightObs).isNotNull();
        assertThat(preflightObs.language()).isEqualTo(envelopeLanguage);
        assertThat(preflightObs.identity()).isEqualTo(RECORD_IDENTITY);
        assertThat(preflightObs.thread()).startsWith("boundedElastic-");

        Observation body = this.tools.bodySeen.get();
        assertThat(body).isNotNull();
        assertThat(body.language()).as("工具主体必须看到执行信封语言").isEqualTo(envelopeLanguage);
        assertThat(body.identity()).isEqualTo(RECORD_IDENTITY);
        assertThat(this.tools.bodyEnvelopeLanguage.get()).as("工具主体经 ToolContext 读到的执行信封语言一致")
                .isEqualTo(envelopeLanguage);

        assertThat(this.apiCallThreads).hasSize(3);
        assertThat(this.apiCallThreads.get(1)).as("工具后续跳必须发生在官方 Reactor boundedElastic 线程")
                .startsWith("boundedElastic-");
        assertThat(this.secondHopSeen.get()).isNotNull();
        assertThat(this.secondHopSeen.get().thread()).startsWith("boundedElastic-");
        assertThat(this.secondHopSeen.get().language()).as("工具返回后 Reactor 线程恢复进入前预置语言")
                .isEqualTo(preloadLanguage);
        assertThat(this.secondHopSeen.get().identity()).isEqualTo(PRELOADED_REACTOR_IDENTITY);

        assertRestoredAfterExit(envelopeLanguage, preloadLanguage);
    }

    private void assertRestoredAfterExit(String envelopeLanguage, String preloadLanguage)
            throws Exception {
        Observation reactorAfter = this.reactorAfterSeen.get();
        assertThat(reactorAfter).isNotNull();
        assertThat(reactorAfter.thread()).startsWith("boundedElastic-");
        assertThat(reactorAfter.language()).as("Reactor 上游线程正常/异常/取消/park 出口恢复预置语言")
                .isEqualTo(preloadLanguage);
        assertThat(reactorAfter.identity()).as("Reactor 上游线程出口恢复预置身份")
                .isEqualTo(PRELOADED_REACTOR_IDENTITY);
        Observation timeoutWorker = this.timeoutPool.submit(OfficialReactorToolLanguageLoopTest::observe)
                .get(5, TimeUnit.SECONDS);
        assertThat(timeoutWorker.language()).as("工具超时执行器线程恢复预置语言").isEqualTo(preloadLanguage);
        assertThat(timeoutWorker.identity()).as("工具超时执行器线程恢复预置身份")
                .isEqualTo(PRELOADED_TIMEOUT_IDENTITY);
    }

    @SafeVarargs
    private OpenAiApi stubApi(Flux<ChatCompletionChunk>... responses) {
        OpenAiApi api = mock(OpenAiApi.class);
        Deque<Flux<ChatCompletionChunk>> queue = new ArrayDeque<>(List.of(responses));
        try {
            when(api.chatCompletionStream(any(), any())).thenAnswer(invocation -> {
                this.apiCallThreads.add(Thread.currentThread().getName());
                this.apiRequests.add(invocation.getArgument(0));
                if (this.apiCallThreads.size() >= 2) {
                    this.secondHopSeen.set(observe());
                }
                Flux<ChatCompletionChunk> next = queue.poll();
                if (next == null) {
                    throw new IllegalStateException("unexpected extra upstream request");
                }
                return next;
            });
        }
        catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
        return api;
    }

    private ReasoningAwareOpenAiChatModel model(OpenAiApi api) {
        return new ReasoningAwareOpenAiChatModel(api,
                OpenAiChatOptions.builder().model("deepseek-flash").build(), this.manager,
                RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);
    }

    private Map<String, Object> toolContext(SpToolCallingManager.TurnTextCapture turnText) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("runId", RUN_ID);
        context.put("sessionId", SESSION_ID);
        context.put(SpToolCallingManager.TOOL_CONTEXT_TURN_TEXT, turnText);
        context.put(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, ToolExecutionEnvelope.fromSnapshot(this.snapshot, 0L));
        return context;
    }

    private void seedSnapshot() {
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            RunSnapshot seeded = this.store.seedRun(RUN_ID, SESSION_ID);
            seeded.setTenantId(RECORD_IDENTITY.tenantId());
            seeded.setUserId(RECORD_IDENTITY.userId());
            seeded.setProviderId(7L);
            seeded.setModelId("deepseek-flash");
            seeded.setCreatedBy(this.store.instanceId());
            seeded.setContext(TASK_CONTEXT.toMap());
            this.store.save(seeded);
            this.snapshot = seeded;
        }
    }

    private void useSnapshotLanguage(String language) {
        this.snapshot.setLanguage(language);
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, language)) {
            this.store.save(this.snapshot);
        }
    }

    private void preloadTimeoutWorker(TenantUser identity, String language) throws Exception {
        AtomicReference<RequestContextUtils.SafeCloseable> scope = new AtomicReference<>();
        this.timeoutPool.submit(() -> scope.set(RequestContextUtils.useContext(identity, language)))
                .get(5, TimeUnit.SECONDS);
        this.timeoutPreloadedScope.set(scope.get());
    }

    private static Observation observe() {
        return new Observation(Thread.currentThread().getName(), RequestContextUtils.currentLocale(),
                RequestContextUtils.currentOrNull());
    }

    private static ToolPreflightService.PreflightReport failingReport() {
        return new ToolPreflightService.PreflightReport(false, Map.of("type", "EXPORT"),
                List.of(new ToolPreflightService.PreflightReport.Check("EXPORT_TASK_EXISTS", "Task available",
                        false, "missing task", Map.of())),
                "", null, "", "", "hash-language-reactor");
    }

    private static ChatCompletionChunk toolCallChunk(String callId, String name, String arguments) {
        ChatCompletionMessage.ToolCall toolCall = new ChatCompletionMessage.ToolCall(callId, "function",
                new ChatCompletionMessage.ChatCompletionFunction(name, arguments));
        ChatCompletionMessage delta = new ChatCompletionMessage("", ChatCompletionMessage.Role.ASSISTANT, null,
                null, List.of(toolCall), null, null, null, null);
        return chunk(ChatCompletionFinishReason.TOOL_CALLS, delta);
    }

    private static ChatCompletionChunk textChunk(String content) {
        ChatCompletionMessage delta = new ChatCompletionMessage(content, ChatCompletionMessage.Role.ASSISTANT, null,
                null, null, null, null, null, null);
        return chunk(ChatCompletionFinishReason.STOP, delta);
    }

    private static ChatCompletionChunk chunk(ChatCompletionFinishReason finishReason, ChatCompletionMessage delta) {
        ChatCompletionChunk.ChunkChoice choice = new ChatCompletionChunk.ChunkChoice(finishReason, 0, delta, null);
        return new ChatCompletionChunk("cmpl-reactor-lang", List.of(choice), 1750000000L, "deepseek-flash", null, null,
                "chat.completion.chunk", null);
    }

    private record Observation(String thread, String language, TenantUser identity) {
    }

    static class ProbeTools {

        private final AtomicReference<Observation> bodySeen = new AtomicReference<>();

        private final AtomicReference<String> bodyEnvelopeLanguage = new AtomicReference<>();

        private final AtomicReference<Consumer<String>> bodyBehavior = new AtomicReference<>();

        @Tool(name = READ_TOOL, description = "查询作业状态和进度")
        @ToolScope("task:*")
        @ToolRisk(ToolMeta.RiskLevel.READ)
        @ToolCategory(ToolMeta.Category.R)
        @ToolChannel(ToolMeta.Channel.BACKEND)
        public String checkJobStatus(@ToolParam(description = "任务ID", required = false) Long taskId,
                                     org.springframework.ai.chat.model.ToolContext toolContext) {
            this.bodySeen.set(observe());
            Object raw = toolContext == null ? null : toolContext.getContext().get(ToolExecutionEnvelope.TOOL_CONTEXT_KEY);
            if (raw instanceof ToolExecutionEnvelope envelope) {
                this.bodyEnvelopeLanguage.set(envelope.language());
            }
            Consumer<String> behavior = this.bodyBehavior.get();
            if (behavior != null) {
                behavior.accept("check_job_status");
            }
            return "任务 #" + taskId + "：无在途作业";
        }

        @Tool(name = CONFIRM_TOOL, description = "启动导出作业（确认门）")
        @ToolScope({ "page:tasks", "task:EXPORT/EXPORT" })
        @ToolRisk(ToolMeta.RiskLevel.DANGER)
        @ToolCategory(ToolMeta.Category.J)
        @ToolChannel(ToolMeta.Channel.BACKEND)
        public String startExport(@ToolParam(description = "任务ID") Long taskId) {
            return "不应被执行";
        }

        @Tool(name = FRONTEND_TOOL, description = "驱动前端页面导航")
        @ToolScope("*")
        @ToolRisk(ToolMeta.RiskLevel.READ)
        @ToolCategory(ToolMeta.Category.U)
        @ToolChannel(ToolMeta.Channel.FRONTEND)
        public String navigateTo(@ToolParam(description = "目标页面") String page,
                                 @ToolParam(description = "任务ID", required = false) Long taskId) {
            return "前端哨兵桩（永不执行）";
        }
    }
}
