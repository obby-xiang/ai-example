package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.excel.ExcelToolGuard;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExcelWriteConfirmGateIntegrationTest {

    private final InMemoryRunStore store = new InMemoryRunStore(true);
    private final RunRegistry registry = mock(RunRegistry.class);
    private final SseChatEmitter emitter = mock(SseChatEmitter.class);
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
    private final AiProperties properties = new AiProperties();
    private final ToolPreflightService preflight = new ToolPreflightService(mock(JobService.class),
            mock(TaskFileRepository.class), mock(DefinitionService.class));
    private final AtomicReference<Runnable> onResume = new AtomicReference<>(() -> { });
    private final AtomicInteger resumeCalls = new AtomicInteger();
    private String runId;
    private String sessionId;
    private ConfirmGate gate;
    private SpToolCallingManager manager;
    private RequestContextUtils.SafeCloseable identity;
    private final String callId = "call-excel-replace";
    private final String args = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"Alpha\",\"replacement\":\"Beta\"}";

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.runId = "run-excel-gate-" + UUID.randomUUID();
        this.sessionId = "s-excel-gate-" + UUID.randomUUID();
        this.properties.getPark().setEnabled(true);
        when(this.registry.of(this.runId)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> { });
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.resume(this.runId)).thenAnswer(invocation -> {
            this.resumeCalls.incrementAndGet();
            this.onResume.get().run();
            return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("resumed", true));
        });
        @SuppressWarnings("unchecked")
        ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(resumeService);
        this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
                List.of(), provider, Runnable::run);
        this.gate.setPreflight(this.preflight);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(toolRegistry);
        when(toolRegistry.channelOf("excel_replace")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(toolRegistry.riskOf("excel_replace")).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(toolRegistry.categoryOf("excel_replace")).thenReturn(ToolMeta.Category.W);
        when(toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, toolRegistry,
                new MessageJsonCodec(), this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
                List.of(new ExcelToolGuard()), this.preflight, null, null, null, this.properties, null);
        AiContext context = AiContext.of("excel-editor", "IMPORT", "UPLOAD", 7L, "ACTIVE",
                Map.of("workbookId", "7:DEMO", "workbooks", List.of(Map.of("workbookId", "7:DEMO", "defCode", "DEMO", "name", "演示配置"), Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一配置"))));
        RunSnapshot snapshot = this.store.seedRun(this.runId, this.sessionId);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(context.toMap());
        snapshot.setMessageJson(new MessageJsonCodec().serializeAll(
                List.of(new SystemMessage("system"), new UserMessage("replace"))));
        this.store.save(snapshot);
    }

    @AfterEach
    void tearDown() throws Exception {
        this.identity.close();
    }

    private Prompt prompt() {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", this.runId);
        toolContext.put("sessionId", this.sessionId);
        return new Prompt(List.of(new UserMessage("replace")),
                ToolCallingChatOptions.builder().toolContext(toolContext).build());
    }

    private ChatResponse response() {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(this.callId, "function", "excel_replace", this.args)))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    @Test
    void approvalParksFrontendWithoutExecutingSentinel() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class);
        PendingToolCall parked = this.store.pending(this.runId, this.callId);
        assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(parked.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(parked.getPreflight()).containsKey("reportHash");
        verify(this.emitter, never()).frontendToolRequest(any(), any());
        verify(this.emitter).confirmRequest(any());

        this.onResume.set(() -> {
            PendingToolCall approved = this.store.pending(this.runId, this.callId);
            this.manager.resolvePending(this.runId, prompt(), approved);
        });
        Logger gateLogger = (Logger) LoggerFactory.getLogger(ConfirmGate.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        gateLogger.addAppender(logs);
        try {
            ConfirmGate.Submission submission = this.gate.submitDecision(this.runId, this.callId, true, null);
            assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
            PendingToolCall handed = this.store.pending(this.runId, this.callId);
            assertThat(handed.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
            assertThat(handed.getStatus()).isEqualTo(PendingToolCall.PENDING);
            verify(this.emitter).frontendToolRequest(any(), any());
            assertThat(this.resumeCalls.get()).as("dead-card 正常 park 只 resume 一次").isEqualTo(1);
            assertThat(logs.list)
                    .as("正常 park 记 INFO PARKED 且不得打 dead-card ERROR")
                    .anyMatch(event -> event.getLevel() == Level.INFO
                            && event.getFormattedMessage().contains("outcome=PARKED"))
                    .noneMatch(event -> event.getLevel() == Level.ERROR
                            && event.getFormattedMessage().contains("dead-card resume threw"));
            // 重复批准：交接后条目已是 FRONTEND，旧 /confirm 不得获得第二次执行授权
            ConfirmGate.Submission repeated = this.gate.submitDecision(this.runId, this.callId, true, null);
            assertThat(repeated.outcome()).isIn(ConfirmGate.Outcome.TOOL_KIND_MISMATCH,
                    ConfirmGate.Outcome.DUPLICATE);
            verify(this.emitter).frontendToolRequest(any(), any());
            assertThat(this.resumeCalls.get()).as("重复批准不得再次触发 resume").isEqualTo(1);
        } finally {
            gateLogger.detachAppender(logs);
        }
    }

    @Test
    void rejectBeforeApprovalDoesNotRequestFrontendOrWrite() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class);
        ConfirmGate.Submission rejected = this.gate.submitDecision(this.runId, this.callId, false, "拒绝");
        assertThat(rejected.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall settled = this.store.pending(this.runId, this.callId);
        assertThat(settled.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(settled.getStatus()).isEqualTo(PendingToolCall.REJECTED);
        verify(this.emitter, never()).frontendToolRequest(any(), any());
    }

    private static final List<String> TOOL_FRAME_TYPES = List.of("suspended", "tool_start", "confirm_request",
            "confirm_decision", "frontend_tool_request", "frontend_tool_result", "tool_result");

    private static final String VALID_RESULT = "{\"status\":\"succeeded\",\"planId\":\"plan-1\",\"contentVersion\":2}";

    private static final String PARTIAL_RESULT = "{\"status\":\"partially_applied\",\"planId\":\"plan-2\",\"contentVersion\":2}";

    private final class FrameHarness {

        private final InMemoryRunStore store = new InMemoryRunStore(true);

        private final AiProperties props = new AiProperties();

        private final CancellationRegistry cancels = mock(CancellationRegistry.class);

        private final ToolActivityBeacon beacon = new ToolActivityBeacon();

        private final RunRegistry registry;

        private final SseChatEmitter out;

        private final FrameWire wire;

        private final ConfirmGate gate;

        private final SpToolCallingManager manager;

        private final String runId;

        private final String sessionId;

        private final String callId = "call-excel-frame";

        private final String args = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"Alpha\",\"replacement\":\"Beta\"}";

        private final AiContext context = AiContext.of("excel-editor", "IMPORT", "UPLOAD", 7L, "ACTIVE",
                Map.of("workbookId", "7:DEMO", "workbooks", List.of(Map.of("workbookId", "7:DEMO", "defCode", "DEMO", "name", "演示配置"), Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一配置"))));

        private final AtomicReference<Runnable> onResume = new AtomicReference<>(() -> { });

        private final AtomicInteger resumeCalls = new AtomicInteger();

        private FrameHarness(boolean park) {
            this.runId = "run-excel-frame-" + UUID.randomUUID();
            this.sessionId = "s-excel-frame-" + UUID.randomUUID();
            this.props.getPark().setEnabled(park);
            this.registry = TestRunRegistryFactory.create(this.store, this.props);
            this.out = this.registry.of(this.runId);
            this.wire = FrameWire.attachTo(this.out);
            when(this.cancels.cancelState(anyString()))
                    .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
            when(this.cancels.onCancel(anyString(), any()))
                    .thenAnswer(invocation -> (AutoCloseable) () -> { });
            ResumeService resumeService = mock(ResumeService.class);
            when(resumeService.resume(this.runId)).thenAnswer(invocation -> {
                this.resumeCalls.incrementAndGet();
                this.onResume.get().run();
                return new ResumeService.ResumeResult(ResumeService.Outcome.ACCEPTED, Map.of("resumed", true));
            });
            @SuppressWarnings("unchecked")
            ObjectProvider<ResumeService> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(resumeService);
            this.gate = new ConfirmGate(this.store, this.registry, this.props, this.cancels, this.beacon,
                    List.of(new ExcelToolGuard()), provider, Runnable::run);
            this.gate.setPreflight(preflight);
            ToolRegistry toolRegistry = mock(ToolRegistry.class);
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(toolRegistry);
            when(toolRegistry.channelOf("excel_replace")).thenReturn(ToolMeta.Channel.FRONTEND);
            when(toolRegistry.riskOf("excel_replace")).thenReturn(ToolMeta.RiskLevel.DANGER);
            when(toolRegistry.categoryOf("excel_replace")).thenReturn(ToolMeta.Category.W);
            when(toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
            this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, toolRegistry,
                    new MessageJsonCodec(), this.beacon, this.cancels, new ToolResultLimiter(this.props),
                    List.of(new ExcelToolGuard()), preflight, null, null, null, this.props, null);
        }

        private Prompt prompt() {
            Map<String, Object> toolContext = new LinkedHashMap<>();
            toolContext.put("runId", this.runId);
            toolContext.put("sessionId", this.sessionId);
            return new Prompt(List.of(new UserMessage("replace")),
                    ToolCallingChatOptions.builder().toolContext(toolContext).build());
        }

        private ChatResponse response() {
            AssistantMessage assistant = AssistantMessage.builder()
                    .toolCalls(List.of(new AssistantMessage.ToolCall(this.callId, "function", "excel_replace",
                            this.args)))
                    .build();
            return new ChatResponse(List.of(new Generation(assistant)));
        }

        private PendingToolCall entry(String status, String kind) {
            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId(this.callId);
            pending.setName("excel_replace");
            pending.setType("function");
            pending.setArguments(this.args);
            pending.setKind(kind);
            pending.setStatus(status);
            pending.setPreflight(new LinkedHashMap<>(
                    preflight.inspect("excel_replace", this.args, this.context).asMap()));
            return pending;
        }

        private PendingToolCall snapshotPending(String kind) {
            PendingToolCall pending = new PendingToolCall();
            pending.setToolCallId(this.callId);
            pending.setName("excel_replace");
            pending.setType("function");
            pending.setArguments(this.args);
            pending.setKind(kind);
            pending.setStatus(PendingToolCall.PENDING);
            pending.setReq(Boolean.TRUE);
            return pending;
        }

        private void seedRun(String status, AiContext ctx, PendingToolCall inFlight, PendingToolCall stored) {
            RunSnapshot snapshot = this.store.seedRun(this.runId, this.sessionId);
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setModelId("test-model");
            snapshot.setStatus(status);
            snapshot.setContext(ctx.toMap());
            snapshot.setMessageJson(new MessageJsonCodec().serializeAll(
                    List.of(new SystemMessage("system"), new UserMessage("replace"))));
            if (inFlight != null) {
                snapshot.setInFlightToolCalls(new ArrayList<>(List.of(inFlight)));
            }
            this.store.save(snapshot);
            if (stored != null) {
                this.store.putPending(this.runId, stored);
            }
        }

        private ResumeService resumeService(ResilientChatService chat, ThreadPoolTaskExecutor executor) {
            return new ResumeService(this.store, this.registry, new MessageJsonCodec(), chat, this.manager,
                    executor, this.props, this.cancels, new ToolResultLimiter(this.props));
        }

        private List<String> toolTypes() {
            return this.store.archivedTypes(this.runId).stream().filter(TOOL_FRAME_TYPES::contains)
                    .collect(Collectors.toList());
        }

        private Map<String, Object> firstFrame(String type) {
            return this.store.events(this.runId).stream().filter(frame -> type.equals(frame.get("type")))
                    .findFirst().orElseThrow();
        }

        private void assertNotExecuted() {
            PendingToolCall pending = this.store.pending(this.runId, this.callId);
            assertThat(pending.isExecuted()).as("未执行后端的 FRONTEND_STUB").isFalse();
            assertThat(pending.getExecutedBy()).isNull();
            assertThat(this.store.ledger(this.runId)).as("不得写后端执行台账").isEmpty();
            assertThat(this.store.claimedBy(this.runId, this.callId)).as("不得占执行认领").isNull();
        }
    }

    @Test
    void approvedExcelWriteEmitsFullToolFrameSequenceAndSettlesFrontendResult() {
        FrameHarness h = new FrameHarness(true);
        h.seedRun(RunSnapshot.RUNNING, h.context, null, null);

        assertThatThrownBy(() -> h.manager.executeToolCalls(h.prompt(), h.response()))
                .isInstanceOf(RunParkedException.class);
        assertThat(h.toolTypes()).containsExactly("suspended", "tool_start", "confirm_request");
        assertThat(h.wire.types()).contains("suspended", "tool_start", "confirm_request");
        PendingToolCall parked = h.store.pending(h.runId, h.callId);
        assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(parked.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(parked.getPreflight()).containsKey("reportHash");
        @SuppressWarnings("unchecked")
        Map<String, Object> target = (Map<String, Object>) parked.getPreflight().get("target");
        assertThat(target).containsOnlyKeys("workbookId", "workbookName", "searchString", "replacement",
                "searchTarget", "searchOrder", "matchCase", "wholeCell", "useWildcard");
        assertThat(target).containsEntry("workbookId", "7:DEMO").containsEntry("workbookName", "演示配置");
        h.assertNotExecuted();

        h.onResume.set(() -> h.manager.resolvePending(h.runId, h.prompt(), h.store.pending(h.runId, h.callId)));
        Logger gateLogger = (Logger) LoggerFactory.getLogger(ConfirmGate.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        gateLogger.addAppender(logs);
        ConfirmGate.Submission decision;
        try {
            decision = h.gate.submitDecision(h.runId, h.callId, true, null);
        } finally {
            gateLogger.detachAppender(logs);
        }
        assertThat(decision.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall handed = h.store.pending(h.runId, h.callId);
        assertThat(handed.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(handed.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(handed.isExecuted()).isFalse();
        assertThat(h.toolTypes()).containsExactly("suspended", "tool_start", "confirm_request",
                "confirm_decision", "frontend_tool_request");
        h.assertNotExecuted();
        assertThat(h.resumeCalls.get()).as("handoff 的正常 park 只 resume 一次").isEqualTo(1);
        assertThat(logs.list)
                .as("正常 park 记 INFO PARKED 且不得打 dead-card ERROR")
                .anyMatch(event -> event.getLevel() == Level.INFO
                        && event.getFormattedMessage().contains("outcome=PARKED"))
                .noneMatch(event -> event.getLevel() == Level.ERROR
                        && event.getFormattedMessage().contains("dead-card resume threw"));

        int framesAfterHandoff = h.toolTypes().size();
        ConfirmGate.Submission repeated = h.gate.submitDecision(h.runId, h.callId, true, null);
        assertThat(repeated.outcome()).isIn(ConfirmGate.Outcome.TOOL_KIND_MISMATCH,
                ConfirmGate.Outcome.DUPLICATE);
        assertThat(h.toolTypes().size()).as("重复批准不再发帧/不再授权").isEqualTo(framesAfterHandoff);
        assertThat(h.resumeCalls.get()).as("重复批准不得再次触发 resume").isEqualTo(1);

        FrameWire reattached = FrameWire.attachTo(h.out);
        ConfirmGate.Submission settled = GateCalls.submit(h.gate, h.runId, h.callId, VALID_RESULT,
                "http-post", false, "ok");
        assertThat(settled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall done = h.store.pending(h.runId, h.callId);
        assertThat(done.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(done.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(done.getResultText()).isEqualTo(VALID_RESULT);
        assertThat(done.isExecuted()).isFalse();
        assertThat(h.toolTypes()).containsExactly("suspended", "tool_start", "confirm_request",
                "confirm_decision", "frontend_tool_request", "frontend_tool_result");
        assertThat(reattached.types()).contains("frontend_tool_result");
        assertThat(h.firstFrame("frontend_tool_result")).containsEntry("status",
                PendingToolCall.FRONTEND_RESULT).containsEntry("outcome", "ok");
        h.assertNotExecuted();
    }

    @Test
    void pendingConfirmCrashRecoveryStaysUnresolvedWithoutReRequestingCardOrExecuting() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM);
        stored.setReq(Boolean.TRUE);
        stored.setReqAtMs(System.currentTimeMillis());
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_CONFIRM), stored);

        ConfirmGate.Submission wrongEndpoint = GateCalls.submit(h.gate, h.runId, h.callId, "{}", "http-post",
                false, "ok");
        assertThat(wrongEndpoint.outcome()).isEqualTo(ConfirmGate.Outcome.TOOL_KIND_MISMATCH);
        assertThat(h.store.pending(h.runId, h.callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(h.toolTypes().size()).isZero();

        ResilientChatService chat = mock(ResilientChatService.class);
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        ResumeService service = h.resumeService(chat, executor);

        ResumeService.ResumeResult result = service.resume(h.runId);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.PENDING_UNRESOLVED);
        assertThat(result.body()).containsEntry("reason", "PENDING_UNRESOLVED");
        assertThat((List<?>) result.body().get("unresolved")).hasSize(1);
        PendingToolCall after = h.store.pending(h.runId, h.callId);
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(h.store.get(h.runId).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(h.toolTypes().size()).as("崩溃恢复不得重复发卡").isZero();
        verify(chat, never()).driveResumed(any(), any(), any(), any(), any());
        h.assertNotExecuted();

        ResumeService.ResumeResult again = service.resume(h.runId);
        assertThat(again.outcome()).isEqualTo(ResumeService.Outcome.PENDING_UNRESOLVED);
        assertThat(h.toolTypes().size()).isZero();
        assertThat(h.store.pending(h.runId, h.callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
    }

    @Test
    void approvedConfirmCrashRecoveryHandsOffWithoutBackendExecutionAndSettlesFrontendResult() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.APPROVED, PendingToolCall.KIND_CONFIRM);
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_CONFIRM), stored);

        assertThatThrownBy(() -> h.manager.resolvePending(h.runId, h.prompt(),
                h.store.pending(h.runId, h.callId))).isInstanceOf(RunParkedException.class);

        PendingToolCall handed = h.store.pending(h.runId, h.callId);
        assertThat(handed.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(handed.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(handed.getArguments()).isEqualTo(h.args);
        assertThat(handed.getPreflight()).containsKey("reportHash");
        assertThat(h.toolTypes()).containsExactly("tool_start", "frontend_tool_request");
        h.assertNotExecuted();

        assertThat(h.gate.submitDecision(h.runId, h.callId, true, null).outcome())
                .isIn(ConfirmGate.Outcome.TOOL_KIND_MISMATCH, ConfirmGate.Outcome.DUPLICATE);
        String badResult = "{\"status\":\"succeeded\",\"planId\":\"plan-1\",\"contentVersion\":2,"
                + "\"matches\":[{\"row\":0,\"col\":0}]}";
        assertThat(GateCalls.submit(h.gate, h.runId, h.callId, badResult, "http-post", false, "ok").outcome())
                .isEqualTo(ConfirmGate.Outcome.REJECTED);
        assertThat(h.store.pending(h.runId, h.callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(h.toolTypes()).containsExactly("tool_start", "frontend_tool_request");

        ConfirmGate.Submission settled = GateCalls.submit(h.gate, h.runId, h.callId, VALID_RESULT,
                "http-post", false, "ok");
        assertThat(settled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall done = h.store.pending(h.runId, h.callId);
        assertThat(done.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(done.getResultText()).isEqualTo(VALID_RESULT);
        assertThat(done.isExecuted()).isFalse();
        assertThat(h.toolTypes()).containsExactly("tool_start", "frontend_tool_request", "frontend_tool_result");
        assertThat(h.firstFrame("frontend_tool_result")).containsEntry("status",
                PendingToolCall.FRONTEND_RESULT).containsEntry("outcome", "ok");

        int frames = h.toolTypes().size();
        ConfirmGate.Submission duplicate = GateCalls.submit(h.gate, h.runId, h.callId, PARTIAL_RESULT,
                "http-post", false, "ok");
        assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertThat(h.toolTypes().size()).as("重复回灌不得发第二帧").isEqualTo(frames);
        PendingToolCall unchanged = h.store.pending(h.runId, h.callId);
        assertThat(unchanged.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(unchanged.getResultText()).isEqualTo(VALID_RESULT);

        assertThat(h.manager.resolvePending(h.runId, h.prompt(), unchanged)).isEqualTo(VALID_RESULT);
        assertThat(h.toolTypes().size()).isEqualTo(frames);
        h.assertNotExecuted();
    }

    @Test
    void pendingFrontendCrashRecoveryDoesNotReRequestAndAcceptsOnlyWhitelistedResult() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.PENDING, PendingToolCall.KIND_FRONTEND);
        stored.setReq(Boolean.TRUE);
        stored.setReqAtMs(System.currentTimeMillis());
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_FRONTEND), stored);

        ResilientChatService chat = mock(ResilientChatService.class);
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        ResumeService service = h.resumeService(chat, executor);
        ResumeService.ResumeResult result = service.resume(h.runId);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.PENDING_UNRESOLVED);
        assertThat(h.toolTypes().size()).as("已交接阶段恢复不得重发请求帧").isZero();
        PendingToolCall unchanged = h.store.pending(h.runId, h.callId);
        assertThat(unchanged.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(unchanged.getStatus()).isEqualTo(PendingToolCall.PENDING);

        assertThat(h.gate.submitDecision(h.runId, h.callId, true, null).outcome())
                .isEqualTo(ConfirmGate.Outcome.TOOL_KIND_MISMATCH);
        assertThat(h.store.pending(h.runId, h.callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(h.toolTypes().size()).isZero();

        String badResult = "{\"status\":\"succeeded\",\"planId\":\"plan-1\",\"contentVersion\":2,"
                + "\"before\":[[\"Alpha\"]]}";
        assertThat(GateCalls.submit(h.gate, h.runId, h.callId, badResult, "http-post", false, "ok").outcome())
                .isEqualTo(ConfirmGate.Outcome.REJECTED);
        assertThat(h.store.pending(h.runId, h.callId).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(h.toolTypes().size()).isZero();

        ConfirmGate.Submission settled = GateCalls.submit(h.gate, h.runId, h.callId, PARTIAL_RESULT,
                "http-post", false, "ok");
        assertThat(settled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall done = h.store.pending(h.runId, h.callId);
        assertThat(done.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(done.getResultText()).isEqualTo(PARTIAL_RESULT);
        assertThat(h.toolTypes()).containsExactly("tool_start", "frontend_tool_result");
        assertThat(h.firstFrame("frontend_tool_result")).containsEntry("status",
                PendingToolCall.FRONTEND_RESULT).containsEntry("outcome", "ok");

        int frames = h.toolTypes().size();
        assertThat(GateCalls.submit(h.gate, h.runId, h.callId, VALID_RESULT, "http-post", false, "ok").outcome())
                .isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertThat(h.toolTypes().size()).isEqualTo(frames);
        assertThat(h.store.pending(h.runId, h.callId).getResultText()).isEqualTo(PARTIAL_RESULT);
        h.assertNotExecuted();
        verify(chat, never()).driveResumed(any(), any(), any(), any(), any());
    }

    @Test
    void frontendResultCrashRecoveryReusesResultWithoutReExecutionOrNewFrames() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.FRONTEND_RESULT, PendingToolCall.KIND_FRONTEND);
        stored.setOutcome("ok");
        stored.setResultText(VALID_RESULT);
        stored.setExecuted(false);
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_FRONTEND), stored);

        String reused = h.manager.resolvePending(h.runId, h.prompt(), h.store.pending(h.runId, h.callId));
        assertThat(reused).isEqualTo(VALID_RESULT);
        assertThat(h.store.pending(h.runId, h.callId).getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(h.toolTypes().size()).isZero();
        h.assertNotExecuted();

        ResilientChatService chat = mock(ResilientChatService.class);
        when(chat.buildResumedPrompt(eq(h.runId), eq(h.sessionId), any(AiContext.class), any()))
                .thenReturn(new Prompt(List.of()));
        when(chat.capabilityRulesText(any())).thenReturn("RULES");
        when(chat.workspaceStateText(any())).thenReturn("WORKSPACE");
        when(chat.systemPromptText(any())).thenReturn("SYSTEM-REBUILT");
        ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        ResumeService service = h.resumeService(chat, executor);

        ResumeService.ResumeResult resumed = service.resume(h.runId);

        assertThat(resumed.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        PendingToolCall after = h.store.pending(h.runId, h.callId);
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(after.getResultText()).isEqualTo(VALID_RESULT);
        assertThat(h.toolTypes()).as("已落定结果阶段恢复不得重发任何工具帧").isEmpty();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Message>> history = ArgumentCaptor.forClass(List.class);
        verify(chat).driveResumed(eq(h.runId), eq(h.sessionId), any(AiContext.class), history.capture(), eq(h.out));
        String responses = history.getValue().stream().filter(ToolResponseMessage.class::isInstance)
                .map(message -> String.valueOf(((ToolResponseMessage) message).getResponses()))
                .collect(Collectors.joining());
        assertThat(responses).contains("plan-1");
        h.assertNotExecuted();
    }

    @Test
    void runCancellationBeforeApprovalDoesNotHandOffOrRequestFrontend() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM);
        stored.setReq(Boolean.TRUE);
        stored.setReqAtMs(System.currentTimeMillis());
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_CONFIRM), stored);
        when(h.cancels.cancelState(h.runId)).thenReturn(CancellationRegistry.CancelState.CANCELLED);

        PendingToolCall resolved = h.gate.awaitDecision(h.runId, h.store.pending(h.runId, h.callId));

        assertThat(resolved.getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(resolved.effectiveCode()).isEqualTo(ErrorCodes.RUN_CANCELLED);
        assertThat(resolved.isExecuted()).isFalse();
        PendingToolCall after = h.store.pending(h.runId, h.callId);
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(h.toolTypes()).contains("confirm_decision")
                .doesNotContain("frontend_tool_request", "frontend_tool_result", "tool_result");
        assertThat(h.firstFrame("confirm_decision")).containsEntry("decision", "cancel");

        int frames = h.toolTypes().size();
        assertThat(h.gate.submitDecision(h.runId, h.callId, true, null).outcome())
                .isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertThat(h.store.pending(h.runId, h.callId).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(h.toolTypes().size()).isEqualTo(frames);
        h.assertNotExecuted();
    }

    @Test
    void frontendCancelAfterHandoffSettlesCancelledWithoutExecutingOrAuthorization() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.PENDING, PendingToolCall.KIND_FRONTEND);
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_FRONTEND), stored);

        ConfirmGate.Submission cancelled = h.gate.submitFrontendResult(h.runId, h.callId, "", "http-post", true,
                null, null);

        assertThat(cancelled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall after = h.store.pending(h.runId, h.callId);
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
        assertThat(after.effectiveOutcome()).isEqualTo(ToolOutcome.CANCELLED);
        assertThat(after.effectiveCode()).isEqualTo(ToolOutcome.CODE_FRONTEND_CANCELLED);
        assertThat(after.isExecuted()).isFalse();
        assertThat(h.toolTypes()).containsExactly("frontend_tool_result");
        assertThat(h.firstFrame("frontend_tool_result")).containsEntry("status",
                PendingToolCall.FRONTEND_CANCELLED).containsEntry("outcome", "cancelled");

        int frames = h.toolTypes().size();
        assertThat(GateCalls.submit(h.gate, h.runId, h.callId, VALID_RESULT, "http-post", false, "ok").outcome())
                .isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertThat(h.store.pending(h.runId, h.callId).getStatus())
                .isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
        assertThat(h.toolTypes().size()).isEqualTo(frames);
        h.assertNotExecuted();
    }

    @Test
    void leavingExcelPageBeforeHandoffBlocksStaleReportWithoutHandoffOrFrontendRequest() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.APPROVED, PendingToolCall.KIND_CONFIRM);
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_CONFIRM), stored);
        RunSnapshot snapshot = h.store.get(h.runId);
        snapshot.setContext(AiContext.of("tasks", "IMPORT", "UPLOAD", 7L, "ACTIVE",
                Map.of("workbookId", "7:DEMO", "workbooks", List.of(Map.of("workbookId", "7:DEMO", "defCode", "DEMO", "name", "演示配置"), Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一配置")))).toMap());
        h.store.save(snapshot);

        String text = h.manager.resolvePending(h.runId, h.prompt(), h.store.pending(h.runId, h.callId));

        assertThat(text).contains(ErrorCodes.PRECHECK_STALE).contains("未执行");
        PendingToolCall after = h.store.pending(h.runId, h.callId);
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(after.effectiveCode()).isEqualTo(ErrorCodes.PRECHECK_STALE);
        assertThat(after.isExecuted()).isFalse();
        assertThat(h.toolTypes()).containsExactly("tool_start", "tool_result");
        assertThat(h.toolTypes()).doesNotContain("frontend_tool_request", "frontend_tool_result");
        h.assertNotExecuted();
    }

    @Test
    void changedWorkbookBeforeHandoffBlocksStaleReportWithoutHandoffOrFrontendRequest() {
        FrameHarness h = new FrameHarness(true);
        PendingToolCall stored = h.entry(PendingToolCall.APPROVED, PendingToolCall.KIND_CONFIRM);
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_CONFIRM), stored);
        RunSnapshot snapshot = h.store.get(h.runId);
        snapshot.setContext(AiContext.of("excel-editor", "IMPORT", "UPLOAD", 7L, "ACTIVE",
                Map.of("workbookId", "7:OTHER", "workbooks", List.of(Map.of("workbookId", "7:DEMO", "defCode", "DEMO", "name", "演示配置"), Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一配置")))).toMap());
        h.store.save(snapshot);

        String text = h.manager.resolvePending(h.runId, h.prompt(), h.store.pending(h.runId, h.callId));

        assertThat(text).contains(ErrorCodes.PRECHECK_STALE).contains("未执行");
        PendingToolCall after = h.store.pending(h.runId, h.callId);
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(after.effectiveCode()).isEqualTo(ErrorCodes.PRECHECK_STALE);
        assertThat(after.isExecuted()).isFalse();
        assertThat(h.toolTypes()).containsExactly("tool_start", "tool_result");
        assertThat(h.toolTypes()).doesNotContain("frontend_tool_request", "frontend_tool_result");
        h.assertNotExecuted();
    }

    @Test
    void frontendTimeoutAfterHandoffSettlesTimeoutAndRejectsLateResult() {
        FrameHarness h = new FrameHarness(false);
        h.props.getHitl().setFrontendToolTimeout(Duration.ofSeconds(1));
        PendingToolCall stored = h.entry(PendingToolCall.APPROVED, PendingToolCall.KIND_CONFIRM);
        h.seedRun(RunSnapshot.SUSPENDED, h.context, h.snapshotPending(PendingToolCall.KIND_CONFIRM), stored);

        long startedAt = System.currentTimeMillis();
        String text = h.manager.resolvePending(h.runId, h.prompt(), h.store.pending(h.runId, h.callId));
        long elapsed = System.currentTimeMillis() - startedAt;

        assertThat(elapsed).isLessThan(10_000L);
        PendingToolCall after = h.store.pending(h.runId, h.callId);
        assertThat(after.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(after.getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(after.effectiveOutcome()).isEqualTo(ToolOutcome.TIMEOUT);
        assertThat(after.effectiveCode()).isEqualTo(ToolOutcome.CODE_FRONTEND_TIMEOUT);
        assertThat(after.getReason()).isEqualTo("FRONTEND_TIMEOUT");
        assertThat(after.isExecuted()).isFalse();
        assertThat(after.getResultText()).contains("未在 1 秒内收到前端回执").contains("结局未知");
        assertThat(text).contains("结局未知");
        assertThat(h.toolTypes()).containsExactly("tool_start", "frontend_tool_request", "frontend_tool_result");
        assertThat(h.firstFrame("frontend_tool_result")).containsEntry("status", PendingToolCall.TIMEOUT)
                .containsEntry("outcome", "timeout");

        int frames = h.toolTypes().size();
        ConfirmGate.Submission late = GateCalls.submit(h.gate, h.runId, h.callId, VALID_RESULT, "http-post",
                false, "ok");
        assertThat(late.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
        assertThat(h.toolTypes().size()).as("超时后的迟到回灌不得覆盖/不得发帧").isEqualTo(frames);
        PendingToolCall still = h.store.pending(h.runId, h.callId);
        assertThat(still.getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
        assertThat(still.getResultText()).contains("未在 1 秒内收到前端回执");
        h.assertNotExecuted();
    }
}
