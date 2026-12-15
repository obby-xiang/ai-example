package com.example.configmgr.ai.tools;

import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code list_tasks} 截断上限（20）与截断告知的回归锁。
 *
 * <h2>为什么必须锁</h2>
 * 本工具是模型判断"任务是否存在、处于哪一步"的入口。两个方向都会制造错误结论：
 * <ul>
 * <li><b>静默截断</b> —— 模型把不完整清单当完整清单；</li>
 * <li><b>假告知</b>（恰好 20 条也追加"仅显示前 20 条"）—— 模型以为还有更多。</li>
 * </ul>
 * 故三条判据（行数 / 告知文案 / 边界不告知）收敛为两个用例：截断且告知（21 条）、边界不告知（恰 20 条）。
 */
class AiToolsListTasksTruncationTest {

    /** 规格值：与 {@link AiTools#LIST_TASKS_MAX_ROWS} 互为锁（常量为实现侧，本值为裁决侧）。 */
    private static final int SPEC_MAX_ROWS = 20;

    private final TaskService taskService = mock(TaskService.class);

    private final AiTools aiTools = new AiTools(mock(DefinitionService.class), taskService, mock(JobService.class));

    @Test
    void truncatesToMaxRowsAndAppendsTotalCountNotice() {
        when(taskService.findRecent(SPEC_MAX_ROWS)).thenReturn(tasks(SPEC_MAX_ROWS));
        when(taskService.countOwned()).thenReturn(21L);

        String text = aiTools.listTasks();
        List<String> lines = List.of(text.split("\n", -1));

        assertThat(AiTools.LIST_TASKS_MAX_ROWS).isEqualTo(SPEC_MAX_ROWS);
        assertThat(lines).hasSize(SPEC_MAX_ROWS + 1);
        assertThat(lines.getLast()).isEqualTo("（共 21 条，仅显示前 20 条）");
        assertThat(text).contains("共 21 条").contains("仅显示前 20 条");
        assertThat(lines.stream().filter(line -> line.startsWith("- #")).count()).isEqualTo(SPEC_MAX_ROWS);
        // 第 21 条只允许出现在告知里的数字中，不得作为任务行出现
        assertThat(text).doesNotContain("任务 21");
        verify(taskService).findRecent(SPEC_MAX_ROWS);
        verify(taskService).countOwned();
        verify(taskService, never()).findAll();
    }

    @Test
    void doesNotAppendNoticeWhenRowCountEqualsMaxRows() {
        when(taskService.findRecent(SPEC_MAX_ROWS)).thenReturn(tasks(SPEC_MAX_ROWS));
        when(taskService.countOwned()).thenReturn(20L);

        String text = aiTools.listTasks();

        assertThat(List.of(text.split("\n", -1))).hasSize(SPEC_MAX_ROWS + 1);
        assertThat(text).doesNotContain("仅显示前");
        assertThat(text).contains("共 20 条").contains("本次返回 20 条");
        assertThat(text).contains("任务 20");
        verify(taskService, never()).findAll();
    }

    @Test
    void singleTaskReturnsCompleteListShape() {
        when(taskService.findRecent(SPEC_MAX_ROWS)).thenReturn(tasks(1));
        when(taskService.countOwned()).thenReturn(1L);

        assertThat(aiTools.listTasks()).isEqualTo(
                "（共 1 条，本次返回 1 条，完整列表）\n- #1 [EXPORT] 任务 1 步骤:STEP-1 状态:ACTIVE");
        verify(taskService, never()).findAll();
    }

    @Test
    void emptyTaskListReturnsEmptyTextWithoutRowQueryFallback() {
        when(taskService.findRecent(SPEC_MAX_ROWS)).thenReturn(List.of());
        when(taskService.countOwned()).thenReturn(0L);

        assertThat(aiTools.listTasks()).isEqualTo(AiTools.LIST_TASKS_EMPTY_TEXT);
        verify(taskService).findRecent(SPEC_MAX_ROWS);
        verify(taskService).countOwned();
        verify(taskService, never()).findAll();
    }

    private static List<Task> tasks(int count) {
        List<Task> tasks = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            Task task = new Task();
            task.setId((long) i);
            task.setType(i % 2 == 0 ? Task.TaskType.IMPORT : Task.TaskType.EXPORT);
            task.setTitle("任务 " + i);
            task.setCurrentStep("STEP-" + i);
            task.setStatus(Task.TaskStatus.ACTIVE);
            tasks.add(task);
        }
        return tasks;
    }
}
