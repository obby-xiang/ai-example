package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.model.ModelOptionsUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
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

    @Test
    void showsCompleteConfirmedFilterItemsForCurrentExportTask() throws Exception {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(List.of());
        ExportFilterDraftStore store = mock(ExportFilterDraftStore.class);
        List<ExportJobInput.Item> items = List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("fields", List.of(
                        field("code", "EQ", "CNY"),
                        field("taxTypes", "IN", List.of("VAT", "GST"))))),
                new ExportJobInput.Item("TAX_UNIT", Map.of("fields", List.of(
                        field("name", "CONTAINS", "华东")))));
        when(store.readLatestConfirmed(TASK_ID)).thenReturn(items);
        AiTools tools = toolsWithStore(store);

        String text = tools.workspaceState(TASK_ID, null);

        String line = text.lines().filter(candidate -> candidate.startsWith("已确认筛选条件: "))
                .findFirst().orElseThrow();
        String json = line.substring("已确认筛选条件: ".length());
        assertThat(json).isEqualTo(ModelOptionsUtils.OBJECT_MAPPER.writer().writeValueAsString(items));
        assertThat(json).contains("\"defCode\":\"CURRENCY\"", "\"defCode\":\"TAX_UNIT\"",
                "\"fieldCode\":\"taxTypes\"", "\"operator\":\"IN\"", "\"VAT\"", "\"GST\"");
        verify(store).readLatestConfirmed(TASK_ID);
    }

    @Test
    void distinguishesNoConfirmedRecordFromExplicitNoFilter() {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(List.of());
        ExportFilterDraftStore noRecord = mock(ExportFilterDraftStore.class);
        when(noRecord.readLatestConfirmed(TASK_ID)).thenReturn(null);
        ExportFilterDraftStore explicitEmpty = mock(ExportFilterDraftStore.class);
        when(explicitEmpty.readLatestConfirmed(TASK_ID)).thenReturn(List.of());

        String noRecordText = toolsWithStore(noRecord).workspaceState(TASK_ID, null);
        String explicitEmptyText = toolsWithStore(explicitEmpty).workspaceState(TASK_ID, null);

        assertThat(noRecordText).contains("已确认筛选条件: 无已确认筛选记录")
                .doesNotContain("用户确认不筛选（全部数据）");
        assertThat(explicitEmptyText).contains("已确认筛选条件: 用户确认不筛选（全部数据）")
                .doesNotContain("无已确认筛选记录");
    }

    @Test
    void doesNotReadFilterStoreForNonExportTaskOrMissingTask() {
        Task importTask = task();
        importTask.setType(Task.TaskType.IMPORT);
        when(this.taskService.findById(TASK_ID)).thenReturn(importTask);
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(List.of());
        ExportFilterDraftStore store = mock(ExportFilterDraftStore.class);
        AiTools tools = toolsWithStore(store);

        tools.workspaceState(TASK_ID, null);
        tools.getWorkspaceState(null);

        verifyNoInteractions(store);
    }

    @Test
    void readsLatestOnlyForTheCurrentlySelectedTask() {
        Task first = task();
        Task second = task(43L);
        when(this.taskService.findById(TASK_ID)).thenReturn(first);
        when(this.taskService.findById(43L)).thenReturn(second);
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.jobService.findByTaskId(43L)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(43L)).thenReturn(List.of());
        ExportFilterDraftStore store = mock(ExportFilterDraftStore.class);
        List<ExportJobInput.Item> items = List.of(new ExportJobInput.Item("CURRENCY",
                Map.of("fields", List.of(field("code", "EQ", "CNY")))));
        when(store.readLatestConfirmed(TASK_ID)).thenReturn(items);
        when(store.readLatestConfirmed(43L)).thenReturn(null);
        AiTools tools = toolsWithStore(store);

        String firstText = tools.workspaceState(TASK_ID, null);
        String secondText = tools.workspaceState(43L, null);

        assertThat(firstText).contains("\"defCode\":\"CURRENCY\"");
        assertThat(secondText).contains("已确认筛选条件: 无已确认筛选记录")
                .doesNotContain("\"defCode\":\"CURRENCY\"");
        verify(store).readLatestConfirmed(TASK_ID);
        verify(store).readLatestConfirmed(43L);
        verifyNoMoreInteractions(store);
    }

    @Test
    void failsClosedWhenLatestConfirmedFilterCannotBeRead() {
        when(this.taskService.findById(TASK_ID)).thenReturn(task());
        when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.taskService.getFiles(TASK_ID)).thenReturn(List.of());
        ExportFilterDraftStore store = mock(ExportFilterDraftStore.class);
        when(store.readLatestConfirmed(TASK_ID)).thenThrow(new IllegalStateException("redis down"));

        String text = toolsWithStore(store).workspaceState(TASK_ID, null);

        assertThat(text).contains("已确认筛选条件: 无法确认")
                .doesNotContain("无已确认筛选记录", "用户确认不筛选（全部数据）");
    }

    private AiTools toolsWithStore(ExportFilterDraftStore store) {
        AiTools tools = new AiTools(mock(DefinitionService.class), this.taskService,
                this.jobService, mock(RunStore.class), mock(DefinitionSlotCatalog.class));
        tools.setExportFilterDraftStore(store);
        return tools;
    }

    private static Map<String, Object> field(String fieldCode, String operator, Object value) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("fieldCode", fieldCode);
        field.put("operator", operator);
        field.put("value", value);
        return field;
    }

    private static Task task(long taskId) {
        Task task = task();
        task.setId(taskId);
        return task;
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
