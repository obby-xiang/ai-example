package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 结构化 {@code create_task(defCodes=…)} 的候选配置项：只写进运行上下文，既不落任务条目，
 * 也足以让宿主/模型的选择表单被"已知槽位"零副作用拒绝。
 *
 * <p>锁两半（同一用例，两半必须同时在）：
 * <ol>
 * <li>带 {@code defCodes} ⇒ {@code RunContextRefresher} 写入候选（{@code extra.taskSlots} 有 defCodes），
 *     宿主配置选择卡只预选该候选；模型 {@code generative_form(SELECT_DEFINITIONS)} 不下发。</li>
 * <li>不带 {@code defCodes} ⇒ 没有候选，宿主选择卡仍默认全选。</li>
 * </ol>
 *
 * <p><b>证红</b>：删掉 {@code RunContextRefresher#applyCreateTask} 里的
 * {@code applyCreateTaskDefCodes(base, settled)} 调用（旧路径：参数被丢弃）⇒ 第 1 半红；
 * 让它无条件写候选 ⇒ 第 2 半红。
 */
class CreateTaskDefCodesSlotTest {

	private static final long TASK_ID = 7L;

	private static final String SELECT_DEFINITIONS_FORM = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\","
			+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
			+ "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"}]}]}}";

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final TaskService taskService = mock(TaskService.class);

	private final RunContextRefresher refresher = new RunContextRefresher(this.taskService);

	private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of());

	@Test
	void defCodesFromCreateTaskBecomeSlotFactsAndOnlyThenBlockTheSelectionForm() {
		when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(
				task(TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE)));

		// ── 上半：用户本轮明确"货币字典" ⇒ 模型在 create_task 里给出结构化候选 ──
		AiContext withDefs = this.refresher.next(null, AiContext.empty(),
				settledCreateTask("{\"defCodes\":[\"CURRENCY\"]}")).orElseThrow();

		assertThat(TaskSlots.fromExtra(withDefs.getExtra()).defCodes())
			.as("create_task 的结构化 defCodes 必须成为槽位候选").containsExactly("CURRENCY");
		assertThat(withDefs.getExtra().get(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES))
			.as("候选同时以服务端键留存，供后续重算槽位").isEqualTo(java.util.List.of("CURRENCY"));

		FrontendToolGuard.Verdict blocked = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				SELECT_DEFINITIONS_FORM, withDefs);
		assertThat(blocked.accepted()).as("已知配置不再允许下发重复选择表单").isFalse();
		assertThat(blocked.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
		assertThat(blocked.render()).contains("CURRENCY").contains("宿主的配置选择卡");

		// ── 下半：用户没提配置 ⇒ 没有候选，表单照常可用（宿主只弹一次） ──
		AiContext withoutDefs = this.refresher.next(null, AiContext.empty(),
				settledCreateTask("{}")).orElseThrow();

		assertThat(TaskSlots.fromExtra(withoutDefs.getExtra()).hasDefCodes())
			.as("未传 defCodes 时不得凭空产生候选").isFalse();
		assertThat(this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, SELECT_DEFINITIONS_FORM, withoutDefs)
			.accepted()).as("配置选择只由宿主选择卡收集，模型表单不下发").isFalse();
	}

	@Test
	void createTaskCandidatesDoNotOverridePersistedExplicitEmptySelection() {
		Task persisted = task(TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE);
		persisted.setSettingsJson("{\"selectionInitialized\":true}");
		when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(persisted));
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("EXPORT", List.of(), false, true).toMap());
		AiContext current = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", extra);

		AiContext next = this.refresher.next(null, current,
				settledCreateTask("{\"defCodes\":[\"CURRENCY\"]}")).orElseThrow();

		TaskSlots slots = TaskSlots.fromExtra(next.getExtra());
		assertThat(slots.defCodes()).as("an explicitly persisted empty selection wins over new candidates").isEmpty();
		assertThat(slots.selectionInitialized()).isTrue();
	}

	@Test
	void createTaskCandidatesDoNotOverridePersistedItems() {
		Task persisted = task(TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE);
		com.example.configmgr.task.entity.TaskItem item = new com.example.configmgr.task.entity.TaskItem();
		item.setTaskId(TASK_ID);
		item.setDefCode("CURRENCY");
		persisted.getItems().add(item);
		when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(persisted));
		AiContext current = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

		AiContext next = this.refresher.next(null, current,
				settledCreateTask("{\"defCodes\":[\"ROLE_DICT\"]}")).orElseThrow();

		assertThat(TaskSlots.fromExtra(next.getExtra()).defCodes())
				.as("persisted task items must not be replaced by the new candidate slots").isEmpty();
		assertThat(next.getExtra().get(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES))
				.as("the candidate is still recorded as a server-side fact").isEqualTo(List.of("ROLE_DICT"));
	}

	@Test
	void nonArrayDefCodesStillCountAsPresentEmptyRequest() {
		when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(
				task(TASK_ID, Task.TaskType.EXPORT, "SELECT_DEFS", Task.TaskStatus.ACTIVE)));

		AiContext absent = this.refresher.next(null, AiContext.empty(), settledCreateTask("{}")).orElseThrow();
		AiContext nonArray = this.refresher.next(null, AiContext.empty(),
				settledCreateTask("{\"defCodes\":\"CURRENCY\"}")).orElseThrow();

		assertThat(absent.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES);
		assertThat(nonArray.getExtra()).containsEntry(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES, List.of());
	}

	private static PendingToolCall settledCreateTask(String arguments) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-create-1");
		pending.setName(RunContextRefresher.TOOL_CREATE_TASK);
		pending.setArguments(arguments);
		pending.setCreatedTaskId(TASK_ID);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("已创建导出任务 #" + TASK_ID + "（标题：导出任务，当前步骤：SELECT_DEFS）");
		return pending;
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

}
