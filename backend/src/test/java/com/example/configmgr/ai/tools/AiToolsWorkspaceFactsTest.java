package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 工作区快照必须同时给出页面身份、最近作业与导出文件事实，且无任务时不查询业务。
 */
class AiToolsWorkspaceFactsTest {

    private static final long TASK_ID = 42L;

    private final TaskService taskService = mock(TaskService.class);

    private final JobService jobService = mock(JobService.class);

    private final AiTools tools = new AiTools(mock(DefinitionService.class), this.taskService,
            this.jobService, mock(RunStore.class), mock(DefinitionSlotCatalog.class));

    @Test
    void pageLineComesFirstForSettingsPage() {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(List.of());
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());

        String text = this.tools.workspaceState(TASK_ID, "settings_ai");

        assertThat(text).startsWith("页面：AI 设置（settings_ai）\n");
    }

    @Test
    void noTaskDoesNotQueryBusinessServices() {
        String text = this.tools.getWorkspaceState(null);

        assertThat(text).startsWith("页面：任务中心（tasks）\n")
                .contains("当前未打开任何任务");
        verifyNoInteractions(this.taskService, this.jobService);
    }

    @Test
    void showsLatestJobAndExportFiles() {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        Job latest = job(7L, Job.JobStatus.FAILED, 3, 22, 5);
        Job older = job(1L, Job.JobStatus.COMPLETED, 22, 22, 0);
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of(latest, older));
        when(this.taskService.getFiles(TASK_ID)).thenReturn(files("EXPORT", 22, "D", "TEMPLATE", "T1"));

        String text = this.tools.workspaceState(TASK_ID, null);

        assertThat(text).contains("最近作业: 作业 #7 [EXPORT] 状态:FAILED 进度:3/22 错误:5")
                .contains("导出文件: 22 个")
                .contains("D01")
                .contains("D22")
                .doesNotContain("作业 #1")
                .doesNotContain("T1")
                .doesNotContain("storage")
                .doesNotContain("secret-storage");
    }

    @Test
    void showsNoJobAndNoFilesExplicitly() {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(List.of());

        String text = this.tools.workspaceState(TASK_ID, null);

        assertThat(text).contains("最近作业: 无作业")
                .contains("导出文件: 无导出文件");
    }

    @Test
    void capsExportFileCodeList() {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(files("EXPORT", 60, "F", "EXPORT", null));

        String text = this.tools.workspaceState(TASK_ID, null);

        assertThat(text).contains("导出文件: 60 个")
                .contains("等 10 个");
    }

    @Test
    void nullFileListShowsNoFiles() {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(null);

        String text = this.tools.workspaceState(TASK_ID, null);

        assertThat(text).contains("导出文件: 无导出文件");
    }

    private static Task task() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("事实快照");
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setItems(List.of());
        task.setSettingsJson("{}");
        return task;
    }

    private static Job job(long id, Job.JobStatus status, int progress, int total, int errors) {
        Job job = new Job();
        job.setId(id);
        job.setTaskId(TASK_ID);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(status);
        job.setProgress(progress);
        job.setTotal(total);
        job.setErrorCount(errors);
        return job;
    }

    private static List<TaskFile> files(String type, int count, String codePrefix, String extraType, String extraCode) {
        List<TaskFile> files = new ArrayList<>();
        for (int index = 1; index <= count; index++) {
            TaskFile file = new TaskFile();
            file.setTaskId(TASK_ID);
            file.setFileType(type);
            file.setDefCode(String.format("%s%02d", codePrefix, index));
            file.setStoragePath("secret-storage-" + file.getDefCode());
            files.add(file);
        }
        if (extraType != null) {
            TaskFile extra = new TaskFile();
            extra.setTaskId(TASK_ID);
            extra.setFileType(extraType);
            extra.setDefCode(extraCode);
            extra.setStoragePath("secret-storage-" + extraCode);
            files.add(extra);
        }
        return files;
    }
}
