package com.example.configmgr.job.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 异步启动失败收敛的异常边界：afterCommit 内的二级失败不得逃逸，也不得把未知结局伪报成终态。
 */
@ExtendWith(MockitoExtension.class)
class JobServiceRunnerStartFailureTest {

    private static final long TASK_ID = 7L;
    private static final long JOB_ID = 42L;

    @Mock
    private JobRepository jobRepository;
    @Mock
    private ValidationIssueRepository issueRepository;
    @Mock
    private TaskSseService taskSseService;
    @Mock
    private JobCancellationRegistry cancellationRegistry;
    @Mock
    private JobHeartbeatRegistry heartbeatRegistry;
    @Mock
    private JobTerminalWriter terminalWriter;
    @Mock
    private AsyncJobExecutor asyncJobExecutor;
    @Mock
    private TaskService taskService;
    @Mock
    private TaskItemRepository taskItemRepository;
    @Mock
    private JobItemRepository jobItemRepository;
    @Mock
    private TaskFileRepository taskFileRepository;
    @Mock
    private FileStorageService fileStorageService;
    @Mock
    private PlatformTransactionManager transactionManager;

    @InjectMocks
    private JobService jobService;

    private ListAppender<ILoggingEvent> logs;

    @AfterEach
    void cleanSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        if (this.logs != null) {
            ((Logger) LoggerFactory.getLogger(JobService.class)).detachAppender(this.logs);
        }
    }

    @Test
    void afterCommitConvergenceFailureDoesNotEscapeAndIsObservable() {
        Job job = startJobInSynchronization();
        RuntimeException executorFailure = new RuntimeException("executor rejected");
        RuntimeException preReadFailure = new RuntimeException("database unavailable");
        doThrow(executorFailure).when(asyncJobExecutor).execute(any());
        Job persisted = new Job();
        persisted.setId(JOB_ID);
        persisted.setStatus(Job.JobStatus.FAILED);
        persisted.setFinishedAt(LocalDateTime.now());
        persisted.setErrorCount(1);
        when(jobRepository.findById(JOB_ID)).thenThrow(preReadFailure).thenReturn(Optional.of(persisted));
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));

        assertThatCode(this::runAfterCommit).doesNotThrowAnyException();

        verify(heartbeatRegistry).endRunner(JOB_ID);
        verify(heartbeatRegistry).clear(JOB_ID);
        verify(cancellationRegistry).unregister(JOB_ID);
        verify(issueRepository).save(any(ValidationIssue.class));
        verify(terminalWriter).completeNow(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0), anyMap());
        assertThat(job.getStatus()).as("只同步真实持久化状态").isEqualTo(Job.JobStatus.FAILED);
        assertThat(executorFailure.getSuppressed()).anySatisfy(suppressed ->
                assertThat(suppressed).isSameAs(preReadFailure));
        assertThat(messages()).anyMatch(m -> m.contains("Failed to start async job execution"))
                .anyMatch(m -> m.contains("pre-read failed"))
                .anyMatch(m -> m.contains("secondary failures"));
    }

    @Test
    void completeNowFailureRemainsObservableAndDoesNotInventTerminalState() {
        Job job = startJobInSynchronization();
        RuntimeException executorFailure = new RuntimeException("executor rejected");
        RuntimeException terminalFailure = new RuntimeException("terminal write failed");
        doThrow(executorFailure).when(asyncJobExecutor).execute(any());
        Job persisted = new Job();
        persisted.setId(JOB_ID);
        persisted.setStatus(Job.JobStatus.PENDING);
        when(jobRepository.findById(JOB_ID)).thenReturn(Optional.of(persisted));
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));
        doThrow(terminalFailure).when(terminalWriter)
                .completeNow(any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyMap());

        assertThatCode(this::runAfterCommit).doesNotThrowAnyException();

        verify(terminalWriter).completeNow(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0), anyMap());
        assertThat(job.getStatus()).as("completeNow 失败不得把返回对象伪写成 FAILED").isEqualTo(Job.JobStatus.PENDING);
        assertThat(executorFailure.getSuppressed()).anySatisfy(suppressed ->
                assertThat(suppressed).isSameAs(terminalFailure));
        assertThat(messages()).anyMatch(m -> m.contains("terminal write unconfirmed"))
                .anyMatch(m -> m.contains("left job PENDING"));
        ArgumentCaptor<ValidationIssue> savedIssue = ArgumentCaptor.forClass(ValidationIssue.class);
        verify(issueRepository).save(savedIssue.capture());
        assertThat(savedIssue.getValue().getMessage())
                .as("issue 不得在终态写之前声称已收敛为 FAILED")
                .isEqualTo("作业异步启动失败（如线程池拒绝），作业未执行，处理结果以作业当前状态为准")
                .doesNotContain("已收敛为 FAILED");
    }

    private Job startJobInSynchronization() {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setStatus(Task.TaskStatus.ACTIVE);
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        when(jobRepository.findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(anyLong(), any(), any()))
                .thenReturn(Optional.empty());
        when(jobRepository.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(jobRepository.save(any(Job.class))).thenAnswer(invocation -> {
            Job saved = invocation.getArgument(0);
            saved.setId(JOB_ID);
            return saved;
        });
        when(heartbeatRegistry.beginRunner(JOB_ID)).thenReturn(true);
        this.logs = attachJobServiceLogs();
        TransactionSynchronizationManager.initSynchronization();
        return jobService.createAndStart(TASK_ID, Job.JobType.PRECHECK);
    }

    private void runAfterCommit() {
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            synchronization.afterCommit();
        }
    }

    private List<String> messages() {
        return this.logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static ListAppender<ILoggingEvent> attachJobServiceLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger(JobService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }
}
