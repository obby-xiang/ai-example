package com.example.configmgr.task.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B5a：任务业务所有权。所有读写都按当前租户+用户过滤，历史无 owner 行 fail-closed。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:b5a-task-ownership;DB_CLOSE_DELAY=-1"
})
class TaskOwnershipTest {

    private static final long TENANT_A = 1L;
    private static final long USER_A = 101L;
    private static final long TENANT_B = 2L;
    private static final long USER_B = 202L;

    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private JobService jobService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private ValidationIssueRepository issueRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(TENANT_A, USER_A);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void createStampsCurrentOwner() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "B5A-owner-create");

        assertThat(ownerOf(task.getId())).containsExactly(TENANT_A, USER_A);
    }

    @Test
    void findAllOnlyReturnsCurrentOwner() {
        Task mine = this.taskService.create(Task.TaskType.EXPORT, "B5A-owner-findall-mine");
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-findall-other");

        List<Task> tasks = this.taskService.findAll();

        assertThat(tasks).extracting(Task::getId).contains(mine.getId());
        assertThat(tasks).extracting(Task::getId).doesNotContain(other.getId());
    }

    @Test
    void searchOnlyReturnsCurrentOwner() {
        Task mine = this.taskService.create(Task.TaskType.IMPORT, "B5A-owner-search-mine");
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-search-other");

        Page<Task> page = this.taskService.search(null, null, "B5A-owner-search-", PageRequest.of(0, 20));

        assertThat(page.getContent()).extracting(Task::getId).contains(mine.getId());
        assertThat(page.getContent()).extracting(Task::getId).doesNotContain(other.getId());
    }

    @Test
    void findByIdOtherOwnerReturnsNotFound() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-findbyid-other");

        assertThatThrownBy(() -> this.taskService.findById(other.getId()))
                .isInstanceOfSatisfying(ResourceNotFoundException.class,
                        ex -> assertThat(ex.getMessage()).contains("Task not found"));
    }

    @Test
    void getFilesOtherOwnerReturnsNotFound() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-getfiles-other");
        TaskFile file = new TaskFile();
        file.setTaskId(other.getId());
        file.setDefCode("CURRENCY");
        file.setFileType("EXPORT");
        file.setStoragePath("secret.xlsx");
        file.setFileName("secret.xlsx");
        this.taskFileRepository.save(file);

        assertThatThrownBy(() -> this.taskService.getFiles(other.getId()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void createIdempotentReusesOnlyWithinSameOwner() {
        TaskService.CreateOutcome first = this.taskService.createIdempotent(
                Task.TaskType.EXPORT, "B5A-owner-idem", "run-owner-idem");
        TaskService.CreateOutcome retry = this.taskService.createIdempotent(
                Task.TaskType.EXPORT, "B5A-owner-idem", "run-owner-idem");
        TaskService.CreateOutcome other = createIdempotentAs(TENANT_B, USER_B,
                "B5A-owner-idem", "run-owner-idem");

        assertThat(first.reused()).isFalse();
        assertThat(retry.reused()).isTrue();
        assertThat(retry.task().getId()).isEqualTo(first.task().getId());
        assertThat(other.reused()).isFalse();
        assertThat(other.task().getId()).isNotEqualTo(first.task().getId());
        assertThat(ownerOf(other.task().getId())).containsExactly(TENANT_B, USER_B);
    }

    @Test
    void createIdempotentCannotContinueAnotherOwnersTask() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-continuation-other");

        assertThatThrownBy(() -> this.taskService.createIdempotent(
                Task.TaskType.EXPORT, "B5A-owner-continuation", "run-continuation-other", other.getId()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void historicalTaskWithoutOwnerFailsClosed() {
        this.jdbcTemplate.update("INSERT INTO tasks(type, title, current_step, status) "
                + "VALUES ('EXPORT', ?, 'SELECT_DEFS', 'ACTIVE')", "B5A-owner-historical");
        Long id = this.jdbcTemplate.queryForObject(
                "SELECT id FROM tasks WHERE title = ?", Long.class, "B5A-owner-historical");

        assertThatThrownBy(() -> this.taskService.findById(id))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThat(this.taskService.findAll()).extracting(Task::getId).doesNotContain(id);
    }

    @Test
    void jobFindByIdOtherOwnerReturnsNotFound() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-job-findbyid-other");
        Job job = createJob(other, Job.JobType.EXPORT, Job.JobStatus.COMPLETED);

        assertThatThrownBy(() -> this.jobService.findById(job.getId()))
                .isInstanceOfSatisfying(ResourceNotFoundException.class,
                        ex -> assertThat(ex.getMessage()).contains("Job not found"));
    }

    @Test
    void jobsByOtherOwnerTaskReturnsNotFound() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-jobs-list-other");
        createJob(other, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED);

        assertThatThrownBy(() -> this.jobService.findByTaskId(other.getId()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void jobIssuesOtherOwnerReturnsNotFound() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-job-issues-other");
        Job job = createJob(other, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED);
        ValidationIssue issue = new ValidationIssue();
        issue.setJobId(job.getId());
        issue.setDefCode("-");
        issue.setSeverity(ValidationIssue.Severity.ERROR);
        issue.setMessage("B5A-owner-issue-secret");
        this.issueRepository.save(issue);

        assertThatThrownBy(() -> this.jobService.findIssues(job.getId(), 0, 50))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void cancelOtherOwnerJobReturnsNotFoundWithoutLeakingTerminalState() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-job-cancel-other");
        Job job = createJob(other, Job.JobType.EXPORT, Job.JobStatus.COMPLETED);

        assertThatThrownBy(() -> this.jobService.cancel(job.getId(), "test"))
                .as("他人作业即使已终态也必须 404，不得泄露 409 JOB_ALREADY_FINAL")
                .isInstanceOf(ResourceNotFoundException.class);
        assertThat(this.jobRepository.findById(job.getId()).orElseThrow().getStatus())
                .as("越权取消不得触碰作业状态")
                .isEqualTo(Job.JobStatus.COMPLETED);
    }

    @Test
    void findTaskOtherOwnerReturnsEmpty() {
        Task other = createAs(TENANT_B, USER_B, "B5A-owner-job-findTask-other");

        assertThat(this.jobService.findTask(other.getId())).isEmpty();
    }

    @Test
    void jobOfHistoricalTaskWithoutOwnerFailsClosed() {
        this.jdbcTemplate.update("INSERT INTO tasks(type, title, current_step, status) "
                + "VALUES ('EXPORT', ?, 'SELECT_DEFS', 'ACTIVE')", "B5A-owner-job-historical");
        Long taskId = this.jdbcTemplate.queryForObject(
                "SELECT id FROM tasks WHERE title = ?", Long.class, "B5A-owner-job-historical");
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.COMPLETED);
        job = this.jobRepository.save(job);
        Long jobId = job.getId();

        assertThatThrownBy(() -> this.jobService.findById(jobId))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> this.jobService.findByTaskId(taskId))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThat(this.jobService.findTask(taskId)).isEmpty();
    }

    private Job createJob(Task task, Job.JobType type, Job.JobStatus status) {
        Job job = new Job();
        job.setTaskId(task.getId());
        job.setJobType(type);
        job.setStatus(status);
        return this.jobRepository.save(job);
    }

    private Task createAs(long tenantId, long userId, String title) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
            return this.taskService.create(Task.TaskType.EXPORT, title);
        }
    }

    private TaskService.CreateOutcome createIdempotentAs(long tenantId, long userId,
                                                         String title, String runId) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
            return this.taskService.createIdempotent(Task.TaskType.EXPORT, title, runId);
        }
    }

    private List<Long> ownerOf(Long taskId) {
        return this.jdbcTemplate.queryForObject(
                "SELECT tenant_id, user_id FROM tasks WHERE id = ?",
                (rs, rowNum) -> List.of(rs.getLong("tenant_id"), rs.getLong("user_id")), taskId);
    }
}
