package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B3d 轨道 B：实时首张 {@code confirm_request} 必须携带真实卡身份与版本。
 *
 * <p>本类不使用反射注入卡字段；真实回填路径为
 * {@link ExportStartForm#parkAfterSubmittedSelection} → {@code RunStore.putPending} →
 * {@code SseChatEmitter.confirmRequest}。
 */
class LiveConfirmCardFactsTest {

    private static final String SESSION_ID = "s-live-confirm";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "live-confirm");

    private static final long TASK_ID = 7L;

    private final RunStore store = mock(RunStore.class);

    private RequestContextUtils.SafeCloseable identity;

    private SseChatEmitter emitter;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.emitter = protocolEmitter();
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void firstLiveConfirmRequestCarriesRealCardIdentityAndVersion() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-live-7");
        pending.setName("start_export");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setArguments("{\"taskId\":7}");
        pending.setCardId("tool:call-live-7");
        pending.setCardVersion(7);

        FrameWire wire = FrameWire.attachTo(this.emitter);
        this.emitter.confirmRequest(pending);

        List<Map<String, Object>> frames = wire.frames();
        assertThat(frames).hasSize(1);
        assertThat(frames.getFirst())
                .as("实时首张确认卡必须携带真实 cardId/cardVersion（版本 7，不得固定为 1）")
                .containsEntry("type", "confirm_request")
                .containsEntry("toolCallId", "call-live-7")
                .containsEntry("cardId", "tool:call-live-7")
                .containsEntry("cardVersion", 7L);
    }

    @Test
    void hostFormBackfillPopulatesRunStorePendingAndConfirmRequestCarriesRealFacts() {
        AiProperties properties = new AiProperties();
        properties.getPark().setEnabled(true);
        InMemoryRunStore store = new InMemoryRunStore(true);
        MessageJsonCodec codec = new MessageJsonCodec();
        seedSuspendedRun(store, codec);

        TaskService taskService = mock(TaskService.class);
        Task task = mock(Task.class);
        TaskItem item = new TaskItem();
        item.setDefCode("CURRENCY");
        when(task.getId()).thenReturn(TASK_ID);
        when(task.getType()).thenReturn(Task.TaskType.EXPORT);
        when(task.getStatus()).thenReturn(Task.TaskStatus.ACTIVE);
        when(task.getCurrentStep()).thenReturn(TaskSteps.EXPORT);
        when(task.getItems()).thenReturn(List.of(item));
        when(taskService.findById(TASK_ID)).thenReturn(task);
        when(taskService.selectDefs(eq(TASK_ID), anyList())).thenReturn(task);
        ToolPreflightService preflight = mock(ToolPreflightService.class);
        when(preflight.prepareExport(anyString(), anyString(), anyString(), any(AiContext.class)))
                .thenReturn("{\"taskId\":7}");
        ToolPreflightService.PreflightReport report = new ToolPreflightService.PreflightReport(true,
                Map.of("type", "EXPORT"), List.of(), null, null, "", null, "fp");
        when(preflight.inspect(anyString(), anyString(), any(AiContext.class), any())).thenReturn(report);

        RunRegistry registry = TestRunRegistryFactory.create(store, properties);
        ExportStartForm form = new ExportStartForm(store, registry, mock(ConfirmGate.class), codec, properties,
                taskService, mock(JobService.class), preflight);
        B1TestFactStore facts = new B1TestFactStore();
        ReflectionTestUtils.setField(form, "conversationFactStore", facts);

        AiContext context = AiContext.of("export", "EXPORT", TaskSteps.SELECT_DEFS, TASK_ID, "ACTIVE", Map.of());
        ExportStartForm.ParkResult parked = form.parkAfterSubmittedSelection(RUN_ID, context, List.of("CURRENCY"),
                List.of(new UserMessage("请导出")));

        assertThat(parked).as("真实 HostForm 回填必须挂起").isEqualTo(ExportStartForm.ParkResult.PARKED);
        String toolCallId = ExportStartForm.toolCallId(RUN_ID, TASK_ID);
        PendingToolCall pending = store.pending(RUN_ID, toolCallId);
        assertThat(pending).isNotNull();
        assertThat(pending.getCardId()).as("RunStore pending 必须由真实回填写入 cardId")
                .isEqualTo("tool:" + toolCallId);
        assertThat(pending.getCardVersion()).as("RunStore pending 必须由真实回填写入 cardVersion")
                .isEqualTo(1);

        SseChatEmitter realEmitter = protocolEmitter();
        FrameWire wire = FrameWire.attachTo(realEmitter);
        realEmitter.confirmRequest(pending);

        List<Map<String, Object>> frames = wire.frames();
        assertThat(frames).filteredOn(frame -> "confirm_request".equals(frame.get("type"))).singleElement()
                .satisfies(frame -> assertThat(frame)
                        .containsEntry("toolCallId", toolCallId)
                        .containsEntry("cardId", "tool:" + toolCallId)
                        .containsEntry("cardVersion", 1L));
    }

    private SseChatEmitter protocolEmitter() {
        RunSnapshot run = new RunSnapshot();
        run.setRunId(RUN_ID);
        run.setTurnId("turn-live-confirm");
        run.setSessionId(SESSION_ID);
        run.setTenantId(1L);
        run.setUserId(101L);
        RunStore protocolStore = mock(RunStore.class);
        when(protocolStore.get(RUN_ID)).thenReturn(run);
        when(protocolStore.claimFor(RUN_ID)).thenReturn(new ClaimToken("confirm-owner", 3L, Instant.now()));
        when(protocolStore.heldRunEpoch(RUN_ID)).thenReturn(1L);
        String conversationId = RunIds.conversationIdOf(RUN_ID);
        ConversationEventStore events = mock(ConversationEventStore.class);
        ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
        ConversationViewSnapshot base = new ConversationViewSnapshot(conversationId, 5L, 0L, RUN_ID,
                RunSnapshot.RUNNING, List.of(), List.of(), false);
        when(projector.project(conversationId)).thenReturn(base);
        when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(events.activeRunEvents(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(events.head(conversationId)).thenReturn(new ConversationEventStore.ConversationHead(
                5L, 0L, RUN_ID, RunSnapshot.RUNNING, 1L, 0L));
        long[] seq = {0L};
        when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
            ConversationEventCandidate candidate = invocation.getArgument(0);
            seq[0]++;
            return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
                    seq[0], candidate.version(), seq[0], 0L, false, "{}");
        });
        return new SseChatEmitter(RUN_ID, protocolStore, events, projector, null);
    }

    private static void seedSuspendedRun(InMemoryRunStore store, MessageJsonCodec codec) {
        store.create(RUN_ID, SESSION_ID, AiContext.empty(), List.of(), codec, 1L, "test-model",
                new RunSnapshot.FrozenParams(null, null, 4096, false), "client-live", "请导出", 1_000L);
        RunSnapshot snapshot = store.get(RUN_ID);
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(AiContext.of("export", "EXPORT", TaskSteps.SELECT_DEFS, TASK_ID, "ACTIVE",
                Map.of()).toMap());
        store.save(snapshot);
    }

}
