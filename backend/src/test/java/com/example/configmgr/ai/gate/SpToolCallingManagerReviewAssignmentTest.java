package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.HostFormParkFailedException;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.ReviewService;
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
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpToolCallingManagerReviewAssignmentTest {

    private static final String RUN_ID = "run-first-round-review-action";

    private static final String SESSION_ID = "session-first-round-review-action";

    private static final long TASK_ID = 61L;

    private static final String CALL_ID = "call-review-1";

    private final TestRunStore store = new TestRunStore(true);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final AiProperties properties = new AiProperties();

    private final ReviewService reviewService = mock(ReviewService.class);

    private RequestContextUtils.SafeCloseable identity;

    private SpToolCallingManager manager;

    @BeforeEach
    void setUp() {
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(this.toolRegistry);
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(eq(AiToolNames.START_REVIEW))).thenReturn(ToolMeta.RiskLevel.DANGER);
        when(this.toolRegistry.riskOf(org.mockito.ArgumentMatchers.argThat(name -> !AiToolNames.START_REVIEW.equals(name))))
                .thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.categoryOf(anyString())).thenReturn(ToolMeta.Category.W);
        when(this.gate.awaitDecision(eq(RUN_ID), any(PendingToolCall.class)))
                .thenAnswer(invocation -> {
                    PendingToolCall pending = invocation.getArgument(1);
                    throw new RunParkedException(RUN_ID, pending.getToolCallId(), PendingToolCall.KIND_CONFIRM);
                });
        this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
                new MessageJsonCodec(), mock(ToolActivityBeacon.class), this.cancellations,
                new ToolResultLimiter(this.properties), List.of(), null, null, null, null, this.properties, null);
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(AiContext.of("import", "IMPORT", "PRECHECK", TASK_ID, "COMPLETED", Map.of()).toMap());
        this.store.save(snapshot);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void firstRoundStartReviewSuspendsAsConfirmCardWithoutAssigningOrHostFormHandoff() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response("{}")))
                .isInstanceOf(RunParkedException.class)
                .satisfies(error -> assertThat(((RunParkedException) error).toolCallId()).isEqualTo(CALL_ID));

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending).isNotNull();
        assertThat(pending.getName()).isEqualTo(AiToolNames.START_REVIEW);
        assertThat(pending.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.isHostIssued()).isFalse();
        assertThat(pending.getArguments()).isEqualTo("{}");
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(item -> item != null && item.isHostIssued()
                        && AiToolNames.GENERATIVE_FORM.equals(item.getName()));
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void modelProvidedReviewerArgumentIsRejectedBeforeCardAndNeverAssigned() {
        org.springframework.ai.model.tool.ToolExecutionResult result = this.manager.executeToolCalls(
                prompt("提交给复核人102（复核人02）"), response("{\"reviewerId\":\"102\"}"));

        assertThat(result).isNotNull();
        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending).isNotNull();
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_FAILED);
        assertThat(pending.isExecuted()).isFalse();
        assertThat(pending.isTranscriptSegmentRequired()).isTrue();
        assertThat(pending.getResultText()).contains("start_review 不接受业务参数");
        assertThat(pending.getPreflight().toString()).doesNotContain("reviewBlockReason");
        verify(this.emitter, times(1)).toolStart(any());
        verify(this.emitter, times(1)).toolResult(any(PendingToolCall.class), anyBoolean(), anyString());
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
        verify(this.gate, never()).awaitDecision(eq(RUN_ID), any(PendingToolCall.class));
    }

    @Test
    void missingReviewerIdStillSuspendsWithoutAssignmentOrToolExecution() {
        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response("{}")))
                .isInstanceOf(RunParkedException.class)
                .satisfies(error -> assertThat(((RunParkedException) error).toolCallId()).isEqualTo(CALL_ID));

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(pending.getOutcome()).isNull();
        assertThat(pending.isExecuted()).isFalse();
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void saveSuspendedFailureConvergesStartReviewAsParkFailedAndThrowsControlledException() {
        this.store.failStartReviewPark = true;

        assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response("{}")))
                .isInstanceOf(HostFormParkFailedException.class)
                .satisfies(error -> {
                    HostFormParkFailedException failure = (HostFormParkFailedException) error;
                    assertThat(failure.getRunId()).isEqualTo(RUN_ID);
                    assertThat(failure.getTaskId()).isEqualTo(TASK_ID);
                    assertThat(failure.getForm()).isEqualTo("start_review");
                });

        PendingToolCall failed = this.store.pending(RUN_ID, CALL_ID);
        assertThat(failed).isNotNull();
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(failed.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(failed.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(failed.isExecuted()).isFalse();
        assertThat(failed.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(this.store.pendingsLenient(RUN_ID))
                .noneMatch(item -> item != null && item.isHostIssued()
                        && AiToolNames.GENERATIVE_FORM.equals(item.getName()));
        verify(this.reviewService, never()).assignReviewer(any(), any());
        verify(this.gate, never()).publishRequestsForParkedBatch(anyString(), any());
    }

    @Test
    void hostSubmittedReviewerIsInjectedIntoActionToolContextAndAssignedOnlyOnExecution() {
        AiTools aiTools = new AiTools(null, null, null);
        aiTools.setReviewService(this.reviewService);
        Task assigned = new Task();
        assigned.setId(TASK_ID);
        assigned.setReviewerId(102L);
        assigned.setReviewerName("复核人02");
        assigned.setReviewStatus(com.example.configmgr.task.entity.ReviewStatus.PENDING_REVIEW);
        assigned.setCurrentStep("REVIEW");
        assigned.setReviewPrecheckJobId(88L);
        when(this.reviewService.assignReviewer(TASK_ID, 102L)).thenReturn(assigned);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(CALL_ID);
        pending.setName(AiToolNames.START_REVIEW);
        pending.setType("function");
        pending.setArguments("{}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.APPROVED);
        pending.setPreflight(Map.of("submission", Map.of("reviewerId", "102")));
        Map<String, Object> envelope = new java.util.LinkedHashMap<>();
        envelope.put("runId", RUN_ID);
        envelope.put("createdBy", "test");
        envelope.put("requestExtraBodyPresent", false);
        envelope.put("language", "ZH");
        envelope.put("tenantId", "1");
        envelope.put("userId", "101");
        envelope.put("context", Map.of("taskId", String.valueOf(TASK_ID)));
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(List.of(MethodToolCallbackProvider.builder().toolObjects(aiTools).build()
                        .getToolCallbacks()))
                .toolContext(Map.of("runId", RUN_ID, "executionEnvelope", envelope))
                .build();
        Prompt executionPrompt = new Prompt(List.of(new UserMessage("提交复核")), options);

        String text = this.manager.delegateSingle(executionPrompt, pending);

        assertThat(text).contains("\"taskId\":\"61\"").contains("\"reviewerId\":\"102\"")
                .contains("\"reviewStatus\":\"PENDING_REVIEW\"");
        verify(this.reviewService).assignReviewer(TASK_ID, 102L);
    }

    @Test
    void expectedReviewStateConflictIsSilentForSingleToolAndKeepsModelReason() {
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        ToolPreflightService.PreflightReport report = reviewBlockedReport("PENDING_REVIEW",
                "任务已提交复核，当前待复核，无需重复提交");
        when(preflight.inspect(eq(AiToolNames.START_REVIEW), eq("{}"), any(AiContext.class), any(), any(),
                anyBoolean())).thenReturn(report);
        SpToolCallingManager silentManager = managerWithPreflight(preflight);

        org.springframework.ai.model.tool.ToolExecutionResult result = silentManager.executeToolCalls(
                prompt(), response("{}"));

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_FAILED);
        assertThat(pending.isExecuted()).isFalse();
        assertThat(pending.isTranscriptSegmentRequired()).isFalse();
        assertThat(pending.getResultText()).contains("任务已提交复核，当前待复核，无需重复提交")
                .doesNotContain("修正后重试", "重新上传");
        assertThat(result.conversationHistory()).anySatisfy(message -> assertThat(message).isInstanceOfSatisfying(
                ToolResponseMessage.class, tool -> assertThat(tool.getResponses()).singleElement().satisfies(
                        response -> assertThat(response.responseData()).contains("任务已提交复核"))));
        verify(this.emitter, never()).toolStart(any());
        verify(this.emitter, never()).toolResult(any(PendingToolCall.class), anyBoolean(), anyString());
        verify(this.emitter, never()).suspended(any(), anyString(), anyString(), anyString());
        verify(this.gate, never()).awaitDecision(anyString(), any());
        verify(this.reviewService, never()).inspectAssignment(any(), any());
        verify(this.reviewService, never()).assignReviewer(any(), any());
    }

    @Test
    void mixedWorkspaceAndSilentReviewBatchEmitsOnlyWorkspaceCard() {
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        when(preflight.inspect(eq(AiToolNames.START_REVIEW), eq("{}"), any(AiContext.class), any(), any(),
                anyBoolean())).thenReturn(reviewBlockedReport("PENDING_REVIEW",
                "任务已提交复核，当前待复核，无需重复提交"));
        SpToolCallingManager silentManager = managerWithPreflight(preflight);
        ToolCallback workspaceCallback = mock(ToolCallback.class);
        when(workspaceCallback.getToolMetadata()).thenReturn(ToolMetadata.builder().build());
        when(workspaceCallback.getToolDefinition()).thenReturn(new DefaultToolDefinition(
                AiToolNames.GET_WORKSPACE_STATE, "工作区快照", "{\"type\":\"object\"}"));
        when(workspaceCallback.call("{}")).thenReturn("reviewReady: false\nreviewBlockReason: PENDING_REVIEW");
        Prompt mixedPrompt = mixedPrompt(workspaceCallback);

        org.springframework.ai.model.tool.ToolExecutionResult result = silentManager.executeToolCalls(
                mixedPrompt, mixedResponse());

        PendingToolCall reviewPending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(reviewPending.isTranscriptSegmentRequired()).isFalse();
        assertThat(reviewPending.getResultText()).contains("任务已提交复核");
        verify(this.emitter, times(1)).toolStart(org.mockito.ArgumentMatchers.argThat(
                pending -> pending != null && AiToolNames.GET_WORKSPACE_STATE.equals(pending.getName())));
        verify(this.emitter, never()).toolStart(org.mockito.ArgumentMatchers.argThat(
                pending -> pending != null && AiToolNames.START_REVIEW.equals(pending.getName())));
        verify(this.emitter, times(1)).toolResult(org.mockito.ArgumentMatchers.argThat(
                pending -> pending != null && AiToolNames.GET_WORKSPACE_STATE.equals(pending.getName())),
                anyBoolean(), anyString());
        verify(this.emitter, never()).toolResult(org.mockito.ArgumentMatchers.argThat(
                pending -> pending != null && AiToolNames.START_REVIEW.equals(pending.getName())),
                anyBoolean(), anyString());
        assertThat(result.conversationHistory()).anySatisfy(message -> assertThat(message).isInstanceOfSatisfying(
                ToolResponseMessage.class, tool -> assertThat(tool.getResponses()).extracting(
                        ToolResponseMessage.ToolResponse::id).contains("call-ws-1", CALL_ID)));
    }

    @Test
    void invalidReviewerArgumentsAndInfrastructureFailureRemainVisibleFailures() {
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        when(preflight.inspect(eq(AiToolNames.START_REVIEW), eq("{}"), any(AiContext.class), any(), any(),
                anyBoolean())).thenThrow(new IllegalStateException("Redis unavailable"));
        SpToolCallingManager failingManager = managerWithPreflight(preflight);

        failingManager.executeToolCalls(prompt(), response("{}"));

        PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
        assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(pending.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
        assertThat(pending.isTranscriptSegmentRequired()).isTrue();
        verify(this.emitter, times(1)).toolStart(any());
        verify(this.emitter, times(1)).toolResult(any(PendingToolCall.class), anyBoolean(), anyString());
    }

    private SpToolCallingManager managerWithPreflight(ToolPreflightService preflight) {
        return new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
                new MessageJsonCodec(), mock(ToolActivityBeacon.class), this.cancellations,
                new ToolResultLimiter(this.properties), List.of(), preflight, null, null, null, this.properties, null);
    }

    private static ToolPreflightService.PreflightReport reviewBlockedReport(String blockReason, String detail) {
        return new ToolPreflightService.PreflightReport(false,
                Map.of("review", Map.of("taskId", "61", "options", List.of())),
                List.of(ToolPreflightService.PreflightReport.check(
                        ToolPreflightService.CheckCode.REVIEW_ASSIGNMENT, false,
                        Map.of("taskId", "61", "errorCode", ErrorCodes.REVIEW_STATE_INVALID,
                                "reviewBlockReason", blockReason),
                        detail)),
                "", null, null, null, "review-blocked-hash");
    }

    private static Prompt mixedPrompt(ToolCallback workspaceCallback) {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .toolCallbacks(List.of(workspaceCallback))
                .build();
        return new Prompt(List.of(new UserMessage("提交复核")), options);
    }

    private static ChatResponse mixedResponse() {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("call-ws-1", "function",
                                AiToolNames.GET_WORKSPACE_STATE, "{}"),
                        new AssistantMessage.ToolCall(CALL_ID, "function",
                                AiToolNames.START_REVIEW, "{}")))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static Prompt prompt() {
        return prompt("提交复核");
    }

    private static Prompt prompt(String userText) {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolContext(Map.of("runId", RUN_ID))
                .build();
        return new Prompt(List.of(new UserMessage(userText)), options);
    }

    private static ChatResponse response(String arguments) {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function",
                        AiToolNames.START_REVIEW, arguments)))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static final class TestRunStore extends InMemoryRunStore {

        private boolean failStartReviewPark;

        private List<Message> lastSuspendedHistory;

        private TestRunStore(boolean deepCopyPending) {
            super(deepCopyPending);
        }

        @Override
        public void saveSuspended(String runId, String assistantContent, String fullText,
                                  List<PendingToolCall> items, List<Message> history, MessageJsonCodec codec,
                                  Map<String, Object> assistantMetadata) {
            if (this.failStartReviewPark && items.stream()
                    .anyMatch(item -> item != null && AiToolNames.START_REVIEW.equals(item.getName()))) {
                throw new IllegalStateException("simulated start_review park snapshot write failure");
            }
            this.lastSuspendedHistory = new ArrayList<>(history);
            super.saveSuspended(runId, assistantContent, fullText, items, history, codec, assistantMetadata);
        }
    }
}
