package com.example.configmgr.ai.resultview;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 第二个迁移对象（设计稿 §7.1-④ 的首个<b>后端</b>工具）：{@code list_tasks} 的
 * {@code kind=table} 视图。
 *
 * <p>判据：
 * <ul>
 * <li>只认领 {@code list_tasks}，其余工具一律不认（缺视图 = 旧卡面）；</li>
 * <li>实时帧的行来自本次工具调用产生的结构化快照（不是把结果文本反解回来，也不再自行查库）；归档通道见下。</li>
 * <li>行数超过工具自身上限（20）⇒ {@code status=partial} + {@code meta.truncated}；</li>
 * <li>零任务 ⇒ {@code status=empty} + {@code empty.text}；</li>
 * <li>快照缺失或构造异常 ⇒ 返回 null（视图构造失败不能拖垮工具执行/帧）。</li>
 * </ul>
 */
class ListTasksResultViewProviderTest {

	@Test
	void supportsOnlyListTasks() {
		ToolResultViewProvider provider = provider();
		assertThat(provider.canSupport("list_tasks")).isTrue();
		assertThat(provider.canSupport("list_config_defs")).isFalse();
		assertThat(provider.canSupport(null)).isFalse();
	}

	@Test
	void buildsATableFromTheStructuredTaskList() {
		TaskService.TaskListSnapshot snapshot = new TaskService.TaskListSnapshot(2L, List.of(
				row(7L, Task.TaskType.EXPORT, "出口报关导出", "EXPORT", Task.TaskStatus.ACTIVE),
				row(8L, Task.TaskType.IMPORT, "进口报关导入", "IMPORT", Task.TaskStatus.COMPLETED)));

		ResultView view = provider().build("call-9", "list_tasks",
				"- #7 [EXPORT] 出口报关导出 步骤:EXPORT 状态:ACTIVE", snapshot);
		assertThat(view).isNotNull();
		Map<String, Object> map = view.toMap();
		assertThat(map).containsEntry("kind", "table")
				.containsEntry("status", "ok")
				.containsEntry("id", "rv-call-9");
		assertThat((List<?>) map.get("columns")).hasSize(5);
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> columns = (List<Map<String, Object>>) map.get("columns");
		assertThat(columns.getFirst()).as("任务 id 列必须是 STRING（Long 以十进制字符串展示）")
				.containsEntry("key", "id").containsEntry("type", "string");
		List<Map<String, Object>> rows = ResultViewTest.rowsOf(map);
		assertThat(rows).hasSize(2);
		assertThat(rows.getFirst()).containsEntry("id", 7L).containsEntry("type", "EXPORT")
				.containsEntry("title", "出口报关导出").containsEntry("step", "EXPORT")
				.containsEntry("status", "ACTIVE");
		@SuppressWarnings("unchecked")
		Map<String, Object> meta = (Map<String, Object>) map.get("meta");
		assertThat(meta).containsEntry("source", "list_tasks");
		assertThat(meta).doesNotContainKey("truncated");
	}

	@Test
	void rowsBeyondTheToolLimitAreMarkedPartial() {
		List<TaskService.TaskListRow> rows = new ArrayList<>();
		for (int i = 0; i < AiTools.LIST_TASKS_MAX_ROWS; i++) {
			rows.add(row((long) i, Task.TaskType.EXPORT, "任务 " + i, "EXPORT", Task.TaskStatus.ACTIVE));
		}
		TaskService.TaskListSnapshot snapshot = new TaskService.TaskListSnapshot(AiTools.LIST_TASKS_MAX_ROWS + 1L, rows);

		Map<String, Object> map = provider().build("call-1", "list_tasks", "rows", snapshot).toMap();
		assertThat(ResultViewTest.rowsOf(map)).hasSize(AiTools.LIST_TASKS_MAX_ROWS);
		assertThat(map).containsEntry("status", "partial");
		@SuppressWarnings("unchecked")
		Map<String, Object> truncated = (Map<String, Object>) ((Map<String, Object>) map.get("meta")).get("truncated");
		assertThat(truncated).containsEntry("shownRows", AiTools.LIST_TASKS_MAX_ROWS)
				.containsEntry("totalRows", AiTools.LIST_TASKS_MAX_ROWS + 1);
	}

	@Test
	void emptyTaskListDegradesToEmptyStatus() {
		TaskService.TaskListSnapshot snapshot = new TaskService.TaskListSnapshot(0L, List.of());
		Map<String, Object> map = provider().build("call-2", "list_tasks", "当前没有任务", snapshot).toMap();
		assertThat(map).containsEntry("status", "empty");
		assertThat(map).containsKey("empty");
		assertThat(map).containsKey("fallback");
	}

	/** 空任务列表 ≠ "任务列表无法以表格展示"：空态文案走工具自己的 key（设计稿 §3.2 `empty`）。 */
	@Test
	void emptyTaskListUsesTheTaskSpecificEmptyText() {
		TaskService.TaskListSnapshot snapshot = new TaskService.TaskListSnapshot(0L, List.of());
		Map<String, Object> map = provider().build("call-2b", "list_tasks", "当前没有任务", snapshot).toMap();
		@SuppressWarnings("unchecked")
		Map<String, Object> empty = (Map<String, Object>) map.get("empty");
		assertThat(empty.get("text")).isEqualTo("i18n:resultview.listTasks.empty");
		@SuppressWarnings("unchecked")
		Map<String, Object> fallback = (Map<String, Object>) map.get("fallback");
		assertThat(fallback.get("text")).as("失败出口仍是一句可读的降级文案").isEqualTo("i18n:resultview.listTasks.fallback");
	}

	@Test
	void snapshotBuildFailureYieldsNoViewInsteadOfBreakingTheFrame() {
		TaskService.TaskListSnapshot overflow = new TaskService.TaskListSnapshot(Long.MAX_VALUE, List.of());
		assertThat(provider().build("call-3", "list_tasks", "文本", overflow)).isNull();
	}

	@Test
	void missingSnapshotYieldsNoViewAndNeverQueriesDatabase() {
		assertThat(provider().build("call-4", "list_tasks", "文本")).isNull();
		assertThat(provider().build("call-5", "list_tasks", "文本", (Object) null)).isNull();
	}

	@Test
	void toolAndRealtimeViewReuseTheSameToolCallSnapshotWithSingleQueryGroup() {
		TaskService taskService = mock(TaskService.class);
		TaskService.TaskListSnapshot snapshot = new TaskService.TaskListSnapshot(2L, List.of(
				row(7L, Task.TaskType.EXPORT, "出口报关导出", "EXPORT", Task.TaskStatus.ACTIVE),
				row(8L, Task.TaskType.IMPORT, "进口报关导入", "IMPORT", Task.TaskStatus.COMPLETED)));
		when(taskService.listRecentTasks(AiTools.LIST_TASKS_MAX_ROWS)).thenReturn(snapshot);
		AtomicReference<Object> holder = new AtomicReference<>();
		ToolContext context = new ToolContext(Map.of(ToolResultViewProvider.TOOL_CONTEXT_RESULT_DATA_KEY, holder));
		AiTools tools = new AiTools(mock(com.example.configmgr.definition.service.DefinitionService.class),
				taskService, mock(com.example.configmgr.job.service.JobService.class));

		String text = tools.listTasks(context);
		Object resultData = holder.get();
		Map<String, Object> map = provider().build("call-shared", "list_tasks", text, resultData).toMap();

		assertThat(resultData).isSameAs(snapshot);
		List<Map<String, Object>> rows = ResultViewTest.rowsOf(map);
		assertThat(rows).extracting(row -> row.get("id")).containsExactly(7L, 8L);
		assertThat(rows).extracting(row -> row.get("title")).containsExactly("出口报关导出", "进口报关导入");
		assertThat(text).isEqualTo("（共 2 条，本次返回 2 条，完整列表）\n"
				+ "- #7 [EXPORT] 出口报关导出 步骤:EXPORT 状态:ACTIVE\n"
				+ "- #8 [IMPORT] 进口报关导入 步骤:IMPORT 状态:COMPLETED");
		verify(taskService, never()).findAll();
		verify(taskService, times(1)).listRecentTasks(AiTools.LIST_TASKS_MAX_ROWS);
		verifyNoMoreInteractions(taskService);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private ToolResultViewProvider provider() {
		return new ListTasksResultViewProvider(new AiProperties());
	}

	private static TaskService.TaskListRow row(Long id, Task.TaskType type, String title, String step,
			Task.TaskStatus status) {
		return new TaskService.TaskListRow(id, type, title, step, status);
	}
}
