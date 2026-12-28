package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * create_task IMPORT 确认门整链：真实 H2 + 真实 TaskService/JobService/DefinitionService/AiTools/
 * ToolRegistry/ToolPreflightService/ConfirmGate/SpToolCallingManager/RunContextRefresher；RunStore 用
 * 进程内替身承接挂起与决策。覆盖：KIND_CONFIRM 挂起（带 reportHash）→ 同一 toolCallId 批准 →
 * ConfirmGate 触发续跑 → SpToolCallingManager 执行创建/续接 → pending/target 真实 createdTaskId →
 * RunContext 绑定 IMPORT 页面与候选且不写 EXPORT 草案。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:create-task-import-gate;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0"
})
class CreateTaskImportConfirmGateIntegrationTest {

    @Autowired
    private TaskService taskService;
    @Autowired
    private JobService jobService;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private TaskRepository taskRepository;

    private RequestContextUtils.SafeCloseable identity;

    private TestRunStore store;
    private RunRegistry registry;
    private SseChatEmitter emitter;
    private AiProperties properties;
    private CancellationRegistry cancellations;
    private ToolActivityBeacon beacon;
    private ExportFilterDraftStore draftStore;
    private ExportFilterConditionValidator validator;
    private ToolPreflightService preflight;
    private ConfirmGate gate;
    private SpToolCallingManager manager;
    private RunContextRefresher refresher;
    private ToolRegistry toolRegistry;
    private String runId;
    private String sessionId;
    private final AtomicReference<Runnable> onResume = new AtomicReference<>(() -> {
    });
    private AtomicReference<Long> createdTaskHolder = new AtomicReference<>();

    @BeforeEach
    void setUp() {
        SpToolCallingManagerTestFactory.stubRegisteredCallbacks(this.toolRegistry);
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.runId = "run-import-gate-" + UUID.randomUUID();
        this.sessionId = "s-import-gate-" + UUID.randomUUID();
        this.store = new TestRunStore();
        this.registry = mock(RunRegistry.class);
        this.emitter = mock(SseChatEmitter.class);
        when(this.registry.of(this.runId)).thenReturn(this.emitter);
        when(this.emitter.transcriptFullText()).thenReturn("");
        this.properties = new AiProperties();
        this.properties.getPark().setEnabled(true);
        this.cancellations = mock(CancellationRegistry.class);
        when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });
        this.beacon = mock(ToolActivityBeacon.class);
        this.draftStore = mock(ExportFilterDraftStore.class);
        this.validator = mock(ExportFilterConditionValidator.class);
        this.refresher = new RunContextRefresher(this.taskService);
        this.refresher.setExportFilterDependencies(this.store, this.draftStore, this.validator);
        this.preflight = new ToolPreflightService(this.jobService, this.taskFileRepository, this.definitionService);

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

        AiTools aiTools = new AiTools(this.definitionService, this.taskService, this.jobService, this.store);
        this.toolRegistry = new ToolRegistry(aiTools);
        this.toolRegistry.init();
        this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
                new MessageJsonCodec(), this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
                List.of(), this.preflight, null, null, null, this.properties, null);
        this.manager.setCreateTaskReferenceResolver(new CreateTaskReferenceResolver(() -> List.of()));
        this.manager.setContextRefresher(this.refresher);
        this.manager.setJobService(this.jobService);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void importNewCreateThroughConfirmGateCreatesTaskAndBindsImportContext() throws Exception {
        String defCode = define("IMPNEW_" + shortId());
        String title = "导入新建-" + shortId();
        AiContext initial = AiContext.empty();
        seedRun(initial);
        String args = "{\"taskType\":\"IMPORT\",\"title\":\"" + title + "\",\"defCodes\":[\"" + defCode
                + "\"],\"openWizard\":true}";
        long before = this.taskRepository.count();

        PendingToolCall parked = parkCreateTask(initial, args);
        assertParkedConfirm(parked, before);

        ConfirmGate.Submission submission = approveAndResume(initial, parked);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

        PendingToolCall settled = this.store.pending(this.runId, parked.getToolCallId());
        Long createdId = settled.getCreatedTaskId();
        assertThat(createdId).isNotNull().isPositive();
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.isExecuted()).isTrue();
        assertThat(settled.getResultText()).contains("已创建导入任务 #" + createdId);
        assertThat(this.taskRepository.count()).isEqualTo(before + 1);

        Task created = this.taskRepository.findById(createdId).orElseThrow();
        assertThat(created.getType()).isEqualTo(Task.TaskType.IMPORT);
        assertThat(created.getTitle()).isEqualTo(title);
        assertThat(created.getCurrentStep()).isEqualTo("UPLOAD");

        AiContext bound = AiContext.fromMap(this.store.get(this.runId).getContext());
        assertThat(bound.getTaskId()).isEqualTo(createdId);
        assertThat(bound.getTaskType()).isEqualTo("IMPORT");
        assertThat(bound.getPage()).isEqualTo("import");
        assertThat(bound.getExtra()).containsEntry(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES,
                List.of(defCode));
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        verify(this.draftStore, never()).read(anyString(), anyString());

        String replay = this.manager.resolvePending(this.runId, prompt(initial), settled);
        assertThat(this.taskRepository.count()).isEqualTo(before + 1);
        assertThat(this.store.pending(this.runId, parked.getToolCallId()).getCreatedTaskId()).isEqualTo(createdId);
        assertThat(replay).isNotBlank();
    }

    @Test
    void importNewCreateWithOmittedDefCodesThroughConfirmGateCreatesTaskAndBindsImportContext() throws Exception {
        String title = "导入未指定配置-" + shortId();
        AiContext initial = AiContext.empty();
        seedRun(initial);
        String args = "{\"taskType\":\"IMPORT\",\"title\":\"" + title + "\",\"openWizard\":true}";
        long before = this.taskRepository.count();

        PendingToolCall parked = parkCreateTask(initial, args);
        assertParkedConfirm(parked, before);
        assertThat(parked.getPreflight().get("configSummary")).isNull();
        assertThat(parked.getPreflight().get("conditionSummary")).isNull();

        ConfirmGate.Submission submission = approveAndResume(initial, parked);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

        PendingToolCall settled = this.store.pending(this.runId, parked.getToolCallId());
        Long createdId = settled.getCreatedTaskId();
        assertThat(createdId).isNotNull().isPositive();
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.getResultText()).contains("已创建导入任务 #" + createdId);
        assertThat(this.taskRepository.count()).isEqualTo(before + 1);

        Task created = this.taskRepository.findById(createdId).orElseThrow();
        assertThat(created.getType()).isEqualTo(Task.TaskType.IMPORT);
        assertThat(created.getTitle()).isEqualTo(title);
        assertThat(created.getCurrentStep()).isEqualTo("UPLOAD");

        AiContext bound = AiContext.fromMap(this.store.get(this.runId).getContext());
        assertThat(bound.getTaskId()).isEqualTo(createdId);
        assertThat(bound.getTaskType()).isEqualTo("IMPORT");
        assertThat(bound.getPage()).isEqualTo("import");
        assertThat(bound.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES);
        TaskSlots slots = TaskSlots.fromExtra(bound.getExtra());
        assertThat(slots.hasDefCodes()).isFalse();
        assertThat(slots.selectionInitialized()).isFalse();
    }

    @Test
    void importNewCreateWithUnsupportedConditionsFailsPreflightWithFinalDetailAndZeroSideEffects() {
        AiContext initial = AiContext.empty();
        seedRun(initial);
        String title = "导入不支持条件-" + shortId();
        String args = "{\"taskType\":\"IMPORT\",\"title\":\"" + title + "\",\"conditions\":null}";
        long before = this.taskRepository.count();

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(initial),
                response("call-import-conditions", args));

        assertThat(this.taskRepository.count()).isEqualTo(before);
        assertThat(this.store.get(this.runId).getStatus()).isNotEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall failed = this.store.pending(this.runId, "call-import-conditions");
        assertThat(failed).isNotNull();
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(failed.getCreatedTaskId()).isNull();
        assertThat(toolText(result)).contains("预检未通过").contains("CREATE_CONDITIONS")
                .contains("IMPORT 任务不支持 conditions 参数；请省略该参数后重试，本次未创建任务。");
        assertThat(AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId()).isNull();
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void importNewCreateWithUnsupportedClearDefinitionsFailsPreflightWithFinalDetailAndZeroSideEffects() {
        AiContext initial = AiContext.empty();
        seedRun(initial);
        String title = "导入不支持清空-" + shortId();
        String args = "{\"taskType\":\"IMPORT\",\"title\":\"" + title + "\",\"clearDefinitions\":false}";
        long before = this.taskRepository.count();

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(initial),
                response("call-import-clear", args));

        assertThat(this.taskRepository.count()).isEqualTo(before);
        assertThat(this.store.get(this.runId).getStatus()).isNotEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall failed = this.store.pending(this.runId, "call-import-clear");
        assertThat(failed).isNotNull();
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(failed.getCreatedTaskId()).isNull();
        assertThat(toolText(result)).contains("预检未通过").contains("CREATE_CLEAR_DEFINITIONS")
                .contains("IMPORT 任务不支持 clearDefinitions 参数；请省略该参数后重试，本次未创建任务。");
        assertThat(AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId()).isNull();
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void importNewCreateWithMixedUnknownDefCodesFailsClosedWithoutCreatingTask() {
        String valid = define("IMPMIX_" + shortId());
        String unknown = "UNKNOWN_" + shortId();
        AiContext initial = AiContext.empty();
        seedRun(initial);
        String title = "导入混合编码-" + shortId();
        String args = "{\"taskType\":\"IMPORT\",\"title\":\"" + title + "\",\"defCodes\":[\"" + valid
                + "\",\"" + unknown + "\"]}";
        long before = this.taskRepository.count();

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(initial),
                response("call-import-mixed", args));

        assertThat(this.taskRepository.count()).isEqualTo(before);
        assertThat(this.store.get(this.runId).getStatus()).isNotEqualTo(RunSnapshot.SUSPENDED);
        PendingToolCall failed = this.store.pending(this.runId, "call-import-mixed");
        assertThat(failed).isNotNull();
        assertThat(failed.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
        assertThat(failed.getCreatedTaskId()).isNull();
        assertThat(toolText(result)).contains("预检未通过").contains("CREATE_DEF_CODES").contains(unknown);
        assertThat(AiContext.fromMap(this.store.get(this.runId).getContext()).getTaskId()).isNull();
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void exportNewCreateWithOmittedDefCodesAndConditionsEntersConfirmGateAndCreatesOnlyAfterApproval()
            throws Exception {
        AiContext initial = AiContext.empty();
        seedRun(initial);
        String title = "导出默认建卡-" + shortId();
        String args = "{\"taskType\":\"EXPORT\",\"title\":\"" + title + "\",\"openWizard\":true}";
        long before = this.taskRepository.count();

        PendingToolCall parked = parkCreateTask(initial, args);
        assertParkedConfirm(parked, before);
        assertThat(parked.getPreflight().get("configSummary")).isEqualTo("暂未确定");
        assertThat(parked.getPreflight().get("conditionSummary")).isEqualTo("暂未确定");

        ConfirmGate.Submission submission = approveAndResume(initial, parked);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

        PendingToolCall settled = this.store.pending(this.runId, parked.getToolCallId());
        Long createdId = settled.getCreatedTaskId();
        assertThat(createdId).isNotNull().isPositive();
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.getResultText()).contains("已创建导出任务 #" + createdId);
        assertThat(this.taskRepository.count()).isEqualTo(before + 1);
        Task created = this.taskRepository.findById(createdId).orElseThrow();
        assertThat(created.getType()).isEqualTo(Task.TaskType.EXPORT);
        assertThat(created.getTitle()).isEqualTo(title);
    }

    @Test
    void newExportAndImportDefinitionAndConditionCombinationsEnterConfirmCardWithoutSideEffects() throws Exception {
        List<String> defCodesValues = List.of("__OMIT__", "null", "[]");
        List<String> conditionValues = List.of("__OMIT__", "null", "{}");
        long expectedTasks = this.taskRepository.count();
        int checked = 0;
        for (String defCodes : defCodesValues) {
            for (String conditions : conditionValues) {
                parkCombinationExpectConfirm("EXPORT", defCodes, conditions, expectedTasks);
                checked += 1;
            }
        }
        for (String defCodes : defCodesValues) {
            parkCombinationExpectConfirm("IMPORT", defCodes, "__OMIT__", expectedTasks);
            checked += 1;
        }
        assertThat(checked).isEqualTo(12);
    }

    private void parkCombinationExpectConfirm(String type, String defCodesJson, String conditionsJson,
                                              long expectedTasks) {
        this.runId = "run-combo-gate-" + UUID.randomUUID();
        this.sessionId = "s-combo-gate-" + UUID.randomUUID();
        when(this.registry.of(this.runId)).thenReturn(this.emitter);
        AiContext initial = AiContext.empty();
        seedRun(initial);
        StringBuilder args = new StringBuilder("{\"taskType\":\"").append(type)
                .append("\",\"title\":\"组合建卡-").append(shortId()).append("\",\"openWizard\":true");
        if (!"__OMIT__".equals(defCodesJson)) {
            args.append(",\"defCodes\":").append(defCodesJson);
        }
        if (!"__OMIT__".equals(conditionsJson)) {
            args.append(",\"conditions\":").append(conditionsJson);
        }
        args.append('}');

        PendingToolCall parked = parkCreateTask(initial, args.toString());
        assertParkedConfirm(parked, expectedTasks);
        assertThat(parked.getCreatedTaskId()).isNull();
        assertThat(parked.getPreflight().get("target").toString()).contains(type);
        assertThat(this.taskRepository.count()).isEqualTo(expectedTasks);
    }

    @Test
    void importContinuationOfActiveImportTaskReusesTaskWithoutCreatingAnother() throws Exception {
        String defCode = define("IMPCONT_" + shortId());
        Task existing = this.taskService.create(Task.TaskType.IMPORT, "导入续接-" + shortId());
        AiContext initial = AiContext.of("import", "IMPORT", "UPLOAD", existing.getId(), "ACTIVE", Map.of());
        seedRun(initial);
        String args = "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + existing.getId()
                + ",\"defCodes\":[\"" + defCode + "\"],\"openWizard\":true}";
        long before = this.taskRepository.count();

        PendingToolCall parked = parkCreateTask(initial, args);
        assertParkedConfirm(parked, before);

        ConfirmGate.Submission submission = approveAndResume(initial, parked);
        assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

        PendingToolCall settled = this.store.pending(this.runId, parked.getToolCallId());
        assertThat(settled.getCreatedTaskId()).isEqualTo(existing.getId());
        assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
        assertThat(settled.getResultText()).contains("续接任务 #" + existing.getId());
        assertThat(this.taskRepository.count()).isEqualTo(before);

        AiContext bound = AiContext.fromMap(this.store.get(this.runId).getContext());
        assertThat(bound.getTaskId()).isEqualTo(existing.getId());
        assertThat(bound.getTaskType()).isEqualTo("IMPORT");
        assertThat(bound.getPage()).isEqualTo("import");
        assertThat(bound.getExtra()).containsEntry(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES,
                List.of(defCode));
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void importContinuationRejectsExportTaskAndOtherTypesWithoutCreating() throws Exception {
        Task exportTask = this.taskService.create(Task.TaskType.EXPORT, "导出不可续接-" + shortId());
        AiContext exportContext = AiContext.of("export", "EXPORT", "SELECT_DEFS", exportTask.getId(), "ACTIVE",
                Map.of());
        seedRun(exportContext);
        String args = "{\"taskType\":\"IMPORT\",\"continuationOfTaskId\":" + exportTask.getId()
                + ",\"openWizard\":true}";
        long before = this.taskRepository.count();

        ToolExecutionResult result = this.manager.executeToolCalls(prompt(exportContext),
                response("call-import-on-export", args));

        assertThat(this.taskRepository.count()).isEqualTo(before);
        assertThat(toolText(result)).doesNotContain("已创建导入任务").doesNotContain("任务已创建");
        assertThat(this.store.get(this.runId).getStatus()).isNotEqualTo(RunSnapshot.SUSPENDED);

        Task importTask = this.taskService.create(Task.TaskType.IMPORT, "导入不可按导出续接-" + shortId());
        AiContext importContext = AiContext.of("import", "IMPORT", "UPLOAD", importTask.getId(), "ACTIVE",
                Map.of());
        String run2 = "run-import-gate-" + UUID.randomUUID();
        this.runId = run2;
        when(this.registry.of(run2)).thenReturn(this.emitter);
        seedRun(importContext);
        String exportArgs = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":" + importTask.getId()
                + ",\"conditions\":{}}";
        long before2 = this.taskRepository.count();

        ToolExecutionResult rejected = this.manager.executeToolCalls(prompt(importContext),
                response("call-export-on-import", exportArgs));

        assertThat(this.taskRepository.count()).isEqualTo(before2);
        assertThat(toolText(rejected)).doesNotContain("已创建导出任务");
    }

    private PendingToolCall parkCreateTask(AiContext context, String args) {
        try {
            this.manager.executeToolCalls(prompt(context), response("call-create-import", args));
            throw new AssertionError("create_task 必须在确认门挂起");
        } catch (RunParkedException expected) {
            return this.store.pending(this.runId, "call-create-import");
        }
    }

    private void assertParkedConfirm(PendingToolCall parked, long tasksBefore) {
        assertThat(parked).isNotNull();
        assertThat(parked.getName()).isEqualTo("create_task");
        assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
        assertThat(parked.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(parked.isHostIssued()).isFalse();
        assertThat(parked.getPreflight()).containsKey("reportHash");
        assertThat(String.valueOf(parked.getPreflight().get("reportHash"))).isNotBlank();
        assertThat(this.store.get(this.runId).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
        assertThat(this.taskRepository.count()).isEqualTo(tasksBefore);
    }

    private ConfirmGate.Submission approveAndResume(AiContext context, PendingToolCall parked) {
        this.onResume.set(() -> {
            PendingToolCall approved = this.store.pending(this.runId, parked.getToolCallId());
            this.manager.resolvePending(this.runId, prompt(context), approved);
            PendingToolCall settled = this.store.pending(this.runId, parked.getToolCallId());
            AiContext current = AiContext.fromMap(this.store.get(this.runId).getContext());
            this.refresher.next(this.runId, current, settled).ifPresent(next -> {
                RunSnapshot snapshot = this.store.get(this.runId);
                snapshot.setContext(next.toMap());
                this.store.save(snapshot);
            });
        });
        return this.gate.submitDecision(this.runId, parked.getToolCallId(), true, null);
    }

    private void seedRun(AiContext context) {
        RunSnapshot snapshot = this.store.seedRun(this.runId, this.sessionId);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setCreatedBy("test-instance");
        snapshot.setCreatedAtMs(System.currentTimeMillis());
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(context.toMap());
        this.createdTaskHolder = new AtomicReference<>();
        snapshot.setMessageJson(new MessageJsonCodec().serializeAll(
                List.of(new SystemMessage("你是配置助手"), new UserMessage("帮我创建任务"))));
        this.store.save(snapshot);
    }

    private Prompt prompt(AiContext context) {
        List<ToolCallback> callbacks = this.toolRegistry.forContext(context);
        java.util.Map<String, Object> toolContext = new java.util.LinkedHashMap<>();
        toolContext.put("runId", this.runId);
        toolContext.put("sessionId", this.sessionId);
        toolContext.put(PendingToolCall.CREATED_TASK_ID, this.createdTaskHolder);
        ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromSnapshot(this.store.get(this.runId), 0L);
        if (envelope != null) {
            toolContext.put(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, envelope);
        }
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(callbacks)
                .toolContext(toolContext)
                .build();
        return new Prompt(List.of(new UserMessage("创建导入任务")), options);
    }

    private static ChatResponse response(String callId, String args) {
        AssistantMessage assistant = AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", "create_task", args)))
                .build();
        return new ChatResponse(List.of(new Generation(assistant)));
    }

    private static String toolText(ToolExecutionResult result) {
        return result.conversationHistory().stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .map(ToolResponseMessage.ToolResponse::responseData)
                .findFirst()
                .orElse("");
    }

    private String define(String code) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName("导入测试-" + code);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setSortOrder(98);
        this.definitionService.save(definition);
        return code;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    /**
     * 进程内 RunStore 替身：补上真实实现里的 completeExecution 与快照归属判定。
     */
    private final class TestRunStore extends InMemoryRunStore {

        private TestRunStore() {
            super(true);
        }

        @Override
        public void completeExecution(String runId, PendingToolCall pending, long claimedEpoch, String claimedBy) {
            putPending(runId, pending);
        }

        @Override
        public SnapshotOwner snapshotOwner(String runId) {
            return new SnapshotOwner(SnapshotOwner.State.ATTRIBUTED, sessionId);
        }
    }
}
