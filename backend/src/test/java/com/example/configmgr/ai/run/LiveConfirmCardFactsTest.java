package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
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

    private final InMemoryFrameStore frames = new InMemoryFrameStore();

    private RequestContextUtils.SafeCloseable identity;

    private SseChatEmitter emitter;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        UiSnapshotTestWiring.readSnapshotsFrom(this.store, this.frames);
        this.emitter = new SseChatEmitter(RUN_ID, this.store, this.frames, Runnable::run,
                AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
                AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
                com.example.configmgr.common.sse.SseWriteBudget.direct(), new NoopWakeBus(), null, null);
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

        this.emitter.confirmRequest(pending);

        List<Map<String, Object>> archived = this.frames.readFrom(RUN_ID, 0L, 0);
        assertThat(archived).hasSize(1);
        assertThat(archived.getFirst())
                .as("实时首张确认卡必须携带真实 cardId/cardVersion（版本 7，不得固定为 1）")
                .containsEntry("type", "confirm_request")
                .containsEntry("toolCallId", "call-live-7")
                .containsEntry("cardId", "tool:call-live-7")
                .containsEntry("cardVersion", 7);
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

        SseChatEmitter realEmitter = new SseChatEmitter(RUN_ID, store, RunStoreFrameStore.of(store), Runnable::run,
                AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
                AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
                com.example.configmgr.common.sse.SseWriteBudget.direct(), new NoopWakeBus(), null, null);
        realEmitter.confirmRequest(pending);

        List<Map<String, Object>> archived = RunStoreFrameStore.of(store).readFrom(RUN_ID, 0L, 0);
        assertThat(archived).filteredOn(frame -> "confirm_request".equals(frame.get("type"))).singleElement()
                .satisfies(frame -> assertThat(frame)
                        .containsEntry("toolCallId", toolCallId)
                        .containsEntry("cardId", "tool:" + toolCallId)
                        .containsEntry("cardVersion", 1));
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
