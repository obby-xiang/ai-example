package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.data.repo.ReferenceValueRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.definition.service.DependencyResolver;
import com.example.configmgr.excel.ExcelReader;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 预检执行器的异常收敛边界：依赖环必须由 {@code run} 自己的 catch 收敛为 FAILED，
 * 不能在进入 {@code try} 前逃逸并把作业悬置在 PENDING。
 */
@ExtendWith(MockitoExtension.class)
class PrecheckJobRunnerTest {

    @Mock
    private DefinitionService definitionService;
    @Mock
    private DependencyResolver dependencyResolver;
    @Mock
    private ConfigDataRowRepository dataRowRepository;
    @Mock
    private ConfigStagingRowRepository stagingRowRepository;
    @Mock
    private ReferenceValueRepository referenceValueRepository;
    @Mock
    private PrecheckReferenceIndexService referenceIndexService;
    @Mock
    private com.example.configmgr.common.ManagedEntityReleaser entityReleaser;
    @Mock
    private TaskItemRepository taskItemRepository;
    @Mock
    private TaskFileRepository taskFileRepository;
    @Mock
    private ValidationIssueRepository issueRepository;
    @Mock
    private ExcelReader excelReader;
    @Mock
    private FileStorageService fileStorage;
    @Mock
    private AppProperties appProperties;
    @Mock
    private JobCancellationRegistry cancellationRegistry;
    @Mock
    private TaskService taskService;
    @Mock
    private JobProgressService progressService;
    @Mock
    private JobTerminalWriter terminalWriter;
    @Mock
    private JobRepository jobRepository;

    @InjectMocks
    private PrecheckJobRunner runner;

    @Test
    void dependencySortFailureIsConvergedByRunCatch() {
        Job job = new Job();
        job.setId(11L);
        job.setTaskId(22L);
        job.setJobType(Job.JobType.PRECHECK);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A")))
                .thenThrow(new IllegalStateException("configuration definitions form a dependency cycle"));

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
        verify(progressService, never()).markRunning(anyLong(), anyInt());
    }

    @Test
    void dependencySortFailureStillClearsOldStagingForImportTask() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A")))
                .thenThrow(new IllegalStateException("configuration definitions form a dependency cycle"));

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository).deleteByTaskId(22L);
        verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        verify(referenceIndexService).clearStaleJobIndexes();
        verify(referenceIndexService).clearJobIndexes(11L);
        var ordered = inOrder(referenceIndexService, stagingRowRepository);
        ordered.verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        ordered.verify(stagingRowRepository).deleteByTaskId(22L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    @Test
    void requireWritableFailureStillClearsOldStagingForImportTask() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        ConfigDefinition noKey = new ConfigDefinition();
        noKey.setCode("A");
        noKey.setFields(List.of());
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        when(definitionService.findByCode("A")).thenReturn(noKey);

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository).deleteByTaskId(22L);
        verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        verify(referenceIndexService).clearJobIndexes(11L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    @Test
    void emptyImportTaskClearsOldIndexesAndJobIndexesBeforeFailing() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of());

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository).deleteByTaskId(22L);
        verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        verify(referenceIndexService).clearStaleJobIndexes();
        verify(referenceIndexService).clearJobIndexes(11L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    @Test
    void taskCleanupFailureFailsClosedBeforeDeletingStaging() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(referenceIndexService.clearTaskIndexes(22L, 11L))
                .thenThrow(new PrecheckReferenceIndexService.TaskCleanupBlockedException(22L, 6L));

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository, never()).deleteByTaskId(22L);
        verify(referenceIndexService, never()).clearStaleJobIndexes();
        verify(referenceIndexService).clearJobIndexes(11L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    private static Job precheckJob() {
        Job job = new Job();
        job.setId(11L);
        job.setTaskId(22L);
        job.setJobType(Job.JobType.PRECHECK);
        return job;
    }
}
