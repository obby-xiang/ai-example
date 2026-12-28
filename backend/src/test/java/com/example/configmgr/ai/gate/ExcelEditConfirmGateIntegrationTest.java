package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.excel.ExcelToolGuard;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExcelEditConfirmGateIntegrationTest {

    private final InMemoryRunStore store = new InMemoryRunStore(true);
    private final RunRegistry registry = mock(RunRegistry.class);
    private final SseChatEmitter emitter = mock(SseChatEmitter.class);
    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);
    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
    private final AiProperties properties = new AiProperties();
    private final ToolPreflightService preflight = new ToolPreflightService(mock(JobService.class),
            mock(TaskFileRepository.class), mock(DefinitionService.class));
    private final AtomicReference<Runnable> onResume = new AtomicReference<>(() -> { });
    private final String callId = "call-excel-edit";
    private final String args = "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"operations\":["
            + "{\"action\":\"SET_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1},\"values\":[[\"X\"]]}]}";
    private String runId;
    private String sessionId;
    private ConfirmGate gate;
    private SpToolCallingManager manager;
    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.runId = "run-excel-edit-gate-" + UUID.randomUUID();
        this.sessionId = "s-excel-edit-gate-" + UUID.randomUUID();
        this.properties.getPark().setEnabled(true);
        when(this.registry.of(this.runId)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> { });
        ResumeService resumeService = mock(ResumeService.class);
        when(resumeService.resume(this.runId)).thenAnswer(invocation -> {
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
        when(toolRegistry.channelOf("excel_edit")).thenReturn(ToolMeta.Channel.FRONTEND);
        when(toolRegistry.riskOf("excel_edit")).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(toolRegistry.categoryOf("excel_edit")).thenReturn(ToolMeta.Category.W);
        when(toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, toolRegistry,
                new MessageJsonCodec(), this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
                List.of(new ExcelToolGuard()), this.preflight, null, null, null, this.properties, null);
        AiContext context = AiContext.of("excel-editor", "IMPORT", "UPLOAD", 7L, "ACTIVE",
                Map.of("workbookId", "7:DEMO", "workbooks", List.of(
                        Map.of("workbookId", "7:DEMO", "defCode", "DEMO", "name", "演示配置"))));
        RunSnapshot snapshot = this.store.seedRun(this.runId, this.sessionId);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(context.toMap());
        snapshot.setMessageJson(new MessageJsonCodec().serializeAll(
                List.of(new SystemMessage("system"), new UserMessage("edit"))));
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
        return new Prompt(List.of(new UserMessage("edit")),
                ToolCallingChatOptions.builder().toolContext(toolContext).build());
    }

    private ChatResponse response() {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(this.callId, "function", "excel_edit", this.args)))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    @Test
    void excelEditParksForConfirmThenHandsOffAndAcceptsPartialFrontendResult() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class);
        PendingToolCall parked = this.store.pending(this.runId, this.callId);
        assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(parked.getStatus()).isEqualTo(PendingToolCall.PENDING);
        @SuppressWarnings("unchecked")
        Map<String, Object> target = (Map<String, Object>) parked.getPreflight().get("target");
        assertThat(target).containsEntry("operationCount", 1).containsEntry("impactCells", "1")
                .containsKey("operations");
        verify(this.emitter, never()).frontendToolRequest(any(), any());
        verify(this.emitter).confirmRequest(any());

        this.onResume.set(() -> this.manager.resolvePending(this.runId, prompt(),
                this.store.pending(this.runId, this.callId)));
        ConfirmGate.Submission approved = this.gate.submitDecision(this.runId, this.callId, true, null);
        assertThat(approved.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall handed = this.store.pending(this.runId, this.callId);
        assertThat(handed.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
        assertThat(handed.getStatus()).isEqualTo(PendingToolCall.PENDING);
        verify(this.emitter).frontendToolRequest(any(), any());

        ConfirmGate.Submission settled = GateCalls.submit(this.gate, this.runId, this.callId,
                "{\"status\":\"partially_applied\",\"planId\":\"plan-edit\",\"contentVersion\":2}",
                "http-post", false, "ok");
        assertThat(settled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        PendingToolCall done = this.store.pending(this.runId, this.callId);
        assertThat(done.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
        assertThat(done.getResultText()).contains("partially_applied");
    }

    @Test
    void excelEditRejectedBeforeApprovalDoesNotRequestFrontend() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
                .isInstanceOf(RunParkedException.class);
        ConfirmGate.Submission rejected = this.gate.submitDecision(this.runId, this.callId, false, "拒绝");
        assertThat(rejected.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
        assertThat(this.store.pending(this.runId, this.callId).getStatus()).isEqualTo(PendingToolCall.REJECTED);
        verify(this.emitter, never()).frontendToolRequest(any(), any());
    }
}
