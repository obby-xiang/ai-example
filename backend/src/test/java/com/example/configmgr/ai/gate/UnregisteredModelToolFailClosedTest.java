package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UnregisteredModelToolFailClosedTest {

    private static final String RUN_ID = "run-unregistered-tool";

    private static final String TOOL_CALL_ID = "call-unregistered-1";

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiProperties properties = new AiProperties();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, this.registry,
            this.gate, this.toolRegistry, this.codec, this.beacon, this.cancellations, this.limiter, List.of());

    @BeforeEach
    void setUp() {
        when(this.store.get(RUN_ID)).thenReturn(snapshot());
        when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
        when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
        when(this.store.instanceId()).thenReturn("test-instance");
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(RUN_ID))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.riskOf(anyString())).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
    }

    @ParameterizedTest
    @ValueSource(strings = {"get_config_def", "list_tasks", "check_job_status", "unknown_model_tool"})
    void unregisteredToolFailsClosedOnFirstTurnWithoutPendingClaimOrLedger(String toolName) {
        when(this.toolRegistry.getCallback(toolName)).thenReturn(null);

        ToolExecutionResult result = execute(toolName);

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
        assertThat(envelope).isNotNull();
        assertThat(envelope.outcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(envelope.code()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        assertThat(envelope.ok()).isFalse();
        assertThat(envelope.retryable()).isFalse();
        assertThat(envelope.message()).contains(toolName).contains("未执行");

        PendingToolCall saved = savedPending();
        assertThat(saved.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(saved.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(saved.getCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        assertThat(saved.isExecuted()).isFalse();
        verifyNoPendingClaimOrLedger();
    }

    @ParameterizedTest
    @ValueSource(strings = {"get_config_def", "list_tasks", "check_job_status", "unknown_model_tool"})
    void unregisteredToolFailsClosedOnLegacyPendingResumeWithoutClaimOrLedger(String toolName) {
        when(this.toolRegistry.getCallback(toolName)).thenReturn(null);
        PendingToolCall pending = pending(toolName, PendingToolCall.KIND_BACKEND, PendingToolCall.PENDING);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains(ToolOutcome.CODE_TOOL_EXECUTION_FAILED).contains(toolName).contains("未执行");
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(pending.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        assertThat(pending.isExecuted()).isFalse();
        verifyNoPendingClaimOrLedger();
    }

    @Test
    void unregisteredToolFirstTurnPendingWriteUnavailableThrowsControlledRecovery() {
        when(this.toolRegistry.getCallback("unknown_model_tool")).thenReturn(null);
        org.mockito.Mockito.doThrow(new AiStateUnavailableException("simulated pending write failure"))
                .when(this.store).putPending(eq(RUN_ID), any(PendingToolCall.class));

        Throwable thrown = catchThrowable(() -> execute("unknown_model_tool"));

        assertThat(thrown).isInstanceOf(SpToolCallingManager.PendingSettlementWriteUnavailableException.class);
        PendingToolCall pending =
                ((SpToolCallingManager.PendingSettlementWriteUnavailableException) thrown).getPending();
        assertThat(pending).isNotNull();
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(pending.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        assertThat(pending.isExecuted()).isFalse();
        verifyNoPendingClaimOrLedger();
    }

    @Test
    void unregisteredToolResumePendingWriteUnavailableThrowsControlledRecovery() {
        when(this.toolRegistry.getCallback("unknown_model_tool")).thenReturn(null);
        org.mockito.Mockito.doThrow(new AiStateUnavailableException("simulated pending write failure"))
                .when(this.store).putPending(eq(RUN_ID), any(PendingToolCall.class));
        PendingToolCall pending = pending("unknown_model_tool", PendingToolCall.KIND_BACKEND,
                PendingToolCall.PENDING);

        Throwable thrown = catchThrowable(() -> this.manager.resolvePending(RUN_ID, prompt(), pending));

        assertThat(thrown).isInstanceOf(SpToolCallingManager.PendingSettlementWriteUnavailableException.class);
        PendingToolCall failed =
                ((SpToolCallingManager.PendingSettlementWriteUnavailableException) thrown).getPending();
        assertThat(failed).isNotNull();
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(failed.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(failed.getCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        assertThat(failed.isExecuted()).isFalse();
        verifyNoPendingClaimOrLedger();
    }

    @Test
    void registeredToolStillReplaysExistingLedgerResult() {
        when(this.toolRegistry.getCallback(AiToolNames.GET_WORKSPACE_STATE)).thenReturn(mock(ToolCallback.class));
        Map<String, Object> ledger = new LinkedHashMap<>();
        ledger.put("resultText", "workspace snapshot");
        ledger.put("outcome", ToolOutcome.OK.wire());
        ledger.put("executedBy", "instance-old");
        when(this.store.idemFor(RUN_ID, TOOL_CALL_ID)).thenReturn(ledger);
        PendingToolCall pending = pending(AiToolNames.GET_WORKSPACE_STATE, PendingToolCall.KIND_BACKEND,
                PendingToolCall.PENDING);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).isEqualTo("workspace snapshot");
        assertThat(pending.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        verify(this.store, never()).tryClaimExecution(anyString(), anyString(), anyString());
        verify(this.store, never()).appendLedger(anyString(), any(PendingToolCall.class), anyString());
        verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void hostStartExportProtocolNameRemainsExemptFromUnregisteredGate() {
        when(this.toolRegistry.getCallback(AiToolNames.START_EXPORT)).thenReturn(null);
        PendingToolCall pending = pending(AiToolNames.START_EXPORT, PendingToolCall.KIND_BACKEND,
                PendingToolCall.PENDING);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).isEqualTo(SpToolCallingManager.NON_HOST_START_EXPORT_TEXT);
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_SCOPE_NOT_DISCLOSED);
        assertThat(pending.getCode()).isNotEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        verify(this.store, never()).tryClaimExecution(anyString(), anyString(), anyString());
        verify(this.store, never()).appendLedger(anyString(), any(PendingToolCall.class), anyString());
        verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void hostStartPrecheckProtocolNameRemainsExemptFromUnregisteredGate() {
        when(this.toolRegistry.getCallback(AiToolNames.START_PRECHECK)).thenReturn(null);
        PendingToolCall pending = pending(AiToolNames.START_PRECHECK, PendingToolCall.KIND_BACKEND,
                PendingToolCall.PENDING);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).isEqualTo(SpToolCallingManager.NON_HOST_START_PRECHECK_TEXT);
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_SCOPE_NOT_DISCLOSED);
        assertThat(pending.getCode()).isNotEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
        verify(this.store, never()).tryClaimExecution(anyString(), anyString(), anyString());
        verify(this.store, never()).appendLedger(anyString(), any(PendingToolCall.class), anyString());
        verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
    }

    private ToolExecutionResult execute(String toolName) {
        return this.manager.executeToolCalls(prompt(), response(toolName));
    }

    private PendingToolCall savedPending() {
        ArgumentCaptor<PendingToolCall> captor = ArgumentCaptor.forClass(PendingToolCall.class);
        verify(this.store).putPending(eq(RUN_ID), captor.capture());
        return captor.getValue();
    }

    private void verifyNoPendingClaimOrLedger() {
        verify(this.gate, never()).awaitDecision(anyString(), any(PendingToolCall.class));
        verify(this.gate, never()).awaitFrontendResult(anyString(), any(PendingToolCall.class));
        verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
        verify(this.store, never()).tryClaimExecution(anyString(), anyString(), anyString());
        verify(this.store, never()).appendLedger(anyString(), any(PendingToolCall.class), anyString());
    }

    private static RunSnapshot snapshot() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("session-unregistered-tool");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(AiContext.empty().toMap());
        return snapshot;
    }

    private static Prompt prompt() {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .build();
        return new Prompt(List.of(new UserMessage("hi")), options);
    }

    private static ChatResponse response(String toolName) {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(TOOL_CALL_ID, "function", toolName, "{}")))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static PendingToolCall pending(String name, String kind, String status) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(TOOL_CALL_ID);
        pending.setName(name);
        pending.setKind(kind);
        pending.setStatus(status);
        pending.setArguments("{}");
        return pending;
    }

    private static String toolText(ToolExecutionResult result) {
        List<Message> history = result.conversationHistory();
        List<ToolResponseMessage> toolMessages = history.stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .toList();
        assertThat(toolMessages).isNotEmpty();
        return toolMessages.stream()
                .flatMap(message -> message.getResponses().stream())
                .map(ToolResponseMessage.ToolResponse::responseData)
                .findFirst()
                .orElseThrow();
    }
}
