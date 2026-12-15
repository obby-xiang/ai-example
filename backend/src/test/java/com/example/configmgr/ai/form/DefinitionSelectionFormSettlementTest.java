package com.example.configmgr.ai.form;

import com.example.configmgr.ai.gate.GateCalls;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.ToolPreflightServiceTestFactory;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 宿主定义选择表单的<b>既有链路</b>：挂起 → 刷新恢复 → 提交/取消/非法回灌 → 不重复问。
 *
 * <p>全部跑在真实的外置存储替身（{@link InMemoryRunStore}）与真实 {@link ConfirmGate} 上 ——
 * 断言落在<b>真实状态与真实帧</b>（条目状态、req 标记、{@code frontend_tool_result} 帧），
 * 不是"方法被调用过"。这一批的要点是证明：宿主新增的只是"谁来发这张表"，
 * <b>挂起/取消/回灌/权限判据一个都没重写</b>。
 */
class DefinitionSelectionFormSettlementTest {

	private static final String RUN_ID = TestRunIds.of("s-def-settle", "def-settle");

	private static final long TASK_ID = 42L;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final com.example.configmgr.ai.run.ClaimCoordinator claims =
			mock(com.example.configmgr.ai.run.ClaimCoordinator.class);

	private final com.example.configmgr.ai.run.ClaimToken claim =
			new com.example.configmgr.ai.run.ClaimToken("owner-def-form", 1L,
					java.time.Instant.now().plusSeconds(60));

	private final AiProperties properties = new AiProperties();

	private final List<SlotDefinition> definitions = new ArrayList<>(List.of(
			new SlotDefinition("CURRENCY", "币种", List.of()),
			new SlotDefinition("FX_RATE", "汇率", List.of()),
			new SlotDefinition("ROLE_DICT", "角色字典", List.of())));

	private static final List<String> FULL_CATALOG = List.of("CURRENCY", "FX_RATE", "ROLE_DICT");

	private final DefinitionCatalog catalog = () -> new ArrayList<>(this.definitions);

	private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of());

	private ConfirmGate gate;

	private DefinitionSelectionForm form;

	private TaskService taskService;

	private JobService jobService;

	private Task task;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.store.setDeepCopyPending(true);
		this.properties.getPark().setEnabled(true);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(this.guard));
		when(this.claims.tryClaim(any())).thenReturn(java.util.Optional.of(this.claim));
		when(this.claims.release(anyString(), any())).thenReturn(true);
		org.springframework.test.util.ReflectionTestUtils.setField(this.gate, "claimCoordinator", this.claims);
		this.form = new DefinitionSelectionForm(this.store, this.registry, this.gate, this.codec, this.properties,
				this.catalog);
		seedNewTaskRun();
	}

	@AfterEach
	void tearDown() {
		this.identity.close();
	}

	// ── ①′ 挂起不得抹掉模型那一轮的正文/推理元数据 ─────────────────────────

	@Test
	void parkingKeepsTheModelTurnTextAndReasoningMetadata() {
		RunSnapshot before = this.store.get(RUN_ID);
		before.setAssistantContent("正在为你打开导出向导");
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", "先建任务，再导航到选择步骤");
		metadata.put("encrypted_content", "sig-abc");
		before.setAssistantMetadata(metadata);
		this.store.save(before);

		assertThat(park()).isTrue();

		RunSnapshot after = this.store.get(RUN_ID);
		// 挂起只换"谁在等"，不换模型刚产出的那一轮：正文与整份推理元数据原样保留
		assertThat(after.getAssistantContent()).isEqualTo("正在为你打开导出向导");
		assertThat(after.getAssistantMetadata()).isEqualTo(metadata);
	}

	// ── ② 挂起后：刷新恢复能看到这张卡（req 已置位） ─────────────────────────

	@Test
	void parkedFormIsRestorableAfterRefreshWithTheRequestMarkerSet() {
		assertThat(park()).isTrue();

		// 刷新恢复只认 req=true 的卡：宿主走下的是同一条置位路径（markRequestEmitted）
		PendingToolCall restored = onlyPending();
		assertThat(restored.getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(restored.getReq()).as("请求帧已置位 ⇒ 刷新/重挂后卡片可恢复").isTrue();
		assertThat(restored.getReqAtMs()).isPositive();
		assertThat(restored.getToolCallId()).isEqualTo(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID));
		// 快照是合法的恢复态：SUSPENDED + in-flight 恰好这张表
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(snapshot.getInFlightToolCalls()).extracting(PendingToolCall::getToolCallId)
			.containsExactly(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID));
	}

	// ── ② 提交：走既有 frontend-tool-result 回灌（值 = 配置项编码） ──────────

	@Test
	void submittingTheFormSettlesThroughTheExistingFrontendResultPath() {
		assertThat(park()).isTrue();
		String values = selectionResult("CURRENCY", "ROLE_DICT");

		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID,
				DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID), values, "unit-test");

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		PendingToolCall settled = onlyPending();
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(settled.getResultText()).isEqualTo(values);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		// 既有结局帧（前端据此收口表单卡），值与用户勾选逐字一致
		verify(this.emitter).frontendToolResult(any(PendingToolCall.class), eq(values));
	}

	// ── ③ 取消：走既有 cancelled=true 明确终态 ──────────────────────────────

	@Test
	void cancellingTheFormSettlesThroughTheExistingFrontendCancelPath() {
		assertThat(park()).isTrue();

		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID,
				DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID), "", "unit-test", true);

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		PendingToolCall settled = onlyPending();
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
		assertThat(settled.getCode()).isEqualTo(ToolOutcome.CODE_FRONTEND_CANCELLED);
		verify(this.emitter).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	// ── ④ 非法/空回灌：既有复核拒绝，挂起不被消费 ──────────────────────────

	@Test
	void outOfOptionsSubmissionIsRejectedAndTheFormKeepsWaiting() {
		assertThat(park()).isTrue();

		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID,
				DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID),
				"{\"" + DefinitionSelectionForm.FIELD_KEY + "\":[\"NOT_A_DEFINITION\"]}", "unit-test");

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
		assertThat(onlyPending().getStatus()).as("拒绝不改状态：用户修正后还能再提交").isEqualTo(
				PendingToolCall.PENDING);
		assertThat(this.form.parkSelectDefinitionsIfDue(RUN_ID, wizardContext(Map.of()), List.of(onlyPending()),
				List.of(new UserMessage("next")))).isFalse();
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
	}

	@Test
	void emptySubmissionIsRejectedAndTheFormKeepsWaiting() {
		assertThat(park()).isTrue();

		ConfirmGate.Submission submission = GateCalls.submit(this.gate, RUN_ID,
				DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID), "{}", "unit-test");

		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
		assertThat(onlyPending().getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(this.form.parkSelectDefinitionsIfDue(RUN_ID, wizardContext(Map.of()), List.of(onlyPending()),
				List.of(new UserMessage("next")))).isFalse();
	}

	// ── ⑤ 重复触发防护：同一任务已挂过（含已决）就不再问 ────────────────────

	@Test
	void theSameTaskNeverGetsASecondFormEvenAfterTheFirstOneWasAnswered() {
		assertThat(park()).isTrue();
		GateCalls.submit(this.gate, RUN_ID, DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID),
				selectionResult("CURRENCY"), "unit-test");

		// 模型可能再次导航到同一任务：宿主不得再弹一张（同一缺口只问一次）
		boolean parkedAgain = this.form.parkIfDue(RUN_ID, wizardContext(java.util.Map.of()),
				List.of(navigateTo(TASK_ID)), List.of(new UserMessage("继续")));

		assertThat(parkedAgain).isFalse();
		assertThat(this.store.pendingsLenient(RUN_ID)).hasSize(1);
	}

	@Test
	void submittedSingleDefinitionFormPersistsSelectionThenAdvances() {
		assertSubmittedSelectionPersistsThenAdvances(List.of("CURRENCY"), false);
	}

	@Test
	void submittedMultipleDefinitionFormsPersistSelectionThenAdvance() {
		assertSubmittedSelectionPersistsThenAdvances(List.of("CURRENCY", "ROLE_DICT"), true);
	}

	@Test
	void cancelledDefinitionFormDoesNotPersistOrAdvance() {
		installExportStartForm();
		assertThat(park()).isTrue();
		GateCalls.submit(this.gate, RUN_ID, DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID), "", "unit-test", true);
		PendingToolCall cancelled = onlyPending();

		assertThat(this.form.parkSelectDefinitionsIfDue(RUN_ID, wizardContext(Map.of()), List.of(cancelled),
				List.of(new UserMessage("next")))).isFalse();
		verifyNoInteractions(this.taskService, this.jobService);
		assertThat(this.store.pendingsLenient(RUN_ID)).noneMatch(pending ->
				com.example.configmgr.ai.tool.AiToolNames.START_EXPORT.equals(pending.getName()));
	}

	@Test
	void historicalSelectionDoesNotPersistOrParkAnotherCard() {
		assertThat(park()).isTrue();
		GateCalls.submit(this.gate, RUN_ID, DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID),
				"{\"defCodes\":[\"CURRENCY\"]}", "unit-test");
		PendingToolCall historicalSelection = new PendingToolCall();
		historicalSelection.setToolCallId("call-historical-select");
		historicalSelection.setKind(PendingToolCall.KIND_FRONTEND);
		historicalSelection.setName(com.example.configmgr.ai.tool.AiToolNames.NAVIGATE_TO);
		historicalSelection.setArguments("{\"page\":\"export\",\"taskId\":" + TASK_ID + "}");
		historicalSelection.setStatus(PendingToolCall.FRONTEND_RESULT);
		historicalSelection.setOutcome(ToolOutcome.OK.wire());
		this.store.putPending(RUN_ID, historicalSelection);
		installExportStartForm();
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(com.example.configmgr.ai.slot.TaskSlots.EXTRA_KEY,
				new com.example.configmgr.ai.slot.TaskSlots("EXPORT", List.of("CURRENCY")).toMap());

		assertThat(this.form.parkIfDue(RUN_ID, wizardContext(extra), List.of(navigateTo(TASK_ID)),
				List.of(new UserMessage("next")))).isFalse();
		assertThat(this.store.pendingsLenient(RUN_ID)).hasSize(2)
				.noneMatch(pending -> com.example.configmgr.ai.tool.AiToolNames.START_EXPORT.equals(pending.getName()));
		verifyNoInteractions(this.taskService, this.jobService);
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private void assertSubmittedSelectionPersistsThenAdvances(List<String> codes, boolean modelForm) {
		PendingToolCall submitted;
		if (modelForm) {
			submitted = submittedModelForm("call-model-form", codes);
		} else {
			assertThat(park()).isTrue();
			GateCalls.submit(this.gate, RUN_ID, DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID),
					selectionResult(codes.toArray(String[]::new)), "unit-test");
			submitted = onlyPending();
		}

		installExportStartForm();
		assertThat(this.form.parkSelectDefinitionsIfDue(RUN_ID, wizardContext(Map.of()), List.of(submitted),
				List.of(new UserMessage("next")))).isTrue();
		PendingToolCall launch = pending(ExportStartForm.toolCallId(RUN_ID, TASK_ID));
		assertThat(launch.getName()).isEqualTo(com.example.configmgr.ai.tool.AiToolNames.START_EXPORT);
		assertThat(launch.getKind()).isEqualTo(PendingToolCall.KIND_CONFIRM);
		verify(this.taskService).selectDefs(TASK_ID, codes);
		verify(this.taskService, never()).goToStep(any(), any());
		assertThat(this.task.getCurrentStep()).isEqualTo("SELECT_DEFS");
		assertThat(this.task.getItems()).extracting(TaskItem::getDefCode).containsExactlyElementsOf(codes);
		verify(this.jobService, never()).createAndStartExport(any(), any());
		try {
			com.fasterxml.jackson.databind.JsonNode arguments = this.mapper.readTree(launch.getArguments());
			assertThat(arguments.path("currentValues").findValuesAsText("defCode")).containsExactlyElementsOf(codes);
			assertThat(arguments.path("revision").asLong()).isPositive();
			assertThat(arguments.path("fingerprint").asText()).startsWith("sha256:");
		} catch (Exception ex) {
			throw new AssertionError(ex);
		}
	}

	private void installExportStartForm() {
		this.task = new Task();
		this.task.setId(TASK_ID);
		this.task.setType(Task.TaskType.EXPORT);
		this.task.setStatus(Task.TaskStatus.ACTIVE);
		this.task.setCurrentStep("SELECT_DEFS");
		this.task.setItems(List.of());
		this.taskService = mock(TaskService.class);
		this.jobService = mock(JobService.class);
		when(this.taskService.findById(TASK_ID)).thenReturn(this.task);
		when(this.taskService.selectDefs(eq(TASK_ID), anyList())).thenAnswer(invocation -> {
			List<String> codes = invocation.getArgument(1);
			this.task.setItems(codes.stream().map(code -> {
				TaskItem item = new TaskItem();
				item.setTaskId(TASK_ID);
				item.setDefCode(code);
				return item;
			}).toList());
			this.task.setCurrentStep("SELECT_DEFS");
			return this.task;
		});
		when(this.taskService.goToStep(TASK_ID, "EXPORT")).thenAnswer(invocation -> {
			this.task.setCurrentStep("EXPORT");
			return this.task;
		});
		when(this.jobService.findTask(TASK_ID)).thenReturn(java.util.Optional.of(this.task));
		ToolPreflightService preflight = ToolPreflightServiceTestFactory.create(this.jobService, mock(TaskFileRepository.class),
				mock(ConfigStagingRowRepository.class), mock(DefinitionService.class));
		ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterSchemaService(schemaService);
		preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemaService,
				mock(ExportFilterOptionService.class)));
		preflight.setExportFilterOptionService(mock(ExportFilterOptionService.class));
		preflight.setExportFilterDraftStore(draftStore);
		when(schemaService.schemaFor(anyString())).thenReturn(List.of());
		when(draftStore.write(eq("s-def-settle"), eq(RUN_ID), anyList())).thenAnswer(invocation ->
				new ExportFilterDraftStore.Draft(invocation.getArgument(2), 7L));
		this.form.setExportStartForm(new ExportStartForm(this.store, this.registry, this.gate, this.codec,
				this.properties, this.taskService, this.jobService, preflight));
	}

	private static String selectionResult(String... codes) {
		List<String> selected = java.util.Arrays.asList(codes);
		String joined = String.join(",", selected.stream().map(code -> "\"" + code + "\"").toList());
		String rows = String.join(",", FULL_CATALOG.stream().map(code -> "{\"code\":\"" + code
				+ "\",\"name\":\"" + code + "\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":"
				+ selected.contains(code) + "}").toList());
		return "{\"defCodes\":[" + joined + "],\"definitionDisplaySnapshot\":[" + rows + "]}";
	}

	private static PendingToolCall submittedModelForm(String toolCallId, List<String> codes) {
		PendingToolCall submitted = new PendingToolCall();
		submitted.setToolCallId(toolCallId);
		submitted.setName(GenerativeFormRules.TOOL_NAME);
		submitted.setKind(PendingToolCall.KIND_FRONTEND);
		submitted.setStatus(PendingToolCall.FRONTEND_RESULT);
		submitted.setOutcome(ToolOutcome.OK.wire());
		String options = String.join(",", codes.stream().map(code -> "{\"value\":\"" + code + "\"}").toList());
		submitted.setArguments("{\"form\":{\"purpose\":\"" + GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS
				+ "\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\","
				+ "\"required\":true,\"options\":[" + options + "]}]}}");
		String joined = String.join(",", codes.stream().map(code -> "\"" + code + "\"").toList());
		String rows = String.join(",", codes.stream().map(code -> "{\"code\":\"" + code + "\",\"name\":\"" + code
				+ "\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true}").toList());
		submitted.setResultText("{\"defCodes\":[" + joined + "],\"definitionDisplaySnapshot\":[" + rows + "]}");
		return submitted;
	}

	private PendingToolCall pending(String toolCallId) {
		return this.store.pendingsLenient(RUN_ID).stream()
				.filter(pending -> toolCallId.equals(pending.getToolCallId())).findFirst().orElseThrow();
	}

	private boolean park() {
		return this.form.parkIfDue(RUN_ID, wizardContext(Map.of()), List.of(navigateTo(TASK_ID)),
				List.of(new UserMessage("帮我新建一个导出任务")));
	}

	private PendingToolCall onlyPending() {
		List<PendingToolCall> pendings = this.store.pendingsLenient(RUN_ID);
		assertThat(pendings).hasSize(1);
		return pendings.get(0);
	}

	private void seedNewTaskRun() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, "s-def-settle");
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(wizardContext(Map.of()).toMap());
		this.store.save(snapshot);
		PendingToolCall createTask = new PendingToolCall();
		createTask.setToolCallId("call-create");
		createTask.setName(RunContextRefresher.TOOL_CREATE_TASK);
		createTask.setKind(PendingToolCall.KIND_CONFIRM);
		createTask.setStatus(PendingToolCall.EXECUTED);
		createTask.setOutcome(ToolOutcome.OK.wire());
		createTask.setExecuted(true);
		createTask.setResultText("已创建导出任务 #" + TASK_ID + "（当前步骤：SELECT_DEFS）");
		this.store.appendLedger(RUN_ID, createTask, createTask.getResultText());
	}

	private static AiContext wizardContext(Map<String, Object> extra) {
		Map<String, Object> pageFacts = new LinkedHashMap<>();
		pageFacts.put("pageId", "export");
		pageFacts.put("selectionSynced", true);
		pageFacts.putAll(extra);
		return AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", pageFacts);
	}

	private static PendingToolCall navigateTo(long taskId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-navigate");
		pending.setName(RunContextRefresher.TOOL_NAVIGATE);
		pending.setType("function");
		pending.setArguments("{\"page\":\"export\",\"taskId\":" + taskId + "}");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.FRONTEND_RESULT);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("前端已执行：navigate_to");
		return pending;
	}

}
