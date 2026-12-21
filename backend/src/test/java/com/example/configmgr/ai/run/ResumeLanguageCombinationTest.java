package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory;
import com.example.configmgr.ai.gate.ToolExecutionEnvelope;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.recovery.RecoveryOfferResult;
import com.example.configmgr.ai.recovery.RecoveryWorkQueue;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextTaskDecorator;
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
import com.example.configmgr.task.service.TaskService;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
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
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 国际化最终验收 §10 缺口 C：同一条真实续跑准备 + 驱动调用链上同时断言
 * SYSTEM 提示 UI locale、工具执行信封语言、同步 preflight 语言与驱动 worker 语言四者一致。
 *
 * <p>链路层级：真实 {@link ResumeService} 准备（真实 {@link ResilientChatService#systemPromptText} 重建 SYSTEM）
 * → 真实 {@link RequestContextTaskDecorator} 装饰的挂起线程池驱动 worker（spy 捕获 worker 语言）
 * → 真实 {@link ResilientChatService#driveResumed} / {@code buildResumedPrompt}
 * → 官方 {@link ReasoningAwareOpenAiChatModel} Reactor 工具循环（mock {@code OpenAiApi}）
 * → 真实 {@link SpToolCallingManager} 同步 preflight 与工具主体（mock {@link ToolPreflightService} 仅捕获语言/身份）。
 */
class ResumeLanguageCombinationTest {

    private static final String RUN_ID = "run-resume-language-combination";

    private static final String SESSION_ID = "s-resume-language-combination";

    private static final TenantUser TEST_IDENTITY = new TenantUser(1L, 101L);

    private static final String CONFIRM_TOOL = "start_export";

    private static final String READ_TOOL = "check_job_status";

    private static final AiContext TASK_CONTEXT = AiContext.of("export", "EXPORT", "EXPORT", null, null);

    private InMemoryRunStore store;

    private RunRegistry registry;

    private final AiProperties properties = new AiProperties();

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

    private final AiConfigService aiConfigService = mock(AiConfigService.class);

    private final ChatMemory chatMemory = mock(ChatMemory.class);

    private final AiSessionService sessionService = mock(AiSessionService.class);

    private final TaskService taskService = mock(TaskService.class);

    private final AtomicReference<String> preflightLanguage = new AtomicReference<>();

    private final AtomicReference<TenantUser> preflightIdentity = new AtomicReference<>();

    private final AtomicReference<String> preflightThread = new AtomicReference<>();

    private final AtomicReference<String> bodyLanguage = new AtomicReference<>();

    private final AtomicReference<TenantUser> bodyIdentity = new AtomicReference<>();

    private final AtomicReference<String> bodyEnvelopeLanguage = new AtomicReference<>();

    private final AtomicReference<String> driveWorkerLanguage = new AtomicReference<>();

    private final AtomicReference<String> driveWorkerThread = new AtomicReference<>();

    private final AtomicReference<String> driveWorkerAfterLanguage = new AtomicReference<>();

    private final AtomicReference<ChatCompletionRequest> firstApiRequest = new AtomicReference<>();

    private RunSnapshot seededSnapshot;

    private final List<ChatCompletionRequest> apiRequests = Collections.synchronizedList(new ArrayList<>());

    private final CountDownLatch driveDone = new CountDownLatch(1);

    private final AtomicReference<Throwable> driveFailure = new AtomicReference<>();

    private LoopTools loopTools;

    private ToolRegistry toolRegistry;

    private ExecutorService timeoutPool;

    private ScheduledExecutorService watchdog;

    private ThreadPoolTaskExecutor suspendExecutor;

    private ResilientChatService chatService;

    private ResumeService resumeService;

    @BeforeEach
    void setUp() throws Exception {
        this.store = spy(new InMemoryRunStore());
        doNothing().when(this.store).completeExecution(anyString(), any(PendingToolCall.class), anyLong(), anyString());
        this.registry = TestRunRegistryFactory.create(this.store, this.properties);
        this.timeoutPool = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ai-tool-timeout-resume-combo");
            thread.setDaemon(true);
            return thread;
        });
        this.watchdog = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "resume-combo-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        this.suspendExecutor = new ThreadPoolTaskExecutor();
        this.suspendExecutor.setCorePoolSize(1);
        this.suspendExecutor.setMaxPoolSize(1);
        this.suspendExecutor.setThreadNamePrefix("ai-suspend-resume-combo-");
        this.suspendExecutor.setTaskDecorator(new RequestContextTaskDecorator());
        this.suspendExecutor.initialize();

        when(this.cancellations.cancelState(anyString()))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
        });
        when(this.chatMemory.get(anyString())).thenReturn(List.of());
        when(this.preflight.prepareExport(anyString(), anyString(), anyString(), any(AiContext.class)))
                .thenAnswer(invocation -> invocation.getArgument(2));
        when(this.preflight.inspect(eq(CONFIRM_TOOL), anyString(), any(AiContext.class), any(), any(), anyBoolean())).thenAnswer(invocation -> {
            this.preflightLanguage.set(RequestContextUtils.currentLocale());
            this.preflightIdentity.set(RequestContextUtils.currentOrNull());
            this.preflightThread.set(Thread.currentThread().getName());
            return failingReport();
        });
        this.loopTools = new LoopTools();
        this.toolRegistry = new ToolRegistry(this.loopTools);
        this.toolRegistry.init();

        AiConfigService.ResolvedProvider resolved = new AiConfigService.ResolvedProvider(7L, "deepseek",
                "http://placeholder", "/chat/completions", "deepseek-flash", "sk-test", "fp", false);
        when(this.aiConfigService.resolveChatTarget(7L, "deepseek-flash"))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(resolved, "deepseek-flash")));

        seedSnapshot();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (this.suspendExecutor != null) {
            this.suspendExecutor.shutdown();
        }
        if (this.watchdog != null) {
            this.watchdog.shutdownNow();
        }
        if (this.timeoutPool != null) {
            this.timeoutPool.shutdownNow();
        }
    }

    @Test
    void englishRecordLanguageDrivesSystemEnvelopePreflightAndWorkerOnChineseRequestThread() throws Exception {
        runCombination(RequestContext.ZH, RequestContext.EN);
    }

    @Test
    void chineseRecordLanguageDrivesSystemEnvelopePreflightAndWorkerOnEnglishRequestThread() throws Exception {
        runCombination(RequestContext.EN, RequestContext.ZH);
    }

    @Test
    void resumeEntryWithoutLanguageUsesChineseRecordLanguageAcrossSystemEnvelopePreflightAndWorker() throws Exception {
        runCombination(null, RequestContext.ZH);
    }

    @Test
    void manualHttpScanWithoutQueueUsesEnglishRecordLanguageEvenOnChineseRequestThread() throws Exception {
        runCombination(RequestContext.ZH, RequestContext.EN, true, false);
    }

    @Test
    void manualHttpScanWithSharedQueueUsesEnglishRecordLanguageEvenOnChineseRequestThread() throws Exception {
        runCombination(RequestContext.ZH, RequestContext.EN, true, true);
    }

    private void runCombination(String requestLanguage, String expectedLanguage) throws Exception {
        runCombination(requestLanguage, expectedLanguage, false, false);
    }

    private void runCombination(String requestLanguage, String expectedLanguage, boolean manualScan,
                                boolean withSharedQueue) throws Exception {
        this.seededSnapshot.setLanguage(expectedLanguage);
        try (RequestContextUtils.SafeCloseable seedScope =
                     RequestContextUtils.useContext(TEST_IDENTITY, expectedLanguage)) {
            this.store.save(this.seededSnapshot);
        }
        OpenAiApi api = mock(OpenAiApi.class);
        Deque<Flux<ChatCompletionChunk>> responses = new ArrayDeque<>(List.of(
                Flux.just(toolCallChunk("call-confirm-1", CONFIRM_TOOL, "{\"taskId\":7}")),
                Flux.just(toolCallChunk("call-read-1", READ_TOOL, "{\"taskId\":7}")),
                Flux.just(textChunk("组合续跑完成"))));
        when(api.chatCompletionStream(any(), any())).thenAnswer(invocation -> {
            ChatCompletionRequest request = invocation.getArgument(0);
            this.apiRequests.add(request);
            this.firstApiRequest.compareAndSet(null, request);
            Flux<ChatCompletionChunk> next = responses.poll();
            if (next == null) {
                throw new IllegalStateException("unexpected extra upstream request");
            }
            return next;
        });
        ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
                OpenAiChatOptions.builder().model("deepseek-flash").build(),
                SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, this.toolRegistry,
                        this.codec, this.beacon, this.cancellations, this.limiter, List.of(), this.preflight,
                        null, null, null, this.properties, this.timeoutPool),
                RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);
        ProviderRuntime runtime = new ProviderRuntime(7L, "deepseek", "deepseek-flash", "http://placeholder",
                "/chat/completions", "7|fp", OpenAiChatOptions.builder().model("deepseek-flash").build(), null,
                model, mock(ChatClient.class));
        when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
        when(this.providerRegistry.current()).thenReturn(runtime);
        when(this.providerRegistry.target(eq(7L), eq("deepseek-flash")))
                .thenReturn(Optional.of(new AiConfigService.ChatTarget(
                        new AiConfigService.ResolvedProvider(7L, "deepseek", "http://placeholder", "/chat/completions",
                                "deepseek-flash", "sk-test", "fp", false), "deepseek-flash")));
        when(this.providerRegistry.forFrozenRequest(any(), anyString(), any(), any(), anyBoolean(), any()))
                .thenReturn(runtime);

        ResilientChatService realChatService = new ResilientChatService(this.providerRegistry, this.chatMemory,
                this.codec, this.store, this.registry, this.toolRegistry, new ContextBuilder(this.taskService),
                this.sessionService, this.properties, this.cancellations, this.beacon, this.watchdog);
        this.chatService = spy(realChatService);
        doAnswer(invocation -> {
            this.driveWorkerLanguage.set(RequestContextUtils.currentLocale());
            this.driveWorkerThread.set(Thread.currentThread().getName());
            try {
                invocation.callRealMethod();
            }
            catch (Throwable ex) {
                this.driveFailure.set(ex);
                throw ex;
            }
            finally {
                this.driveWorkerAfterLanguage.set(RequestContextUtils.currentLocale());
                this.driveDone.countDown();
            }
            return null;
        }).when(this.chatService).driveResumed(anyString(), anyString(), any(AiContext.class), anyList(),
                any(SseChatEmitter.class));

        this.resumeService = new ResumeService(this.store, this.registry, this.codec, this.chatService,
                SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, this.toolRegistry,
                        this.codec, this.beacon, this.cancellations, this.limiter, List.of(), this.preflight,
                        null, null, null, this.properties, this.timeoutPool),
                this.suspendExecutor, this.properties, this.cancellations, this.limiter);
        ReflectionTestUtils.setField(this.resumeService, "aiConfigService", this.aiConfigService);

        RecoveryWorkQueue sharedQueue = null;
        if (manualScan) {
            ResumeService scanService = spy(this.resumeService);
            doReturn(List.of(startupCandidate())).when(scanService)
                    .listRunsForRecoveryAfter(anyInt(), anyLong(), any());
            StartupResumeRunner runner = new StartupResumeRunner(scanService, this.store, this.properties,
                    alwaysAvailable());
            if (withSharedQueue) {
                sharedQueue = mock(RecoveryWorkQueue.class);
                when(sharedQueue.offerIfAbsent(any(), eq(RUN_ID), any()))
                        .thenReturn(RecoveryOfferResult.offered());
                runner.setRecoveryWorkQueue(sharedQueue);
            }
            try (RequestContextUtils.SafeCloseable requestScope =
                         RequestContextUtils.useContext(TEST_IDENTITY, requestLanguage)) {
                SseChatEmitter out = this.registry.of(RUN_ID);
                out.start(SESSION_ID);
                Map<String, Object> report = runner.scan(true);
                List<?> resumed = (List<?>) report.get("resumed");
                assertThat(resumed).hasSize(1);
                Map<String, Object> item = asMap(resumed.getFirst());
                assertThat(item.get("outcome")).as("手工首次恢复响应必须是直接 ResumeService 真实结局，不得伪装 QUEUED")
                        .isEqualTo(ResumeService.Outcome.ACCEPTED.name());
                assertThat(item.get("body")).isInstanceOf(Map.class);
                assertThat(asMap(item.get("body"))).containsEntry("resumed", true);
                assertThat(String.valueOf(item.get("outcome"))).isNotEqualTo("QUEUED");
                assertThat(RequestContextUtils.currentLocale()).as("续跑准备后恢复请求线程原语言")
                        .isEqualTo(requestLanguage == null ? RequestContext.ZH : requestLanguage);
            }
            if (sharedQueue != null) {
                verify(sharedQueue, never()).offer(any(), anyString(), any());
                verify(sharedQueue, never()).offerIfAbsent(any(), anyString(), any());
            }
        }
        else {
            try (RequestContextUtils.SafeCloseable requestScope =
                         RequestContextUtils.useContext(TEST_IDENTITY, requestLanguage)) {
                SseChatEmitter out = this.registry.of(RUN_ID);
                out.start(SESSION_ID);
                ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);
                assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
                assertThat(RequestContextUtils.currentLocale()).as("续跑准备后恢复请求线程原语言")
                        .isEqualTo(requestLanguage == null ? RequestContext.ZH : requestLanguage);
            }
        }
        assertThat(this.driveDone.await(15, TimeUnit.SECONDS)).as("续跑驱动必须在挂起线程池完成").isTrue();
        assertThat(this.driveFailure.get()).isNull();
        assertThat(this.apiRequests).hasSize(3);

        ChatCompletionMessage systemMessage = this.firstApiRequest.get().messages().stream()
                .filter(message -> message.role() == ChatCompletionMessage.Role.SYSTEM)
                .findFirst()
                .orElseThrow(() -> new AssertionError("续跑上游请求缺少 SYSTEM 消息"));
        assertThat(systemMessage.content())
                .as("续跑重建 SYSTEM 的 UI locale 必须使用快照记录语言")
                .contains("当前 UI locale：" + expectedLanguage)
                .doesNotContain("zh-CN")
                .doesNotContain("en-US");

        assertThat(this.preflightLanguage.get()).as("同步预检必须看到快照记录语言").isEqualTo(expectedLanguage);
        assertThat(this.preflightIdentity.get()).isEqualTo(TEST_IDENTITY);
        assertThat(this.preflightThread.get()).startsWith("boundedElastic-");

        assertThat(this.bodyLanguage.get()).as("工具主体必须看到快照记录语言").isEqualTo(expectedLanguage);
        assertThat(this.bodyIdentity.get()).isEqualTo(TEST_IDENTITY);
        assertThat(this.bodyEnvelopeLanguage.get()).as("ToolContext 中执行信封 language 必须与记录语言一致")
                .isEqualTo(expectedLanguage);

        assertThat(this.driveWorkerLanguage.get()).as("驱动 worker 必须看到快照记录语言").isEqualTo(expectedLanguage);
        assertThat(this.driveWorkerThread.get()).startsWith("ai-suspend-resume-combo-");
        assertThat(this.driveWorkerAfterLanguage.get()).as("驱动完成收尾时仍在本次记录语言作用域内，语言保持一致")
                .isEqualTo(expectedLanguage);
    }

    private static Map<String, Object> startupCandidate() {
        Map<String, Object> run = new LinkedHashMap<>();
        run.put("runId", RUN_ID);
        run.put("tenantId", TEST_IDENTITY.tenantId());
        run.put("userId", TEST_IDENTITY.userId());
        run.put("sessionId", SESSION_ID);
        run.put("status", RunSnapshot.SUSPENDED);
        run.put("updatedAtMs", System.currentTimeMillis());
        run.put("activeAtMs", System.currentTimeMillis());
        run.put("cancelled", false);
        run.put("zombieRunning", false);
        run.put("unresolvedExternal", List.of());
        return run;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static AiAvailability alwaysAvailable() {
        AiConfigService configService = mock(AiConfigService.class);
        when(configService.availability())
                .thenReturn(new AiConfigService.Availability(true, "AI_AVAILABLE", "ok"));
        return new AiAvailability(configService);
    }

    private void seedSnapshot() {
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(TEST_IDENTITY, RequestContext.ZH)) {
            RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(TEST_IDENTITY.tenantId());
            snapshot.setUserId(TEST_IDENTITY.userId());
            snapshot.setProviderId(7L);
            snapshot.setModelId("deepseek-flash");
            snapshot.setCreatedBy(this.store.instanceId());
            snapshot.setStatus(RunSnapshot.SUSPENDED);
            snapshot.setContext(TASK_CONTEXT.toMap());
            snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("继续这一轮"))));
            this.store.save(snapshot);
            this.seededSnapshot = snapshot;
        }
    }

    private static ToolPreflightService.PreflightReport failingReport() {
        return new ToolPreflightService.PreflightReport(false, Map.of("type", "EXPORT"),
                List.of(new ToolPreflightService.PreflightReport.Check("EXPORT_TASK_EXISTS", "Task available",
                        false, "missing task", Map.of())),
                "", null, "", "", "hash-language-resume-combo");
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
        return new ChatCompletionChunk("cmpl-resume-combo", List.of(choice), 1750000000L, "deepseek-flash", null, null,
                "chat.completion.chunk", null);
    }

    class LoopTools {

        @Tool(name = READ_TOOL, description = "查询作业状态和进度")
        @ToolScope("task:*")
        @ToolRisk(ToolMeta.RiskLevel.READ)
        @ToolCategory(ToolMeta.Category.R)
        @ToolChannel(ToolMeta.Channel.BACKEND)
        public String checkJobStatus(@ToolParam(description = "任务ID", required = false) Long taskId,
                                     ToolContext toolContext) {
            ResumeLanguageCombinationTest.this.bodyLanguage.set(RequestContextUtils.currentLocale());
            ResumeLanguageCombinationTest.this.bodyIdentity.set(RequestContextUtils.currentOrNull());
            Object raw = toolContext == null ? null
                    : toolContext.getContext().get(ToolExecutionEnvelope.TOOL_CONTEXT_KEY);
            if (raw instanceof ToolExecutionEnvelope envelope) {
                ResumeLanguageCombinationTest.this.bodyEnvelopeLanguage.set(envelope.language());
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
    }
}
