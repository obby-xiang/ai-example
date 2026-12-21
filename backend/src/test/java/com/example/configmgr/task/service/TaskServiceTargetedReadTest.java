package com.example.configmgr.task.service;

import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 定向读取服务方法：任务列表限量标量投影、最近作业单条投影、EXPORT 文件 defCode 投影。
 */
@ExtendWith(MockitoExtension.class)
class TaskServiceTargetedReadTest {

    @Mock
    private TaskRepository taskRepository;

    @Mock
    private TaskItemRepository taskItemRepository;

    @Mock
    private TaskFileRepository taskFileRepository;

    @Mock
    private JobRepository jobRepository;

    @InjectMocks
    private TaskService taskService;

    @Test
    void listRecentTasksUsesBoundedPageAndAuthoritativeCount() {
        TaskRepository.RecentTaskRow row = mock(TaskRepository.RecentTaskRow.class);
        when(row.getId()).thenReturn(7L);
        when(row.getType()).thenReturn(Task.TaskType.EXPORT);
        when(row.getTitle()).thenReturn("最近任务");
        when(row.getCurrentStep()).thenReturn("SELECT_DEFS");
        when(row.getStatus()).thenReturn(Task.TaskStatus.ACTIVE);
        when(this.taskRepository.findRecentRows(any(Pageable.class))).thenReturn(List.of(row));
        when(this.taskRepository.count()).thenReturn(25L);

        TaskService.TaskListSnapshot snapshot = this.taskService.listRecentTasks(20);

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(this.taskRepository).findRecentRows(page.capture());
        assertThat(page.getValue().getPageNumber()).isZero();
        assertThat(page.getValue().getPageSize()).isEqualTo(20);
        assertThat(snapshot.total()).isEqualTo(25L);
        assertThat(snapshot.rows()).containsExactly(
                new TaskService.TaskListRow(7L, Task.TaskType.EXPORT, "最近任务", "SELECT_DEFS", Task.TaskStatus.ACTIVE));
        verify(this.taskRepository, never()).findAllOrdered();
        verify(this.taskRepository, never()).findAll();
        verify(this.taskItemRepository, never()).findByTaskIdOrderBySortOrder(any());
    }

    @Test
    void listRecentTasksEmptyRowsKeepsAuthoritativeCount() {
        when(this.taskRepository.findRecentRows(any(Pageable.class))).thenReturn(List.of());
        when(this.taskRepository.count()).thenReturn(3L);

        TaskService.TaskListSnapshot snapshot = this.taskService.listRecentTasks(20);

        assertThat(snapshot.total()).isEqualTo(3L);
        assertThat(snapshot.rows()).isEmpty();
        verify(this.taskRepository, times(1)).count();
    }

    @Test
    void listRecentTasksNonPositiveLimitStillReturnsAuthoritativeCount() {
        when(this.taskRepository.count()).thenReturn(5L);

        TaskService.TaskListSnapshot snapshot = this.taskService.listRecentTasks(0);

        assertThat(snapshot.total()).isEqualTo(5L);
        assertThat(snapshot.rows()).isEmpty();
        verify(this.taskRepository, never()).findRecentRows(any());
        verify(this.taskRepository, times(1)).count();
    }

    @Test
    void listRecentTasksIsReadOnlyTransactional() throws NoSuchMethodException {
        org.springframework.transaction.annotation.Transactional annotation = TaskService.class
                .getMethod("listRecentTasks", int.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class);

        assertThat(annotation).isNotNull();
        assertThat(annotation.readOnly()).isTrue();
    }

    @Test
    void findLatestJobUsesSingleRowScalarProjection() {
        JobRepository.LatestJobRef ref = mock(JobRepository.LatestJobRef.class);
        when(this.jobRepository.findLatestRefs(eq(42L), any(Pageable.class))).thenReturn(List.of(ref));

        Optional<JobRepository.LatestJobRef> latest = this.taskService.findLatestJob(42L);

        assertThat(latest).containsSame(ref);
        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(this.jobRepository).findLatestRefs(eq(42L), page.capture());
        assertThat(page.getValue().getPageNumber()).isZero();
        assertThat(page.getValue().getPageSize()).isEqualTo(1);
        verify(this.jobRepository, never()).findByTaskIdOrderByCreatedAtDescIdDesc(42L);
        verify(this.jobRepository, never()).findByTaskId(42L);
    }

    @Test
    void findLatestJobReturnsEmptyWhenNoRows() {
        when(this.jobRepository.findLatestRefs(eq(42L), any(Pageable.class))).thenReturn(List.of());

        assertThat(this.taskService.findLatestJob(42L)).isEmpty();
    }

    @Test
    void findExportDefCodesQueriesOnlyExportTypeScalarColumn() {
        when(this.taskFileRepository.findDefCodesByTaskIdAndFileType(42L, "EXPORT"))
                .thenReturn(List.of("D01", "D02"));

        List<String> codes = this.taskService.findExportDefCodes(42L);

        assertThat(codes).containsExactly("D01", "D02");
        verify(this.taskFileRepository, never()).findByTaskId(42L);
        verify(this.taskFileRepository, never()).findByTaskIdAndFileType(42L, "EXPORT");
    }
}
