package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.DefinitionSelectionForm;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.ToolPreflightServiceTestFactory;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolCategory;
import com.example.configmgr.ai.tool.ToolChannel;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tool.ToolRisk;
import com.example.configmgr.ai.tool.ToolScope;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>续跑侧的真实链</b>：新建任务 → 导航到配置选择步骤之后，宿主是否<b>代替模型</b>把平铺多选表单挂起。
 *
 * <h2>为什么测在续跑侧</h2>
 * 生产 {@code app.ai.park.enabled=true}：{@code navigate_to} 是前端工具，它在首轮的等待处就结束了
 * 那一轮（{@code RunParkedException}），真正的结算、批间上下文刷新与"下一跳"都在 {@link ResumeService}。
 * 于是"导航成功之后、模型再被问之前"的唯一确定点就在这里 —— 本类断言的就是这个点上<b>模型没有被问</b>
 * （{@code driveResumed} 一次都没被调用 ⇒ 不可能出现文字反问），以及挂起的是<b>既有面</b>上的一张平铺表。
 *
 * <h2>口径</h2>
 * <ol>
 * <li>新任务 + 未知配置 ⇒ 挂起平铺多选（选项顺序 = 目录顺序，值 = defCode，无层级/无预填）；</li>
 * <li>用户已明确配置（本轮原话/任务条目给出编码）⇒ 仍挂起可编辑的平铺多选，已知值只作预填；</li>
 * <li>旧任务的槽位/任务号不得污染新任务：旧槽位不压制新任务的表单，表单也不预填旧选择；</li>
 * <li>已完成的旧任务（普通浏览，本轮没有 {@code create_task}）⇒ 不弹；</li>
 * <li>表单回灌后的续跑：照常交棒（选择值进历史）；</li>
 * <li>提交后的连续节点（提交值直接保存 → 宿主直接交给筛选启动卡）
 * ⇒ 不驱动模型，也不再问第二次配置。</li>
 * </ol>
 */
class DefinitionFormResumeParkTest {

	private static final String SESSION_ID = "s-def-form-resume";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "def-form-resume");

	private static final long NEW_TASK_ID = 42L;

	private static final long OLD_TASK_ID = 7L;

	private static final String CALL_CREATE = "call-create";

	private static final String CALL_NAVIGATE = "call-navigate";

	private static final String CALL_SELECT = "call-select";

	private static final String CALL_FORM = DefinitionSelectionForm.toolCallId(RUN_ID, NEW_TASK_ID);

	private static final String PRIOR_FORM_ID = "host-def-form-prior-run-" + NEW_TASK_ID;

	private static final String PRIOR_RESULT = "{\"ok\":false,\"outcome\":\"cancelled\",\"message\":\"prior\"}";

	private InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ResumeTestFixture fixture = new ResumeTestFixture();

	private final ResilientChatService chatService = this.fixture.chatService();

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
		@Override
		public void execute(Runnable task) {
			task.run();
		}
	};

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final AiProperties properties = new AiProperties();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final TaskService taskService = mock(TaskService.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final AtomicReference<Task> taskState = new AtomicReference<>();

	private final DefinitionCatalog catalog = () -> new ArrayList<>(List.of(
			new SlotDefinition("CURRENCY", "币种", List.of()),
			new SlotDefinition("FX_RATE", "汇率", List.of()),
			new SlotDefinition("ROLE_DICT", "角色字典", List.of())));

	private AnnotationConfigApplicationContext registryContext;

	private ToolRegistry toolRegistry;

	private ResumeService service;

	private ExportStartForm exportStartForm;

	private ConfirmGate gate;

	private DefinitionSelectionForm selectionForm;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		// 本类要的是**生产装配**（park=true）：宿主表单只在 park 下生效（见 DefinitionSelectionForm 类注）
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
		// 结算替身：把条目自带的 resultText 当作结算结果（真实实现由 SpToolCallingManager 写回）
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenAnswer(invocation -> invocation.<PendingToolCall>getArgument(2).getResultText());
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		when(this.chatService.systemPromptText(any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(SYSTEM_TEXT);
		when(this.chatService.workspaceStateText(any())).thenAnswer(invocation -> {
			AiContext context = invocation.getArgument(0);
			return "## 当前工作区状态\n<workspace_state>\n任务: #" + context.getTaskId()
					+ "\n当前步骤: " + context.getStep() + "\n</workspace_state>\n";
		});
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenAnswer(invocation -> new Prompt(invocation.<List<Message>>getArgument(3),
					ToolCallingChatOptions.builder().build()));

		this.service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
				this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);
		RunContextRefresher refresher = new RunContextRefresher(this.taskService);
		RunStore owners = mock(RunStore.class);
		when(owners.snapshotOwner(anyString())).thenReturn(new RunStore.SnapshotOwner(
				RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
		refresher.setExportFilterDependencies(owners, mock(com.example.configmgr.export.filter.ExportFilterDraftStore.class),
				mock(com.example.configmgr.export.filter.ExportFilterConditionValidator.class));
		this.service.setContextRefresher(refresher);
		this.service.setTaskSlotResolver(new TaskSlotResolver(this.taskService));
		ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
				this.beacon, List.of(new GenerativeFormGuard(() -> List.of())));
		this.gate = gate;
		this.exportStartForm = mock(ExportStartForm.class);
		when(this.exportStartForm.parkAfterSubmittedSelection(anyString(), any(), anyList(), any()))
				.thenReturn(ExportStartForm.ParkResult.PARKED);
		DefinitionSelectionForm selectionForm = new DefinitionSelectionForm(this.store, this.registry, gate,
				this.codec, this.properties, this.catalog);
		this.selectionForm = selectionForm;
		ReflectionTestUtils.setField(selectionForm, "conversationFactStore", this.fixture.facts());
		selectionForm.setExportStartForm(this.exportStartForm);
		this.service.setDefinitionSelectionForm(selectionForm);
		// 条件表在真实链路上是同一次交棒前的最后一个宿主动作；桩只回答"该不该挂起"，候选用例不在本类。
	}

	@AfterEach
	void tearDown() {
		if (this.registryContext != null) {
			this.registryContext.close();
		}
		this.identity.close();
	}

	// ── ① 新任务 + 未知配置：宿主挂表，模型不被问 ────────────────────────────

	@Test
	void newTaskNavigationParksTheFlatFormInsteadOfCallingTheModel() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(navigateEntry(NEW_TASK_ID)), "帮我新建一个导出任务");

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("reason", "DEFINITION_FORM_PARKED");
		// 模型一次都没被问 ⇒ 不可能出现"请告诉我导出哪个配置"这类文字反问
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(),
				any());

		// 挂起态是合法的恢复态：SUSPENDED + in-flight = 这张表 + req 已置位（刷新恢复可重挂）
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(snapshot.getInFlightToolCalls()).extracting(PendingToolCall::getToolCallId)
			.containsExactly(CALL_FORM);
		PendingToolCall parked = this.store.pending(RUN_ID, CALL_FORM);
		assertThat(parked.getName()).isEqualTo(GenerativeFormRules.TOOL_NAME);
		assertThat(parked.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
		assertThat(parked.getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(parked.getReq()).as("请求帧已置位（刷新/重挂只认 req=true 的卡）").isTrue();

		// 真实帧链：suspended 公告 + 请求帧（前端由后者渲染既有表单卡），无 tool_start 也不影响渲染
		verify(this.emitter).suspended(eq(List.of(parked)), anyString(), anyString(), anyString());
		verify(this.emitter).frontendToolRequest(eq(parked), org.mockito.ArgumentMatchers.isNull());

		// 平铺多选：值 = 目录编码、顺序 = 目录顺序；未显式选择时默认全选（当前生产口径）。
		JsonNode form = parse(parked.getArguments()).path("form");
		assertThat(form.path("purpose").asText()).isEqualTo(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
		JsonNode field = form.path("fields").get(0);
		assertThat(field.path("type").asText()).isEqualTo("multi_select");
		assertThat(field.path("options").findValuesAsText("value"))
			.containsExactly("CURRENCY", "FX_RATE", "ROLE_DICT");
		assertThat(field.path("options").findValuesAsText("label")).containsExactly("币种", "汇率", "角色字典");
		assertThat(field.path("defaultValue")).hasSize(3);
		assertThat(field.path("defaultValue").get(0).asText()).isEqualTo("CURRENCY");
		assertThat(field.path("defaultValue").get(1).asText()).isEqualTo("FX_RATE");
		assertThat(field.path("defaultValue").get(2).asText()).isEqualTo("ROLE_DICT");
		assertThat(field.has("optionsFrom")).isFalse();

		// 本批的 navigate_to 结果仍在交棒历史里；host form 的 assistant/toolCall 也必须持久化，
		// 且只能有一条携带 CALL_FORM 的 assistant，紧跟在 TOOL 响应之后。
		List<Message> persisted = parkedHistory();
		assertThat(persisted).hasSizeGreaterThanOrEqualTo(2);
		assertThat(persisted.get(persisted.size() - 2).getMessageType().name()).isEqualTo("TOOL");
		assertThat(persisted.getLast()).isInstanceOf(AssistantMessage.class);
		AssistantMessage formAssistant = (AssistantMessage) persisted.getLast();
		assertThat(formAssistant.getToolCalls()).extracting(AssistantMessage.ToolCall::id)
			.containsExactly(CALL_FORM);
		assertThat(persisted).filteredOn(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filteredOn(assistant -> assistant.getToolCalls().stream()
				.anyMatch(call -> CALL_FORM.equals(call.id())))
			.hasSize(1);
	}

	@Test
	void parkedDefinitionFormSurvivesCancelAsFrontendCancelledHistoryEntry() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(navigateEntry(NEW_TASK_ID)), "帮我新建一个导出任务",
			AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE", Map.of()));
		this.service.resume(RUN_ID);

		RunSnapshot parked = this.store.get(RUN_ID);
		parked.setCreatedAtMs(System.currentTimeMillis());
		parked.setTurnStartedAtMs(System.currentTimeMillis());
		assertThat(this.store.pending(RUN_ID, CALL_FORM)).as("host form must be parked").isNotNull();
		List<Message> persisted = parkedHistory();
		assertThat(persisted).extracting(message -> message.getMessageType().name()).contains("ASSISTANT");
		AssistantMessage formAssistant = persisted.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filter(assistant -> assistant.getToolCalls().stream().anyMatch(call -> CALL_FORM.equals(call.id())))
			.findFirst()
			.orElse(null);
		assertThat(formAssistant).as("park snapshot must persist the host form assistant/toolCall").isNotNull();

		PendingToolCall form = this.store.pending(RUN_ID, CALL_FORM);
		form.setStatus(PendingToolCall.FRONTEND_CANCELLED);
		form.setOutcome(ToolOutcome.CANCELLED.wire());
		form.setResultText("用户取消了表单");
		form.setResolvedAtMs(System.currentTimeMillis());
		this.store.putPending(RUN_ID, form);

		AssistantMessage.ToolCall formCall = formAssistant.getToolCalls().stream()
			.filter(call -> CALL_FORM.equals(call.id()))
			.findFirst()
			.orElseThrow();

		when(this.registry.of(RUN_ID)).thenReturn(null);
		Map<String, Object> cancelledState = new LinkedHashMap<>();
		cancelledState.put("status", PendingToolCall.FRONTEND_CANCELLED);
		TranscriptEntry parkedEntry = TranscriptEntries.assistant(RUN_ID, 0L, 1L, formAssistant.getText(),
			List.of(new TranscriptEntry.ToolCallView(CALL_FORM, formCall.type(), formCall.name(),
				formCall.arguments())),
			Map.of(CALL_FORM, cancelledState));
		SseChatEmitter out = mock(SseChatEmitter.class);
		when(out.terminalMaterial(any())).thenReturn(new SseChatEmitter.TerminalMaterial(
			"{\"runId\":\"" + RUN_ID + "\"}", 2L, List.of(parkedEntry)));
		RunStore cancelStore = mock(RunStore.class);
		when(cancelStore.get(RUN_ID)).thenReturn(parked);
		when(cancelStore.pendingsLenient(RUN_ID)).thenReturn(List.of(form));
		when(cancelStore.commitTerminal(any(), anyString(), anyLong(), anyString()))
			.thenReturn(RunStore.TerminalCommitResult.COMMITTED);
		when(cancelStore.isWritePermitted(RUN_ID, "memory convergence")).thenReturn(true);
		TerminalOutboxRelay relay = mock(TerminalOutboxRelay.class);
		when(relay.relay(any(TerminalOutbox.class), eq(false)))
			.thenReturn(new TerminalOutboxRelay.Result(true, true, 1, 1, null));
		ResilientChatService chat = com.example.configmgr.ai.run.TestChatServices.create(mock(AiProviderRegistry.class), mock(ChatMemory.class),
			this.codec, cancelStore, this.registry, mock(ToolRegistry.class), mock(ContextBuilder.class),
			mock(AiSessionService.class), this.properties, this.cancellations, this.beacon,
			mock(ScheduledExecutorService.class));
		ReflectionTestUtils.setField(chat, "terminalRelay", relay);
		ReflectionTestUtils.setField(chat, "conversationFactStore", this.fixture.facts());

		Object persistence = ReflectionTestUtils.invokeMethod(chat, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1, parked,
			"", false, out);
		@SuppressWarnings("unchecked")
		List<Message> cancelled = (List<Message>) ReflectionTestUtils.getField(persistence, "history");
		// 与生产 cancelTerminalLocked 同序：落库成功后把本轮事实收敛进 B1，重复取消从 B1 重建。
		ReflectionTestUtils.invokeMethod(chat, "convergeMemory", RUN_ID, SESSION_ID, cancelled);

		verify(cancelStore).commitTerminal(eq(parked), anyString(), anyLong(), anyString());
		verify(cancelStore, never()).save(any(RunSnapshot.class));
		ArgumentCaptor<UiRunProjector.TerminalEntryRequest> material =
			ArgumentCaptor.forClass(UiRunProjector.TerminalEntryRequest.class);
		verify(out).terminalMaterial(material.capture());
		assertThat(material.getValue().status()).as("终态投影请求必须是 CANCELLED")
			.isEqualTo(RunSnapshot.CANCELLED);
		assertThat(material.getValue().errorCode()).isEqualTo(com.example.configmgr.common.ErrorCodes.AI_RUN_CANCELLED);
		ArgumentCaptor<TerminalOutbox> outbox = ArgumentCaptor.forClass(TerminalOutbox.class);
		verify(relay).relay(outbox.capture(), eq(false));
		assertThat(outbox.getValue().status()).isEqualTo(RunSnapshot.CANCELLED);
		TranscriptEntry terminal = outbox.getValue().entries().stream()
			.filter(entry -> entry.entryId().equals(RUN_ID + ":assistant:" + CALL_FORM))
			.findFirst()
			.orElse(null);
		assertThat(terminal).as("cancel must keep the host form assistant entryId").isNotNull();
		assertThat(terminal.toolCallStates().get(CALL_FORM)).asString().contains("FRONTEND_CANCELLED");

		assertThat(parked.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertExactlyOnePair(cancelled, CALL_FORM);
		assertResponseOutcome(cancelled, CALL_FORM, ToolOutcome.CANCELLED.wire(),
			ToolOutcome.CODE_FRONTEND_CANCELLED);
		int historySize = cancelled.size();

		Object second = ReflectionTestUtils.invokeMethod(chat, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1, parked,
			"", false, out);
		@SuppressWarnings("unchecked")
		List<Message> again = (List<Message>) ReflectionTestUtils.getField(second, "history");
		assertThat(again).as("重复取消不得重复追加终态条目").hasSize(historySize);
		assertExactlyOnePair(again, CALL_FORM);
	}

	// ── ②′ 挂起表单不得抹掉上一轮的推理元数据（下一跳的 provider 回放要用） ─────────

	@Test
	void parkedFormKeepsTheNavigationTurnReasoningMetadata() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(navigateEntry(NEW_TASK_ID)), "帮我新建一个导出任务");
		RunSnapshot seeded = this.store.get(RUN_ID);
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", "先建任务，再导航到选择步骤");
		metadata.put("encrypted_content", "sig-abc");
		seeded.setAssistantMetadata(metadata);
		this.store.save(seeded);

		this.service.resume(RUN_ID);

		RunSnapshot parked = this.store.get(RUN_ID);
		assertThat(parked.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		// 挂起只换"谁在等"：推理元数据原样留在快照上（否则下一跳请求少了 provider 要求的推理件）
		assertThat(parked.getAssistantMetadata()).isEqualTo(metadata);
	}

	// ── ③ 已知配置：仍弹可编辑选择卡，已知值只作预填 ─────────────────────────

	@Test
	void knownConfigFromTheUserMessageStillShowsTheSelectionForm() {
		// 已知配置来自任务条目（结构化 defCodes）；仍必须显示可编辑选择卡，已知值只作预选。
		this.taskState.set(taskWithDefs(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS",
				Task.TaskStatus.ACTIVE, "CURRENCY", "ROLE_DICT"));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(navigateEntry(NEW_TASK_ID)),
				"帮我新建一个导出任务，导出 CURRENCY 和 ROLE_DICT",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE",
						Map.of("pageId", "export")));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).as("已知配置仍显示可编辑选择卡")
			.containsEntry("reason", "DEFINITION_FORM_PARKED")
			.doesNotContainEntry("reason", "DEFINITION_SELECT_PARKED");
		verify(this.chatService, never()).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(),
				eq(this.emitter));
		PendingToolCall parked = this.store.pending(RUN_ID, CALL_FORM);
		assertThat(parked).as("已知配置仍必须挂起可编辑选择卡").isNotNull();
		List<String> defaults = new ArrayList<>();
		parse(parked.getArguments()).path("form").path("fields").get(0).path("defaultValue")
			.forEach(node -> defaults.add(node.asText()));
		assertThat(defaults).as("已知值只作可编辑预选").containsExactly("CURRENCY", "ROLE_DICT");
	}

	// ── ③ 旧任务配置不带入新任务 ────────────────────────────────────────────

	@Test
	void oldTaskSlotsNeverSuppressOrPrefillTheNewTaskForm() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		// 现场：上下文还停在旧任务 #7 上，且带着旧任务解析出来的槽位（这是"旧任务配置"最典型的残留形态）
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY")).toMap());
		seedSuspendedRun(List.of(navigateEntry(NEW_TASK_ID)), "帮我新建一个导出任务",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", OLD_TASK_ID, "ACTIVE", extra));

		this.service.resume(RUN_ID);

		PendingToolCall parked = this.store.pending(RUN_ID, CALL_FORM);
		assertThat(parked).as("旧任务的槽位/任务号不得压制新任务的选择表单").isNotNull();
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(),
				any());
		JsonNode field = parse(parked.getArguments()).path("form").path("fields").get(0);
		List<String> defaults = new ArrayList<>();
		field.path("defaultValue").forEach(node -> defaults.add(node.asText()));
		assertThat(defaults).as("旧任务槽位不得把新任务表单窄化成旧选择；未指定时默认全选")
			.containsExactly("CURRENCY", "FX_RATE", "ROLE_DICT");
		// 上下文已换成新任务（判据落在新任务的权威值上，而不是旧任务）
		assertThat(AiContext.fromMap(this.store.get(RUN_ID).getContext()).getTaskId()).isEqualTo(NEW_TASK_ID);
	}

	// ── ④ 已完成的旧任务：普通浏览不误弹 ────────────────────────────────────

	@Test
	void browsingACompletedOldTaskNeverParksTheForm() {
		this.taskState.set(task(OLD_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.COMPLETED));
		seedSuspendedRun(List.of(navigateEntry(OLD_TASK_ID)), "打开任务 7 看看");

		this.service.resume(RUN_ID);

		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(),
				eq(this.emitter));
		assertThat(this.store.pendingsLenient(RUN_ID))
			.as("本轮没有 create_task（只是打开既有/已完成任务）⇒ 宿主不得弹表单")
			.noneMatch(pending -> CALL_FORM.equals(pending.getToolCallId()));
	}

	// ── ⑤ 挂起快照成功后的发帧失败：不得交回模型（否则 SUSPENDED + 待决 + 模型在跑 = 双驱动） ──

	@Test
	void framePublishFailureAfterTheSnapshotIsParkedNeverDrivesTheModel() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(navigateEntry(NEW_TASK_ID)), "帮我新建一个导出任务");
		// 请求帧发布失败（SSE 通道抖动）：快照此时已经写成 SUSPENDED
		org.mockito.Mockito.doThrow(new IllegalStateException("sse down")).when(this.emitter)
			.frontendToolRequest(any(), any());

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("reason", "DEFINITION_FORM_PARKED");
		// 快照已是"等人在填表" ⇒ 本拍绝不能再让模型跑（双驱动会让同一轮的帧/历史分叉）
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(),
				any());
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		// 待决条目保持可恢复：用户提交/取消仍能结算它（不是被收敛成终态的孤儿）
		PendingToolCall parked = this.store.pending(RUN_ID, CALL_FORM);
		assertThat(parked).isNotNull();
		assertThat(parked.getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(snapshot.getInFlightToolCalls()).extracting(PendingToolCall::getToolCallId)
			.containsExactly(CALL_FORM);
	}

	// ── ⑥ 表单回灌后的续跑：宿主直接保存选择并挂筛选卡，不再问模型 ──────────

	@Test
	void formSubmissionSavesDefinitionsAndParksLaunchWithoutDrivingModel() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		String values = "{\"defCodes\":[\"CURRENCY\"],\"definitionDisplaySnapshot\":["
				+ "{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true}]}";
		// 挂起那一刻的现场就是"已在新任务的配置选择步骤"（宿主表单正是在这里挂起的）
		seedSuspendedRun(List.of(formEntry(PendingToolCall.FRONTEND_RESULT, values, null)),
				"帮我新建一个导出任务",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE", Map.of()));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("reason", "DEFINITION_SELECT_PARKED");
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
		verify(this.exportStartForm).parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
				eq(List.of("CURRENCY")), any());
		assertThat(this.store.pendingsLenient(RUN_ID))
				.noneMatch(pending -> "select_definitions".equals(pending.getName()));
	}

	@Test
	void resumeAfterRebuiltFormAssistantDoesNotDuplicateToolCalls() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "EXPORT", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		PendingToolCall form = formEntry(PendingToolCall.FRONTEND_RESULT, "{\"defCodes\":[\"CURRENCY\"],"
				+ "\"definitionDisplaySnapshot\":[{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\","
				+ "\"description\":\"\",\"selected\":true}]}", null);
		form.setArguments(form.getArguments().replace("SELECT_DEFINITIONS", "CLARIFY_FORM"));
		seedSuspendedRun(List.of(form), "帮我新建一个导出任务",
				AiContext.of("export", "EXPORT", "EXPORT", NEW_TASK_ID, "ACTIVE", Map.of()));
		AssistantMessage rebuilt = AssistantMessage.builder().content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_FORM, "function",
				GenerativeFormRules.TOOL_NAME, form.getArguments())))
			.build();
		RunSnapshot snapshot = this.store.get(RUN_ID);
		this.fixture.seedHistory(SESSION_ID,
			List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage("帮我新建一个导出任务"), rebuilt));
		this.store.save(snapshot);

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(),
			eq(this.emitter));
		List<Message> handed = historyOfDriveResumed();
		assertThat(handed).filteredOn(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filteredOn(assistant -> assistant.getToolCalls().stream()
				.anyMatch(call -> CALL_FORM.equals(call.id())))
			.hasSize(1);
	}

	@Test
	void manualTaskSwitchUsesPersistedPageFactsWithoutNavigateEvidence() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(), "帮我新建一个导出任务",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE",
						Map.of("pageId", "export", "selectionSynced", true)));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.body()).containsEntry("reason", "DEFINITION_FORM_PARKED");
		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNotNull();
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
	}

	@Test
	void createTaskAloneDoesNotProveThatItsWizardPageIsOpen() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(), "帮我新建一个导出任务",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE", Map.of()));

		this.service.resume(RUN_ID);

		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNull();
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
	}

	@Test
	void taskAEvidenceNeverParksAFormForTaskB() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedSuspendedRun(List.of(), "继续",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE",
						Map.of("pageId", "export", "selectionSynced", true)));
		// 台账必须晚于 seedRun 写入（seedRun 会清空该 run 的现场）。
		seedCreatedTask(OLD_TASK_ID);

		this.service.resume(RUN_ID);

		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNull();
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
	}

	// ── ③b SW-4：任务归属/页面证据门（严格 TDD 边界）────────────────────────

	@Test
	void pageFactsActivateAnExistingTaskWithoutCreatedTaskEvidence() {
		// 既有任务手工切换：没有本 run 的 create_task，当前页事实（pageId+selectionSynced）即可证明归属。
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedSuspendedRun(List.of(), "打开既有任务继续",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE",
						Map.of("pageId", "export", "selectionSynced", true)));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.body()).containsEntry("reason", "DEFINITION_FORM_PARKED");
		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNotNull();
		verify(this.chatService, never()).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
	}

	@Test
	void wrongTaskNavigationEvidenceDoesNotParkAnotherTasksForm() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		// 导航回执指向旧任务；没有当前页事实 ⇒ 不能证明"当前页属于新任务"。
		seedSuspendedRun(List.of(navigateEntry(OLD_TASK_ID)), "继续",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE", Map.of()));

		this.service.resume(RUN_ID);

		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNull();
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
	}

	@Test
	void failedNavigationEvidenceDoesNotParkTheForm() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		PendingToolCall failedNavigate = entry(CALL_NAVIGATE, RunContextRefresher.TOOL_NAVIGATE,
				"{\"page\":\"export\",\"taskId\":" + NEW_TASK_ID + "}", PendingToolCall.KIND_FRONTEND,
				PendingToolCall.FRONTEND_RESULT, ToolOutcome.FAILED.wire());
		seedSuspendedRun(List.of(failedNavigate), "继续",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE", Map.of()));

		this.service.resume(RUN_ID);

		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNull();
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
	}

	@Test
	void selectionSyncedFalsePageFactsDoNotParkTheForm() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(), "继续",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE",
						Map.of("pageId", "export", "selectionSynced", false)));

		this.service.resume(RUN_ID);

		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNull();
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
	}

	@Test
	void cancelledTaskStatusNeverParksTheForm() {
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.CANCELLED));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(), "继续",
				AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "CANCELLED",
						Map.of("pageId", "export", "selectionSynced", true)));

		this.service.resume(RUN_ID);

		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNull();
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(), eq(this.emitter));
	}

	// ── ⑦ 真实终态配对：取消重发卡 / 提交后拒绝筛选 ─────────────────────────

	@Test
	void cancelledReissuedCardUsesRealTerminalPairing() {
		this.store.setDeepCopyPending(true);
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		seedSuspendedRun(List.of(navigateEntry(NEW_TASK_ID)), "重新打开", exportSelectionContext());
		seedPriorRunPair();

		this.service.resume(RUN_ID);
		assertThat(this.store.pending(RUN_ID, CALL_FORM)).isNotNull();
		assertThat(this.store.pending(RUN_ID, CALL_FORM).getStatus()).isEqualTo(PendingToolCall.PENDING);

		ConfirmGate.Submission cancelled = this.gate.submitFrontendResult(RUN_ID, CALL_FORM, "", "unit-test", true, null, null);
		assertThat(cancelled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(this.store.pending(RUN_ID, CALL_FORM).getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
		assertThat(this.store.pending(RUN_ID, CALL_FORM).effectiveOutcome()).isEqualTo(ToolOutcome.CANCELLED);
		assertThat(this.store.pending(RUN_ID, CALL_FORM).isExecuted()).isFalse();

		List<Message> history = terminalCancel();
		RunSnapshot terminal = this.store.get(RUN_ID);
		assertThat(terminal.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertExactlyOnePair(history, CALL_FORM);
		assertResponseOutcome(history, CALL_FORM, ToolOutcome.CANCELLED.wire(), ToolOutcome.CODE_FRONTEND_CANCELLED);
		assertPriorPairUnchanged(history);
		assertStrictlyPaired(history);
		assertNoStopped(history);
	}

	@Test
	void submittedSelectionThenRejectedFilterUsesRealResumeAndTerminalPairing() {
		this.store.setDeepCopyPending(true);
		this.taskState.set(task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE));
		seedCreatedTask(NEW_TASK_ID);
		installRealExportStartForm();
		seedSuspendedRun(List.of(formEntry(PendingToolCall.FRONTEND_RESULT,
				"{\"defCodes\":[\"CURRENCY\"]}", ToolOutcome.OK.wire())), "选择配置", exportSelectionContext());
		seedPriorRunPair();

		this.service.resume(RUN_ID);
		assertThat(this.store.pending(RUN_ID, CALL_FORM).getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(this.store.pending(RUN_ID, CALL_FORM).effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		assertThat(this.store.pending(RUN_ID, CALL_FORM).isExecuted()).isFalse();
		String launchId = ExportStartForm.toolCallId(RUN_ID, NEW_TASK_ID);
		PendingToolCall launch = this.store.pending(RUN_ID, launchId);
		assertThat(launch).isNotNull();
		assertThat(launch.getStatus()).isEqualTo(PendingToolCall.PENDING);

		ConfirmGate.Submission rejected = this.gate.submitDecision(RUN_ID, launchId, false, "unit-test reject");
		assertThat(rejected.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(this.store.pending(RUN_ID, launchId).getStatus()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(this.store.pending(RUN_ID, launchId).effectiveOutcome()).isEqualTo(ToolOutcome.REJECTED);
		assertThat(this.store.pending(RUN_ID, launchId).isExecuted()).isFalse();

		List<Message> history = terminalCancel();
		RunSnapshot terminal = this.store.get(RUN_ID);
		assertThat(terminal.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertExactlyOnePair(history, CALL_FORM);
		assertExactlyOnePair(history, launchId);
		assertResponseOutcome(history, CALL_FORM, ToolOutcome.OK.wire(), null);
		assertResponseOutcome(history, launchId, ToolOutcome.REJECTED.wire(), ToolOutcome.CODE_REJECTED);
		assertPriorPairUnchanged(history);
		assertStrictlyPaired(history);
		assertNoStopped(history);
	}

	private static AiContext exportSelectionContext() {
		return AiContext.of("export", "EXPORT", "SELECT_DEFS", NEW_TASK_ID, "ACTIVE",
				Map.of("pageId", "export", "selectionSynced", true));
	}

	private void seedPriorRunPair() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		AssistantMessage priorAssistant = AssistantMessage.builder().content("").toolCalls(List.of(
				new AssistantMessage.ToolCall(PRIOR_FORM_ID, "function", GenerativeFormRules.TOOL_NAME, "{}"))).build();
		ToolResponseMessage priorResponse = ToolResponseMessage.builder().responses(List.of(
				new ToolResponseMessage.ToolResponse(PRIOR_FORM_ID, GenerativeFormRules.TOOL_NAME,
						PRIOR_RESULT))).build();
		snapshot.setRequestText("当前任务");
		this.fixture.seedHistory(SESSION_ID, List.of(
				new SystemMessage(SYSTEM_TEXT), new UserMessage("之前的任务"), priorAssistant, priorResponse,
				new UserMessage("当前任务")));
		this.store.save(snapshot);
	}

	private List<Message> parkedHistory() {
		return this.fixture.facts().turns(SESSION_ID).stream()
			.filter(turn -> RUN_ID.equals(turn.turnId()))
			.reduce((first, second) -> second)
			.map(B1TestFactStore::messagesOf)
			.orElseThrow(() -> new AssertionError("B1 没有本轮 turn: " + RUN_ID));
	}

	private List<Message> terminalCancel() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		ResilientChatService chat = com.example.configmgr.ai.run.TestChatServices.create(mock(AiProviderRegistry.class), mock(ChatMemory.class),
				this.codec, this.store, this.registry, mock(ToolRegistry.class), mock(ContextBuilder.class),
				mock(AiSessionService.class), this.properties, this.cancellations, this.beacon,
				mock(ScheduledExecutorService.class));
		ReflectionTestUtils.setField(chat, "conversationFactStore", this.fixture.facts());
		Object persistence = ReflectionTestUtils.invokeMethod(chat, "persistCancelledSnapshot", RUN_ID, SESSION_ID, null, 1,
				snapshot, "", false, null);
		@SuppressWarnings("unchecked")
		List<Message> history = (List<Message>) ReflectionTestUtils.getField(persistence, "history");
		return history == null ? List.of() : history;
	}

	private static void assertExactlyOnePair(List<Message> history, String toolCallId) {
		int assistantIndex = -1;
		int responseIndex = -1;
		for (int i = 0; i < history.size(); i++) {
			Message message = history.get(i);
			if (message instanceof AssistantMessage assistant
					&& assistant.getToolCalls().stream().anyMatch(call -> toolCallId.equals(call.id()))) {
				assertThat(assistantIndex).as("assistant for " + toolCallId + " must be unique").isEqualTo(-1);
				assistantIndex = i;
			}
			if (message instanceof ToolResponseMessage toolResponse
					&& toolResponse.getResponses().stream().anyMatch(response -> toolCallId.equals(response.id()))) {
				assertThat(responseIndex).as("response for " + toolCallId + " must be unique").isEqualTo(-1);
				responseIndex = i;
			}
		}
		assertThat(assistantIndex).as("assistant for " + toolCallId).isGreaterThanOrEqualTo(0);
		assertThat(responseIndex).as("response for " + toolCallId).isEqualTo(assistantIndex + 1);
	}

	private static void assertPriorPairUnchanged(List<Message> history) {
		assertExactlyOnePair(history, PRIOR_FORM_ID);
		ToolResponseMessage.ToolResponse response = responseFor(history, PRIOR_FORM_ID);
		assertThat(response.responseData()).isEqualTo(PRIOR_RESULT);
	}

	private static void assertResponseOutcome(List<Message> history, String toolCallId, String outcome,
			String expectedCode) {
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(responseFor(history, toolCallId).responseData());
		assertThat(envelope).as("tool response envelope for " + toolCallId).isNotNull();
		assertThat(envelope.outcome()).isEqualTo(outcome);
		if (expectedCode != null) {
			assertThat(envelope.code()).isEqualTo(expectedCode);
		}
	}

	private static ToolResponseMessage.ToolResponse responseFor(List<Message> history, String toolCallId) {
		return history.stream().filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast)
				.flatMap(message -> message.getResponses().stream())
				.filter(response -> toolCallId.equals(response.id()))
				.findFirst()
				.orElseThrow();
	}

	private static void assertStrictlyPaired(List<Message> history) {
		java.util.Set<String> declared = null;
		java.util.Set<String> allCalls = new java.util.LinkedHashSet<>();
		java.util.Set<String> allResponses = new java.util.LinkedHashSet<>();
		for (Message message : history) {
			if (message instanceof AssistantMessage assistant) {
				java.util.Set<String> calls = new java.util.LinkedHashSet<>();
				for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
					assertThat(allCalls.add(call.id())).as("duplicate tool call: " + call.id()).isTrue();
					calls.add(call.id());
				}
				declared = calls;
			} else if (message instanceof ToolResponseMessage toolResponse) {
				for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
					assertThat(allResponses.add(response.id())).as("duplicate tool response: " + response.id())
							.isTrue();
					assertThat(declared).as("tool response must follow its declaring assistant: " + response.id())
							.contains(response.id());
				}
			} else if (message instanceof UserMessage || message instanceof SystemMessage) {
				declared = null;
			}
		}
		assertThat(allResponses).as("every tool call needs exactly one response").containsExactlyInAnyOrderElementsOf(allCalls);
	}

	private static void assertNoStopped(List<Message> history) {
		for (Message message : history) {
			if (message instanceof AssistantMessage assistant && assistant.getMetadata() != null) {
				assertThat(assistant.getMetadata().get("stopped")).isNotEqualTo(Boolean.TRUE);
			}
		}
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n页面：任务中心\n"
			+ "</workspace_state>\n";

	@SuppressWarnings("unchecked")
	private List<Message> historyOfDriveResumed() {
		ArgumentCaptor<List<Message>> history = ArgumentCaptor.forClass(List.class);
		verify(this.chatService, org.mockito.Mockito.atLeastOnce()).driveResumed(eq(RUN_ID), eq(SESSION_ID),
				any(AiContext.class), history.capture(), eq(this.emitter));
		return history.getValue();
	}

	private void seedCreatedTask(long taskId) {
		PendingToolCall createTask = entry(CALL_CREATE, RunContextRefresher.TOOL_CREATE_TASK,
				"{\"type\":\"EXPORT\"}", PendingToolCall.KIND_CONFIRM, PendingToolCall.EXECUTED, ToolOutcome.OK.wire());
		createTask.setCreatedTaskId(taskId);
		createTask.setResultText("已创建导出任务 #" + taskId + "（当前步骤：SELECT_DEFS）");
		this.store.appendLedger(RUN_ID, createTask, createTask.getResultText());
	}

	private void installRealExportStartForm() {
		JobService jobService = mock(JobService.class);
		ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(jobService, mock(TaskFileRepository.class),
				mock(ConfigStagingRowRepository.class), mock(DefinitionService.class));
		ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterSchemaService(schemaService);
		preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemaService,
				mock(ExportFilterOptionService.class)));
		preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
		preflight.setExportFilterDraftStore(draftStore);
		when(schemaService.schemaFor(anyString())).thenReturn(List.of());
		when(draftStore.write(anyString(), anyString(), anyList())).thenAnswer(invocation ->
				new ExportFilterDraftStore.Draft(invocation.getArgument(2), 1L));
		when(this.taskService.selectDefs(eq(NEW_TASK_ID), anyList())).thenAnswer(invocation -> {
			List<String> codes = invocation.getArgument(1);
			Task selected = task(NEW_TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE);
			List<TaskItem> items = new ArrayList<>();
			for (String code : codes) {
				TaskItem item = new TaskItem();
				item.setTaskId(NEW_TASK_ID);
				item.setDefCode(code);
				items.add(item);
			}
			selected.setItems(items);
			this.taskState.set(selected);
			return selected;
		});
		when(jobService.findTask(NEW_TASK_ID)).thenAnswer(invocation -> Optional.ofNullable(this.taskState.get()));
		ExportStartForm realExportStartForm = new ExportStartForm(this.store, this.registry, this.gate,
				this.codec, this.properties, this.taskService, jobService, preflight);
		ReflectionTestUtils.setField(realExportStartForm, "conversationFactStore", this.fixture.facts());
		this.selectionForm.setExportStartForm(realExportStartForm);
	}

	private void seedSuspendedRun(List<PendingToolCall> inFlight, String userMessage) {
		seedSuspendedRun(inFlight, userMessage, AiContext.of("tasks", null, null, null, null));
	}

	private void seedSuspendedRun(List<PendingToolCall> inFlight, String userMessage, AiContext context) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(context.toMap());
		snapshot.setRequestText(userMessage);
		this.fixture.seedHistory(SESSION_ID,
				List.of(new SystemMessage(SYSTEM_TEXT), new UserMessage(userMessage)));
		snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
		this.store.save(snapshot);
		for (PendingToolCall pending : inFlight) {
			this.store.putPending(RUN_ID, pending);
		}
	}

	private static PendingToolCall navigateEntry(long taskId) {
		return entry(CALL_NAVIGATE, RunContextRefresher.TOOL_NAVIGATE,
				"{\"page\":\"export\",\"taskId\":" + taskId + "}", PendingToolCall.KIND_FRONTEND,
				PendingToolCall.FRONTEND_RESULT, ToolOutcome.OK.wire());
	}

	private static PendingToolCall formEntry(String status, String resultText, String outcome) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_FORM);
		pending.setName(GenerativeFormRules.TOOL_NAME);
		pending.setType("function");
		pending.setArguments("{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\","
				+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
				+ "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"}]}]}}");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(status);
		pending.setOutcome(outcome == null ? ToolOutcome.OK.wire() : outcome);
		pending.setResultText(resultText);
		pending.setReq(Boolean.TRUE);
		return pending;
	}

	private static PendingToolCall entry(String callId, String name, String arguments, String kind, String status,
			String outcome) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(callId);
		pending.setName(name);
		pending.setType("function");
		pending.setArguments(arguments);
		pending.setKind(kind);
		pending.setStatus(status);
		pending.setOutcome(outcome);
		pending.setResultText("前端已执行：" + name);
		pending.setReq(Boolean.TRUE);
		return pending;
	}

	private JsonNode parse(String json) {
		try {
			return this.mapper.readTree(json);
		}
		catch (Exception ex) {
			throw new IllegalStateException("不是合法 JSON：" + json, ex);
		}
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

	/** 带结构化条目（仅 defCodes，条件未决定）的任务：已知配置的唯一事实来源。 */
	private static Task taskWithDefs(Long id, Task.TaskType type, String step, Task.TaskStatus status,
			String... defCodes) {
		Task task = task(id, type, step, status);
		List<com.example.configmgr.task.entity.TaskItem> items = new ArrayList<>();
		int order = 0;
		for (String defCode : defCodes) {
			com.example.configmgr.task.entity.TaskItem item = new com.example.configmgr.task.entity.TaskItem();
			item.setTaskId(id);
			item.setDefCode(defCode);
			item.setSortOrder(order++);
			items.add(item);
		}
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

	}

}
