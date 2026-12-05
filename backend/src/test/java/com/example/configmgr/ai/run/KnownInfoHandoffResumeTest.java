package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.DefinitionSelectionForm;
import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolCategory;
import com.example.configmgr.ai.tool.ToolChannel;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tool.ToolRisk;
import com.example.configmgr.ai.tool.ToolScope;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>已知信息跨"切标签页/导航"的续跑交棒</b>：用户在任务中心说"导出CNY货币字典"，模型建任务并导航到
 * 导出向导后，宿主仍显示<b>可编辑</b>的配置选择卡；本轮明确给出的配置只作为 {@code defaultValue}
 * 预选，不自动代选、不跳过用户确认。
 *
 * <h2>被钉住的缺陷</h2>
 * 交棒前的槽位重算 {@code taskSlotResolver.enrich(context, "", history)} 用<b>空串</b>当"本轮用户文本"：
 * 而新任务的向导页在首次导航后会上报"已同步的空勾选"（{@code selectedDefs=[]} +
 * {@code selectionSynced=true}），这是<b>权威空</b>。当前文本为空 ⇒ 解析结果是"本轮没提选择" ⇒
 * 回落到权威空 ⇒ 用户刚说过的 CURRENCY 与 code=CNY 被一并抹掉，选择卡因此没有可用预选。
 *
 * <h2>本用例锁的口径</h2>
 * <ol>
 * <li>本轮原文<b>明确</b>给出的配置/条件按"当前用户明确值"参与重算：{@code defCodes=[CURRENCY]}、
 * {@code CURRENCY.code=CNY} 原样进入交棒槽位，并作为选择卡的可编辑预选；</li>
 * <li>用户后来<b>手动清空</b>且最后一句只是"继续"时，权威空不得被历史选择复活（仍按缺失处理）；</li>
 * <li>只有"当前文本"能压过权威空 —— 用整段历史拼接当当前文本会复活旧选择，故只取<b>最近一条真实
 * 用户原文</b>（跳过合成消息）。</li>
 * </ol>
 *
 * <p><b>证红</b>：交棒前仍用空串当当前文本 ⇒ 第 1 条红（预选丢失、表单回落到整目录）；把整段历史拼成
 * 当前文本 ⇒ 第 2 条红（清空后的旧选择复活）。
 */
class KnownInfoHandoffResumeTest {

	private static final String RUN_ID = "run-known-handoff";

	private static final String SESSION_ID = "s-known-handoff";

	private static final long TASK_ID = 42L;

	private static final String CALL_CREATE = "call-create";

	private static final String CALL_NAVIGATE = "call-navigate";

	private static final String DEF_FORM = DefinitionSelectionForm.toolCallId(TASK_ID);

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final AiProperties properties = new AiProperties();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final TaskService taskService = mock(TaskService.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final AtomicReference<Task> taskState = new AtomicReference<>();

	/** 目录里"货币字典" = CURRENCY，主键 code 的取值集合含 CNY（"导出CNY货币字典"才可解析成条件）。 */
	private final DefinitionCatalog catalog = () -> new ArrayList<>(List.of(new SlotDefinition("CURRENCY",
			"货币字典", List.of(new SlotDefinition.SlotField("code", "代码", true, List.of("CNY", "USD")))),
			new SlotDefinition("FX_RATE", "汇率", List.of(new SlotDefinition.SlotField("code", "代码", true,
					List.of("SPOT"))))));

	private AnnotationConfigApplicationContext registryContext;

	private ToolRegistry toolRegistry;

	private ResumeService service;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.properties.getPark().setEnabled(true);
		this.registryContext = new AnnotationConfigApplicationContext();
		this.registryContext.registerBean(WizardTools.class);
		this.registryContext.registerBean(ToolRegistry.class);
		this.registryContext.refresh();
		this.toolRegistry = this.registryContext.getBean(ToolRegistry.class);

		when(this.taskService.findByIdRaw(any())).thenAnswer(invocation -> Optional.ofNullable(this.taskState.get())
			.filter(task -> task.getId() != null && task.getId().equals(invocation.getArgument(0))));
		when(this.taskService.findById(any())).thenAnswer(invocation -> this.taskState.get() != null
				&& this.taskState.get().getId() != null
				&& this.taskState.get().getId().equals(invocation.getArgument(0)) ? this.taskState.get() : null);
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenAnswer(invocation -> invocation.<PendingToolCall>getArgument(2).getResultText());
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		when(this.chatService.systemPromptText(any(), org.mockito.ArgumentMatchers.anyBoolean()))
			.thenReturn(SYSTEM_TEXT);
		when(this.chatService.workspaceStateText(any())).thenReturn("## 当前工作区状态\n<workspace_state>\n"
				+ "当前步骤: SELECT_DEFS\n</workspace_state>\n");
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenAnswer(invocation -> new Prompt(invocation.<List<Message>>getArgument(3),
					ToolCallingChatOptions.builder().build()));
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));

		this.service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
				this.toolCallingManager, this.executor, this.redis, this.properties, this.cancellations, this.limiter);
		this.service.setContextRefresher(new RunContextRefresher(this.taskService));
		this.service.setTaskSlotResolver(new TaskSlotResolver(this.taskService));
		ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
				this.beacon, List.of(new GenerativeFormGuard()));
		this.service.setDefinitionSelectionForm(new DefinitionSelectionForm(this.store, this.registry, gate,
				this.codec, this.properties, this.catalog));
	}

	@AfterEach
	void tearDown() {
		if (this.registryContext != null) {
			this.registryContext.close();
		}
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
		seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典"),
				wizardContext(unsyncedSelection()));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		// 已知配置仍必须显示可编辑选择卡：已知值只作预选，不再由宿主自动代选。
		assertThat(result.body()).as("已知配置仍显示可编辑选择卡")
			.containsEntry("resumed", false)
			.containsEntry("reason", "DEFINITION_FORM_PARKED")
			.doesNotContainEntry("reason", "DEFINITION_SELECT_PARKED");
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
		seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典"),
				wizardContext(pageSelection(List.of("FX_RATE"),
						List.of("进入导出向导（来源：界面）", "绑定任务 #42（来源：界面）",
								"已选择配置项：FX_RATE（来源：界面）"))));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.body()).as("页面已给出非空勾选 ⇒ 仍显示选择卡，页面值只作可编辑预选")
			.containsEntry("resumed", false)
			.containsEntry("reason", "DEFINITION_FORM_PARKED")
			.doesNotContainEntry("reason", "DEFINITION_SELECT_PARKED");
		verify(this.chatService, never()).driveResumed(any(), any(), any(), any(), any());
		assertDefinitionFormParked("FX_RATE");
	}

	@Test
	void laterClearActionKeepsTheAuthoritativeEmpty() {
		this.taskState.set(task(TASK_ID, "SELECT_DEFS"));
		seedCreatedTask();
		// 用户先说了"导出CNY货币字典"，随后把勾选清空（页面权威空 + 最近动作里有清空记录）
		seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典"),
				wizardContext(pageSelection(List.of(), List.of("进入导出向导（来源：界面）",
						"已选择配置项：CURRENCY（来源：界面）", "已选择配置项：（空）（来源：界面）"))));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.body()).as("用户清空过 ⇒ 配置确实是空的，宿主照常给选择表单")
			.containsEntry("reason", "DEFINITION_FORM_PARKED");
		PendingToolCall parked = this.store.pending(RUN_ID, DEF_FORM);
		assertThat(parked).as("不得把用户清空前的 CURRENCY 复活成已知配置").isNotNull();
	}

	// ── ③ 手动清空后最后一句只是"继续"：权威空不复活历史选择 ────────────────

	@Test
	void manualClearStaysClearedWhenTheLastMessageIsJustContinue() {
		this.taskState.set(task(TASK_ID, "SELECT_DEFS"));
		seedCreatedTask();
		// 历史里有"导出CNY货币字典"，但用户随后清空了勾选、最后一句只是"继续"
		seedSuspendedRun(List.of(navigateEntry()), List.of("导出CNY货币字典", "继续"),
				wizardContext(emptySyncedSelection()));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.body()).as("配置此刻确实是空的（用户清空过）⇒ 宿主照常给选择表单")
			.containsEntry("reason", "DEFINITION_FORM_PARKED");
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(),
				any());
		PendingToolCall parked = this.store.pending(RUN_ID, DEF_FORM);
		assertThat(parked).isNotNull();
		assertThat(parked.getArguments()).as("清空后不得把历史里的 CURRENCY 预填回表单")
			.doesNotContain("defaultValue");
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n当前步骤: SELECT_DEFS\n"
			+ "</workspace_state>\n";

	private AiContext contextOfDriveResumed() {
		ArgumentCaptor<AiContext> nextHop = ArgumentCaptor.forClass(AiContext.class);
		verify(this.chatService, org.mockito.Mockito.atLeastOnce()).driveResumed(eq(RUN_ID), eq(SESSION_ID),
				nextHop.capture(), any(), eq(this.emitter));
		return nextHop.getValue();
	}

	/**
	 * 已知配置时的当前口径：仍必须挂起可编辑的平铺选择卡（{@code host-def-form-42}），已知值只作
	 * {@code defaultValue} 预选；不得再出现宿主的 {@code select_definitions} 代选条目。
	 */
	private void assertDefinitionFormParked(String... expectedDefaults) {
		PendingToolCall form = this.store.pending(RUN_ID, DEF_FORM);
		assertThat(form).as("已知配置仍必须显示可编辑选择卡").isNotNull();
		assertThat(form.getToolCallId()).isEqualTo("host-def-form-" + TASK_ID);
		assertThat(form.getName()).isEqualTo(GenerativeFormRules.TOOL_NAME);
		assertThat(this.store.pending(RUN_ID, DefinitionSelectionForm.SELECT_TOOL_CALL_ID_PREFIX + TASK_ID))
			.as("不得自动代选").isNull();
		try {
			com.fasterxml.jackson.databind.JsonNode args = this.mapper.readTree(form.getArguments());
			assertThat(args.path("form").path("purpose").asText())
				.isEqualTo(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
			List<String> defaults = new ArrayList<>();
			args.path("form").path("fields").get(0).path("defaultValue")
				.forEach(node -> defaults.add(node.asText()));
			assertThat(defaults).as("已知值只作可编辑预选").containsExactly(expectedDefaults);
		}
		catch (java.io.IOException ex) {
			throw new AssertionError("选择表单参数不是合法 JSON: " + form.getArguments(), ex);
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
		snapshot.setMessageJson(this.codec.serializeAll(history));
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

	/**
	 * 向导页已同步的勾选 + 本轮的"最近动作"时间线。
	 *
	 * <p>{@code recentActions} 的真实形态（前端 {@code workspace.buildContext()}）：{@code List<String>}，
	 * 每条 = {@code "${record.summary}（来源：${record.source}）"}；每发一次消息由
	 * {@code clearRecentActions()} 清空，因此它只包含"这条用户消息之后"发生的动作。
	 * 选择动作的唯一摘要前缀是 {@code 已选择配置项：}（{@code setSelectedDefs} 同时覆盖选中与清空）。
	 */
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

	/** 只声明本用例关心的披露面（与 {@code AiTools} 的真实注解同源）：工具体永不执行。 */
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

		@Tool(name = "create_task", description = "创建任务（确认门）")
		@ToolScope({ "page:tasks", "task:EXPORT", "task:IMPORT" })
		@ToolRisk(ToolMeta.RiskLevel.DANGER)
		@ToolCategory(ToolMeta.Category.W)
		public String createTask(@ToolParam(description = "任务类型") String type,
				@ToolParam(description = "标题", required = false) String title) {
			return "不应被执行";
		}

		@Tool(name = "select_definitions", description = "勾选配置项")
		@ToolScope({ "task:EXPORT/SELECT_DEFS", "task:IMPORT/UPLOAD" })
		@ToolRisk(ToolMeta.RiskLevel.WRITE)
		@ToolCategory(ToolMeta.Category.U)
		@ToolChannel(ToolMeta.Channel.FRONTEND)
		public String selectDefinitions(@ToolParam(description = "配置定义编码列表") String[] codes) {
			return "前端哨兵桩（永不执行）";
		}

		@Tool(name = "confirm_step", description = "推进向导步骤")
		@ToolScope({ "task:EXPORT", "task:IMPORT" })
		@ToolRisk(ToolMeta.RiskLevel.WRITE)
		@ToolCategory(ToolMeta.Category.U)
		@ToolChannel(ToolMeta.Channel.FRONTEND)
		public String confirmStep(@ToolParam(description = "目标步骤", required = false) String step) {
			return "前端哨兵桩（永不执行）";
		}

	}

}
