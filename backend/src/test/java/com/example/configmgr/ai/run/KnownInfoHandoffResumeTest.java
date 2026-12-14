package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.DefinitionSelectionForm;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.history.SyntheticMessages;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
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
 * <b>已知信息跨"切标签页/导航"的交棒</b>：用户在任务中心说"导出CNY货币字典"，模型建任务并导航到
 * 导出向导后，宿主仍显示<b>可编辑</b>的配置选择卡；本轮明确给出的配置只作为 {@code defaultValue}
 * 预选，不自动代选、不跳过用户确认。
 *
 * <p>旧 {@code ResumeService.resume} 已删除。本类按新链重写：交棒上下文由
 * {@link RunContextRefresher} + {@link TaskSlotResolver} 生成，宿主表单由
 * {@link DefinitionSelectionForm#parkIfDue} 挂起；断言仍是已知值预选、页面权威值优先、
 * 清空不被历史复活，且交棒不驱动模型。
 */
class KnownInfoHandoffResumeTest {

    private static final String SESSION_ID = "s-known-handoff";

    private static final String RUN_ID = TestRunIds.of(SESSION_ID, "known-handoff");

    private static final long TASK_ID = 42L;

    private static final String CALL_CREATE = "call-create";

    private static final String CALL_NAVIGATE = "call-navigate";

    private static final String DEF_FORM = DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID);

    private final InMemoryRunStore store = new InMemoryRunStore();

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final MessageJsonCodec codec = new MessageJsonCodec();

    private final RunRegistry registry = mock(RunRegistry.class);

    private final SseChatEmitter emitter = mock(SseChatEmitter.class);

    private final ResumeTestFixture fixture = new ResumeTestFixture();

    private final ResilientChatService chatService = this.fixture.chatService();

    private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

    private final AiProperties properties = new AiProperties();

    private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

    private final TaskService taskService = mock(TaskService.class);

    private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

    private final AtomicReference<Task> taskState = new AtomicReference<>();

    /** 目录里"货币字典" = CURRENCY，主键 code 的取值集合含 CNY（"导出CNY货币字典"才可解析成条件）。 */
    private final DefinitionCatalog catalog = () -> new ArrayList<>(List.of(new SlotDefinition("CURRENCY",
            "货币字典", List.of(new SlotDefinition.SlotField("code", "代码", true, List.of("CNY", "USD")))),
            new SlotDefinition("FX_RATE", "汇率", List.of(new SlotDefinition.SlotField("code", "代码", true,
                    List.of("SPOT"))))));

    private RunContextRefresher contextRefresher;

    private TaskSlotResolver taskSlotResolver;

    private DefinitionSelectionForm selectionForm;

    private List<Message> seededHistory = List.of();

    private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
        this.properties.getPark().setEnabled(true);

        when(this.taskService.findByIdRaw(any())).thenAnswer(invocation -> Optional.ofNullable(this.taskState.get())
                .filter(task -> task.getId() != null && task.getId().equals(invocation.getArgument(0))));
        when(this.taskService.findById(any())).thenAnswer(invocation -> this.taskState.get() != null
                && this.taskState.get().getId() != null
                && this.taskState.get().getId().equals(invocation.getArgument(0)) ? this.taskState.get() : null);
        when(this.taskService.findOwnedTaskRaw(any())).thenAnswer(invocation ->
                Optional.ofNullable(this.taskState.get()).filter(task -> task.getId() != null
                        && task.getId().equals(invocation.getArgument(0))));
        when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
                .thenAnswer(invocation -> invocation.<PendingToolCall>getArgument(2).getResultText());
        when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
        when(this.cancellations.cancelState(anyString()))
                .thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
        when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
        });

        this.contextRefresher = new RunContextRefresher(this.taskService);
        this.taskSlotResolver = new TaskSlotResolver(this.taskService);
        ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
                this.beacon, List.of());
        this.selectionForm = new DefinitionSelectionForm(this.store, this.registry, gate, this.codec,
                this.properties, this.catalog);
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    // ── ① 结构化已知配置与条件：导航到选择步不弹表，都在槽位里 ───────────────

    @Test
    void structuredKnownDefinitionSurvivesTheNavigationHandoff() {
        // 已知配置来自任务条目；页面尚未水合（未同步）⇒ 允许按任务条目回落。
        this.taskState.set(task(TASK_ID, "SELECT_DEFS"));
        seedCreatedTask();
        List<PendingToolCall> batch = List.of(navigateEntry());
        seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典"),
                wizardContext(unsyncedSelection()));

        boolean parked = parkDefinitionForm(batch);

        // 已知配置仍必须显示可编辑选择卡：已知值只作预选，不再由宿主自动代选。
        assertThat(parked).as("已知配置仍显示可编辑选择卡").isTrue();
        verify(this.chatService, never()).driveResumed(any(), any(), any(), any(), any());
        assertDefinitionFormParked("CURRENCY");

        // 预选来自权威配置，且必须仍留在持久化下一跳上下文里。
        AiContext persisted = AiContext.fromMap(this.store.get(RUN_ID).getContext());
        TaskSlots persistedSlots = TaskSlots.fromExtra(persisted.getExtra());
        assertThat(persistedSlots.defCodes()).as("持久化上下文保留本轮已知配置项")
                .containsExactly("CURRENCY");
    }

    // ── ② 后续改选/清空：页面权威值赢过原始原话 ─────────────────────────────

    @Test
    void laterPageReselectionWinsOverTheOriginalUserWords() {
        this.taskState.set(task(TASK_ID, "SELECT_DEFS"));
        seedCreatedTask();
        // 用户先说了"导出CNY货币字典"，随后在页面上改选成 FX_RATE（页面权威非空）
        List<PendingToolCall> batch = List.of(navigateEntry());
        seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典"),
                wizardContext(pageSelection(List.of("FX_RATE"),
                        List.of("进入导出向导（来源：界面）", "绑定任务 #42（来源：界面）",
                                "已选择配置项：FX_RATE（来源：界面）"))));

        boolean parked = parkDefinitionForm(batch);

        assertThat(parked).as("页面已给出非空勾选 ⇒ 仍显示选择卡，页面值只作可编辑预选").isTrue();
        verify(this.chatService, never()).driveResumed(any(), any(), any(), any(), any());
        assertDefinitionFormParked("FX_RATE");
    }

    @Test
    void laterClearActionKeepsTheAuthoritativeEmpty() {
        this.taskState.set(task(TASK_ID, "SELECT_DEFS"));
        seedCreatedTask();
        // 用户先说了"导出CNY货币字典"，随后把勾选清空（页面权威空 + 最近动作里有清空记录）
        List<PendingToolCall> batch = List.of(navigateEntry());
        seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典"),
                wizardContext(pageSelection(List.of(), List.of("进入导出向导（来源：界面）",
                        "已选择配置项：CURRENCY（来源：界面）", "已选择配置项：（空）（来源：界面）"))));

        boolean parked = parkDefinitionForm(batch);

        assertThat(parked).as("用户清空过 ⇒ 配置确实是空的，宿主照常给选择表单").isTrue();
        assertDefinitionFormParked();
    }

    // ── ③ 手动清空后最后一句只是"继续"：权威空不复活历史选择 ────────────────

    @Test
    void manualClearStaysClearedWhenTheLastMessageIsJustContinue() {
        this.taskState.set(task(TASK_ID, "SELECT_DEFS"));
        seedCreatedTask();
        // 历史里有"导出CNY货币字典"，但用户随后清空了勾选、最后一句只是"继续"
        List<PendingToolCall> batch = List.of(navigateEntry());
        seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典", "继续"),
                wizardContext(emptySyncedSelection()));

        boolean parked = parkDefinitionForm(batch);

        assertThat(parked).as("配置此刻确实是空的（用户清空过）⇒ 宿主照常给选择表单").isTrue();
        verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(),
                any());
        PendingToolCall form = this.store.pending(RUN_ID, DEF_FORM);
        assertThat(form).isNotNull();
        JsonNode defaultValue = parse(form.getArguments()).path("form").path("fields").get(0).path("defaultValue");
        assertThat(defaultValue.size()).as("清空后不得把历史里的 CURRENCY 预填回表单").isZero();
    }

    // ── 新链交棒：上下文刷新 + 宿主表单挂起 ──────────────────────────────────

    private boolean parkDefinitionForm(List<PendingToolCall> settledBatch) {
        List<Message> history = handoffHistory(settledBatch);
        AiContext handoff = handoffContext(history, settledBatch);
        RunSnapshot snapshot = this.store.get(RUN_ID);
        snapshot.setContext(handoff.toMap());
        this.store.save(snapshot);
        return this.selectionForm.parkIfDue(RUN_ID, handoff, settledBatch, history);
    }

    private AiContext handoffContext(List<Message> history, List<PendingToolCall> settledBatch) {
        AiContext context = AiContext.fromMap(this.store.get(RUN_ID).getContext());
        for (PendingToolCall settled : settledBatch) {
            context = this.contextRefresher.next(RUN_ID, context, settled).orElse(context);
        }
        context = this.contextRefresher.syncTask(context).orElse(context);
        return this.taskSlotResolver.enrich(context, lastUserText(history), history);
    }

    private List<Message> handoffHistory(List<PendingToolCall> settledBatch) {
        List<Message> history = new ArrayList<>(this.seededHistory);
        for (PendingToolCall settled : settledBatch) {
            if (settled == null || !settled.resolved() || hasToolCall(history, settled.getToolCallId())) {
                continue;
            }
            history.add(AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall(
                    settled.getToolCallId(), StringUtils.defaultIfBlank(settled.getType(), "function"),
                    settled.getName(), StringUtils.defaultString(settled.getArguments())))).build());
            history.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                    settled.getToolCallId(), settled.getName(),
                    StringUtils.defaultString(settled.getResultText())))).build());
        }
        return history;
    }

    private static boolean hasToolCall(List<Message> history, String toolCallId) {
        for (Message message : history) {
            if (message instanceof AssistantMessage assistant && assistant.getToolCalls().stream()
                    .anyMatch(call -> toolCallId.equals(call.id()))) {
                return true;
            }
        }
        return false;
    }

    private static String lastUserText(List<Message> history) {
        for (int index = history.size() - 1; index >= 0; index--) {
            if (history.get(index) instanceof UserMessage user && !SyntheticMessages.isSynthetic(user)) {
                return user.getText();
            }
        }
        return "";
    }

    // ── 桩与辅助 ────────────────────────────────────────────────────────────

    private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n当前步骤: SELECT_DEFS\n"
            + "</workspace_state>\n";

    private void assertDefinitionFormParked(String... expectedDefaults) {
        PendingToolCall form = this.store.pending(RUN_ID, DEF_FORM);
        assertThat(form).as("已知配置仍必须显示可编辑选择卡").isNotNull();
        assertThat(form.getToolCallId()).isEqualTo(DEF_FORM);
        assertThat(form.getName()).isEqualTo(GenerativeFormRules.TOOL_NAME);
        try {
            com.fasterxml.jackson.databind.JsonNode args = this.mapper.readTree(form.getArguments());
            assertThat(args.path("form").path("purpose").asText())
                    .isEqualTo(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
            List<String> defaults = new ArrayList<>();
            args.path("form").path("fields").get(0).path("defaultValue")
                    .forEach(node -> defaults.add(node.asText()));
            assertThat(defaults).as("已知值只作可编辑预选").containsExactly(expectedDefaults);
        } catch (java.io.IOException ex) {
            throw new AssertionError("选择表单参数不是合法 JSON: " + form.getArguments(), ex);
        }
    }

    private com.fasterxml.jackson.databind.JsonNode parse(String json) {
        try {
            return this.mapper.readTree(json);
        } catch (java.io.IOException ex) {
            throw new AssertionError("不是合法 JSON: " + json, ex);
        }
    }

    private void seedCreatedTask() {
        PendingToolCall createTask = new PendingToolCall();
        createTask.setToolCallId(CALL_CREATE);
        createTask.setName(RunContextRefresher.TOOL_CREATE_TASK);
        createTask.setKind(PendingToolCall.KIND_CONFIRM);
        createTask.setStatus(PendingToolCall.EXECUTED);
        createTask.setOutcome(ToolOutcome.OK.wire());
        createTask.setExecuted(true);
        createTask.setCreatedTaskId(TASK_ID);
        createTask.setResultText("已创建导出任务 #" + TASK_ID + "（当前步骤：SELECT_DEFS）");
        this.store.appendLedger(RUN_ID, createTask, createTask.getResultText());
    }

    private void seedSuspendedRun(List<PendingToolCall> inFlight, List<String> userMessages, AiContext context) {
        RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
        snapshot.setTenantId(1L);
        snapshot.setUserId(101L);
        snapshot.setModelId("test-model");
        snapshot.setStatus(RunSnapshot.SUSPENDED);
        snapshot.setContext(context.toMap());
        List<Message> history = new ArrayList<>();
        history.add(new SystemMessage(SYSTEM_TEXT));
        for (String userMessage : userMessages) {
            history.add(new UserMessage(userMessage));
        }
        this.fixture.seedHistory(SESSION_ID, history);
        this.seededHistory = List.copyOf(history);
        snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
        this.store.save(snapshot);
        for (PendingToolCall pending : inFlight) {
            this.store.putPending(RUN_ID, pending);
        }
    }

    private static PendingToolCall navigateEntry() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(CALL_NAVIGATE);
        pending.setName(RunContextRefresher.TOOL_NAVIGATE);
        pending.setType("function");
        pending.setArguments("{\"page\":\"export\",\"taskId\":" + TASK_ID + "}");
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setResultText("前端已执行：navigate_to");
        pending.setReq(Boolean.TRUE);
        return pending;
    }

    private static Map<String, Object> pageSelection(List<String> codes, List<String> recentActions) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", "export");
        extra.put("selectedDefs", codes);
        extra.put("selectionSynced", true);
        extra.put("recentActions", recentActions);
        return extra;
    }

    /** 新任务首次导航后的现场：页面同步了空勾选，时间线里只有"进入/绑定任务"，没有任何选择动作。 */
    private static Map<String, Object> emptySyncedSelection() {
        return pageSelection(List.of(), List.of("进入导出向导（来源：界面）", "绑定任务 #42（来源：界面）"));
    }

    /** 页面尚未水合：只有 pageId，没有 selectedDefs/selectionSynced（按"未同步"回落任务条目）。 */
    private static Map<String, Object> unsyncedSelection() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", "export");
        return extra;
    }

    private static AiContext wizardContext(Map<String, Object> extra) {
        return AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", extra);
    }

    private static Task task(Long id, String step) {
        Task task = new Task();
        task.setId(id);
        task.setType(Task.TaskType.EXPORT);
        task.setCurrentStep(step);
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setTitle("任务 " + id);
        TaskItem item = new TaskItem();
        item.setTaskId(id);
        item.setDefCode("CURRENCY");
        item.setSortOrder(0);
        List<TaskItem> items = new java.util.ArrayList<>();
        items.add(item);
        task.setItems(items);
        return task;
    }
}