package com.example.configmgr.task.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskServiceContinuationTest {

    private static final long TENANT_ID = 1L;
    private static final long USER_ID = 101L;

    private final TaskRepository taskRepository = mock(TaskRepository.class);

    private final TaskService service = service();

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(TENANT_ID, USER_ID);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void sameRunRetryReusesTheTaskWithoutCreatingAnother() {
        java.util.concurrent.atomic.AtomicReference<Task> saved = new java.util.concurrent.atomic.AtomicReference<>();
        when(this.taskRepository.findFirstByTenantIdAndUserIdAndAiCreateRunOrderByIdAsc(
                TENANT_ID, USER_ID, "run-same"))
                .thenReturn(Optional.empty())
                .thenAnswer(invocation -> Optional.ofNullable(saved.get()));
        when(this.taskRepository.saveAndFlush(any(Task.class))).thenAnswer(invocation -> {
            Task task = invocation.getArgument(0);
            task.setId(5L);
            saved.set(task);
            return task;
        });

        TaskService.CreateOutcome first = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-same");
        TaskService.CreateOutcome retry = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-same");

        assertThat(first.reused()).isFalse();
        assertThat(retry.reused()).isTrue();
        assertThat(retry.task().getId()).isEqualTo(5L);
        verify(this.taskRepository, org.mockito.Mockito.times(1)).saveAndFlush(any(Task.class));
    }

    @Test
    void crossRunContinuationKeepsPerRunKeysAndInterleavedRuns() {
        Task task = task(9L, Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
        task.setTitle("导出任务");
        when(this.taskRepository.findByIdForUpdate(9L)).thenReturn(Optional.of(task));
        when(this.taskRepository.findFirstByTenantIdAndUserIdAndAiCreateRunOrderByIdAsc(
                org.mockito.ArgumentMatchers.eq(TENANT_ID), org.mockito.ArgumentMatchers.eq(USER_ID),
                org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(Optional.empty());
        when(this.taskRepository.saveAndFlush(any(Task.class))).thenAnswer(invocation -> invocation.getArgument(0));

        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-a", 9L).reused())
                .isTrue();
        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-a", 9L).reused())
                .as("同 run 同 key 复用").isTrue();
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "另一个标题", "run-a", 9L))
                .as("同 run 异 key 冲突").isInstanceOf(ConflictException.class);

        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "另一个标题", "run-b", 9L).reused())
                .isTrue();
        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-a", 9L).reused())
                .as("交错 run 各自保留 key").isTrue();
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-b", 9L))
                .as("run-b 的旧 key 不能被 run-a 的 key 覆盖").isInstanceOf(ConflictException.class);
    }

    @Test
    void sameRunExplicitContinuationCannotReturnAnotherTaskCreatedInTheRun() {
        java.util.concurrent.atomic.AtomicReference<Task> saved = new java.util.concurrent.atomic.AtomicReference<>();
        when(this.taskRepository.findFirstByTenantIdAndUserIdAndAiCreateRunOrderByIdAsc(
                TENANT_ID, USER_ID, "run-same-target"))
                .thenReturn(Optional.empty())
                .thenAnswer(invocation -> Optional.ofNullable(saved.get()));
        when(this.taskRepository.saveAndFlush(any(Task.class))).thenAnswer(invocation -> {
            Task task = invocation.getArgument(0);
            task.setId(5L);
            saved.set(task);
            return task;
        });
        when(this.taskRepository.findByIdForUpdate(9L))
                .thenReturn(Optional.of(task(9L, Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE)));

        this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-same-target");

        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-same-target", 9L))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("explicit continuation target");
    }

    @Test
    void sameRunContinuationOfTheInRunTaskReusesIt() {
        java.util.concurrent.atomic.AtomicReference<Task> saved = new java.util.concurrent.atomic.AtomicReference<>();
        when(this.taskRepository.findFirstByTenantIdAndUserIdAndAiCreateRunOrderByIdAsc(
                TENANT_ID, USER_ID, "run-same-own"))
                .thenReturn(Optional.empty())
                .thenAnswer(invocation -> Optional.ofNullable(saved.get()));
        when(this.taskRepository.saveAndFlush(any(Task.class))).thenAnswer(invocation -> {
            Task task = invocation.getArgument(0);
            task.setId(5L);
            saved.set(task);
            return task;
        });

        this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-same-own");
        TaskService.CreateOutcome outcome = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-same-own", 5L);

        assertThat(outcome.reused()).isTrue();
        assertThat(outcome.task().getId()).isEqualTo(5L);
    }

    @Test
    void sameRunContinuationOfTheInRunTaskWithDifferentKeyConflicts() {
        java.util.concurrent.atomic.AtomicReference<Task> saved = new java.util.concurrent.atomic.AtomicReference<>();
        when(this.taskRepository.findFirstByTenantIdAndUserIdAndAiCreateRunOrderByIdAsc(
                TENANT_ID, USER_ID, "run-same-own-key"))
                .thenReturn(Optional.empty())
                .thenAnswer(invocation -> Optional.ofNullable(saved.get()));
        when(this.taskRepository.saveAndFlush(any(Task.class))).thenAnswer(invocation -> {
            Task task = invocation.getArgument(0);
            task.setId(5L);
            saved.set(task);
            return task;
        });

        this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-same-own-key");

        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "另一个标题", "run-same-own-key", 5L))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("already created in this turn");
    }

    @Test
    void continuationTargetThatIsMissingCompletedOrWrongTypeFailsClosed() {
        when(this.taskRepository.findByIdForUpdate(9L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-missing", 9L))
                .isInstanceOf(ConflictException.class)
                .extracting("code").isEqualTo(ErrorCodes.TARGET_INVALID);

        Task completed = task(5L, Task.TaskType.EXPORT, Task.TaskStatus.COMPLETED);
        when(this.taskRepository.findByIdForUpdate(5L)).thenReturn(Optional.of(completed));
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-completed", 5L))
                .isInstanceOf(ConflictException.class)
                .extracting("code").isEqualTo(ErrorCodes.TARGET_INVALID);

        Task importTask = task(6L, Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
        when(this.taskRepository.findByIdForUpdate(6L)).thenReturn(Optional.of(importTask));
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", "run-import", 6L))
                .isInstanceOf(ConflictException.class)
                .extracting("code").isEqualTo(ErrorCodes.TARGET_INVALID);
        verify(this.taskRepository, never()).saveAndFlush(any(Task.class));
    }

    @Test
    void effectiveDefinitionCodesSharesEmptyAndClearRules() {
        Task task = task(7L, Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
        com.example.configmgr.task.entity.TaskItem item = new com.example.configmgr.task.entity.TaskItem();
        item.setTaskId(7L);
        item.setDefCode("MERP_HTAX_SS_140");
        task.setItems(java.util.List.of(item));

        assertThat(TaskService.effectiveDefinitionCodes(task, java.util.List.of(), false))
                .containsExactly("MERP_HTAX_SS_140");
        assertThat(TaskService.effectiveDefinitionCodes(task, null, false))
                .containsExactly("MERP_HTAX_SS_140");
        assertThat(TaskService.effectiveDefinitionCodes(task, java.util.List.of(), true)).isEmpty();
        assertThat(TaskService.effectiveDefinitionCodes(task,
                java.util.List.of("MERP_HTAX_SS_030"), false)).containsExactly("MERP_HTAX_SS_030");
    }

    private TaskService service() {
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new TaskService(this.taskRepository, mock(TaskItemRepository.class),
                mock(TaskFileRepository.class), mock(JobRepository.class), mock(JobHeartbeatRegistry.class),
                mock(JobItemRepository.class), mock(ValidationIssueRepository.class),
                mock(ConfigStagingRowRepository.class), mock(FileStorageService.class), transactionManager);
    }

    private static Task task(long id, Task.TaskType type, Task.TaskStatus status) {
        Task task = new Task();
        task.setId(id);
        task.setTenantId(TENANT_ID);
        task.setUserId(USER_ID);
        task.setType(type);
        task.setStatus(status);
        task.setTitle("导出任务");
        task.setCurrentStep(TaskSteps.first(type));
        return task;
    }
}
