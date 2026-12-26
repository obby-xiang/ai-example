package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工作区状态必须能区分“已保存集合”“已明确清空的空集”和“尚未初始化”，
 * 供模型在增量选择前计算 REMOVE/ADD 基线。
 */
class AiToolsWorkspaceStateSelectionTest {

    private static final long TASK_ID = 42L;

    private final TaskService taskService = mock(TaskService.class);

    private final AiTools tools = new AiTools(mock(DefinitionService.class), this.taskService,
            mock(JobService.class), mock(RunStore.class), mock(DefinitionSlotCatalog.class));

    @Test
    void workspaceStateShowsSavedDefCodesAndInitializedTrue() {
        Task task = task();
        TaskItem item = new TaskItem();
        item.setDefCode("CURRENCY");
        item.setStatus("READY");
        task.setItems(List.of(item));
        task.setSettingsJson("{\"selectionInitialized\":true}");
        when(this.taskService.findById(TASK_ID)).thenReturn(task);

        String text = this.tools.getWorkspaceState(TASK_ID);

        assertThat(text).contains("已初始化选择: true")
                .contains("已保存配置项: CURRENCY");
    }

    @Test
    void workspaceStateTreatsNonEmptyItemsAsPersistedSelectionWithoutMarker() {
        Task task = task();
        task.setItems(List.of(item("CURRENCY"), item("DOC_TYPE")));
        task.setSettingsJson("{}");
        when(this.taskService.findById(TASK_ID)).thenReturn(task);

        String text = this.tools.getWorkspaceState(TASK_ID);

        assertThat(text).contains("已初始化选择: true")
                .contains("已保存配置项: CURRENCY, DOC_TYPE")
                .doesNotContain("未初始化");
    }

    @Test
    void workspaceStateShowsInitializedEmptySelectionExplicitly() {
        Task task = task();
        task.setItems(List.of());
        task.setSettingsJson("{\"selectionInitialized\":true}");
        when(this.taskService.findById(TASK_ID)).thenReturn(task);

        String text = this.tools.getWorkspaceState(TASK_ID);

        assertThat(text).contains("已初始化选择: true")
                .contains("已保存配置项: （空，已明确清空）")
                .doesNotContain("未初始化");
    }

    @Test
    void workspaceStateShowsUninitializedEmptySelectionExplicitly() {
        Task task = task();
        task.setItems(List.of());
        when(this.taskService.findById(TASK_ID)).thenReturn(task);

        String text = this.tools.getWorkspaceState(TASK_ID);

        assertThat(text).contains("已初始化选择: false")
                .contains("已保存配置项: （未初始化）")
                .doesNotContain("已明确清空");
    }

    @Test
    void workspaceStateShowsSelectionAndExplicitNoFilterTogether() {
        Task task = task();
        task.setItems(List.of(item("CURRENCY")));
        task.setSettingsJson("{\"selectionInitialized\":true}");
        TaskService localTasks = mock(TaskService.class);
        JobService localJobs = mock(JobService.class);
        when(localTasks.findById(TASK_ID)).thenReturn(task);
        when(localTasks.getFiles(TASK_ID)).thenReturn(List.of());
        when(localJobs.findByTaskId(TASK_ID)).thenReturn(List.of());
        ExportFilterDraftStore store = mock(ExportFilterDraftStore.class);
        when(store.readLatestConfirmed(TASK_ID)).thenReturn(List.of());
        AiTools localTools = new AiTools(mock(DefinitionService.class), localTasks, localJobs,
                mock(RunStore.class), mock(DefinitionSlotCatalog.class));
        localTools.setExportFilterDraftStore(store);

        String text = localTools.getWorkspaceState(TASK_ID);

        assertThat(text).contains("已初始化选择: true")
                .contains("已保存配置项: CURRENCY")
                .contains("已确认筛选条件: 用户确认不筛选（全部数据）");
    }

    private static TaskItem item(String defCode) {
        TaskItem item = new TaskItem();
        item.setDefCode(defCode);
        item.setStatus("READY");
        return item;
    }

    private static Task task() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("选择增量");
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        return task;
    }

}
