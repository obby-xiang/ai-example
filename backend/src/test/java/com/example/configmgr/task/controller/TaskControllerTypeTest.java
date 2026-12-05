package com.example.configmgr.task.controller;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TaskControllerTypeTest {

    private TaskService taskService;
    private TaskController controller;

    @BeforeEach
    void setUp() {
        this.taskService = mock(TaskService.class);
        this.controller = new TaskController(this.taskService, mock(TaskSseService.class),
                mock(JobRepository.class), mock(TaskFileRepository.class));
    }

    @Test
    void blankCreateTypeIsRejectedBeforeService() {
        assertThatThrownBy(() -> this.controller.create(Map.of("type", "   ")))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.TASK_TYPE_INVALID));
        verifyNoInteractions(this.taskService);
    }

    @Test
    void blankCreateTitleIsRejectedBeforeService() {
        assertThatThrownBy(() -> this.controller.create(Map.of("type", "EXPORT", "title", "   ")))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.TASK_TITLE_EMPTY));
        verifyNoInteractions(this.taskService);
    }

    @Test
    void createNormalizesTrimmedTypeWithRootLocale() {
        Task task = new Task();
        when(this.taskService.create(Task.TaskType.IMPORT, "导入任务")).thenReturn(task);

        this.controller.create(Map.of("type", " import "));

        verify(this.taskService).create(Task.TaskType.IMPORT, "导入任务");
    }

    @Test
    void unknownCreateTypeIsRejectedBeforeService() {
        assertThatThrownBy(() -> this.controller.create(Map.of("type", "not-a-type")))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> org.assertj.core.api.Assertions.assertThat(ex.getCode())
                                .isEqualTo(ErrorCodes.TASK_TYPE_INVALID));
        verifyNoInteractions(this.taskService);
    }

    @Test
    void listNormalizesTypeAndStatusLikeQueryParams() {
        when(this.taskService.search(any(), any(), any(), any())).thenReturn(Page.empty());

        this.controller.list(" export ", " active ", null, 0, 10);

        verify(this.taskService).search(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE, null,
                PageRequest.of(0, 10));
    }
}
