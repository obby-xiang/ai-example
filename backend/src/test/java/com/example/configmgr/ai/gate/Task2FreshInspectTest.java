package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Z6：fresh inspect 必须独立读取当前任务，不得复用挂起/确认卡时的 Task 或预检快照。
 */
class Task2FreshInspectTest {

    private static final String RUN_ID = "run-task2-fresh-inspect";

    private static final String SESSION_ID = "s-task2-fresh-inspect";

    private static final long TASK_ID = 42L;

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final JobService jobService = mock(JobService.class);

    private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);

    private final ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);

    private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);

    private final ExportLaunchService launchService = mock(ExportLaunchService.class);

    private final ToolPreflightService preflight = new ToolPreflightService(this.jobService,
            this.taskFileRepository, mock(DefinitionService.class));

    private SpToolCallingManager manager;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
                "code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
        when(this.schemas.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
        this.preflight.setExportFilterSchemaService(this.schemas);
        this.preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
        this.preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(this.schemas,
                mock(ExportFilterOptionService.class)));
        this.preflight.setExportFilterDraftStore(this.draftStore);
        AiProperties properties = new AiProperties();
        this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, mock(ConfirmGate.class),
                mock(ToolRegistry.class), new MessageJsonCodec(), new ToolActivityBeacon(),
                mock(CancellationRegistry.class), new ToolResultLimiter(properties), List.of(), this.preflight);
        this.manager.setExportFilterDraftStore(this.draftStore);
        this.manager.setExportLaunchService(this.launchService);
        this.manager.setJobService(this.jobService);
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void verifyApprovedReportFreshInspectReadsChangedTaskInsteadOfReusingCardSnapshot() {
        Task oldTask = task("任务旧标题", "CURRENCY");
        Task changedTask = task("任务新标题", (String[]) null);
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(oldTask));
        AiContext context = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of());
        ExportFilterDraftStore.Draft draft = new ExportFilterDraftStore.Draft(
                List.of(new ExportJobInput.Item("CURRENCY", Map.of())), 2L);
        String arguments = ToolPreflightService.confirmedExportArguments("{\"taskId\":\"" + TASK_ID + "\"}", draft);
        when(this.draftStore.readConfirmed(RUN_ID, ExportStartForm.toolCallId(RUN_ID, TASK_ID)))
                .thenReturn(draft);
        ToolPreflightService.PreflightReport stored = this.preflight.inspect(AiToolNames.START_EXPORT, arguments,
                context, ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION);
        assertThat(stored.pass()).as("挂起时旧任务预检必须通过").isTrue();

        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setContext(context.toMap());
        this.store.save(snapshot);
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(ExportStartForm.toolCallId(RUN_ID, TASK_ID));
        pending.setName(AiToolNames.START_EXPORT);
        pending.setType("function");
        pending.setArguments(arguments);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.APPROVED);
        pending.setHostIssued(true);
        pending.setPreflight(stored.asMap());
        this.store.putPending(RUN_ID, pending);
        when(this.jobService.findTask(TASK_ID)).thenReturn(Optional.of(changedTask));
        clearInvocations(this.jobService);

        String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

        assertThat(text).contains("PRECHECK_STALE").contains("未执行");
        verify(this.jobService, times(1)).findTask(TASK_ID);
        verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
        PendingToolCall settled = this.store.pending(RUN_ID, pending.getToolCallId());
        assertThat(settled.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
        assertThat(settled.effectiveCode()).isEqualTo("PRECHECK_STALE");
        assertThat(settled.getPreflight()).containsEntry("reportHash", stored.asMap().get("reportHash"));
    }

    private static Task task(String title, String... defCodes) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle(title);
        task.setCurrentStep("EXPORT");
        task.setStatus(Task.TaskStatus.ACTIVE);
        java.util.List<TaskItem> items = new java.util.ArrayList<>();
        if (defCodes != null) {
            for (String defCode : defCodes) {
                TaskItem item = new TaskItem();
                item.setTaskId(TASK_ID);
                item.setDefCode(defCode);
                items.add(item);
            }
        }
        task.setItems(items);
        return task;
    }

    private static Prompt prompt() {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", RUN_ID);
        toolContext.put("sessionId", SESSION_ID);
        return new Prompt(List.of(new UserMessage("继续启动导出")),
                ToolCallingChatOptions.builder().toolContext(toolContext).build());
    }
}
