package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.StreamViolationException;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.slot.TaskSlotResolver.TaskLookup;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolCategory;
import com.example.configmgr.ai.tool.ToolChannel;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tool.ToolRisk;
import com.example.configmgr.ai.tool.ToolScope;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 多步工作流批的“运行上下文推进 / 下一跳动态披露”用例（不连 Redis、不连数据库、不起 Spring 容器）。
 *
 * <p>覆盖四条口径：
 * <ol>
 * <li><b>批间刷新、批内冻结</b>：{@code navigate_to}/{@code create_task} 成功结算后
 * 按真实结果刷新 {@code RunSnapshot.context}；<b>同一批</b>里后续调用的 scope 判据仍是批首那一份
 * （导航后同批选配置必须 {@code SCOPE_NOT_DISCLOSED}），下一批才按新上下文披露；</li>
 * <li><b>下一跳重算披露面</b>：{@code resolveToolDefinitions} 每跳按<b>当前快照</b>重算
 * {@code ToolRegistry#forContext}；进入 EXPORT 之前不出现 {@code start_export}，进入之后才出现
 * （步骤只认 TaskService 权威值，不认入参自报的 {@code step}）；</li>
 * <li><b>失败降级</b>：刷新失败只保留旧上下文（工具轮照常成功），无 runId/无快照/空 callbacks 时
 * 回落到原委托 —— 绝不把“没有工具”变成“全部工具”。</li>
 * </ol>
 *
 * <p>披露面用<b>真实 {@link ToolRegistry}</b>（注解 scope 参与判定），不是替身；只有领域侧
 * （{@code TaskService}）与存储侧（{@code RunStore}）是替身。
 */
class SpToolCallingManagerDynamicDisclosureTest {

    private static final String RUN_ID = "run-dyn-disclosure";

    /** 起始页面不是向导：任务类工具（含 select/set/confirm/start_export）一律不可见。 */
    private static final AiContext DEFINITIONS_PAGE = AiContext.of("definitions", null, null, null, null);

    private final RunStore store = mock(RunStore.class);

    private final RunRegistry registry = mock(RunRegistry.class);

    private final ConfirmGate gate = mock(ConfirmGate.class);

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final AiProperties properties = new AiProperties();

    private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

    private final TaskService taskService = mock(TaskService.class);

    private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

    private final ExportFilterDraftStore exportFilterDraftStore = mock(ExportFilterDraftStore.class);

    private ResilientChatService chatService;

    private final AtomicReference<Task> taskState = new AtomicReference<>();

    private boolean dropChangedContextSave;

    private boolean throwAfterChangedContextSave;

    private RereadFailure nextRereadFailure = RereadFailure.NONE;

    private RereadFailure armedRereadFailure = RereadFailure.NONE;

    /** “Redis 里的那一份”快照：每次 {@code get} 给副本、每次 {@code save} 覆盖 —— 漏写就会丢上下文。 */
    private RunSnapshot stored;

    private AnnotationConfigApplicationContext registryContext;

    private ToolRegistry toolRegistry;

    private SpToolCallingManager manager;

    @BeforeEach
    void setUp() {
        this.registryContext = new AnnotationConfigApplicationContext();
        this.registryContext.registerBean(ToolRegistry.class, () -> new ToolRegistry(new WizardTools()));
        this.registryContext.refresh();
        this.toolRegistry = this.registryContext.getBean(ToolRegistry.class);

        when(this.store.get(RUN_ID)).thenAnswer(invocation -> {
            RereadFailure failure = this.armedRereadFailure;
            if (failure != RereadFailure.NONE) {
                this.armedRereadFailure = RereadFailure.NONE;
                return rereadFailureSnapshot(failure);
            }
            return this.stored == null ? null : copyOf(this.stored);
        });
        doAnswer(invocation -> {
            RunSnapshot incoming = invocation.getArgument(0);
            boolean changedContext = incoming.getContext() != null
                    && !"definitions".equals(incoming.getContext().get("page"));
            if (this.dropChangedContextSave && changedContext) {
                return null;
            }
            this.stored = copyOf(incoming);
            if (this.throwAfterChangedContextSave && changedContext) {
                this.throwAfterChangedContextSave = false;
                throw new IllegalStateException("save outcome unknown");
            }
            if (changedContext && this.nextRereadFailure != RereadFailure.NONE) {
                this.armedRereadFailure = this.nextRereadFailure;
                this.nextRereadFailure = RereadFailure.NONE;
            }
            return null;
        }).when(this.store).save(any(RunSnapshot.class));
        when(this.contextBuilder.buildContextMessage(any(AiContext.class)))
                .thenAnswer(invocation -> workspaceText(invocation.getArgument(0)));
        when(this.contextBuilder.buildContextMessage(any(AiContext.class), any()))
                .thenAnswer(invocation -> workspaceText(invocation.getArgument(0)));
        when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
        when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
        when(this.store.instanceId()).thenReturn("test-instance");
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.store.tryClaimExecution(eq(RUN_ID), anyString(), anyString()))
            .thenReturn(new RunStore.ClaimResult(RunStore.ClaimOutcome.WON, 0L, 0L));
        when(this.store.isExecutionCompletedWithLedger(eq(RUN_ID), any(PendingToolCall.class), anyString(),
                org.mockito.ArgumentMatchers.anyLong(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
            .thenReturn(true);
        when(this.taskService.findByIdRaw(any())).thenAnswer(invocation -> Optional.ofNullable(this.taskState.get())
            .filter(task -> task.getId() != null && task.getId().equals(invocation.getArgument(0))));

        when(this.store.snapshotOwner(RUN_ID)).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, "session-dyn"));
        this.chatService = new ResilientChatService(mock(AiProviderRegistry.class),
                mock(org.springframework.ai.chat.memory.ChatMemory.class), this.codec, this.store, this.registry,
                this.toolRegistry, this.contextBuilder, mock(AiSessionService.class), this.properties,
                this.cancellations, this.beacon, mock(ScheduledExecutorService.class));
        this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, this.toolRegistry, this.codec,
                this.beacon, this.cancellations, this.limiter, List.of());
        this.manager.setChatServiceForTest(this.chatService);
        // 既有构造签名不动：刷新器走可选 setter 注入（轻装配面不注入 = 不刷新）
        RunContextRefresher refresher = new RunContextRefresher(this.taskService);
        refresher.setExportFilterDependencies(this.store, this.exportFilterDraftStore,
                mock(ExportFilterConditionValidator.class));
        this.manager.setContextRefresher(refresher);
        this.manager.setCreateTaskReferenceResolver(new CreateTaskReferenceResolver(() -> List.of()));
    }

    @AfterEach
    void tearDown() {
        if (this.registryContext != null) {
            this.registryContext.close();
        }
    }

    // ── A：导航成功 → 批间刷新 → 下一批披露；同批 scope 冻结 ─────────────────

    @Test
    void navigateRefreshesSnapshotAndNextBatchDisclosesWizardTools() {
        seedSnapshot(DEFINITIONS_PAGE);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);
        // 请求边界按 page:definitions 披露：只有 * 级工具，向导动作一个都没有
        assertThat(definitionNames(this.manager.resolveToolDefinitions(boundary)))
            .containsExactly("navigate_to");

        ToolExecutionResult batch = run(boundary,
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":7}"),
                call("c2", "check_job_status", "{\"taskId\":7}"));

        assertThat(envelopeOf(batch, "c1").outcome()).isEqualTo(ToolOutcome.OK.wire());
        // 同一批：导航成功后不得按新上下文自我扩权 —— 后续调用仍按批首冻结的 scope 判据被拒
        ToolResultEnvelope outOfScope = envelopeOf(batch, "c2");
        assertThat(outOfScope.outcome()).isEqualTo(ToolOutcome.BLOCKED.wire());
        assertThat(outOfScope.code()).isEqualTo(SpToolCallingManager.SCOPE_VIOLATION_CODE);
        verify(this.gate, times(1)).awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class));

        // 批间：快照上下文按真实任务推进（page/taskId 来自入参，type/step/status 来自 TaskService）
        AiContext refreshed = persistedContext();
        assertThat(refreshed.getPage()).isEqualTo("export");
        assertThat(refreshed.getTaskId()).isEqualTo(7L);
        assertThat(refreshed.getTaskType()).isEqualTo("EXPORT");
        assertThat(refreshed.getStep()).isEqualTo("SELECT_DEFS");
        assertThat(refreshed.getTaskStatus()).isEqualTo("ACTIVE");
        verify(this.store, atLeastOnce()).save(any(RunSnapshot.class));

        // 下一跳：同一份冻结 options，按新上下文重算披露面 —— 当前 SELECT_DEFS 仍不出现 start_export
        List<String> nextHop = definitionNames(this.manager.resolveToolDefinitions(boundary));
        assertThat(nextHop).contains("navigate_to", "check_job_status");
        assertThat(nextHop).doesNotContain("start_export");

        // 本批新增披露的后端回调不在旧 options 里：执行侧必须用当前 callbacks 副本保证可解析
        ToolExecutionResult backendBatch = run(boundary, call("c4", "check_job_status", "{\"taskId\":7}"));
        ToolResultEnvelope backend = envelopeOf(backendBatch, "c4");
        assertThat(backend.outcome()).isEqualTo(ToolOutcome.OK.wire());
        assertThat(backend.message()).contains("无在途作业");

        // 任务推进到 EXPORT 之后：再导航一次同一任务时按 TaskService 的权威步骤刷新 —— 此时才出现
        // start_export（正控：证明重算真的是按上下文算的，不是"总是带上"；confirm_step 的同类刷新见
        // confirmStepRefreshesStepAndDisclosesStartExportOnlyAfterExport）
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE));
        ToolExecutionResult stepBatch = run(boundary,
                call("c5", "navigate_to", "{\"page\":\"export\",\"taskId\":7}"));
        assertThat(envelopeOf(stepBatch, "c5").outcome()).isEqualTo(ToolOutcome.OK.wire());
        assertThat(persistedContext().getStep()).isEqualTo("EXPORT");
        assertThat(definitionNames(this.manager.resolveToolDefinitions(boundary))).contains("start_export");
    }

    @Test
    void modelToolCallCannotClaimReservedHostToolCallId() {
        seedSnapshot(DEFINITIONS_PAGE);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);

        ToolExecutionResult batch = run(boundary,
                call("host-def-form-7", "navigate_to", "{\"page\":\"export\",\"taskId\":7}"));

        ToolResultEnvelope rejected = envelopeOf(batch, "host-def-form-7");
        assertThat(rejected.outcome()).isEqualTo(ToolOutcome.REJECTED.wire());
        assertThat(rejected.code()).isEqualTo(PendingToolCall.CODE_HOST_TOOL_CALL_ID_RESERVED);
        verify(this.gate, never()).awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class));
    }

    // ── B：无任务导航清旧任务字段 + 换页删 uiRegionCount ──────────────────────
    @Test
    void tasklessNavigateClearsStaleTaskFieldsAndRegionCount() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("uiRegionCount", 3);
        extra.put("keep", "x");
        seedSnapshot(AiContext.of("export", "EXPORT", "EXPORT", 7L, "ACTIVE", extra));
        frontendSucceeds();
        ToolCallingChatOptions boundary = optionsFor(AiContext.of("export", "EXPORT", "EXPORT", 7L, "ACTIVE",
                extra));

        ToolExecutionResult batch = run(boundary, call("c1", "navigate_to", "{\"page\":\"tasks\"}"));

        assertThat(envelopeOf(batch, "c1").outcome()).isEqualTo(ToolOutcome.OK.wire());
        AiContext refreshed = persistedContext();
        assertThat(refreshed.getPage()).isEqualTo("tasks");
        // 无 taskId 的导航：旧任务的类型/步骤/状态/ID 一律清掉（否则下一页仍在旧任务的披露面里）
        assertThat(refreshed.getTaskId()).isNull();
        assertThat(refreshed.getTaskType()).isNull();
        assertThat(refreshed.getStep()).isNull();
        assertThat(refreshed.getTaskStatus()).isNull();
        // 换页：旧页的 uiRegionCount 不再代表新页；其它 extra 原样保留
        assertThat(refreshed.getExtra()).doesNotContainKey("uiRegionCount");
        assertThat(refreshed.getExtra()).containsEntry("keep", "x");
        verify(this.taskService, never()).findByIdRaw(any());
    }

    // ── C：create_task 提取真实 taskId；刷新失败/无快照/空 callbacks 回落 ──────

    @Test
    void createTaskRefreshUsesRealTaskIdAndDegradesOnRefreshFailure() {
        seedSnapshot(AiContext.of("tasks", null, null, null, null));
        this.taskState.set(task(42L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        confirmApproves();
        frontendSucceeds();
        ToolCallingChatOptions boundary = optionsFor(AiContext.of("tasks", null, null, null, null));

        ToolExecutionResult created = run(boundary,
                call("c1", "create_task", "{\"title\":\"月度导出\"}"));

        assertThat(envelopeOf(created, "c1").outcome()).isEqualTo(ToolOutcome.OK.wire());
        AiContext afterCreate = persistedContext();
        // taskId 来自回执的真实任务号；type/step/status 来自 TaskService 的权威值
        assertThat(afterCreate.getTaskId()).isEqualTo(42L);
        assertThat(afterCreate.getTaskType()).isEqualTo("EXPORT");
        assertThat(afterCreate.getStep()).isEqualTo("SELECT_DEFS");
        assertThat(afterCreate.getTaskStatus()).isEqualTo("ACTIVE");
        // 已有页面事实（任务中心）不按任务类型覆盖
        assertThat(afterCreate.getPage()).isEqualTo("tasks");

        // 刷新失败：TaskService 抛错 ⇒ 保留旧上下文，工具轮照常成功（不许把整轮打穿）
        when(this.taskService.findByIdRaw(9L)).thenThrow(new IllegalStateException("db down"));
        ToolExecutionResult failedRefresh = run(boundary,
                call("c2", "navigate_to", "{\"page\":\"export\",\"taskId\":9}"));

        assertThat(envelopeOf(failedRefresh, "c2").outcome()).isEqualTo(ToolOutcome.OK.wire());
        AiContext kept = persistedContext();
        assertThat(kept.getTaskId()).isEqualTo(42L);
        assertThat(kept.getTaskType()).isEqualTo("EXPORT");
        assertThat(kept.getStep()).isEqualTo("SELECT_DEFS");
        assertThat(kept.getPage()).isEqualTo("tasks");

        // 空 callbacks：回落原委托（空就是空，绝不换成 registry 的全集）
        ToolCallingChatOptions noCallbacks = ToolCallingChatOptions.builder()
            .toolContext(Map.of("runId", RUN_ID))
            .build();
        assertThat(this.manager.resolveToolDefinitions(noCallbacks)).isEmpty();

        // 无快照：同样回落原委托 —— 若误按“当前上下文”重算，会多出一批工具
        ToolCallingChatOptions unknownRun = ToolCallingChatOptions.builder()
            .toolCallbacks(this.toolRegistry.forContext(DEFINITIONS_PAGE))
            .toolContext(Map.of("runId", "run-missing"))
            .build();
        assertThat(definitionNames(this.manager.resolveToolDefinitions(unknownRun)))
            .containsExactly("navigate_to");
    }

    // ── D：confirm_step 推进步骤 → 进入 EXPORT 才披露 start_export ────────────

    /**
     * 步骤推进的刷新口径：{@code navigate_to} 成功结算后按 <b>TaskService 权威 currentStep</b> 刷新，
     * 而不是照抄入参里的 {@code step}；披露面下一批才变 —— 进入 EXPORT 前仍无 {@code start_export}，
     * 进入后才出现。HITL/风险通道不变（{@code start_export} 仍是 DANGER+BACKEND，执行前照样进确认门）。
     */
    @Test
    void startExportStaysDangerBackendAndGoesThroughConfirmGate() {
        AiContext wizard = AiContext.of("export", "EXPORT", "EXPORT", 7L, "ACTIVE", null);
        seedSnapshot(wizard);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE));
        ToolCallingChatOptions boundary = optionsFor(wizard);
        assertThat(definitionNames(this.manager.resolveToolDefinitions(boundary))).contains("start_export");

        // 动态披露不等于授权：高危确认卡照样先问人
        assertThat(this.toolRegistry.riskOf("start_export")).isEqualTo(ToolMeta.RiskLevel.DANGER);
        assertThat(this.toolRegistry.channelOf("start_export")).isEqualTo(ToolMeta.Channel.BACKEND);
        confirmRejects();
        assertThatThrownBy(() -> run(boundary, call("c1", "start_export", "{\"taskId\":7}")))
            .isInstanceOf(StreamViolationException.class)
            .satisfies(ex -> assertThat(((StreamViolationException) ex).getCode())
                .isEqualTo(StreamViolationException.CANCELLED));
        verify(this.gate, times(1)).awaitDecision(eq(RUN_ID), any(PendingToolCall.class));
    }

    @Test
    void navigateRefreshRewritesLeadingSystemAndToolEnvelopeAcrossBothHistories() {
        seedSnapshot(DEFINITIONS_PAGE);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);
        ToolExecutionEnvelope originalEnvelope = ToolExecutionEnvelope.fromToolContext(boundary.getToolContext());
        assertThat(originalEnvelope).isNotNull();
        assertThat(AiContext.fromMap(originalEnvelope.context()).getPage()).isEqualTo("definitions");

        ToolExecutionResult batch = run(boundary, "旧 SYSTEM：definitions",
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":7}"));

        assertThat(envelopeOf(batch, "c1").outcome()).isEqualTo(ToolOutcome.OK.wire());
        AiContext refreshed = persistedContext();
        assertThat(refreshed.getPage()).isEqualTo("export");
        assertThat(refreshed.getTaskId()).isEqualTo(7L);
        String expectedSystem = this.chatService.systemPromptText(refreshed,
                TaskLookup.found(7L, this.taskState.get()));
        assertThat(expectedSystem).contains("页面：export", "任务: #7").doesNotContain("页面：definitions");
        List<Message> modelHistory = batch.conversationHistory();
        List<Message> persistedHistory = this.codec.deserializeAll(this.stored.getMessageJson());
        assertThat(((SystemMessage) modelHistory.getFirst()).getText()).isEqualTo(expectedSystem);
        assertThat(((SystemMessage) persistedHistory.getFirst()).getText()).isEqualTo(expectedSystem);
        List<String> modelNonSystem = nonSystemFingerprint(modelHistory);
        assertThat(modelNonSystem).hasSize(3);
        assertThat(modelNonSystem.get(0)).startsWith("USER|");
        assertThat(modelNonSystem.get(1)).startsWith("ASSISTANT|");
        assertThat(modelNonSystem.get(2)).startsWith("TOOL|");
        assertThat(nonSystemFingerprint(persistedHistory)).isEqualTo(modelNonSystem);

        ToolExecutionEnvelope updatedEnvelope = ToolExecutionEnvelope.fromToolContext(boundary.getToolContext());
        assertThat(updatedEnvelope).isNotNull().isNotSameAs(originalEnvelope);
        AiContext envelopeContext = AiContext.fromMap(updatedEnvelope.context());
        assertThat(envelopeContext.getPage()).isEqualTo("export");
        assertThat(envelopeContext.getTaskId()).isEqualTo(7L);
    }

    @Test
    void unchangedNavigateContextDoesNotRewriteSystemOrEnvelope() {
        AiContext current = AiContext.of("export", "EXPORT", "SELECT_DEFS", 7L, "ACTIVE",
                Map.of("pageId", "export"));
        seedSnapshot(current);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        ToolCallingChatOptions boundary = optionsFor(current);
        ToolExecutionEnvelope originalEnvelope = ToolExecutionEnvelope.fromToolContext(boundary.getToolContext());

        ToolExecutionResult batch = run(boundary, "保留原 SYSTEM：context 未变化",
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":7}"));

        assertThat(envelopeOf(batch, "c1").outcome()).isEqualTo(ToolOutcome.OK.wire());
        List<Message> modelHistory = batch.conversationHistory();
        List<Message> persistedHistory = this.codec.deserializeAll(this.stored.getMessageJson());
        assertThat(((SystemMessage) modelHistory.getFirst()).getText()).isEqualTo("保留原 SYSTEM：context 未变化");
        assertThat(((SystemMessage) persistedHistory.getFirst()).getText()).isEqualTo("保留原 SYSTEM：context 未变化");
        assertThat(ToolExecutionEnvelope.fromToolContext(boundary.getToolContext())).isSameAs(originalEnvelope);
        assertThat(persistedContext().getPage()).isEqualTo("export");
        assertThat(persistedContext().getTaskId()).isEqualTo(7L);
    }

    @Test
    void failedRefreshKeepsOldConsistentSystemAndEnvelope() {
        seedSnapshot(DEFINITIONS_PAGE);
        when(this.taskService.findByIdRaw(9L)).thenThrow(new IllegalStateException("db down"));
        frontendSucceeds();
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);
        ToolExecutionEnvelope originalEnvelope = ToolExecutionEnvelope.fromToolContext(boundary.getToolContext());

        ToolExecutionResult batch = run(boundary, "旧一致 SYSTEM：definitions",
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":9}"));

        assertThat(envelopeOf(batch, "c1").outcome()).isEqualTo(ToolOutcome.OK.wire());
        assertThat(persistedContext().getPage()).isEqualTo("definitions");
        List<Message> modelHistory = batch.conversationHistory();
        List<Message> persistedHistory = this.codec.deserializeAll(this.stored.getMessageJson());
        assertThat(((SystemMessage) modelHistory.getFirst()).getText()).isEqualTo("旧一致 SYSTEM：definitions");
        assertThat(((SystemMessage) persistedHistory.getFirst()).getText()).isEqualTo("旧一致 SYSTEM：definitions");
        assertThat(nonSystemFingerprint(persistedHistory)).isEqualTo(nonSystemFingerprint(modelHistory));
        ToolExecutionEnvelope keptEnvelope = ToolExecutionEnvelope.fromToolContext(boundary.getToolContext());
        assertThat(keptEnvelope).isSameAs(originalEnvelope);
        assertThat(AiContext.fromMap(keptEnvelope.context()).getPage()).isEqualTo("definitions");
        assertThat(AiContext.fromMap(keptEnvelope.context()).getTaskId()).isNull();
    }

    @Test
    void unconfirmedRefreshedContextWriteKeepsOldConsistentView() {
        seedSnapshot(DEFINITIONS_PAGE);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        this.dropChangedContextSave = true;
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);
        ToolExecutionEnvelope originalEnvelope = ToolExecutionEnvelope.fromToolContext(boundary.getToolContext());

        ToolExecutionResult batch = run(boundary, "旧一致 SYSTEM：写未确认",
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":7}"));

        assertThat(envelopeOf(batch, "c1").outcome()).isEqualTo(ToolOutcome.OK.wire());
        assertThat(persistedContext().getPage()).isEqualTo("definitions");
        List<Message> modelHistory = batch.conversationHistory();
        List<Message> persistedHistory = this.codec.deserializeAll(this.stored.getMessageJson());
        assertThat(((SystemMessage) modelHistory.getFirst()).getText()).isEqualTo("旧一致 SYSTEM：写未确认");
        assertThat(((SystemMessage) persistedHistory.getFirst()).getText()).isEqualTo("旧一致 SYSTEM：写未确认");
        assertThat(ToolExecutionEnvelope.fromToolContext(boundary.getToolContext())).isSameAs(originalEnvelope);
    }

    @Test
    void rereadExceptionAfterRefreshedSaveStopsNextHop() {
        assertRereadFailureStops(RereadFailure.THROW, "export");
    }

    @Test
    void rereadNullAfterRefreshedSaveStopsNextHop() {
        assertRereadFailureStops(RereadFailure.NULL, "export");
    }

    @Test
    void rereadUnreadableContextAfterRefreshedSaveStopsNextHop() {
        assertRereadFailureStops(RereadFailure.UNREADABLE, "export");
    }

    @Test
    void rereadDifferentContextAfterRefreshedSaveStopsNextHop() {
        assertRereadFailureStops(RereadFailure.DIFFERENT_CONTEXT, "export");
    }

    @Test
    void saveExceptionAfterRefreshedContextStopsNextHopWithoutRollback() {
        seedSnapshot(DEFINITIONS_PAGE);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        this.throwAfterChangedContextSave = true;
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);

        assertThatThrownBy(() -> run(boundary, "旧 SYSTEM：definitions",
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":7}")))
                .isInstanceOf(StreamViolationException.class)
                .satisfies(error -> assertThat(((StreamViolationException) error).getCode())
                        .isEqualTo(StreamViolationException.STATE_UNAVAILABLE));
        AiContext storedContext = AiContext.fromMap(this.stored.getContext());
        assertThat(storedContext.getPage()).as("写入结局未知时不回滚已写入的刷新后快照").isEqualTo("export");
        assertThat(storedContext.getTaskId()).isEqualTo(7L);
    }

    @Test
    void blockedSaveExceptionStopsNextHopWithoutRollback() {
        AiContext tasksPage = AiContext.of("tasks", null, null, null, null);
        seedSnapshot(tasksPage);
        this.taskState.set(task(42L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        confirmApproves();
        AiContext blockedContext = AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE",
                Map.of("pageId", "export"));
        RunContextRefresher blocked = new RunContextRefresher(this.taskService) {
            @Override
            public ApplyResult apply(String runId, AiContext current, PendingToolCall settled, TaskLookup prior) {
                if ("create_task".equals(settled.getName())) {
                    throw RunContextRefresher.exportFilterDraftWriteFailure(blockedContext,
                            new IllegalStateException("draft write failed"));
                }
                return super.apply(runId, current, settled, prior);
            }
        };
        this.manager.setContextRefresher(blocked);
        this.throwAfterChangedContextSave = true;
        ToolCallingChatOptions boundary = optionsFor(tasksPage);

        assertThatThrownBy(() -> run(boundary, call("c1", "create_task", "{\"title\":\"月度导出\"}")))
                .isInstanceOf(StreamViolationException.class)
                .satisfies(error -> assertThat(((StreamViolationException) error).getCode())
                        .isEqualTo(StreamViolationException.STATE_UNAVAILABLE));
        AiContext storedContext = AiContext.fromMap(this.stored.getContext());
        assertThat(storedContext.getTaskId()).as("blocked 路径写入结局未知时不回滚").isEqualTo(42L);
        assertThat(storedContext.getExtra())
                .containsEntry(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED, true);
    }

    private void assertRereadFailureStops(RereadFailure failure, String expectedStoredPage) {
        seedSnapshot(DEFINITIONS_PAGE);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        this.nextRereadFailure = failure;
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);

        assertThatThrownBy(() -> run(boundary, "旧 SYSTEM：definitions",
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":7}")))
                .isInstanceOf(StreamViolationException.class)
                .satisfies(error -> assertThat(((StreamViolationException) error).getCode())
                        .isEqualTo(StreamViolationException.STATE_UNAVAILABLE));
        AiContext storedContext = AiContext.fromMap(this.stored.getContext());
        assertThat(storedContext.getPage()).as("已写入的刷新后快照不回滚").isEqualTo(expectedStoredPage);
        if ("export".equals(expectedStoredPage)) {
            assertThat(storedContext.getTaskId()).isEqualTo(7L);
        }
    }

    private RunSnapshot rereadFailureSnapshot(RereadFailure failure) {
        if (failure == RereadFailure.THROW) {
            throw new IllegalStateException("reread failed");
        }
        if (failure == RereadFailure.NULL) {
            return null;
        }
        RunSnapshot reread = copyOf(this.stored);
        if (failure == RereadFailure.UNREADABLE) {
            reread.setContext(Map.of("taskId", "not-a-number"));
        } else if (failure == RereadFailure.DIFFERENT_CONTEXT) {
            reread.setContext(AiContext.of("settings_ai", null, null, null, null).toMap());
        }
        return reread;
    }

    private enum RereadFailure {
        NONE,
        THROW,
        NULL,
        UNREADABLE,
        DIFFERENT_CONTEXT
    }

    @Test
    void confirmedContextDerivationFailureStopsNextHopWithoutRollback() {
        seedSnapshot(DEFINITIONS_PAGE);
        this.taskState.set(task(7L, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        frontendSucceeds();
        when(this.contextBuilder.buildContextMessage(any(AiContext.class))).thenAnswer(invocation -> {
            AiContext context = invocation.getArgument(0);
            if ("export".equals(context.getPage())) {
                throw new IllegalStateException("system prompt derive failed");
            }
            return workspaceText(context);
        });
        when(this.contextBuilder.buildContextMessage(any(AiContext.class), any())).thenAnswer(invocation -> {
            AiContext context = invocation.getArgument(0);
            if ("export".equals(context.getPage())) {
                throw new IllegalStateException("system prompt derive failed");
            }
            return workspaceText(context);
        });
        ToolCallingChatOptions boundary = optionsFor(DEFINITIONS_PAGE);

        assertThatThrownBy(() -> run(boundary, "旧 SYSTEM：definitions",
                call("c1", "navigate_to", "{\"page\":\"export\",\"taskId\":7}")))
                .isInstanceOf(StreamViolationException.class)
                .satisfies(error -> assertThat(((StreamViolationException) error).getCode())
                        .isEqualTo(StreamViolationException.STATE_UNAVAILABLE));
        assertThat(persistedContext().getPage()).as("已确认的新 context 不回滚").isEqualTo("export");
        assertThat(persistedContext().getTaskId()).isEqualTo(7L);
        assertThat(this.stored.getMessageJson()).as("派生失败停止下一跳，不落旧 SYSTEM 历史").isEmpty();
    }

    // ── 桩与辅助 ────────────────────────────────────────────────────────────

    private static List<String> nonSystemFingerprint(List<Message> history) {
        List<String> out = new ArrayList<>();
        for (Message message : history) {
            if (message instanceof SystemMessage) {
                continue;
            }
            String fingerprint = message.getMessageType().name() + "|" + message.getText();
            if (message instanceof AssistantMessage assistant) {
                fingerprint += "|" + assistant.getToolCalls().stream()
                        .map(call -> call.id() + ":" + call.name() + ":" + call.arguments()).toList();
            } else if (message instanceof ToolResponseMessage toolMessage) {
                fingerprint += "|" + toolMessage.getResponses().stream()
                        .map(response -> response.id() + ":" + response.name() + ":" + response.responseData()).toList();
            }
            out.add(fingerprint);
        }
        return out;
    }

    /**
     * 只声明本用例关心的披露面（scope/风险/通道与 {@code AiTools} 的真实注解一致）：
     * 工具体不触达任何服务，只回显固定文本。
     */
    static class WizardTools {

        @Tool(name = "navigate_to", description = "驱动前端页面导航")
        @ToolScope("*")
        @ToolRisk(ToolMeta.RiskLevel.READ)
        @ToolCategory(ToolMeta.Category.U)
        @ToolChannel(ToolMeta.Channel.FRONTEND)
        public String navigateTo(@ToolParam(description = "目标页面") String page,
                @ToolParam(description = "任务ID", required = false) Long taskId) {
            return "前端哨兵桩（永不执行）";
        }

        @Tool(name = "open_export_file_editor", description = "打开导出文件在线编辑器")
        @ToolScope("task:EXPORT/EXPORT")
        @ToolRisk(ToolMeta.RiskLevel.READ)
        @ToolCategory(ToolMeta.Category.U)
        @ToolChannel(ToolMeta.Channel.FRONTEND)
        public String openExportFileEditor(@ToolParam(description = "任务ID") Long taskId,
                @ToolParam(description = "配置编码") String defCode) {
            return "前端哨兵桩（永不执行）";
        }

        @Tool(name = "start_export", description = "启动导出作业（确认门）")
        @ToolScope({ "page:tasks", "task:EXPORT/EXPORT" })
        @ToolRisk(ToolMeta.RiskLevel.DANGER)
        @ToolCategory(ToolMeta.Category.J)
        public String startExport(@ToolParam(description = "任务ID") Long taskId) {
            return "不应被执行";
        }

        @Tool(name = "create_task", description = "创建任务（确认门）")
        @ToolScope({ "page:tasks", "task:EXPORT", "task:IMPORT" })
        @ToolRisk(ToolMeta.RiskLevel.DANGER)
        @ToolCategory(ToolMeta.Category.W)
        @SuppressWarnings("unchecked")
        public String createTask(@ToolParam(description = "标题", required = false) String title,
                ToolContext toolContext) {
            // 结构化任务号由工具上下文写入（与 AiTools#createTask 同形），回执照样带 #42 供展示
            Object holder = toolContext == null ? null : toolContext.getContext().get(PendingToolCall.CREATED_TASK_ID);
            if (holder instanceof AtomicReference<?> reference) {
                ((AtomicReference<Object>) reference).set(42L);
            }
            return "已创建导出任务 #42（标题：" + title + "，当前步骤：SELECT_DEFS）。创建不等于执行：尚未启动任何作业。";
        }

        /**
         * 只在任务上下文披露的后端只读工具（与 {@code check_job_status} 的 {@code task:*} 同形）：
         * 导航前不在请求边界冻结的 options 里，导航后由下一跳重算出来 —— 执行侧必须能解析它。
         */
        @Tool(name = "check_job_status", description = "查询作业状态和进度")
        @ToolScope("task:*")
        @ToolRisk(ToolMeta.RiskLevel.READ)
        @ToolCategory(ToolMeta.Category.R)
        public String checkJobStatus(@ToolParam(description = "任务ID", required = false) Long taskId) {
            return "任务 #" + taskId + "：无在途作业";
        }

        @Tool(name = "context_probe", description = "读取工具执行信封上下文")
        @ToolScope("task:*")
        @ToolRisk(ToolMeta.RiskLevel.READ)
        @ToolCategory(ToolMeta.Category.R)
        public String contextProbe(ToolContext toolContext) {
            ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromToolContext(
                    toolContext == null ? null : toolContext.getContext());
            if (envelope == null) {
                return "no-envelope";
            }
            return "probe:" + envelope.context().get("page") + ":" + envelope.context().get("taskId");
        }
    }

    private void seedSnapshot(AiContext context) {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId("sess-dyn");
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setLanguage(RequestContext.ZH);
        snapshot.setStatus(RunSnapshot.RUNNING);
        snapshot.setContext(context.toMap());
        this.stored = snapshot;
    }

    private static String workspaceText(AiContext context) {
        AiContext effective = context == null ? AiContext.empty() : context;
        return "## 当前工作区状态\n<workspace_state>\n页面：" + effective.getPage()
                + "\n任务: #" + effective.getTaskId() + "\n</workspace_state>\n";
    }

    private AiContext persistedContext() {
        return AiContext.fromMap(this.stored.getContext());
    }

    private void frontendSucceeds() {
        when(this.gate.awaitFrontendResult(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
            PendingToolCall pending = invocation.getArgument(1);
            pending.setStatus(PendingToolCall.FRONTEND_RESULT);
            pending.setOutcome(ToolOutcome.OK.wire());
            pending.setResultText("前端已执行：" + pending.getName());
            return pending;
        });
    }

    private void confirmApproves() {
        when(this.gate.awaitDecision(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
            PendingToolCall pending = invocation.getArgument(1);
            pending.setStatus(PendingToolCall.APPROVED);
            return pending;
        });
    }

    /** 确认门被用户拒绝（HITL 接线证据：动态披露后的高危工具照样先问人）。 */
    private void confirmRejects() {
        when(this.gate.awaitDecision(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
            PendingToolCall pending = invocation.getArgument(1);
            pending.setStatus(PendingToolCall.REJECTED);
            pending.setOutcome(ToolOutcome.REJECTED.wire());
            pending.setResultText("用户拒绝了该操作，工具未执行。");
            return pending;
        });
    }

    private ToolCallingChatOptions optionsFor(AiContext boundary) {
        Map<String, Object> toolContext = new LinkedHashMap<>();
        toolContext.put("runId", RUN_ID);
        toolContext.put(PendingToolCall.CREATED_TASK_ID, new AtomicReference<Long>());
        if (this.stored != null) {
            ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromSnapshot(copyOf(this.stored), 0L);
            if (envelope != null) {
                toolContext.put(ToolExecutionEnvelope.TOOL_CONTEXT_KEY, envelope);
            }
        }
        return ToolCallingChatOptions.builder()
            .toolCallbacks(this.toolRegistry.forContext(boundary))
            .toolContext(toolContext)
            .build();
    }

    private ToolExecutionResult run(ToolCallingChatOptions options, AssistantMessage.ToolCall... calls) {
        return run(options, "SYSTEM-INITIAL", calls);
    }

    private ToolExecutionResult run(ToolCallingChatOptions options, String systemText,
                                    AssistantMessage.ToolCall... calls) {
        AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(calls)).build();
        Prompt prompt = new Prompt(List.of(new SystemMessage(systemText), new UserMessage("hi")), options);
        return this.manager.executeToolCalls(prompt, new ChatResponse(List.of(new Generation(assistant))));
    }

    private static AssistantMessage.ToolCall call(String id, String name, String arguments) {
        return new AssistantMessage.ToolCall(id, "function", name, arguments);
    }

    private static List<String> definitionNames(List<ToolDefinition> definitions) {
        return definitions.stream().map(ToolDefinition::name).toList();
    }

    private static ToolResultEnvelope envelopeOf(ToolExecutionResult result, String toolCallId) {
        String text = null;
        for (Message message : result.conversationHistory()) {
            if (message instanceof ToolResponseMessage toolMessage) {
                for (ToolResponseMessage.ToolResponse response : toolMessage.getResponses()) {
                    if (toolCallId.equals(response.id())) {
                        text = response.responseData();
                    }
                }
            }
        }
        return ToolResultEnvelope.fromJson(text);
    }

    private static Task task(Long id, Task.TaskType type, String step, Task.TaskStatus status) {
        Task task = new Task();
        task.setId(id);
        task.setType(type);
        task.setCurrentStep(step);
        task.setStatus(status);
        task.setTitle("任务 " + id);
        return task;
    }

    /** 模拟 Redis：{@code get} 给副本、{@code save} 覆盖 —— 上下文没写回去就会在下一跳丢失。 */
    private static RunSnapshot copyOf(RunSnapshot source) {
        RunSnapshot copy = new RunSnapshot();
        copy.setRunId(source.getRunId());
        copy.setSessionId(source.getSessionId());
        copy.setTenantId(source.getTenantId());
        copy.setUserId(source.getUserId());
        copy.setLanguage(source.getLanguage());
        copy.setStatus(source.getStatus());
        copy.setRound(source.getRound());
        copy.setAttempts(source.getAttempts());
        copy.setToolSteps(source.getToolSteps());
        copy.setCancelled(source.isCancelled());
        copy.setMessageJson(source.getMessageJson() == null ? new ArrayList<>()
                : new ArrayList<>(source.getMessageJson()));
        copy.setInFlightToolCalls(new ArrayList<>());
        copy.setContext(source.getContext() == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(source.getContext()));
        copy.setProviderId(source.getProviderId());
        copy.setModelId(source.getModelId());
        copy.setCreatedBy(source.getCreatedBy());
        copy.setCreatedAtMs(source.getCreatedAtMs());
        copy.setBudgetArmedAtMs(source.getBudgetArmedAtMs());
        copy.setBudgetSkippedBatches(source.getBudgetSkippedBatches());
        return copy;
    }

}
