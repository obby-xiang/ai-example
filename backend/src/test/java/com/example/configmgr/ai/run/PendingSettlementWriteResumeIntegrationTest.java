package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工具结算写 pending 不可确认（预检失败/不可用路径）后的续跑收敛：
 * 快照以内部标记识别该状态，在重建/交棒前返回 503 STATE_UNKNOWN、不驱动模型；
 * 正常混合挂起批（已结算 PRECHECK_FAILED + 仍有 PENDING）不误判。
 */
class PendingSettlementWriteResumeIntegrationTest {

    private static final String RUN_ID = "run-pending-settlement-unconfirmed";

    private static final String SESSION_ID = "session-pending-settlement-unconfirmed";

    private static final long TASK_ID = 61L;

    private static final String CALL_PRECHECK = "call-preflight-1";

    private static final String CALL_NORMAL = "call-check-job";

    private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n"
            + "</workspace_state>\n";

    private final ToggleStore store = new ToggleStore(true);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final AiProperties properties = new AiProperties();

    private final ResilientChatService chatService = mock(ResilientChatService.class);

    private final SpToolCallingManager resumeToolManager = mock(SpToolCallingManager.class);

    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
        @Override
        public void execute(Runnable task) {
            task.run();
        }
    };

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final TaskService taskService = mock(TaskService.class);

    private final ImportPrepareForm importPrepareForm = mock(ImportPrepareForm.class);

    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

    private final AtomicReference<Task> taskState = new AtomicReference<>();

    private final AtomicReference<CancellationRegistry.CancelState> cancelState =
            new AtomicReference<>(CancellationRegistry.CancelState.NOT_CANCELLED);

    private RunRegistry registry;

    private SseChatEmitter emitter;

    private ResumeService resumeService;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);
        this.registry = TestRunRegistryFactory.create(this.store, this.properties);
        this.emitter = this.registry.of(RUN_ID);
        when(this.taskService.findByIdRaw(any())).thenAnswer(invocation -> Optional.ofNullable(this.taskState.get())
                .filter(task -> task.getId() != null && task.getId().equals(invocation.getArgument(0))));
        when(this.taskService.findById(any())).thenAnswer(invocation -> this.taskState.get() != null
                && this.taskState.get().getId() != null
                && this.taskState.get().getId().equals(invocation.getArgument(0)) ? this.taskState.get() : null);
        when(this.resumeToolManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
                .thenReturn("普通工具结果");
        when(this.importPrepareForm.persistedParkFailed(anyString(), any())).thenReturn(false);
        when(this.importPrepareForm.parkIfDueAtUpload(anyString(), any(), anyList()))
                .thenReturn(ImportPrepareForm.ParkResult.NOT_DUE);
        when(this.cancellations.cancelState(anyString())).thenAnswer(invocation -> this.cancelState.get());
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        when(this.chatService.systemPromptText(any())).thenReturn(SYSTEM_TEXT);
        when(this.chatService.workspaceStateText(any()))
                .thenReturn("## 当前工作区状态\n<workspace_state>\n</workspace_state>\n");
        when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
                .thenAnswer(invocation -> new Prompt(invocation.<List<Message>>getArgument(3),
                        ToolCallingChatOptions.builder().build()));
        this.resumeService = new ResumeService(this.store, this.registry, this.codec, this.chatService,
                this.resumeToolManager, this.executor, this.properties, this.cancellations, this.limiter);
        RunContextRefresher refresher = new RunContextRefresher(this.taskService);
        RunStore owners = mock(RunStore.class);
        when(owners.snapshotOwner(anyString())).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
        refresher.setExportFilterDependencies(owners,
                mock(com.example.configmgr.export.filter.ExportFilterDraftStore.class),
                mock(com.example.configmgr.export.filter.ExportFilterConditionValidator.class));
        this.resumeService.setContextRefresher(refresher);
        this.resumeService.setTaskSlotResolver(new TaskSlotResolver(this.taskService));
        this.resumeService.setImportPrepareForm(this.importPrepareForm);
        when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
        when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
        when(this.toolRegistry.riskOf(anyString())).thenReturn(ToolMeta.RiskLevel.READ);
        when(this.toolRegistry.categoryOf(anyString())).thenReturn(ToolMeta.Category.W);
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(this.toolRegistry);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void preflightPendingWriteFailedResumeWithMissingPendingFailsClosedRepeatedlyWithoutDrive() {
        PendingToolCall failed = precheckPending(CALL_PRECHECK, ToolOutcome.CODE_PRECHECK_FAILED);
        seedRun(List.of(failed), false, true, true);
        FrameWire wire = FrameWire.attachTo(this.emitter);

        assertStateUnknownWithoutDrive();
        assertThat(FrameWire.normalize(wire.frames())).singleElement().satisfies(frame -> assertThat(frame)
                .containsEntry("type", "error")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true));
        assertStateUnknownWithoutDrive();

        assertThat(FrameWire.normalize(wire.frames())).as("重复 resume 不得重复发 unconfirmed").hasSize(1);
        assertThat(this.emitter.subscriberCount()).isZero();
        assertThat(this.store.getPendingPuts()).isZero();
        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(snapshot.isPendingSettlementWriteUnconfirmed()).isTrue();
        assertThat(snapshot.getInFlightToolCalls()).singleElement().satisfies(restored -> {
            assertThat(restored.getToolCallId()).isEqualTo(CALL_PRECHECK);
            assertThat(restored.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
            assertThat(restored.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
            assertThat(restored.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_FAILED);
            assertThat(restored.isExecuted()).isFalse();
            assertThat(restored.getResultText()).isEqualTo(failed.getResultText());
        });
        assertThat(this.store.pendingsLenient(RUN_ID)).isEmpty();
    }

    @Test
    void preflightPendingWriteFailedResumePreservesOriginalPrecheckReason() {
        PendingToolCall failed = precheckPending(CALL_PRECHECK, ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
        seedRun(List.of(failed), true, true, true);

        assertStateUnknownWithoutDrive();
        assertStateUnknownWithoutDrive();

        PendingToolCall stored = this.store.pending(RUN_ID, CALL_PRECHECK);
        assertThat(stored).isNotNull();
        assertThat(stored.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(stored.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(stored.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
        assertThat(stored.getReason()).isEqualTo(ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
        assertThat(stored.isExecuted()).isFalse();
        assertThat(stored.getResultText()).isEqualTo(failed.getResultText());
        assertThat(stored.getCode()).isNotEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(this.store.getPendingPuts()).isZero();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.store.get(RUN_ID).isPendingSettlementWriteUnconfirmed()).isTrue();
        assertThat(this.store.get(RUN_ID).getInFlightToolCalls()).singleElement().satisfies(restored -> {
            assertThat(restored.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
            assertThat(restored.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
        });
    }

    @Test
    void normalMixedSuspendedBatchWithPrecheckFailedEntryStillResumesAndDrives() {
        PendingToolCall failed = precheckPending(CALL_PRECHECK, ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
        PendingToolCall normal = new PendingToolCall();
        normal.setToolCallId(CALL_NORMAL);
        normal.setName(AiToolNames.GET_WORKSPACE_STATE);
        normal.setType("function");
        normal.setArguments("{}");
        normal.setKind(PendingToolCall.KIND_BACKEND);
        normal.setStatus(PendingToolCall.PENDING);
        seedRun(List.of(failed, normal), true, true, false);

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
        assertThat(result.body()).doesNotContainEntry("reason", "STATE_UNKNOWN");
        verify(this.resumeToolManager).resolvePending(eq(RUN_ID), any(Prompt.class), argThat(pending ->
                pending != null && CALL_PRECHECK.equals(pending.getToolCallId())));
        verify(this.resumeToolManager).resolvePending(eq(RUN_ID), any(Prompt.class), argThat(pending ->
                pending != null && CALL_NORMAL.equals(pending.getToolCallId())));
        verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), any());
    }

    @Test
    void snapshotWriteRefusalDuringPendingRecoveryDoesNotForgeSuspendedOrStateUnknown() {
        seedRun(List.of(), false, false, false);
        PendingToolCall failed = precheckPending(CALL_PRECHECK, ToolOutcome.CODE_PRECHECK_FAILED);
        SpToolCallingManager.PendingSettlementWriteUnavailableException failure =
                new SpToolCallingManager.PendingSettlementWriteUnavailableException(RUN_ID, failed,
                        new AiStateUnavailableException("simulated pending write failure"));
        this.store.failStatusWrites = true;

        boolean restored = ResilientChatService.keepSuspendedAfterPendingSettlementFailure(this.store, RUN_ID, failure);

        this.store.failStatusWrites = false;
        assertThat(restored).isFalse();
        RunSnapshot snapshot = this.store.get(RUN_ID);
        assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.RUNNING);
        assertThat(snapshot.getInFlightToolCalls()).isEmpty();
        assertThat(snapshot.isPendingSettlementWriteUnconfirmed()).isFalse();

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_RUNNING);
        assertThat(result.body()).containsEntry("resumed", false);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.resumeToolManager, never()).resolvePending(anyString(), any(), any());
    }

    @Test
    void pendingSettlementWriteUnconfirmedMarkerRoundTripsThroughSnapshotJson() throws Exception {
        PendingToolCall failed = precheckPending(CALL_PRECHECK, ToolOutcome.CODE_PRECHECK_FAILED);
        seedRun(List.of(failed), false, true, true);
        RunSnapshot snapshot = this.store.get(RUN_ID);
        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot);

        assertThat(json).contains("\"pendingSettlementWriteUnconfirmed\":true");
        RunSnapshot restored = AiJsonUtils.OBJECT_MAPPER.readValue(json, RunSnapshot.class);
        assertThat(restored.isPendingSettlementWriteUnconfirmed()).isTrue();

        RunSnapshot normal = new RunSnapshot();
        normal.setRunId(RUN_ID);
        normal.setSessionId(SESSION_ID);
        normal.setStatus(RunSnapshot.SUSPENDED);
        assertThat(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(normal))
                .doesNotContain("pendingSettlementWriteUnconfirmed");

        this.store.save(restored);
        assertStateUnknownWithoutDrive();
    }

    @Test
    void cancelledUnconfirmedResumeStillReturnsAlreadyCancelled() {
        PendingToolCall failed = precheckPending(CALL_PRECHECK, ToolOutcome.CODE_PRECHECK_FAILED);
        seedRun(List.of(failed), false, true, true);
        this.cancelState.set(CancellationRegistry.CancelState.CANCELLED);
        FrameWire wire = FrameWire.attachTo(this.emitter);

        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_CANCELLED);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "ALREADY_CANCELLED");
        assertThat(wire.size()).isZero();
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.resumeToolManager, never()).resolvePending(anyString(), any(), any());
    }

    private void assertStateUnknownWithoutDrive() {
        ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);
        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.resumeToolManager, never()).resolvePending(anyString(), any(), any());
        verify(this.importPrepareForm, never()).parkIfDueAtUpload(anyString(), any(), anyList());
    }

    private void seedRun(List<PendingToolCall> inFlight, boolean writePendings, boolean suspended,
                         boolean unconfirmedMarker) {
        this.taskState.set(uploadTask());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(suspended ? RunSnapshot.SUSPENDED : RunSnapshot.RUNNING);
        snapshot.setPendingSettlementWriteUnconfirmed(unconfirmedMarker);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", Map.of()).toMap());
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("继续"))));
        snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
        this.store.save(snapshot);
        if (writePendings) {
            for (PendingToolCall pending : inFlight) {
                this.store.putPending(RUN_ID, pending);
            }
        }
        this.store.resetPendingPuts();
    }

    private static PendingToolCall precheckPending(String toolCallId, String code) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName("create_task");
        pending.setType("function");
        pending.setArguments("{\"title\":\"季度导出\",\"defCodes\":[\"ORDER\"],\"conditions\":{}}");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PRECHECK_FAILED);
        pending.setOutcome(ToolOutcome.FAILED.wire());
        pending.setCode(code);
        pending.setReason(code);
        pending.setExecuted(false);
        pending.setResultText("未批准·未执行：" + code);
        if (ToolOutcome.CODE_PRECHECK_FAILED.equals(code)) {
            pending.setPreflight(Map.of("reportHash", "3a9f2b1c", "pass", false));
        }
        return pending;
    }

    private static Task uploadTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.COMPLETED);
        task.setSettingsJson("{\"selectionInitialized\":true}");
        return task;
    }

    private static final class ToggleStore extends InMemoryRunStore {

        private volatile boolean failStatusWrites;

        private final AtomicInteger pendingPutCount = new AtomicInteger();

        private ToggleStore(boolean deepCopyPending) {
            super(deepCopyPending);
        }

        private void resetPendingPuts() {
            this.pendingPutCount.set(0);
        }

        private int getPendingPuts() {
            return this.pendingPutCount.get();
        }

        @Override
        public void putPending(String runId, PendingToolCall pending) {
            this.pendingPutCount.incrementAndGet();
            super.putPending(runId, pending);
        }

        @Override
        public boolean isStatusSavedUnlessCancelled(RunSnapshot snapshot) {
            if (this.failStatusWrites) {
                snapshot.setStatus(RunSnapshot.RUNNING);
                snapshot.setInFlightToolCalls(new ArrayList<>());
                snapshot.setPendingSettlementWriteUnconfirmed(false);
                return false;
            }
            return super.isStatusSavedUnlessCancelled(snapshot);
        }
    }
}
