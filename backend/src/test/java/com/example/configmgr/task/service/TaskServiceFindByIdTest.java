package com.example.configmgr.task.service;

import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R-153 B2 之后的定向读取修正：{@code Task.items} 是 EAGER，{@code findById} 不得再显式
 * 查一次 task_items；{@code findByIdRaw} 的注释必须与实体 EAGER 行为一致。
 */
@ExtendWith(MockitoExtension.class)
class TaskServiceFindByIdTest {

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
    void findByIdUsesRepositoryHydratedItemsWithoutExplicitItemQuery() {
        Task stored = new Task();
        stored.setId(7L);
        TaskItem item = new TaskItem();
        item.setTaskId(7L);
        item.setDefCode("CURRENCY");
        item.setStatus("READY");
        stored.setItems(List.of(item));
        when(this.taskRepository.findById(7L)).thenReturn(Optional.of(stored));

        Task result = this.taskService.findById(7L);

        assertThat(result).isSameAs(stored);
        assertThat(result.getItems()).extracting(TaskItem::getDefCode).containsExactly("CURRENCY");
        verify(this.taskItemRepository, never()).findByTaskIdOrderBySortOrder(anyLong());
        verify(this.taskRepository, times(1)).findById(7L);
    }

    @Test
    void findByIdRawDelegatesToRepositoryWithoutExtraItemQuery() {
        Task stored = new Task();
        stored.setId(8L);
        stored.setStatus(Task.TaskStatus.ACTIVE);
        TaskItem item = new TaskItem();
        item.setDefCode("DOC_TYPE");
        stored.setItems(List.of(item));
        when(this.taskRepository.findById(8L)).thenReturn(Optional.of(stored));

        Optional<Task> result = this.taskService.findByIdRaw(8L);

        assertThat(result).containsSame(stored);
        assertThat(result.orElseThrow().getItems()).hasSize(1);
        verify(this.taskItemRepository, never()).findByTaskIdOrderBySortOrder(anyLong());
    }
}
