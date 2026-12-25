package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 宿主确定性定义选择表单：<b>新任务 + 停在选择步骤 + 配置未知</b> ⇒ 宿主自己挂起一张平铺多选表单。
 *
 * <h2>被钉住的缺陷</h2>
 * 过去这一步完全交给模型自由决定：同一现场下它可能写成文字反问（"请告诉我导出哪个配置"），
 * 也可能自己拼一份层级 options 的表单。用户口径是<b>确定性的</b>：新建任务 → 上下文到达选择步骤 →
 * 配置未知 ⇒ 宿主直接挂起 {@code purpose=SELECT_DEFINITIONS} 的平铺多选，选项来自
 * {@code DefinitionCatalog}（{@code value=defCode}、{@code label=定义名称}），不需要
 * {@code dependsOn} / 层级，也不需要模型先 {@code list_config_defs}。
 *
 * <h2>本用例锁的口径</h2>
 * <ol>
 * <li>新建或既有任务 + 页/步骤是 {@code export}/{@code SELECT_DEFS} 时挂起；导航是否成功、导航到哪都不参与判定
 * （前端导航有等待上限，瞬时边等不到时表单仍须出现）；</li>
 * <li>已知配置（槽位里有 defCodes）作为可编辑表单的预填值，不再绕过人工核对；</li>
 * <li>目录为空/读取失败 ⇒ <b>不生成空表单</b>（走既有失败恢复，模型侧照旧）；目录超过固定筛选下拉的
 * {@link FormOptionSource#MAX_SOURCE_OPTIONS} 预算时仍下发完整目录（选择卡不受该预算截断）；</li>
 * <li>表单正文与回灌值走同一份白名单规则（{@link GenerativeFormRules}），与闸门逐条对账 ——
 * 本批不新增表单框架，也不新增中断路径。</li>
 * <li>选择成功后由宿主持久化并直接生成筛选启动卡；保存失败时不生成筛选启动卡。</li>
 * </ol>
 */
class DefinitionSelectionFormTest {

	private static final String RUN_ID = "run-def-form";

	private static final String OTHER_RUN_ID = "run-def-form-other";

	private static final long TASK_ID = 42L;

	private final RunStore store = mock(RunStore.class);

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	private final List<SlotDefinition> catalogEntries = new ArrayList<>(List.of(
			new SlotDefinition("CURRENCY", "币种", List.of()),
			new SlotDefinition("FX_RATE", "汇率", List.of())));

	private final DefinitionCatalog catalog = () -> new ArrayList<>(this.catalogEntries);

	private DefinitionSelectionForm form;

	private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of());

	@BeforeEach
	void setUp() {
		this.properties.getPark().setEnabled(true);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
		when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
		when(this.store.instanceId()).thenReturn("test-instance");
		when(this.store.ledger(RUN_ID)).thenReturn(List.of(createTaskRecord(TASK_ID)));
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of());
		this.form = new DefinitionSelectionForm(this.store, this.registry, this.gate, this.codec, this.properties,
				this.catalog);
	}

	// ── ① 新任务 + 未知配置：必出平铺多选 ──────────────────────────────────

	@Test
	void exportCreateWithOpenWizardFalseStillParksRequiredNavigation() {
		Map<String, Object> createRecord = createTaskRecord(TASK_ID);
		createRecord.put(PendingToolCall.CREATED_TASK_ID, TASK_ID);
		when(this.store.ledger(RUN_ID)).thenReturn(List.of(createRecord));
		PendingToolCall created = new PendingToolCall();
		created.setToolCallId("call-create-export");
		created.setName(RunContextRefresher.TOOL_CREATE_TASK);
		created.setKind(PendingToolCall.KIND_CONFIRM);
		created.setStatus(PendingToolCall.EXECUTED);
		created.setOutcome(ToolOutcome.OK.wire());
		created.setArguments("{\"type\":\"EXPORT\",\"openWizard\":false}");
		created.setCreatedTaskId(TASK_ID);

		boolean parked = this.form.hasParkedNavigateIfDue(RUN_ID,
				AiContext.of("tasks", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()),
				List.of(created), history());

		assertThat(parked).isTrue();
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), captor.capture(), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
		PendingToolCall navigation = captor.getValue().getFirst();
		assertThat(navigation.getToolCallId()).isEqualTo("host-nav-" + RUN_ID + "-" + TASK_ID);
		assertThat(navigation.getName()).isEqualTo(RunContextRefresher.TOOL_NAVIGATE);
		assertThat(navigation.getArguments()).isEqualTo("{\"page\":\"export\",\"taskId\":\"42\"}");
	}

	@Test
	void parksFlatMultiSelectFormAfterCreatingAndNavigatingToTheNewTask() {
		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).as("新任务 + 导航成功 + 配置未知 ⇒ 宿主必须自己挂起表单").isTrue();

		PendingToolCall pending = capturedPending();
		assertThat(pending.getName()).isEqualTo(GenerativeFormRules.TOOL_NAME);
		assertThat(pending.getKind()).isEqualTo(PendingToolCall.KIND_FRONTEND);
		assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
		// 同一 run 的同一个任务只会挂起一张宿主表单（toolCallId 由 runId+任务号决定，重导航不重弹）
		assertThat(pending.getToolCallId()).isEqualTo(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID));

		JsonNode arguments = parse(pending.getArguments());
		JsonNode form = arguments.path("form");
		assertThat(form.path("purpose").asText()).isEqualTo(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
		assertThat(form.has("scenario")).isFalse();
		JsonNode fields = form.path("fields");
		assertThat(fields).hasSize(1);
		JsonNode field = fields.get(0);
		assertThat(field.path("key").asText()).isEqualTo(DefinitionSelectionForm.FIELD_KEY);
		assertThat(field.path("type").asText()).isEqualTo("multi_select");
		assertThat(field.path("required").asBoolean()).isTrue();
		// 平铺多选：直接是配置项；未指定时默认全选，用户仍可调整
		assertThat(field.has("optionsFrom")).isFalse();
		assertThat(field.path("defaultValue")).hasSize(2);
		assertThat(field.path("defaultValue").get(0).asText()).isEqualTo("CURRENCY");
		assertThat(field.path("defaultValue").get(1).asText()).isEqualTo("FX_RATE");
		assertThat(field.path("options")).hasSize(2);
		assertThat(field.path("options").get(0).path("value").asText()).isEqualTo("CURRENCY");
		assertThat(field.path("options").get(0).path("label").asText()).isEqualTo("币种");
		assertThat(field.path("options").get(1).path("value").asText()).isEqualTo("FX_RATE");
		assertThat(field.path("options").get(1).path("label").asText()).isEqualTo("汇率");

		// 走既有挂起面：先外置挂起态，再发 suspended + 请求帧（前端据此渲染既有表单卡）
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), eq(List.of(pending)), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
		verify(this.emitter).suspended(eq(List.of(pending)), anyString(), anyString(), anyString());
		verify(this.gate).publishRequestsForParkedBatch(RUN_ID, List.of(pending));
	}

	@Test
	void generatedFormPassesTheSameWhitelistRulesAsTheGate() {
		this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());
		PendingToolCall pending = capturedPending();

		// 宿主表单与模型表单共用同一份 schema 白名单（宿主写坏同样拒绝下发）
		assertThat(GenerativeFormRules.argumentReasons(parse(pending.getArguments()))).isEmpty();
		String result = "{\"defCodes\":[\"CURRENCY\",\"FX_RATE\"],\"definitionDisplaySnapshot\":["
				+ "{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true},"
				+ "{\"code\":\"FX_RATE\",\"name\":\"汇率\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true}]}";
		assertThat(GenerativeFormRules.resultReasons(parse(pending.getArguments()).path("form"), parse(result)))
			.isEmpty();
		assertThat(this.guard.inspectResult(RUN_ID, pending.getToolCallId(), pending.getArguments(), result)
			.accepted()).isTrue();
	}

	// ── ② 已知配置保留为可编辑预填 ──────────────────────────────────────────

	@Test
	void knownConfigPrefillsTheEditableForm() {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY")).toMap());
		extra.put("pageId", "export");
		extra.put("selectionSynced", true);

		Optional<String> arguments = this.form.argumentsIfDue(RUN_ID, selectionStepContext(extra),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)));

		assertThat(arguments).isPresent();
		JsonNode field = parse(arguments.orElseThrow()).path("form").path("fields").get(0);
		assertThat(field.path("defaultValue")).hasSize(1);
		assertThat(field.path("defaultValue").get(0).asText()).isEqualTo("CURRENCY");
	}

	@Test
	void unavailableSlotsNeverPopANewSelectionForm() {
		Map<String, Object> created = createTaskRecord(TASK_ID);
		created.put(PendingToolCall.CREATED_TASK_ID, TASK_ID);
		when(this.store.ledger(RUN_ID)).thenReturn(List.of(created));
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, Map.of("taskType", "EXPORT", "unavailable", true));
		extra.put("pageId", "export");
		extra.put("selectionSynced", true);
		Map<String, Object> available = new LinkedHashMap<>(extra);
		available.put(TaskSlots.EXTRA_KEY, Map.of("taskType", "EXPORT"));

		assertThat(this.form.argumentsIfDue(RUN_ID, selectionStepContext(available),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK))))
			.as("对照：正常缺失配置会生成选择表参数")
			.isPresent();
		assertThat(this.form.argumentsIfDue(RUN_ID, selectionStepContext(extra),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK))))
			.as("读取不可用不是配置缺失，宿主不得据此生成新表")
			.isEmpty();
	}

	@Test
	void corruptSettingsJsonNeverPopsTheDefaultSelectAllForm() {
		TaskService taskService = mock(TaskService.class);
		Task task = new Task();
		task.setId(TASK_ID);
		task.setType(Task.TaskType.EXPORT);
		task.setCurrentStep("SELECT_DEFS");
		task.setStatus(Task.TaskStatus.ACTIVE);
		task.setSettingsJson("{\"selectionInitialized\":");
		when(taskService.findById(any())).thenReturn(task);
		AiContext enriched = new TaskSlotResolver(taskService).enrich(selectionStepContext(Map.of()));

		Optional<String> arguments = this.form.argumentsIfDue(RUN_ID, enriched,
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)));

		assertThat(TaskSlotResolver.hasPersistedSelection(task)).isFalse();
		assertThat(TaskSlots.fromExtra(enriched.getExtra()).isUnavailable()).isTrue();
		assertThat(arguments).as("损坏配置必须失败关闭，不得按默认全选生成选择表").isEmpty();
	}

	@Test
	void acceptedModelSelectionFormDoesNotSkipHostSelectionCard() {		PendingToolCall modelForm = entry("call-own-form", GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.OK);
		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK), modelForm), history());

		assertThat(parked).as("模型自己的表单不是宿主选择卡 ⇒ 宿主仍必须挂出可编辑的选择卡").isTrue();
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), any(), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
	}

	@Test
	void optionsKeepTheCatalogOrderAndFallBackToTheCodeWhenTheNameIsBlank() {
		this.catalogEntries.clear();
		this.catalogEntries.add(new SlotDefinition("ROLE_DICT", "角色字典", List.of()));
		this.catalogEntries.add(new SlotDefinition("CURRENCY", "   ", List.of()));
		this.catalogEntries.add(new SlotDefinition("FX_RATE", "汇率", List.of()));

		this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		JsonNode options = parse(capturedPending().getArguments()).path("form").path("fields").get(0)
			.path("options");
		assertThat(options.findValuesAsText("value")).as("选项顺序 = 目录顺序（用户按目录认项）")
			.containsExactly("ROLE_DICT", "CURRENCY", "FX_RATE");
		assertThat(options.findValuesAsText("label")).as("名称为空时回落编码，不留空标签")
			.containsExactly("角色字典", "CURRENCY", "汇率");
	}

	@Test
	void importWizardNeverPopsTheSelectionForm() {
		// 导入向导的首步是 UPLOAD（没有"选择配置项"这一步），因此这里不该有宿主表单
		AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", Map.of());

		boolean parked = this.form.hasParkedIfDue(RUN_ID, context,
				List.of(entry("call-navigate", RunContextRefresher.TOOL_NAVIGATE,
						"{\"page\":\"import\",\"taskId\":" + TASK_ID + "}", PendingToolCall.KIND_FRONTEND,
						ToolOutcome.OK)), history());

		assertThat(parked).isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	// ── ③ 权威状态判据：导航边不参与；普通浏览 / 别的页面 / 别的步骤 / 别的任务不弹 ──

	@Test
	void existingTaskWithSyncedSelectionStepPopsThePrefilledForm() {
		when(this.store.ledger(RUN_ID)).thenReturn(List.of());
		Map<String, Object> extra = knownConfig();
		extra.put("pageId", "export");
		extra.put("selectionSynced", true);

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(extra), List.of(), history());

		assertThat(parked).as("既有任务停在已同步的选择步骤 ⇒ 宿主也应弹表单").isTrue();
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), captor.capture(), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
		PendingToolCall pending = captor.getValue().get(0);
		assertThat(pending.getToolCallId()).isEqualTo("host-def-form-" + RUN_ID + "-" + TASK_ID);
		JsonNode field = parse(pending.getArguments()).path("form").path("fields").get(0);
		assertThat(field.path("defaultValue")).hasSize(1);
		assertThat(field.path("defaultValue").get(0).asText()).isEqualTo("CURRENCY");
	}

	@Test
	void navigationTargetIsNotPartOfTheStateCriterion() {
		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(7L, ToolOutcome.OK)), history());

		assertThat(parked).as("判据看权威上下文（page/taskId/step），导航到哪个任务不参与判定").isTrue();
		assertThat(capturedPending().getToolCallId()).isEqualTo(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID));
	}

	@Test
	void failedNavigationStillPopsTheFormWhenPageTaskAndStepMatch() {
		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.FAILED)), history());

		assertThat(parked).as("page/taskId/step 满足 + 配置未知 ⇒ 导航 failed 也必须发表单").isTrue();
		JsonNode form = parse(capturedPending().getArguments()).path("form");
		assertThat(form.path("purpose").asText()).isEqualTo(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
		assertThat(form.path("fields")).hasSize(1);
		assertThat(form.path("fields").get(0).path("key").asText()).isEqualTo(DefinitionSelectionForm.FIELD_KEY);
	}

	@Test
	void contextPointingAtAnExistingTaskAlsoPopsTheForm() {
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 7L, "ACTIVE", Map.of());

		boolean parked = this.form.hasParkedIfDue(RUN_ID, context, List.of(navigateTo(7L, ToolOutcome.OK)), history());

		assertThat(parked).as("既有任务停在选择步骤 ⇒ 宿主同样弹表单（k 卡按上下文任务号去重）").isTrue();
		assertThat(capturedPending().getToolCallId()).isEqualTo(DefinitionSelectionForm.toolCallId(RUN_ID, 7L));
	}

	@Test
	void selectionStepOnAnotherPageNeverPopsTheForm() {
		AiContext context = AiContext.of("tasks", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

		boolean parked = this.form.hasParkedIfDue(RUN_ID, context, List.of(navigateTo(TASK_ID, ToolOutcome.OK)),
				history());

		assertThat(parked).isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void stepPastSelectionNeverPopsTheForm() {
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, "ACTIVE", Map.of());

		boolean parked = this.form.hasParkedIfDue(RUN_ID, context, List.of(navigateTo(TASK_ID, ToolOutcome.OK)),
				history());

		assertThat(parked).isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void theSameTaskNeverPopsASecondForm() {
		PendingToolCall already = entry(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID),
				GenerativeFormRules.TOOL_NAME, "{}", PendingToolCall.KIND_FRONTEND, null);
		already.setHostIssued(true);
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(already));

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).as("同一 run 的同一任务已挂过宿主表单 ⇒ 不重复挂起").isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void parkDisabledNeverPopsTheForm() {
		this.properties.getPark().setEnabled(false);

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).as("非 park 装配（阻塞式等待）不引入新中断路径").isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void optionLabelsTrimThenTruncateOnlyAtGraphemeBoundaries() {
		String surrogate = "a".repeat(99) + "😀tail";
		String combining = "a".repeat(99) + "e\u0301tail";
		String zwj = "a".repeat(95) + "👨‍👩‍👧‍👦tail";
		String exactLimit = "b".repeat(98) + "😀tail";
		this.catalogEntries.clear();
		this.catalogEntries.add(new SlotDefinition("SURROGATE", "  " + surrogate + "  ", List.of()));
		this.catalogEntries.add(new SlotDefinition("COMBINING", combining, List.of()));
		this.catalogEntries.add(new SlotDefinition("ZWJ", zwj, List.of()));
		this.catalogEntries.add(new SlotDefinition("EXACT", exactLimit, List.of()));

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).isTrue();
		JsonNode options = parse(capturedPending().getArguments()).path("form").path("fields").get(0)
			.path("options");
		List<String> labels = options.findValuesAsText("label");
		assertThat(labels).containsExactly(
			"a".repeat(99),
			"a".repeat(99),
			"a".repeat(95),
			"b".repeat(98) + "😀");
		assertThat(labels).allSatisfy(label ->
			assertThat(label.length()).isLessThanOrEqualTo(GenerativeFormRules.MAX_OPTION_TEXT_CHARS));
	}

	// ── ④ 目录空 / 读取失败 / 超上限：不得生成空表单 ─────────────────────────

	@Test
	void emptyCatalogNeverProducesAnEmptyForm() {
		this.catalogEntries.clear();

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).as("目录为空 ⇒ 不生成空表单（走既有失败恢复）").isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void catalogReadFailureNeverProducesAnEmptyForm() {
		this.form = new DefinitionSelectionForm(this.store, this.registry, this.gate, this.codec, this.properties,
				() -> {
					throw new IllegalStateException("catalog down");
				});

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).as("目录读取失败 ⇒ 不生成空表单").isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void catalogBeyondTheFixedFilterOptionLimitStillProducesTheFullForm() {
		this.catalogEntries.clear();
		for (int i = 0; i < FormOptionSource.MAX_SOURCE_OPTIONS + 10; i++) {
			this.catalogEntries.add(new SlotDefinition("DEF_" + i, "定义 " + i, List.of()));
		}

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).as("选择表单承载完整目录，不按固定筛选下拉的 50 项预算截断").isTrue();
		JsonNode field = parse(capturedPending().getArguments()).path("form").path("fields").get(0);
		assertThat(field.path("options")).hasSize(FormOptionSource.MAX_SOURCE_OPTIONS + 10);
		assertThat(field.path("defaultValue")).hasSize(FormOptionSource.MAX_SOURCE_OPTIONS + 10);
	}

	// ── ⑤ 挂起写失败：不留"看不见的待决条目"（否则续跑会被 PENDING_UNRESOLVED 卡死） ──

	@Test
	void parkWriteFailureConvergesTheEntryInsteadOfLeavingItPending() {
		org.mockito.Mockito.doThrow(new IllegalStateException("redis down")).when(this.store)
			.saveSuspended(anyString(), any(), any(), any(), any(), any(), any());

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history());

		assertThat(parked).isFalse();
		ArgumentCaptor<PendingToolCall> converged = ArgumentCaptor.forClass(PendingToolCall.class);
		verify(this.store).putPending(eq(RUN_ID), converged.capture());
		assertThat(converged.getValue().getStatus()).as("收敛成终态：不再以 PENDING 挡住续跑").isEqualTo(
				PendingToolCall.BLOCKED);
		assertThat(converged.getValue().isExecuted()).isFalse();
		// 没有挂起，就没有任何"卡已下发"的帧
		verify(this.emitter, never()).suspended(any(), anyString(), anyString(), anyString());
		verifyNoInteractions(this.gate);
	}

	// ── ⑥ 模型表单不冒充宿主选择卡 ──────────────────────────────────────────

	@Test
	void rejectedModelSelectionFormDoesNotSkipHostSelectionCard() {
		PendingToolCall modelForm = entry("call-model-select", GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.REJECTED);

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()), List.of(modelForm), history());

		assertThat(parked).isTrue();
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), captor.capture(), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
		assertThat(captor.getValue()).singleElement().satisfies(
				pending -> assertThat(pending.getToolCallId()).isEqualTo("host-def-form-" + RUN_ID + "-" + TASK_ID));
	}

	@Test
	void modelFormInSameBatchDoesNotSkipHostSelectionCard() {
		PendingToolCall modelForm = entry("call-model-form", GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.OK);

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()), List.of(modelForm), history());

		assertThat(parked).isTrue();
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), captor.capture(), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
		assertThat(captor.getValue()).singleElement().satisfies(
				pending -> assertThat(pending.getToolCallId()).isEqualTo("host-def-form-" + RUN_ID + "-" + TASK_ID));
	}

	@Test
	void modelFormSquattingHostIdOkStillPopsHostSelectionCard() {
		PendingToolCall squat = entry(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID), GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.OK);

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()), List.of(squat), history());

		assertThat(parked).as("模型伪造宿主 ID 但无宿主来源事实 ⇒ 不得冒充宿主卡").isTrue();
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), any(), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
	}

	@Test
	void modelFormSquattingHostIdAndRejectedStillPopsHostSelectionCard() {
		PendingToolCall squat = entry(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID), GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.REJECTED);

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()), List.of(squat), history());

		assertThat(parked).as("模型伪造宿主 ID 且被拒 ⇒ 宿主卡仍必须挂出").isTrue();
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), any(), any(), eq(this.codec),
				org.mockito.ArgumentMatchers.isNull());
	}

	@Test
	void realHostFormWithResolvedOkDoesNotPopASecondCard() {
		PendingToolCall host = entry(DefinitionSelectionForm.toolCallId(RUN_ID, TASK_ID), GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.OK);
		host.setHostIssued(true);

		boolean parked = this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()), List.of(host), history());

		assertThat(parked).as("真实宿主卡已成功结算 ⇒ 不重复挂卡").isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void modelFormOkOnInitializedTaskSavesOnceWithoutHostCard() {
		PendingToolCall modelForm = submittedForm(List.of("CURRENCY"));
		modelForm.setToolCallId("call-model-form");
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		when(exportStartForm.parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
				eq(List.of("CURRENCY")), any())).thenReturn(ExportStartForm.ParkResult.PARKED);
		this.form.setExportStartForm(exportStartForm);

		assertThat(this.form.hasParkedIfDue(RUN_ID, selectionStepContext(initializedSelection()),
				List.of(modelForm), history())).as("模型选择卡已结算 ⇒ 宿主不补第二张选择卡").isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());

		assertThat(this.form.hasParkedSelectDefinitionsIfDue(RUN_ID, selectionStepContext(initializedSelection()),
				List.of(modelForm), history())).isTrue();
		verify(exportStartForm, times(1)).parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
				eq(List.of("CURRENCY")), any());
	}

	@Test
	void cancelledModelFormDoesNotReissueOrSave() {
		PendingToolCall modelForm = submittedForm(List.of("CURRENCY"));
		modelForm.setToolCallId("call-model-cancel");
		modelForm.setStatus(PendingToolCall.FRONTEND_CANCELLED);
		modelForm.setOutcome(ToolOutcome.CANCELLED.wire());
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		this.form.setExportStartForm(exportStartForm);

		assertThat(this.form.hasParkedIfDue(RUN_ID, selectionStepContext(initializedSelection()),
				List.of(modelForm), history())).isFalse();
		assertThat(this.form.hasParkedSelectDefinitionsIfDue(RUN_ID, selectionStepContext(initializedSelection()),
				List.of(modelForm), history())).isFalse();
		verifyNoInteractions(exportStartForm);
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void rejectedModelFormDoesNotReissueOrSave() {
		PendingToolCall modelForm = submittedForm(List.of("CURRENCY"));
		modelForm.setToolCallId("call-model-reject");
		modelForm.setOutcome(ToolOutcome.REJECTED.wire());
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		this.form.setExportStartForm(exportStartForm);

		assertThat(this.form.hasParkedIfDue(RUN_ID, selectionStepContext(initializedSelection()),
				List.of(modelForm), history())).isFalse();
		assertThat(this.form.hasParkedSelectDefinitionsIfDue(RUN_ID, selectionStepContext(initializedSelection()),
				List.of(modelForm), history())).isFalse();
		verifyNoInteractions(exportStartForm);
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void modelFormWithoutRealFrontendOkDoesNotSave() {
		PendingToolCall modelForm = submittedForm(List.of("CURRENCY"));
		modelForm.setToolCallId("call-model-executed");
		modelForm.setStatus(PendingToolCall.EXECUTED);
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		this.form.setExportStartForm(exportStartForm);

		assertThat(this.form.hasParkedSelectDefinitionsIfDue(RUN_ID, selectionStepContext(initializedSelection()),
				List.of(modelForm), history())).isFalse();
		verifyNoInteractions(exportStartForm);
	}

	// ── ⑥ 提交值直接保存：不读旧槽位，空值/保存失败不出筛选卡 ────────────────

	@Test
	void submittedValuesWinOverContextSlotsAndParkLaunch() {
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		when(exportStartForm.parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
				eq(List.of("FX_RATE")), any())).thenReturn(ExportStartForm.ParkResult.PARKED);
		this.form.setExportStartForm(exportStartForm);

		boolean parked = this.form.hasParkedSelectDefinitionsIfDue(RUN_ID,
				selectionStepContext(knownConfig()), List.of(submittedForm(List.of("FX_RATE"))), history());

		assertThat(parked).isTrue();
		verify(exportStartForm).parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
				eq(List.of("FX_RATE")), any());
	}

	@Test
	void emptySubmittedValuesAreNotSaved() {
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		this.form.setExportStartForm(exportStartForm);

		boolean parked = this.form.hasParkedSelectDefinitionsIfDue(RUN_ID,
				selectionStepContext(knownConfig()), List.of(submittedForm(List.of())), history());

		assertThat(parked).isFalse();
		verifyNoInteractions(exportStartForm);
	}

	@Test
	void absentSubmittedFormLeavesSelectionUntouched() {
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		this.form.setExportStartForm(exportStartForm);

		boolean parked = this.form.hasParkedSelectDefinitionsIfDue(RUN_ID,
				selectionStepContext(knownConfig()), List.of(), history());

		assertThat(parked).isFalse();
		verifyNoInteractions(exportStartForm);
	}

	@Test
	void malformedSubmittedValuesAreNotSaved() {
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		this.form.setExportStartForm(exportStartForm);

		for (List<String> codes : List.of(List.of("FX_RATE", "FX_RATE"), List.of("FX_RATE", " "))) {
			boolean parked = this.form.hasParkedSelectDefinitionsIfDue(RUN_ID,
					selectionStepContext(knownConfig()), List.of(submittedForm(codes)), history());
			assertThat(parked).as("非法提交值不得保存: %s", codes).isFalse();
		}
		verifyNoInteractions(exportStartForm);
	}

	@Test
	void saveFailurePropagatesFromSubmittedSelection() {
		ExportStartForm exportStartForm = mock(ExportStartForm.class);
		when(exportStartForm.parkAfterSubmittedSelection(anyString(), any(AiContext.class), any(), any()))
				.thenThrow(new IllegalStateException("save failed"));
		this.form.setExportStartForm(exportStartForm);

		assertThatThrownBy(() -> this.form.hasParkedSelectDefinitionsIfDue(RUN_ID,
				selectionStepContext(knownConfig()), List.of(submittedForm(List.of("FX_RATE"))), history()))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("save failed");
	}

	// ── ⑦ 宿主 ID 的 run 归属（跨 run 不同、同 run 稳定） ─────────────────────

	@Test
	void runScopedSelectionFormIdIsStableWithinRunAndDifferentAcrossRuns() {
		stubRun(OTHER_RUN_ID);

		assertThat(this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history())).isTrue();
		assertThat(this.form.hasParkedIfDue(OTHER_RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history())).isTrue();

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.store, times(2)).saveSuspended(anyString(), any(), any(), captor.capture(), any(), any(), any());
		List<String> ids = captor.getAllValues().stream()
			.map(pendings -> pendings.getFirst().getToolCallId())
			.toList();
		assertThat(ids).containsExactly("host-def-form-" + RUN_ID + "-" + TASK_ID,
				"host-def-form-" + OTHER_RUN_ID + "-" + TASK_ID);
	}

	@Test
	void secondParkInTheSameRunIsSuppressedByItsOwnRunScopedId() {
		PendingToolCall already = entry("host-def-form-" + RUN_ID + "-" + TASK_ID,
				GenerativeFormRules.TOOL_NAME, "{}", PendingToolCall.KIND_FRONTEND, null);
		already.setHostIssued(true);
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(already));

		assertThat(this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()),
				List.of(navigateTo(TASK_ID, ToolOutcome.OK)), history())).isFalse();
		verify(this.store, never()).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void priorRunHostFormSettlementDoesNotSuppressCurrentRunCard() {
		PendingToolCall priorHost = entry("host-def-form-" + OTHER_RUN_ID + "-" + TASK_ID,
				GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.OK);
		priorHost.setHostIssued(true);

		assertThat(this.form.hasParkedIfDue(RUN_ID, selectionStepContext(Map.of()), List.of(priorHost), history()))
			.isTrue();
		assertThat(capturedPending().getToolCallId()).isEqualTo("host-def-form-" + RUN_ID + "-" + TASK_ID);
	}

	@Test
	void navigationIdsAreRunScopedAndTheRetryFiresAtMostOnce() {
		Map<String, Object> createRecord = createTaskRecord(TASK_ID);
		createRecord.put(PendingToolCall.CREATED_TASK_ID, TASK_ID);
		when(this.store.ledger(RUN_ID)).thenReturn(List.of(createRecord));

		assertThat(this.form.hasParkedNavigateIfDue(RUN_ID,
				AiContext.of("tasks", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()),
				List.of(createdTask()), history())).isTrue();
		assertThat(capturedPending().getToolCallId()).isEqualTo("host-nav-" + RUN_ID + "-" + TASK_ID);

		PendingToolCall firstFailed = entry("host-nav-" + RUN_ID + "-" + TASK_ID,
				RunContextRefresher.TOOL_NAVIGATE, "{\"page\":\"export\",\"taskId\":" + TASK_ID + "}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.FAILED);
		assertThat(this.form.hasParkedNavigateIfDue(RUN_ID,
				AiContext.of("tasks", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()),
				List.of(firstFailed), history())).isTrue();

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.store, times(2)).saveSuspended(anyString(), any(), any(), captor.capture(), any(), any(), any());
		assertThat(captor.getAllValues().get(1).getFirst().getToolCallId())
			.isEqualTo("host-nav-" + RUN_ID + "-" + TASK_ID + "-r2");

		PendingToolCall retryFailed = entry("host-nav-" + RUN_ID + "-" + TASK_ID + "-r2",
				RunContextRefresher.TOOL_NAVIGATE, "{\"page\":\"export\",\"taskId\":" + TASK_ID + "}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.FAILED);
		assertThat(this.form.hasParkedNavigateIfDue(RUN_ID,
				AiContext.of("tasks", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()),
				List.of(retryFailed), history())).isFalse();
		verify(this.store, times(2)).saveSuspended(anyString(), any(), any(), any(), any(), any(), any());
	}

	/** context.taskId 为 null/不匹配/匹配：createdTaskId 前置非空不变，导航结论分别为 false/false/true。 */
	@Test
	void navigationDecisionIsUnchangedForNullMismatchedAndMatchingContextTask() {
		Map<String, Object> createRecord = createTaskRecord(TASK_ID);
		createRecord.put(PendingToolCall.CREATED_TASK_ID, TASK_ID);
		when(this.store.ledger(RUN_ID)).thenReturn(List.of(createRecord));

		assertThat(this.form.hasParkedNavigateIfDue(RUN_ID,
				AiContext.of("tasks", "EXPORT", "SELECT_DEFS", null, "ACTIVE", Map.of()),
				List.of(createdTask()), history())).as("context 未绑定任务 ⇒ 不导航").isFalse();
		assertThat(this.form.hasParkedNavigateIfDue(RUN_ID,
				AiContext.of("tasks", "EXPORT", "SELECT_DEFS", TASK_ID + 1, "ACTIVE", Map.of()),
				List.of(createdTask()), history())).as("任务不匹配 ⇒ 不导航").isFalse();
		assertThat(this.form.hasParkedNavigateIfDue(RUN_ID,
				AiContext.of("tasks", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()),
				List.of(createdTask()), history())).as("任务匹配 ⇒ 导航").isTrue();
	}

	private static PendingToolCall submittedForm(List<String> codes) {
		PendingToolCall pending = entry("call-form", GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择\",\"fields\":[]}}",
				PendingToolCall.KIND_FRONTEND, ToolOutcome.OK);
		String joined = String.join(",", codes.stream().map(code -> "\"" + code + "\"").toList());
		pending.setResultText("{\"defCodes\":[" + joined + "]}");
		return pending;
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private PendingToolCall capturedPending() {
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<PendingToolCall>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.store).saveSuspended(eq(RUN_ID), org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.isNull(), captor.capture(),
				any(), eq(this.codec), org.mockito.ArgumentMatchers.isNull());
		assertThat(captor.getValue()).hasSize(1);
		return captor.getValue().get(0);
	}

	private static PendingToolCall createdTask() {
		PendingToolCall created = new PendingToolCall();
		created.setToolCallId("call-create");
		created.setName(RunContextRefresher.TOOL_CREATE_TASK);
		created.setKind(PendingToolCall.KIND_CONFIRM);
		created.setStatus(PendingToolCall.EXECUTED);
		created.setOutcome(ToolOutcome.OK.wire());
		created.setArguments("{\"type\":\"EXPORT\"}");
		created.setCreatedTaskId(TASK_ID);
		return created;
	}

	private void stubRun(String runId) {
		when(this.registry.of(runId)).thenReturn(this.emitter);
		when(this.store.runKey(runId)).thenReturn("ai:run:" + runId);
		when(this.store.pendingKey(runId)).thenReturn("ai:pending:" + runId);
		when(this.store.pendingsLenient(runId)).thenReturn(List.of());
	}

	private static List<Message> history() {
		return List.of(new UserMessage("帮我新建一个导出任务"));
	}

	private static AiContext selectionStepContext(Map<String, Object> extra) {
		return AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", extra);
	}

	/** 已落条目的已知配置（选择成功之后交棒上下文里应有的槽位）。 */
	private static Map<String, Object> knownConfig() {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY")).toMap());
		return extra;
	}

	private static Map<String, Object> initializedSelection() {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of("CURRENCY"), false, true).toMap());
		return extra;
	}

	private static Map<String, Object> createTaskRecord(long taskId) {
		Map<String, Object> record = new LinkedHashMap<>();
		record.put("name", RunContextRefresher.TOOL_CREATE_TASK);
		record.put("outcome", ToolOutcome.OK.wire());
		record.put("resultText", "已创建导出任务 #" + taskId + "（当前步骤：SELECT_DEFS）");
		return record;
	}

	private static PendingToolCall navigateTo(long taskId, ToolOutcome outcome) {
		return entry("call-navigate", RunContextRefresher.TOOL_NAVIGATE,
				"{\"page\":\"export\",\"taskId\":" + taskId + "}", PendingToolCall.KIND_FRONTEND, outcome);
	}

	private static PendingToolCall entry(String toolCallId, String name, String arguments, String kind,
			ToolOutcome outcome) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setType("function");
		pending.setArguments(arguments);
		pending.setKind(kind);
		pending.setStatus(PendingToolCall.FRONTEND_RESULT);
		pending.setOutcome(outcome == null ? null : outcome.wire());
		pending.setResultText("前端已执行：" + name);
		return pending;
	}

	private JsonNode parse(String json) {
		try {
			return this.mapper.readTree(json);
		}
		catch (Exception ex) {
			throw new IllegalStateException("表单入参不是合法 JSON：" + json, ex);
		}
	}

}
