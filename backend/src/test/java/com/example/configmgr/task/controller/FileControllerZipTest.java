package com.example.configmgr.task.controller;

import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelTemplateBuilder;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.FileUploadService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FileControllerZipTest {

    private final TaskService taskService = mock(TaskService.class);
    private final FileUploadService fileUploadService = mock(FileUploadService.class);
    private final FileController controller = new FileController(mock(FileStorageService.class),
            mock(TaskFileRepository.class), mock(TaskItemRepository.class), mock(TaskRepository.class),
            mock(DefinitionService.class), mock(ExcelTemplateBuilder.class), taskService, fileUploadService);

    @Test
    void jsonUploadDelegatesKindFileIdsAndDefCodesToUploadService() throws Exception {
        Task locked = new Task();
        locked.setId(1L);
        when(taskService.lockForUpdate(1L)).thenReturn(locked);
        Map<String, Object> result = Map.of("count", 1, "matchedFiles", List.of());
        when(fileUploadService.uploadToTask(locked, "ZIP", List.of("f-1"), List.of("ROLE_DICT")))
                .thenReturn(result);

        ApiResponse<Map<String, Object>> response = controller.upload(1L,
                new FileController.UploadRequest("ZIP", List.of("f-1"), List.of("ROLE_DICT")));

        assertThat(response.getData()).isEqualTo(result);
        verify(fileUploadService).uploadToTask(locked, "ZIP", List.of("f-1"), List.of("ROLE_DICT"));
    }
}
