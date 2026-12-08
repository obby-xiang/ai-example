package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.definition.service.DependencyResolver;
import com.example.configmgr.excel.ExcelReader;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSseService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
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
    private TaskSseService taskSseService;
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

        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0), anyMap());
        verify(progressService, never()).markRunning(anyLong(), anyInt());
    }
}
