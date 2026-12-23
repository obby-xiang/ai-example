package com.example.configmgr.job.service;

import com.example.configmgr.ai.gate.ImportPrecheckFacts;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ImportPrecheckLaunchTest {

    private static final long TASK_ID = 21L;

    private final JobRepository jobRepository = mock(JobRepository.class);

    private final JobCancellationRegistry cancellationRegistry = mock(JobCancellationRegistry.class);

    private final JobHeartbeatRegistry heartbeatRegistry = mock(JobHeartbeatRegistry.class);

    private final AsyncJobExecutor asyncJobExecutor = mock(AsyncJobExecutor.class);

    private final TaskService taskService = mock(TaskService.class);

    private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);

    private final FileStorageService fileStorage = mock(FileStorageService.class);

    private JobService jobService;

    @BeforeEach
    void setUp() throws Exception {
        this.jobService = new JobService(this.jobRepository, mock(ValidationIssueRepository.class),
                this.cancellationRegistry, this.heartbeatRegistry, mock(JobTerminalWriter.class),
                this.asyncJobExecutor, this.taskService, mock(TaskItemRepository.class),
                mock(ConfigStagingRowRepository.class), mock(JobItemRepository.class), this.taskFileRepository,
                this.fileStorage, mock(PlatformTransactionManager.class));
        when(this.jobRepository.save(any(Job.class))).thenAnswer(invocation -> {
            Job job = invocation.getArgument(0);
            job.setId(100L);
            return job;
        });
        when(this.jobRepository.findByTaskId(TASK_ID)).thenReturn(List.of());
        when(this.jobRepository.findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(anyLong(), any(), any()))
                .thenReturn(Optional.empty());
        when(this.heartbeatRegistry.isRunnerBegun(100L)).thenReturn(true);
        when(this.fileStorage.digest("A.xlsx")).thenReturn(new FileStorageService.FileDigest("shaA", 10L));
        when(this.fileStorage.digest("B.xlsx")).thenReturn(new FileStorageService.FileDigest("shaB", 20L));
    }

    @Test
    void createsPrecheckJobAndWritesStepInOneLaunch() throws Exception {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        List<TaskFile> uploads = List.of(uploadFile("A"), uploadFile("B"));
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD")).thenReturn(uploads);
        String approvedHash = approvedHash(uploads);
        clearInvocations(this.fileStorage);

        Job job = this.jobService.createAndStartPrecheck(TASK_ID, approvedHash, null);

        assertThat(job.getJobType()).isEqualTo(Job.JobType.PRECHECK);
        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.PENDING);
        var order = inOrder(this.jobRepository, this.taskService);
        order.verify(this.jobRepository).save(any(Job.class));
        order.verify(this.taskService).writeImportPrecheckStepAfterJobLaunch(TASK_ID);
        verify(this.fileStorage, times(1)).digest("A.xlsx");
        verify(this.fileStorage, times(1)).digest("B.xlsx");
    }

    @Test
    void createsPrecheckJobReusesLockedTaskWithoutSecondLockOrTaskReload() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        List<TaskFile> uploads = List.of(uploadFile("A"), uploadFile("B"));
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD")).thenReturn(uploads);

        this.jobService.createAndStartPrecheck(TASK_ID, approvedHash(uploads), null);

        verify(this.taskService, times(1)).lockForUpdate(TASK_ID);
        verify(this.taskService, never()).findByIdRaw(TASK_ID);
    }

    @Test
    void refusesWhenAnySelectedDefinitionHasNoUpload() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD"))
                .thenReturn(List.of(uploadFile("A")));

        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, approvedHash(List.of(
                uploadFile("A"), uploadFile("B"))), null))
                .isInstanceOf(ConflictException.class);

        verify(this.jobRepository, never()).save(any(Job.class));
        verify(this.taskService, never()).writeImportPrecheckStepAfterJobLaunch(TASK_ID);
    }

    @Test
    void refusesWhenApprovedLaunchFactsHashDoesNotMatchCurrentFiles() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD"))
                .thenReturn(List.of(uploadFile("A"), uploadFile("B")));

        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, "stale-hash", null))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("PRECHECK_STALE"));

        verify(this.jobRepository, never()).save(any(Job.class));
    }

    @Test
    void refusesDuplicateUploadRowsForSelectedDefinition() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        List<TaskFile> uploads = List.of(uploadFile("A"), uploadFile("A"), uploadFile("B"));
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD")).thenReturn(uploads);

        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, approvedHash(uploads), null))
                .isInstanceOf(ConflictException.class);

        verify(this.jobRepository, never()).save(any(Job.class));
    }

    @Test
    void allowsCompletedTaskRerunAfterPrecheckSuccess() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        task.setStatus(Task.TaskStatus.COMPLETED);
        List<TaskFile> uploads = List.of(uploadFile("A"), uploadFile("B"));
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD")).thenReturn(uploads);

        Job job = this.jobService.createAndStartPrecheck(TASK_ID, approvedHash(uploads), null);

        assertThat(job.getJobType()).isEqualTo(Job.JobType.PRECHECK);
        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.PENDING);
    }

    @Test
    void allowsFailedTaskRetry() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        task.setStatus(Task.TaskStatus.FAILED);
        List<TaskFile> uploads = List.of(uploadFile("A"), uploadFile("B"));
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD")).thenReturn(uploads);

        Job job = this.jobService.createAndStartPrecheck(TASK_ID, approvedHash(uploads), null);

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.PENDING);
    }

    @Test
    void allowsRejectedTaskAtUploadStepToCreateNewPrecheck() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        task.setStatus(Task.TaskStatus.COMPLETED);
        task.setReviewStatus(com.example.configmgr.task.entity.ReviewStatus.REJECTED);
        List<TaskFile> uploads = List.of(uploadFile("A"), uploadFile("B"));
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD")).thenReturn(uploads);

        Job job = this.jobService.createAndStartPrecheck(TASK_ID, approvedHash(uploads), null);

        assertThat(job.getJobType()).isEqualTo(Job.JobType.PRECHECK);
        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.PENDING);
        verify(this.taskService).writeImportPrecheckStepAfterJobLaunch(TASK_ID);
    }

    @Test
    void refusesCancelledTaskAndSuccessfulPublishWithoutPendingRow() {
        Task cancelled = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        cancelled.setStatus(Task.TaskStatus.CANCELLED);
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(cancelled);
        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, "hash", null))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("TASK_FINALIZED"));
        verify(this.jobRepository, never()).save(any(Job.class));

        Task published = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        published.setStatus(Task.TaskStatus.COMPLETED);
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(published);
        when(this.jobRepository.findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(
                anyLong(), any(), any())).thenReturn(Optional.of(new Job()));
        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, "hash", null))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("TASK_FINALIZED"));
        verify(this.jobRepository, never()).save(any(Job.class));
    }

    @Test
    void refusesReviewLockedTaskWithoutPendingRow() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "UPLOAD");
        List<TaskFile> uploads = List.of(uploadFile("A"), uploadFile("B"));
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);
        when(this.taskFileRepository.findByTaskIdAndFileType(TASK_ID, "UPLOAD")).thenReturn(uploads);
        org.mockito.Mockito.doThrow(new ConflictException("REVIEW_LOCKED", "locked"))
                .when(this.taskService).assertReviewInputUnlocked(task);

        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, approvedHash(uploads), null))
                .isInstanceOf(ConflictException.class)
                .satisfies(ex -> assertThat(((ConflictException) ex).getCode()).isEqualTo("REVIEW_LOCKED"));
        verify(this.jobRepository, never()).save(any(Job.class));
    }

    @Test
    void refusesWhenTaskIsNotAtUploadStep() {
        Task task = uploadReadyTask(Task.TaskType.IMPORT, "PRECHECK");
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);

        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, "hash", null))
                .isInstanceOf(ConflictException.class);

        verify(this.jobRepository, never()).save(any(Job.class));
        verify(this.taskService, never()).writeImportPrecheckStepAfterJobLaunch(TASK_ID);
    }

    @Test
    void refusesWhenTaskIsNotImport() {
        Task task = uploadReadyTask(Task.TaskType.EXPORT, "UPLOAD");
        when(this.taskService.lockForUpdate(TASK_ID)).thenReturn(task);

        assertThatThrownBy(() -> this.jobService.createAndStartPrecheck(TASK_ID, "hash", null))
                .isInstanceOf(ConflictException.class);

        verify(this.jobRepository, never()).save(any(Job.class));
    }

    private String approvedHash(List<TaskFile> uploads) {
        ImportPrecheckFacts.LaunchSnapshot snapshot = ImportPrecheckFacts.launch(TASK_ID, List.of("A", "B"),
                uploads, this.fileStorage);
        return ImportPrecheckFacts.launchFactsHash(snapshot);
    }

    private static Task uploadReadyTask(Task.TaskType type, String step) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(type);
        task.setTitle("导入任务");
        task.setCurrentStep(step);
        task.setStatus(Task.TaskStatus.ACTIVE);
        List<TaskItem> items = new ArrayList<>();
        for (String code : List.of("A", "B")) {
            TaskItem item = new TaskItem();
            item.setDefCode(code);
            items.add(item);
        }
        task.setItems(items);
        return task;
    }

    private static TaskFile uploadFile(String defCode) {
        TaskFile file = new TaskFile();
        file.setTaskId(TASK_ID);
        file.setDefCode(defCode);
        file.setFileType("UPLOAD");
        file.setStoragePath(defCode + ".xlsx");
        file.setOriginalPath(defCode + ".xlsx");
        file.setFileName(defCode + ".xlsx");
        file.setVersion(1L);
        return file;
    }
}
