package com.example.configmgr.task.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 2026-10-28 步骤披露收口（同族残余）：{@link TaskService#selectDefs} 写回的权威步骤必须按
 * <b>任务类型</b>取首步 —— EXPORT 是 {@code SELECT_DEFS}，IMPORT 是 {@code UPLOAD}
 * （{@code TaskSteps.IMPORT} = UPLOAD/PRECHECK/IMPORT/PUBLISH，导入没有 SELECT_DEFS 步）。
 *
 * <p><b>为什么要紧</b>：AI 的披露面按 {@code task:<type>/<step>} 收窄
 * （{@code AiTools#selectDefinitions} 的 {@code @ToolScope} 只在 {@code task:EXPORT/SELECT_DEFS}
 * 与 {@code task:IMPORT/UPLOAD} 披露），而 {@code RunContextRefresher} 刷新上下文时只认
 * {@link TaskService} 的权威 {@code currentStep}。若导入任务被写成 {@code SELECT_DEFS}，
 * 刷出来的上下文就是 {@code task:IMPORT/SELECT_DEFS}：该步不披露表格工具，
 * 模型"刚选过配置却看不见选择工具"。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:select-defs-initial-step;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0"
})
class TaskSelectDefsInitialStepTest {

    @Autowired
    private TaskService taskService;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private TaskItemRepository taskItemRepository;

    @Autowired
    private JobRepository jobRepository;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUpIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDownIdentity() {
        this.identity.close();
    }

    @Test
    void importSelectDefsResetsAuthoritativeStepToUpload() {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "AI导入-首步归属");
        // 现场：勾选可能发生在任务已推进过之后（再次勾选/换配置项）⇒ 权威步骤必须回到该类型的首步
        this.taskService.goToStep(task.getId(), "PRECHECK");

        Task updated = this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM"));

        assertThat(updated.getCurrentStep())
                .as("导入首步是 UPLOAD：select_defs 不得写入 EXPORT 的 SELECT_DEFS（导入没有这一步）")
                .isEqualTo("UPLOAD");
        // 权威值确实落库（不只是返回对象上改了一把）
        assertThat(this.taskService.findByIdRaw(task.getId()).orElseThrow().getCurrentStep())
                .as("落库的 current_step 与返回对象一致")
                .isEqualTo("UPLOAD");
    }

    @Test
    void exportSelectDefsResetsAuthoritativeStepToSelectDefs() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-首步归属");
        this.taskService.writeExportStepAfterJobLaunch(task.getId());

        Task updated = this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM"));

        assertThat(updated.getCurrentStep())
                .as("导出首步是 SELECT_DEFS（正控：类型感知修正不得改坏 EXPORT）")
                .isEqualTo("SELECT_DEFS");
        assertThat(this.taskService.findByIdRaw(task.getId()).orElseThrow().getCurrentStep())
                .isEqualTo("SELECT_DEFS");
    }

    @Test
    void selectDefsMarksSelectionInitializedAndKeepsOtherSettings() throws Exception {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-选择已初始化");
        Task stored = this.taskRepository.findById(task.getId()).orElseThrow();
        stored.setSettingsJson("{\"aiCreateKey\":\"key-1\",\"aiCreateRun\":\"run-1\",\"importMode\":\"MERGE\"}");
        this.taskRepository.save(stored);

        this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM"));

        Map<String, Object> settings = settingsOf(task.getId());
        assertThat(settings)
                .containsEntry("aiCreateKey", "key-1")
                .containsEntry("aiCreateRun", "run-1")
                .containsEntry("importMode", "MERGE")
                .containsEntry("selectionInitialized", true);
    }

    @Test
    void emptySelectionIsRejectedAndPreservesExistingSelection() throws Exception {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-空选择拒绝");
        this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM"));
        Task before = this.taskService.findById(task.getId());
        Map<String, Object> settingsBefore = settingsOf(task.getId());

        assertThatThrownBy(() -> this.taskService.selectDefs(task.getId(), List.of()))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.BAD_REQUEST));

        Task after = this.taskService.findById(task.getId());
        assertThat(after.getItems()).extracting(TaskItem::getDefCode).containsExactly("SYS_PARAM");
        assertThat(after.getCurrentStep()).isEqualTo(before.getCurrentStep());
        assertThat(settingsOf(task.getId())).isEqualTo(settingsBefore);
    }

    @Test
    void duplicateCodesAreDedupedKeepingFirstOccurrenceOrder() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-重复编码去重");

        Task updated = this.taskService.selectDefs(task.getId(),
                List.of("SYS_PARAM", "ROLE_DICT", "SYS_PARAM", "ROLE_DICT"));

        assertThat(updated.getItems()).extracting(TaskItem::getDefCode)
                .containsExactly("SYS_PARAM", "ROLE_DICT");
        assertThat(updated.getItems()).extracting(TaskItem::getSortOrder).containsExactly(0, 1);
        assertThat(this.taskItemRepository.findByTaskIdOrderBySortOrder(task.getId()))
                .extracting(TaskItem::getDefCode)
                .containsExactly("SYS_PARAM", "ROLE_DICT");
    }

    @Test
    void unreadableSettingsFailClosedAndPreserveRawJson() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-导入模式设置不可读");
        Task stored = this.taskRepository.findById(task.getId()).orElseThrow();
        stored.setSettingsJson("{not-json");
        this.taskRepository.save(stored);

        assertThatThrownBy(() -> this.taskService.setImportMode(task.getId(), "MERGE"))
                .isInstanceOfSatisfying(CodedIllegalStateException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.TASK_SETTINGS_UNREADABLE));

        Task reloaded = this.taskService.findByIdRaw(task.getId()).orElseThrow();
        assertThat(reloaded.getSettingsJson()).isEqualTo("{not-json");
    }

    @Test
    void validModesUpdateOnlyImportModeAndPreserveMarkers() throws Exception {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-导入模式合并");
        Task stored = this.taskRepository.findById(task.getId()).orElseThrow();
        stored.setSettingsJson("{\"aiCreateKey\":\"key-1\",\"aiCreateRun\":\"run-1\"}");
        this.taskRepository.save(stored);

        this.taskService.setImportMode(task.getId(), "REPLACE");

        Map<String, Object> settings = settingsOf(task.getId());
        assertThat(settings)
                .containsEntry("aiCreateKey", "key-1")
                .containsEntry("aiCreateRun", "run-1")
                .containsEntry("importMode", "REPLACE");

        this.taskService.setImportMode(task.getId(), "MERGE");
        assertThat(settingsOf(task.getId()))
                .containsEntry("importMode", "MERGE")
                .containsEntry("aiCreateKey", "key-1")
                .containsEntry("aiCreateRun", "run-1");
    }

    /**
     * 非空 → 子集对照：只保留被选中的条目，其余真实删除（同时证明非空分支的删除原语可靠）。
     */
    @Test
    void narrowingExistingSelectionKeepsOnlySubmittedSubset() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-缩小选择");
        this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM", "ROLE_DICT", "CURRENCY"));

        Task updated = this.taskService.selectDefs(task.getId(), List.of("ROLE_DICT"));

        assertThat(updated.getItems()).extracting(item -> item.getDefCode()).containsExactly("ROLE_DICT");
        assertThat(this.taskItemRepository.findByTaskIdOrderBySortOrder(task.getId()))
                .extracting(item -> item.getDefCode())
                .as("task_items 实际只剩子集")
                .containsExactly("ROLE_DICT");
    }

    @Test
    void unreadableSettingsFailAndLeaveSelectionUntouched() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-设置不可读");
        Task stored = this.taskRepository.findById(task.getId()).orElseThrow();
        stored.setSettingsJson("{not-json");
        this.taskRepository.save(stored);

        assertThatThrownBy(() -> this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM")))
                .isInstanceOfSatisfying(CodedIllegalStateException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.TASK_SETTINGS_UNREADABLE));

        Task reloaded = this.taskService.findById(task.getId());
        assertThat(reloaded.getItems()).as("settings failure must roll back the item rewrite").isEmpty();
        assertThat(reloaded.getSettingsJson()).isEqualTo("{not-json");
    }

    @Test
    void cancelledTaskRejectsSelectionAndStepReset() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-CANCELLED-选择变更");
        task.setStatus(Task.TaskStatus.CANCELLED);
        this.taskRepository.save(task);

        assertThatThrownBy(() -> this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM")))
                .isInstanceOfSatisfying(ConflictException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo("TASK_FINALIZED");
                    assertThat(ex.getMessage()).contains("CANCELLED");
                });

        Task reloaded = this.taskService.findById(task.getId());
        assertThat(reloaded.getCurrentStep())
                .as("CANCELLED 任务不得被选择变更带回首步")
                .isEqualTo("SELECT_DEFS");
        assertThat(reloaded.getItems())
                .as("被拒绝的选择变更不留下任何任务条目")
                .isEmpty();
    }

    @Test
    void completedTaskWithSuccessfulExportRejectsSelectionAndStepReset() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "AI导出-COMPLETED-选择变更");
        this.taskService.writeExportStepAfterJobLaunch(task.getId());
        Task fresh = this.taskRepository.findById(task.getId()).orElseThrow();
        fresh.setStatus(Task.TaskStatus.COMPLETED);
        this.taskRepository.save(fresh);
        Job export = new Job();
        export.setTaskId(task.getId());
        export.setJobType(Job.JobType.EXPORT);
        export.setStatus(Job.JobStatus.COMPLETED);
        this.jobRepository.save(export);

        assertThatThrownBy(() -> this.taskService.selectDefs(task.getId(), List.of("SYS_PARAM")))
                .isInstanceOfSatisfying(ConflictException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo("TASK_FINALIZED");
                    assertThat(ex.getMessage()).contains("COMPLETED");
                });

        Task reloaded = this.taskService.findById(task.getId());
        assertThat(reloaded.getCurrentStep())
                .as("COMPLETED（导出成功）任务不得被选择变更回落到 SELECT_DEFS")
                .isEqualTo("EXPORT");
        assertThat(reloaded.getItems()).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> settingsOf(Long taskId) throws Exception {
        String json = this.taskService.findById(taskId).getSettingsJson();
        return AiJsonUtils.OBJECT_MAPPER.readValue(json, Map.class);
    }
}
