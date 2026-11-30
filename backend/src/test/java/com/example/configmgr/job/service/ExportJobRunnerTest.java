package com.example.configmgr.job.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:export-frozen-input;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/export-frozen-input-files"
})
class ExportJobRunnerTest {

    @Autowired
    private TaskService taskService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private ExportJobRunner exportJobRunner;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoBean
    private ExportJobInputStore inputStore;

    @Test
    void readsOnlyFrozenJobInput() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "冻结输入唯一来源");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        ExportJobInput frozen = new ExportJobInput(task.getId(), List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "EQ", "value", "CNY"))))),
                3L, "sha256:frozen");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isPresent()
                .get().extracting(file -> file.getRowCount()).isEqualTo(1);
        verify(this.inputStore).read(1L, 101L, job.getId());
    }

    @Test
    void frozenItemsSurviveTaskSelectionChangesAfterLaunch() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "启动后改选仍执行冻结集");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        ExportJobInput frozen = new ExportJobInput(task.getId(), List.of(
                new ExportJobInput.Item("CURRENCY", Map.of())), 4L, "sha256:frozen-selection");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);
        new TransactionTemplate(this.transactionManager).executeWithoutResult(
                ignored -> this.taskItemRepository.deleteByTaskId(task.getId()));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isPresent();
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "ROLE_DICT", "EXPORT")).isEmpty();
    }

    @Test
    void failsWhenFrozenJobInputCannotBeRead() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "冻结输入读取失败");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        when(this.inputStore.read(1L, 101L, job.getId()))
                .thenThrow(new IllegalStateException("Failed to read export job input"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(finished.getErrorCount()).isEqualTo(1);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isEmpty();
    }

    @Test
    void emptyFormExportsEverythingAndCleansUpFrozenInput() {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "空表单全量与快照回收");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        ExportJobInput frozen = new ExportJobInput(task.getId(), List.of(
                new ExportJobInput.Item("CURRENCY", Map.of())), 1L, "sha256:empty");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isPresent()
                .get().extracting(file -> file.getRowCount()).isEqualTo(5);
        verify(this.inputStore).renew(1L, 101L, job.getId());
        verify(this.inputStore).delete(1L, 101L, job.getId());
    }

    private Job job(Long taskId) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        return this.jobRepository.save(job);
    }
}
