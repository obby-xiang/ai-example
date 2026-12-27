package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.ReviewService;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PARK_FAILED 续跑重挂收流：resume 返回 STATE_UNKNOWN 时只向当前订阅投递一次既有
 * recoverable-unknown（error + unconfirmed=true + AI_REDIS_UNAVAILABLE）并收流，
 * 不新开错误事实、不重复发帧、不驱动模型。
 */
class ResumeServiceParkFailedDeliveryTest {

    private static final String RUN_ID = "run-park-failed-delivery";

    private static final String SESSION_ID = "s-park-failed-delivery";

    private static final long TASK_ID = 43L;

    private static final String CALL_START_REVIEW = "call-start-review-delivery";

    private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n"
            + "</workspace_state>\n";

    private final TestRunStore store = new TestRunStore(true);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final AiProperties properties = new AiProperties();

    private final ResilientChatService chatService = mock(ResilientChatService.class);

    private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
        @Override
        public void execute(Runnable task) {
            task.run();
        }
    };

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final TaskService taskService = mock(TaskService.class);

    private final ReviewService reviewService = mock(ReviewService.class);

    private final ConfirmGate confirmGate = mock(ConfirmGate.class);

    private final JobService jobService = mock(JobService.class);

    private final ToolPreflightService preflight = mock(ToolPreflightService.class);

    private final AtomicReference<Task> taskState = new AtomicReference<>();

    private RunRegistry registry;

    private SseChatEmitter emitter;

    private ResumeService service;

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
        when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
                .thenAnswer(invocation -> invocation.<PendingToolCall>getArgument(2).getResultText());
        when(this.reviewService.assignablePrecheckForReview(TASK_ID)).thenReturn(new com.example.configmgr.job.entity.Job());
        Reviewer reviewer = new Reviewer();
        reviewer.setId("102");
        reviewer.setName("复核人02");
        when(this.reviewService.listReviewers()).thenReturn(List.of(reviewer));
        when(this.cancellations.cancelState(anyString())).thenAnswer(invocation ->
                this.store.parkFailureTriggered ? CancellationRegistry.CancelState.CANCELLED
                        : CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        when(this.chatService.systemPromptText(any())).thenReturn(SYSTEM_TEXT);
        when(this.chatService.workspaceStateText(any())).thenReturn("## 当前工作区状态\n<workspace_state>\n</workspace_state>\n");
        when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
                .thenAnswer(invocation -> new Prompt(invocation.<List<Message>>getArgument(3),
                        ToolCallingChatOptions.builder().build()));
        this.service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
                this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);
        RunContextRefresher refresher = new RunContextRefresher(this.taskService);
        RunStore owners = mock(RunStore.class);
        when(owners.snapshotOwner(anyString())).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
        refresher.setExportFilterDependencies(owners,
                mock(com.example.configmgr.export.filter.ExportFilterDraftStore.class),
                mock(com.example.configmgr.export.filter.ExportFilterConditionValidator.class));
        this.service.setContextRefresher(refresher);
        this.service.setTaskSlotResolver(new TaskSlotResolver(this.taskService));
        this.service.setReviewAssignmentForm(new ReviewAssignmentForm(this.store, this.registry, this.confirmGate,
                this.codec, this.properties, this.reviewService));
        this.service.setImportPrepareForm(new ImportPrepareForm(this.store, this.registry, this.confirmGate,
                this.codec, this.properties, this.taskService, this.jobService, this.preflight));
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void parkFailedResumeDeliversOneUnconfirmedFrameAndClosesStream() {
        seedUploadReviewRun();
        this.store.failHostFormPark = true;
        FrameWire wire = FrameWire.attachTo(this.emitter);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "STATE_UNKNOWN")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        List<Map<String, Object>> frames = FrameWire.normalize(wire.frames());
        assertThat(frames).singleElement().satisfies(frame -> assertThat(frame)
                .containsEntry("type", "error")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true));
        assertThat(this.emitter.subscriberCount()).isZero();
        verify(wire.emitter()).complete();
        assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall review = this.store.pending(RUN_ID, ReviewAssignmentForm.toolCallId(RUN_ID, TASK_ID));
        assertThat(review).isNotNull();
        assertThat(review.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(review.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
        assertThat(review.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
        assertThat(review.isExecuted()).isFalse();
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
        verify(this.jobService, never()).createAndStartPrecheck(any(), anyString(), any());
    }

    @Test
    void repeatedResumeDoesNotResendUnconfirmedFrameToNewSubscriber() {
        seedUploadReviewRun();
        this.store.failHostFormPark = true;
        FrameWire first = FrameWire.attachTo(this.emitter);
        assertThat(this.service.resume(RUN_ID).outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(FrameWire.normalize(first.frames())).hasSize(1);

        FrameWire second = FrameWire.attachTo(this.emitter);
        ResumeService.ResumeResult again = this.service.resume(RUN_ID);

        assertThat(again.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(second.size()).as("重复 resume 不得向新订阅重复发 unconfirmed").isZero();
        assertThat(first.size()).isEqualTo(1);
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
    }

    @Test
    void noCurrentSubscriberCreatesNoErrorFactAndLaterSubscriberReceivesOne() {
        seedUploadReviewRun();
        this.store.failHostFormPark = true;

        assertThat(this.service.resume(RUN_ID).outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(this.emitter.subscriberCount()).isZero();
        assertThat(this.store.events(RUN_ID)).as("无当前订阅不得新建错误事实/归档").isEmpty();

        FrameWire late = FrameWire.attachTo(this.emitter);
        assertThat(this.service.resume(RUN_ID).outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(FrameWire.normalize(late.frames())).singleElement().satisfies(frame -> assertThat(frame)
                .containsEntry("type", "error")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true));
        assertThat(this.emitter.subscriberCount()).isZero();

        FrameWire duplicate = FrameWire.attachTo(this.emitter);
        assertThat(this.service.resume(RUN_ID).outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(duplicate.size()).isZero();
    }

    @Test
    void cancelledParkFailureDoesNotDeliverUnconfirmedFrame() {
        seedUploadReviewRun();
        this.store.failHostFormPark = true;
        this.store.cancelOnParkFailure = true;
        FrameWire wire = FrameWire.attachTo(this.emitter);

        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_CANCELLED);
        assertThat(result.body()).containsEntry("resumed", false)
                .containsEntry("reason", "ALREADY_CANCELLED");
        assertThat(wire.size()).as("取消路径保持原状，不得追加 recoverable-unknown 帧").isZero();
        assertThat(this.emitter.subscriberCount()).isEqualTo(1);
    }

    @Test
    void firstRoundUnconfirmedDeliverySuppressesLaterResumeFrame() {
        seedUploadReviewRun();
        this.store.failHostFormPark = true;
        FrameWire first = FrameWire.attachTo(this.emitter);

        ResilientChatService.emitRecoverableUnknown(RUN_ID, SESSION_ID, 1, this.emitter);

        assertThat(FrameWire.normalize(first.frames())).singleElement().satisfies(frame -> assertThat(frame)
                .containsEntry("type", "error")
                .containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
                .containsEntry("unconfirmed", true));
        assertThat(this.emitter.subscriberCount()).isZero();

        FrameWire second = FrameWire.attachTo(this.emitter);
        ResumeService.ResumeResult result = this.service.resume(RUN_ID);

        assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
        assertThat(second.size()).as("首轮已投递 unconfirmed 后，后续 resume 不得重复发帧").isZero();
    }

    private void seedUploadReviewRun() {
        this.taskState.set(uploadTask());
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "COMPLETED", null).toMap());
        PendingToolCall settledStartReview = settledStartReview();
        snapshot.setMessageJson(this.codec.serializeAll(
                List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("提交复核"))));
        snapshot.setInFlightToolCalls(new ArrayList<>(List.of(settledStartReview)));
        this.store.save(snapshot);
        this.store.putPending(RUN_ID, settledStartReview);
    }

    private static Task uploadTask() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.COMPLETED);
        task.setSettingsJson("{\"selectionInitialized\":true}");
        List<TaskItem> items = new ArrayList<>();
        for (String code : List.of("A", "B")) {
            TaskItem item = new TaskItem();
            item.setDefCode(code);
            items.add(item);
        }
        task.setItems(items);
        return task;
    }

    private static PendingToolCall settledStartReview() {
        PendingToolCall startReview = new PendingToolCall();
        startReview.setToolCallId(CALL_START_REVIEW);
        startReview.setName(AiToolNames.START_REVIEW);
        startReview.setType("function");
        startReview.setArguments("{}");
        startReview.setKind(PendingToolCall.KIND_BACKEND);
        startReview.setStatus(PendingToolCall.EXECUTED);
        startReview.setOutcome(ToolOutcome.OK.wire());
        startReview.setExecuted(true);
        startReview.setResultText("已收到提交复核请求");
        return startReview;
    }

    private static final class TestRunStore extends InMemoryRunStore {

        private boolean failHostFormPark;

        private boolean cancelOnParkFailure;

        private volatile boolean parkFailureTriggered;

        private TestRunStore(boolean deepCopyPending) {
            super(deepCopyPending);
        }

        @Override
        public void saveSuspended(String runId, String assistantContent, String fullText,
                                  List<PendingToolCall> items, List<Message> history, MessageJsonCodec codec,
                                  Map<String, Object> assistantMetadata) {
            if (this.failHostFormPark && items.stream().anyMatch(item -> item != null && item.isHostIssued())) {
                if (this.cancelOnParkFailure) {
                    this.parkFailureTriggered = true;
                }
                throw new IllegalStateException("simulated host form park snapshot write failure");
            }
            super.saveSuspended(runId, assistantContent, fullText, items, history, codec, assistantMetadata);
        }
    }
}
