package com.example.configmgr.task.service;

import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 定向读取的真实 JPA/Hibernate 证据：标量投影不水合 EAGER 集合、
 * 最近任务限量排序、最近作业 LIMIT 1、EXPORT 文件仅取 defCode、findById 不重复查询 items。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:task-read-reduction-it;DB_CLOSE_DELAY=-1",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "app.job.demo-batch-delay-ms=0",
        "app.job.runner-active-store=memory",
        "app.file.storage-path=./target/task-read-reduction-it-files"
})
class TaskReadReductionIntegrationTest {

    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private AiTools aiTools;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private jakarta.persistence.EntityManagerFactory entityManagerFactory;

    private JdbcTemplate jdbc;

    private Statistics statistics;

    @BeforeEach
    void cleanTablesAndResetStatistics() {
        this.jdbc = new JdbcTemplate(this.dataSource);
        this.jdbc.update("DELETE FROM job_items");
        this.jdbc.update("DELETE FROM validation_issues");
        this.jdbc.update("DELETE FROM jobs");
        this.jdbc.update("DELETE FROM task_items");
        this.jdbc.update("DELETE FROM task_files");
        this.jdbc.update("DELETE FROM tasks");
        this.statistics = this.entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        this.statistics.clear();
    }

    @Test
    void configDefsReadsScalarProjectionWithoutLoadingEagerFields() {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("READ_REDUCTION_DEF");
        definition.setName("定向读取定义");
        definition.setLevel(ConfigDefinition.ConfigLevel.TAX_UNIT);
        definition.setDescription("只读标量目录，不加载字段");
        definition.setSortOrder(999);
        ConfigField field = new ConfigField();
        field.setCode("fieldOne");
        field.setLabel("字段一");
        field.setFieldType(ConfigField.FieldType.STRING);
        definition.setFields(new ArrayList<>(List.of(field)));
        this.definitionService.save(definition);
        this.statistics.clear();

        String text = this.aiTools.listConfigDefs();

        assertThat(text).contains("- READ_REDUCTION_DEF（定向读取定义）层级:TAX_UNIT 说明:只读标量目录，不加载字段");
        assertThat(this.statistics.getEntityLoadCount()).as("目录输出不得水合 ConfigDefinition 实体").isZero();
        assertThat(this.statistics.getCollectionFetchCount()).as("目录输出不得加载 EAGER fields 集合").isZero();
        assertThat(this.statistics.getQueryExecutionCount()).as("目录输出只执行一次标量投影查询").isEqualTo(1L);
    }

    @Test
    void recentTasksAreLimitedOrderedAndScalarProjected() {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            ids.add(this.taskService.create(Task.TaskType.EXPORT, "T-" + i).getId());
        }
        LocalDateTime base = LocalDateTime.of(2026, 1, 1, 0, 0);
        for (int i = 0; i < 25; i++) {
            LocalDateTime updatedAt = i >= 19 ? base.plusSeconds(200) : base.plusSeconds(i);
            this.jdbc.update("UPDATE tasks SET updated_at = ? WHERE id = ?",
                    Timestamp.valueOf(updatedAt), ids.get(i));
        }
        this.statistics.clear();

        TaskService.TaskListSnapshot snapshot = this.taskService.listRecentTasks(20);

        assertThat(snapshot.total()).isEqualTo(25L);
        assertThat(snapshot.rows()).hasSize(20);
        List<Long> expected = new ArrayList<>();
        for (int i = 24; i >= 19; i--) {
            expected.add(ids.get(i));
        }
        for (int i = 18; i >= 5; i--) {
            expected.add(ids.get(i));
        }
        assertThat(snapshot.rows()).extracting(TaskService.TaskListRow::id).containsExactlyElementsOf(expected);
        TaskService.TaskListRow first = snapshot.rows().getFirst();
        assertThat(first.type()).isEqualTo(Task.TaskType.EXPORT);
        assertThat(first.title()).isEqualTo("T-24");
        assertThat(first.status()).isEqualTo(Task.TaskStatus.ACTIVE);
        assertThat(first.currentStep()).isEqualTo(TaskSteps.first(Task.TaskType.EXPORT));
        assertThat(this.statistics.getEntityLoadCount()).as("任务列表只读标量投影").isZero();
        assertThat(this.statistics.getCollectionFetchCount()).as("任务列表不得加载 EAGER items").isZero();
        assertThat(this.statistics.getQueryExecutionCount()).as("限量行查询 + 权威总数查询").isEqualTo(2L);
    }

    @Test
    void listRecentTasksZeroLimitStillReturnsAuthoritativeCount() {
        this.taskService.create(Task.TaskType.EXPORT, "zero-1");
        this.taskService.create(Task.TaskType.EXPORT, "zero-2");
        this.taskService.create(Task.TaskType.IMPORT, "zero-3");
        this.statistics.clear();

        TaskService.TaskListSnapshot snapshot = this.taskService.listRecentTasks(0);

        assertThat(snapshot.rows()).isEmpty();
        assertThat(snapshot.total()).isEqualTo(3L);
        assertThat(this.statistics.getEntityLoadCount()).isZero();
        assertThat(this.statistics.getQueryExecutionCount()).isEqualTo(1L);
    }

    @Test
    void findByIdLoadsEagerItemsOnceWithSortOrder() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "items-once");
        TaskItem second = new TaskItem();
        second.setTaskId(task.getId());
        second.setDefCode("B");
        second.setSortOrder(2);
        second.setStatus("READY");
        this.taskItemRepository.saveAndFlush(second);
        TaskItem first = new TaskItem();
        first.setTaskId(task.getId());
        first.setDefCode("A");
        first.setSortOrder(1);
        first.setStatus("READY");
        this.taskItemRepository.saveAndFlush(first);
        this.statistics.clear();

        Task loaded = this.taskService.findById(task.getId());

        assertThat(loaded.getItems()).extracting(TaskItem::getDefCode).containsExactly("A", "B");
        assertThat(this.statistics.getPrepareStatementCount())
                .as("任务行 + EAGER items 至多两条查询；旧实现会额外重复查一次 task_items")
                .isLessThanOrEqualTo(2L);
    }

    @Test
    void latestJobIsSingleScalarQueryOrderedByCreatedAtThenId() {
        long taskId = this.taskService.create(Task.TaskType.EXPORT, "latest-job").getId();
        long firstId = saveJob(taskId, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED, 0, 0, 0, "first");
        long secondId = saveJob(taskId, Job.JobType.EXPORT, Job.JobStatus.FAILED, 3, 22, 5, "second");
        long thirdId = saveJob(taskId, Job.JobType.IMPORT, Job.JobStatus.RUNNING, 7, 9, 1, "third");
        LocalDateTime base = LocalDateTime.of(2026, 2, 1, 0, 0);
        this.jdbc.update("UPDATE jobs SET created_at = ? WHERE id = ?", Timestamp.valueOf(base), firstId);
        this.jdbc.update("UPDATE jobs SET created_at = ? WHERE id = ?", Timestamp.valueOf(base.plusSeconds(10)), secondId);
        this.jdbc.update("UPDATE jobs SET created_at = ? WHERE id = ?", Timestamp.valueOf(base.plusSeconds(10)), thirdId);
        this.statistics.clear();

        Optional<JobRepository.LatestJobRef> latest = this.taskService.findLatestJob(taskId);

        assertThat(latest).isPresent();
        JobRepository.LatestJobRef ref = latest.orElseThrow();
        assertThat(ref.getId()).isEqualTo(thirdId);
        assertThat(ref.getJobType()).isEqualTo(Job.JobType.IMPORT);
        assertThat(ref.getStatus()).isEqualTo(Job.JobStatus.RUNNING);
        assertThat(ref.getProgress()).isEqualTo(7);
        assertThat(ref.getTotal()).isEqualTo(9);
        assertThat(ref.getErrorCount()).isEqualTo(1);
        assertThat(this.statistics.getEntityLoadCount()).as("最近作业只读标量投影，不水合 Job").isZero();
        assertThat(this.statistics.getCollectionFetchCount()).as("不加载 EAGER job_items").isZero();
        assertThat(this.statistics.getQueryExecutionCount()).as("单条 LIMIT 查询").isEqualTo(1L);
    }

    @Test
    void exportDefCodesOnlyReadsExportTypeAndScalarDefCode() {
        long taskId = this.taskService.create(Task.TaskType.EXPORT, "export-files").getId();
        saveFile(taskId, "E1", "EXPORT");
        saveFile(taskId, "U1", "UPLOAD");
        saveFile(taskId, "T1", "TEMPLATE");
        saveFile(taskId, "E2", "EXPORT");
        this.statistics.clear();

        List<String> codes = this.taskService.findExportDefCodes(taskId);

        assertThat(codes).containsExactly("E1", "E2");
        assertThat(this.statistics.getEntityLoadCount()).as("只读 defCode 标量列，不水合 TaskFile").isZero();
        assertThat(this.statistics.getQueryExecutionCount()).isEqualTo(1L);
    }

    @Test
    void workspaceStateShowsOnlyTargetedLatestJobAndExportFiles() {
        long taskId = this.taskService.create(Task.TaskType.EXPORT, "workspace-snapshot").getId();
        this.taskService.selectDefs(taskId, List.of("CURRENCY"));
        long older = saveJob(taskId, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED, 0, 0, 0, "older");
        long latest = saveJob(taskId, Job.JobType.EXPORT, Job.JobStatus.FAILED, 3, 22, 5, "latest");
        LocalDateTime base = LocalDateTime.of(2026, 3, 1, 0, 0);
        this.jdbc.update("UPDATE jobs SET created_at = ? WHERE id = ?", Timestamp.valueOf(base), older);
        this.jdbc.update("UPDATE jobs SET created_at = ? WHERE id = ?", Timestamp.valueOf(base.plusSeconds(5)), latest);
        saveFile(taskId, "CURRENCY", "EXPORT");
        saveFile(taskId, "UPLOAD_ONLY", "UPLOAD");

        String text = this.aiTools.getWorkspaceState(taskId);

        assertThat(text).contains("workspace-snapshot")
                .contains("最近作业: 作业 #" + latest + " [EXPORT] 状态:FAILED 进度:3/22 错误:5")
                .doesNotContain("作业 #" + older)
                .contains("导出文件: 1 个（CURRENCY）")
                .doesNotContain("UPLOAD_ONLY")
                .contains("已初始化选择: true")
                .contains("已保存配置项: CURRENCY");
    }

    private long saveJob(long taskId, Job.JobType type, Job.JobStatus status, int progress, int total, int errors,
                         String resultJson) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(status);
        job.setProgress(progress);
        job.setTotal(total);
        job.setErrorCount(errors);
        job.setResultJson(resultJson);
        return this.jobRepository.saveAndFlush(job).getId();
    }

    private void saveFile(long taskId, String defCode, String fileType) {
        TaskFile file = new TaskFile();
        file.setTaskId(taskId);
        file.setDefCode(defCode);
        file.setFileType(fileType);
        file.setStoragePath("storage-" + defCode + "-" + fileType);
        file.setOriginalPath("orig-" + defCode);
        file.setFileName(defCode + ".xlsx");
        this.taskFileRepository.saveAndFlush(file);
    }
}
