package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiToolsImportCreateTest {

    private final DefinitionService definitionService = mock(DefinitionService.class);

    private final TaskService taskService = mock(TaskService.class);

    private final JobService jobService = mock(JobService.class);

    private final RunStore runStore = mock(RunStore.class);

    private final AiTools aiTools = new AiTools(this.definitionService, this.taskService, this.jobService,
            this.runStore);

    @Test
    void defaultTaskTypeStaysExport() {
        Task task = task(8L, Task.TaskType.EXPORT, "导出任务", "SELECT_DEFS");
        when(this.taskService.createIdempotent(eq(Task.TaskType.EXPORT), eq("导出任务"), any()))
                .thenReturn(new TaskService.CreateOutcome(task, false));

        String text = this.aiTools.createTask(null, new String[0], null, null, null, null, null, null);

        assertThat(text).contains("已创建导出任务 #8");
        assertThat(text).contains("navigate_to(page=\"export\", taskId=8)");
    }

    @Test
    void importTaskTypeCreatesImportAndNavigatesToImportWizard() {
        Task task = task(9L, Task.TaskType.IMPORT, "导入任务", "UPLOAD");
        when(this.taskService.createIdempotent(eq(Task.TaskType.IMPORT), eq("导入任务"), any()))
                .thenReturn(new TaskService.CreateOutcome(task, false));
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("runId", "run-import");
        java.util.concurrent.atomic.AtomicReference<Long> createdTaskId = new java.util.concurrent.atomic.AtomicReference<>();
        context.put(com.example.configmgr.ai.run.PendingToolCall.CREATED_TASK_ID, createdTaskId);

        String text = this.aiTools.createTask(null, new String[] { "CURRENCY" }, null, null, null, null,
                "IMPORT", new ToolContext(context));

        verify(this.taskService).createIdempotent(Task.TaskType.IMPORT, "导入任务", "run-import");
        assertThat(text).contains("已创建导入任务 #9");
        assertThat(text).contains("navigate_to(page=\"import\", taskId=9)");
        assertThat(createdTaskId.get()).isEqualTo(9L);
        assertThat(text).doesNotContain("筛选启动确认卡");
        assertThat(text).doesNotContain("start_precheck");
    }

    @Test
    void unknownTaskTypeIsRejected() {
        assertThatThrownBy(() -> this.aiTools.createTask(null, null, null, null, null, null, "OTHER", null))
                .isInstanceOf(CodedIllegalArgumentException.class);
    }

    private static Task task(long id, Task.TaskType type, String title, String step) {
        Task task = new Task();
        task.setId(id);
        task.setType(type);
        task.setTitle(title);
        task.setCurrentStep(step);
        task.setStatus(Task.TaskStatus.ACTIVE);
        return task;
    }
}
