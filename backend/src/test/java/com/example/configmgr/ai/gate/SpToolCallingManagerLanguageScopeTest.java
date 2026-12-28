package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 国际化第 4 步：官方工具接缝的完整上下文作用域（信封身份+语言）。
 *
 * <p>
 * 模拟 Reactor 上游线程预置不同的身份/语言：同步预检、工具主体与工具超时线程都必须看到
 * 执行信封里的记录身份与语言；正常、异常、park 后恢复外层完整上下文。
 */
class SpToolCallingManagerLanguageScopeTest {

    private static final String RUN_ID = "run-tool-language-scope";

    private static final String SESSION_ID = "s-tool-language-scope";

    private static final String READ_TOOL = "list_tasks";

    private static final String CONFIRM_TOOL = "start_export";

    private static final String FRONTEND_TOOL = "navigate_to";

    private static final TenantUser RECORD_IDENTITY = new TenantUser(9001L, 7L);

    private static final TenantUser RESIDUAL_IDENTITY = new TenantUser(9002L, 8L);

    private static final TenantUser PRELOADED_TIMEOUT_IDENTITY = new TenantUser(700L, 70L);

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiProperties properties = new AiProperties();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final AtomicReference<TenantUser> bodyIdentity = new AtomicReference<>();

    private final AtomicReference<String> bodyLanguage = new AtomicReference<>();

    private final AtomicReference<Consumer<PendingToolCall>> bodyBehavior = new AtomicReference<>();

    private final AtomicBoolean bodyInterrupted = new AtomicBoolean();

    private final AtomicReference<RequestContextUtils.SafeCloseable> preloadedTimeoutScope =
            new AtomicReference<>();

    private ExecutorService timeoutPool;

    private SpToolCallingManager manager;

    @BeforeEach
    void setUp() {
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(this.toolRegistry);
        this.timeoutPool = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ai-tool-timeout-language");
            thread.setDaemon(true);
            return thread;
        });
        when(this.cancellations.cancelState(RUN_ID))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
        });
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(anyString())).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.categoryOf(anyString())).thenReturn(ToolMeta.Category.J);
        when(this.toolRegistry.riskOf(CONFIRM_TOOL)).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(this.toolRegistry.channelOf(FRONTEND_TOOL)).thenReturn(ToolMeta.Channel.FRONTEND);
    }

    @AfterEach
    void tearDown() throws Exception {
        RequestContextUtils.SafeCloseable scope = this.preloadedTimeoutScope.getAndSet(null);
        if (scope != null) {
            this.timeoutPool.submit(scope::close).get(5, TimeUnit.SECONDS);
        }
        this.timeoutPool.shutdownNow();
    }

    @Test
    void toolBodyAndTimeoutCallableSeeEnvelopeLanguageAndRecordIdentity() throws Exception {
        RunSnapshot snapshot = seedSnapshot(RECORD_IDENTITY);
        ToolExecutionEnvelope envelope = envelope(snapshot, RequestContext.EN);
        preloadTimeoutWorker();
        this.manager = manager(null);

        AtomicReference<TenantUser> outerSeenAfter = new AtomicReference<>();
        ToolExecutionResult result;
        try (RequestContextUtils.SafeCloseable residual =
                RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.ZH)) {
            result = this.manager.executeToolCalls(prompt(envelope, READ_TOOL, "{}"),
                    response(call("c-read", READ_TOOL, "{}")));
            outerSeenAfter.set(RequestContextUtils.currentOrNull());
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        }

        assertThat(result).isNotNull();
        assertThat(this.bodyIdentity.get()).isEqualTo(RECORD_IDENTITY);
        assertThat(this.bodyLanguage.get()).isEqualTo(RequestContext.EN);
        assertThat(outerSeenAfter.get()).as("工具调用返回后恢复外层残留身份").isEqualTo(RESIDUAL_IDENTITY);
        assertThat(probeTimeoutWorker()).isEqualTo(
                new Observation(PRELOADED_TIMEOUT_IDENTITY, RequestContext.ZH));
    }

    @Test
    void syncPreflightRunsInEnvelopeLanguageAndRecordIdentity() throws Exception {
        RunSnapshot snapshot = seedSnapshot(RECORD_IDENTITY);
        ToolExecutionEnvelope envelope = envelope(snapshot, RequestContext.EN);
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        AtomicReference<TenantUser> preflightIdentity = new AtomicReference<>();
        AtomicReference<String> preflightLanguage = new AtomicReference<>();
        when(preflight.prepareExport(anyString(), anyString(), anyString(), any(AiContext.class)))
                .thenAnswer(invocation -> invocation.getArgument(2));
        when(preflight.inspect(eq(CONFIRM_TOOL), anyString(), any(AiContext.class), any(), any(), anyBoolean())).thenAnswer(invocation -> {
            preflightIdentity.set(RequestContextUtils.currentOrNull());
            preflightLanguage.set(RequestContextUtils.currentLocale());
            return failingReport();
        });
        this.manager = manager(preflight);

        ToolExecutionResult result;
        try (RequestContextUtils.SafeCloseable residual =
                RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.ZH)) {
            result = this.manager.executeToolCalls(prompt(envelope, CONFIRM_TOOL, "{\"taskId\":7}"),
                    response(call("c-confirm", CONFIRM_TOOL, "{\"taskId\":7}")));
            assertThat(RequestContextUtils.currentOrNull()).as("预检失败返回后恢复外层身份")
                    .isEqualTo(RESIDUAL_IDENTITY);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        }

        assertThat(preflightIdentity.get()).isEqualTo(RECORD_IDENTITY);
        assertThat(preflightLanguage.get()).as("同步预检必须看到信封语言 EN").isEqualTo(RequestContext.EN);
        List<ToolResponseMessage.ToolResponse> responses = toolResponses(result);
        assertThat(responses).hasSize(1);
        assertThat(responses.getFirst().responseData())
                .as("预检失败文案由信封语言 EN 渲染（不是外层 ZH）")
                .contains("NOT APPROVED")
                .doesNotContain("预检未通过");
    }

    @Test
    void toolBodyRestoresOuterContextAfterException() throws Exception {
        RunSnapshot snapshot = seedSnapshot(RECORD_IDENTITY);
        ToolExecutionEnvelope envelope = envelope(snapshot, RequestContext.EN);
        preloadTimeoutWorker();
        this.bodyBehavior.set(pending -> {
            throw new IllegalStateException("tool body boom");
        });
        this.manager = manager(null);

        try (RequestContextUtils.SafeCloseable residual =
                RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.ZH)) {
            this.manager.executeToolCalls(prompt(envelope, READ_TOOL, "{}"),
                    response(call("c-ex", READ_TOOL, "{}")));
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RESIDUAL_IDENTITY);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        }
        assertThat(this.bodyIdentity.get()).isEqualTo(RECORD_IDENTITY);
        assertThat(this.bodyLanguage.get()).isEqualTo(RequestContext.EN);
        assertThat(probeTimeoutWorker()).isEqualTo(
                new Observation(PRELOADED_TIMEOUT_IDENTITY, RequestContext.ZH));
    }

    @Test
    void toolBodyRestoresOuterContextAfterPark() {
        RunSnapshot snapshot = seedSnapshot(RECORD_IDENTITY);
        ToolExecutionEnvelope envelope = envelope(snapshot, RequestContext.EN);
        when(this.gate.awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class)))
                .thenThrow(new RunParkedException(RUN_ID, "c-nav", "FRONTEND"));
        this.manager = manager(null);

        Throwable thrown;
        try (RequestContextUtils.SafeCloseable residual =
                RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.ZH)) {
            thrown = catchThrowable(() -> this.manager.executeToolCalls(
                    prompt(envelope, FRONTEND_TOOL, "{\"page\":\"export\"}"),
                    response(call("c-nav", FRONTEND_TOOL, "{\"page\":\"export\"}"))));
            assertThat(RequestContextUtils.currentOrNull()).as("park 后恢复外层身份")
                    .isEqualTo(RESIDUAL_IDENTITY);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        }
        assertThat(thrown).isInstanceOf(RunParkedException.class);
    }

    @Test
    void noEnvelopePathUsesSnapshotRecordLanguageInsteadOfCurrentThreadLanguage() throws Exception {
        RunSnapshot snapshot = seedSnapshot(RESIDUAL_IDENTITY);
        preloadTimeoutWorker();
        this.manager = manager(null);

        try (RequestContextUtils.SafeCloseable outer =
                RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.ZH)) {
            this.manager.executeToolCalls(prompt(null, READ_TOOL, "{}"),
                    response(call("c-no-env", READ_TOOL, "{}")));
            assertThat(this.bodyIdentity.get()).isEqualTo(RESIDUAL_IDENTITY);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RESIDUAL_IDENTITY);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        }
        assertThat(this.bodyLanguage.get())
                .as("无信封时仍使用快照记录语言 EN，不回落当前线程 ZH")
                .isEqualTo(RequestContext.EN);
        assertThat(probeTimeoutWorker()).isEqualTo(
                new Observation(PRELOADED_TIMEOUT_IDENTITY, RequestContext.ZH));
    }

    @Test
    void snapshotRecordLanguageWinsOverConflictingEnvelopeLanguage() {
        RunSnapshot snapshot = seedSnapshot(RECORD_IDENTITY);
        ToolExecutionEnvelope conflicting = envelopeWithLanguage(snapshot, RequestContext.ZH);
        this.manager = manager(null);

        try (RequestContextUtils.SafeCloseable outer =
                RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            this.manager.executeToolCalls(prompt(conflicting, READ_TOOL, "{}"),
                    response(call("c-conflict", READ_TOOL, "{}")));
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        }
        assertThat(this.bodyIdentity.get()).isEqualTo(RECORD_IDENTITY);
        assertThat(this.bodyLanguage.get())
                .as("快照 EN 与信封 ZH 冲突时快照记录语言胜出")
                .isEqualTo(RequestContext.EN);
    }

    @Test
    void noRecordUsesMatchingEnvelopeLanguageThenCurrentLanguage() {
        this.manager = manager(null);
        ToolExecutionEnvelope envelope = new ToolExecutionEnvelope(RUN_ID, SESSION_ID,
                RECORD_IDENTITY.tenantId(), RECORD_IDENTITY.userId(), null, null, null, null, 0, 0, 0L, 0,
                1000L, "instance-test", 0L, Map.of(), true, RequestContext.EN);

        try (RequestContextUtils.SafeCloseable outer =
                RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.ZH)) {
            assertThat((String) ReflectionTestUtils.invokeMethod(SpToolCallingManager.class, "toolExecutionLanguage",
                    null, envelope, RUN_ID)).as("无记录时匹配信封按信封语言 EN").isEqualTo(RequestContext.EN);
            assertThat((String) ReflectionTestUtils.invokeMethod(SpToolCallingManager.class, "toolExecutionLanguage",
                    null, envelope, "other-run")).as("信封 runId 不匹配时回落当前有效语言 ZH")
                    .isEqualTo(RequestContext.ZH);
            assertThat((String) ReflectionTestUtils.invokeMethod(SpToolCallingManager.class, "toolExecutionLanguage",
                    null, null, RUN_ID)).as("无记录且无信封时回落当前有效语言 ZH").isEqualTo(RequestContext.ZH);
        }
        try (RequestContextUtils.SafeCloseable outer =
                RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.EN)) {
            assertThat((String) ReflectionTestUtils.invokeMethod(SpToolCallingManager.class, "toolExecutionLanguage",
                    null, null, RUN_ID)).as("无记录无信封时当前有效语言 EN").isEqualTo(RequestContext.EN);
        }
    }

    @Test
    void skippedUpstreamFailedMessageUsesRecordLanguageForPendingFrameAndModelBackfill() {
        this.manager = manager(null);
        PendingToolCall upstreamEn = upstream("Model endpoint", ErrorCodes.AI_PROVIDER_GONE);
        PendingToolCall pendingEn = pending("c-skip-en");
        ToolResponseMessage.ToolResponse responseEn;
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            responseEn = this.manager.skipAsUpstreamFailed(RUN_ID, pendingEn, upstreamEn);
        }
        String expectedEn = "Not executed: upstream Model endpoint failed (" + ErrorCodes.AI_PROVIDER_GONE
                + "), this call was skipped";
        assertThat(pendingEn.getStatus()).isEqualTo(PendingToolCall.SKIPPED);
        assertThat(pendingEn.getOutcome()).isEqualTo(ToolOutcome.SKIPPED.wire());
        assertThat(pendingEn.getCode()).isEqualTo(ToolOutcome.CODE_UPSTREAM_FAILED);
        assertThat(pendingEn.isExecuted()).isFalse();
        assertThat(pendingEn.getResultText()).isEqualTo(expectedEn);
        assertThat(ToolResultEnvelope.fromJson(responseEn.responseData()).message()).isEqualTo(expectedEn);
        verify(this.emitter).toolResult(same(pendingEn), eq(false), eq(expectedEn));

        PendingToolCall upstreamZh = upstream("模型端点", ErrorCodes.AI_PROVIDER_GONE);
        PendingToolCall pendingZh = pending("c-skip-zh");
        ToolResponseMessage.ToolResponse responseZh;
        try (RequestContextUtils.SafeCloseable ignored =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.ZH)) {
            responseZh = this.manager.skipAsUpstreamFailed(RUN_ID, pendingZh, upstreamZh);
        }
        String expectedZh = "未执行：上游 模型端点 以 " + ErrorCodes.AI_PROVIDER_GONE
                + " 结束，本调用已跳过；不要重复该依赖调用。";
        assertThat(pendingZh.getStatus()).isEqualTo(PendingToolCall.SKIPPED);
        assertThat(pendingZh.getResultText()).isEqualTo(expectedZh);
        assertThat(ToolResultEnvelope.fromJson(responseZh.responseData()).message()).isEqualTo(expectedZh);
        verify(this.emitter).toolResult(same(pendingZh), eq(false), eq(expectedZh));
    }

    @Test
    void toolTimeoutCallablePropagatesEnvelopeLanguageCancelsAndRestoresTimeoutThreadContext() throws Exception {
        preloadTimeoutWorker();
        this.manager = manager(null);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        Callable<String> call = () -> {
            this.bodyIdentity.set(RequestContextUtils.currentOrNull());
            this.bodyLanguage.set(RequestContextUtils.currentLocale());
            started.countDown();
            try {
                Thread.sleep(5_000L);
            }
            catch (InterruptedException ex) {
                this.bodyInterrupted.set(true);
                interrupted.countDown();
                throw ex;
            }
            return "完成";
        };

        Future<String> future;
        try (RequestContextUtils.SafeCloseable residual =
                     RequestContextUtils.useContext(RESIDUAL_IDENTITY, RequestContext.ZH);
             RequestContextUtils.SafeCloseable toolScope =
                     RequestContextUtils.useContext(RECORD_IDENTITY, RequestContext.EN)) {
            future = ReflectionTestUtils.invokeMethod(this.manager, "submitBounded", call, READ_TOOL, "c-timeout");
            assertThat(future).isNotNull();
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(RECORD_IDENTITY);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        future.cancel(true);
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(this.bodyInterrupted.get()).isTrue();
        assertThat(this.bodyIdentity.get()).as("超时 Callable 必须看到提交侧完整身份").isEqualTo(RECORD_IDENTITY);
        assertThat(this.bodyLanguage.get()).as("超时 Callable 必须看到提交侧语言").isEqualTo(RequestContext.EN);
        assertThat(probeTimeoutWorker()).as("取消/中断后恢复超时池线程原有完整上下文").isEqualTo(
                new Observation(PRELOADED_TIMEOUT_IDENTITY, RequestContext.ZH));
    }

    private SpToolCallingManager manager(ToolPreflightService preflight) {
        return new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry, this.codec,
                this.beacon, this.cancellations, this.limiter, List.of(), preflight, null, null, null,
                this.properties, this.timeoutPool) {
            @Override
            String delegateSingle(Prompt prompt, PendingToolCall pending) {
                SpToolCallingManagerLanguageScopeTest.this.bodyIdentity.set(RequestContextUtils.currentOrNull());
                SpToolCallingManagerLanguageScopeTest.this.bodyLanguage.set(RequestContextUtils.currentLocale());
                Consumer<PendingToolCall> behavior = SpToolCallingManagerLanguageScopeTest.this.bodyBehavior.get();
                if (behavior != null) {
                    behavior.accept(pending);
                }
                return "执行成功";
            }
        };
    }

    private RunSnapshot seedSnapshot(TenantUser owner) {
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(owner, RequestContext.ZH)) {
            RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
            snapshot.setTenantId(owner.tenantId());
            snapshot.setUserId(owner.userId());
            snapshot.setModelId("test-model");
            snapshot.setCreatedBy("test-instance");
            snapshot.setLanguage(RequestContext.EN);
            this.store.save(snapshot);
            return snapshot;
        }
    }

    private static ToolExecutionEnvelope envelope(RunSnapshot snapshot, String language) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
                new TenantUser(snapshot.getTenantId(), snapshot.getUserId()), language)) {
            return ToolExecutionEnvelope.fromSnapshot(snapshot, 0L);
        }
    }

    private static ToolExecutionEnvelope envelopeWithLanguage(RunSnapshot snapshot, String language) {
        return new ToolExecutionEnvelope(snapshot.getRunId(), snapshot.getSessionId(), snapshot.getTenantId(),
                snapshot.getUserId(), snapshot.getProviderId(), snapshot.getModelId(), snapshot.getContext(),
                snapshot.frozenParams(), snapshot.getRound(), snapshot.getToolSteps(), snapshot.getBudgetArmedAtMs(),
                snapshot.getBudgetSkippedBatches(), snapshot.getCreatedAtMs(), snapshot.getCreatedBy(), 0L,
                snapshot.getRequestExtraBody(), true, language);
    }

    private static PendingToolCall pending(String toolCallId) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(FRONTEND_TOOL);
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.PENDING);
        return pending;
    }

    private static PendingToolCall upstream(String name, String code) {
        PendingToolCall upstream = new PendingToolCall();
        upstream.setName(name);
        upstream.setOutcome(ToolOutcome.FAILED.wire());
        upstream.setCode(code);
        return upstream;
    }

    private void preloadTimeoutWorker() throws Exception {
        AtomicReference<RequestContextUtils.SafeCloseable> scope = new AtomicReference<>();
        this.timeoutPool.submit(() -> scope.set(RequestContextUtils.useContext(
                PRELOADED_TIMEOUT_IDENTITY, RequestContext.ZH))).get(5, TimeUnit.SECONDS);
        this.preloadedTimeoutScope.set(scope.get());
    }

    private Observation probeTimeoutWorker() throws Exception {
        Future<Observation> probe = this.timeoutPool.submit(() -> new Observation(
                RequestContextUtils.currentOrNull(), RequestContextUtils.currentLocale()));
        return probe.get(5, TimeUnit.SECONDS);
    }

    private static Prompt prompt(ToolExecutionEnvelope envelope, String toolName, String args) {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", RUN_ID);
        toolContext.put("sessionId", SESSION_ID);
        if (envelope != null) {
            toolContext.put(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, envelope);
        }
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(toolContext)
                .build();
        return new Prompt(List.of(new UserMessage("执行工具 " + toolName)), options);
    }

    private static AssistantMessage.ToolCall call(String id, String name, String args) {
        return new AssistantMessage.ToolCall(id, "function", name, args);
    }

    private static ChatResponse response(AssistantMessage.ToolCall... calls) {
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(calls)).build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static List<ToolResponseMessage.ToolResponse> toolResponses(ToolExecutionResult result) {
        List<ToolResponseMessage.ToolResponse> out = new ArrayList<>();
        if (result == null || result.conversationHistory() == null) {
            return out;
        }
        for (Message message : result.conversationHistory()) {
            if (message instanceof ToolResponseMessage toolMessage) {
                out.addAll(toolMessage.getResponses());
            }
        }
        return out;
    }

    private static ToolPreflightService.PreflightReport failingReport() {
        return new ToolPreflightService.PreflightReport(false, Map.of("type", "EXPORT"),
                List.of(new ToolPreflightService.PreflightReport.Check("EXPORT_TASK_EXISTS", "Task available",
                        false, "missing task", Map.of())),
                "", null, "", "", "hash-language-test");
    }

    private record Observation(TenantUser identity, String language) {
    }

}
