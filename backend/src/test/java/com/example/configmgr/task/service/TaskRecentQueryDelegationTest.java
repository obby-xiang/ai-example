package com.example.configmgr.task.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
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
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * TaskService 查询下推的委托边界：findRecent 只发一次带 limit 的 Slice 查询，
 * countOwned 只发一次 owner 计数，均不触碰 findAll。
 */
class TaskRecentQueryDelegationTest {

    private static final long TENANT_ID = 1L;
    private static final long USER_ID = 101L;

    private final TaskRepository taskRepository = mock(TaskRepository.class);

    private final TaskService taskService = new TaskService(taskRepository,
            mock(TaskItemRepository.class),
            mock(TaskFileRepository.class),
            mock(JobRepository.class),
            mock(JobHeartbeatRegistry.class),
            mock(JobItemRepository.class),
            mock(ValidationIssueRepository.class),
            mock(ConfigStagingRowRepository.class),
            mock(FileStorageService.class),
            mock(PlatformTransactionManager.class));

    @Test
    void findRecentUsesOneSliceQueryAndCountOwnedUsesOneOwnerCount() {
        Task task = new Task();
        task.setId(7L);
        PageRequest request = PageRequest.of(0, 20);
        when(this.taskRepository.findByTenantIdAndUserIdOrderByUpdatedAtDescIdDesc(
                TENANT_ID, USER_ID, request)).thenReturn(new SliceImpl<>(List.of(task), request, true));
        when(this.taskRepository.countByTenantIdAndUserId(TENANT_ID, USER_ID)).thenReturn(21L);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            assertThat(this.taskService.findRecent(20)).extracting(Task::getId).containsExactly(7L);
            assertThat(this.taskService.countOwned()).isEqualTo(21L);
        }

        verify(this.taskRepository).findByTenantIdAndUserIdOrderByUpdatedAtDescIdDesc(TENANT_ID, USER_ID, request);
        verify(this.taskRepository).countByTenantIdAndUserId(TENANT_ID, USER_ID);
        verify(this.taskRepository, never()).findAll();
        verify(this.taskRepository, never())
                .findAllByTenantIdAndUserIdOrderByUpdatedAtDescIdDesc(anyLong(), anyLong());
    }

    @Test
    void nonPositiveLimitReturnsEmptyWithoutQueryingRepository() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
            assertThat(this.taskService.findRecent(0)).isEmpty();
            assertThat(this.taskService.findRecent(-1)).isEmpty();
        }

        verifyNoInteractions(this.taskRepository);
    }
}
