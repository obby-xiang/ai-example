package com.example.configmgr.task.controller;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.FileUploadMetadataStore;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 任务删除后的子表写入映射 404；两段上传中 TaskFile 落库 FK 冲突时释放已消费元数据并保留物理文件。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:r113-file-task-gone;DB_CLOSE_DELAY=-1",
        "app.file.storage-path=./target/r113-file-task-gone"
})
class FileControllerTaskGoneTest {

    private static final String DEF_CODE = "R113_UPLOAD";

    private static final String FILE_ID = "r113-upload-key.xlsx";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private com.example.configmgr.definition.service.DefinitionService definitionService;

    @MockitoBean
    private FileStorageService fileStorage;
    @MockitoBean
    private TaskFileRepository taskFileRepository;
    @MockitoBean
    private FileUploadMetadataStore metadataStore;

    @Test
    void uploadOnMissingTaskReturns404BeforeWriting() throws Exception {
        mockMvc.perform(post("/api/tasks/{id}/files/upload", 999_999L)
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(uploadPayload("RESOURCE_MISSING.xlsx")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verifyNoInteractions(fileStorage, metadataStore);
    }

    @Test
    void putOnMissingTaskReturns404BeforeWriting() throws Exception {
        mockMvc.perform(put("/api/tasks/{id}/files/{defCode}", 999_999L, DEF_CODE)
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("x".getBytes()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verifyNoInteractions(fileStorage);
    }

    @Test
    void uploadFkConflictReleasesMetadataWithoutDeletingUploadedBytes() throws Exception {
        ensureDefinition();
        long taskId = taskWithItem();
        when(fileStorage.digest(FILE_ID)).thenReturn(new FileStorageService.FileDigest("digest-1", 1L));
        FileUploadMetadataStore.FileUploadMetadata metadata = new FileUploadMetadataStore.FileUploadMetadata(
                1L, 101L, FILE_ID, DEF_CODE + ".xlsx", 1L, "digest-1",
                FileUploadMetadataStore.STATUS_AVAILABLE, null, null, null, null);
        when(metadataStore.find(1L, 101L, FILE_ID)).thenReturn(Optional.of(metadata));
        when(metadataStore.consume(eq(metadata), eq(taskId), eq(DEF_CODE), eq("EXCEL"), anyString()))
                .thenAnswer(invocation -> new FileUploadMetadataStore.ConsumeResult(
                        FileUploadMetadataStore.ConsumeResult.Outcome.CONSUMED, metadata));
        when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(taskId, DEF_CODE, "UPLOAD"))
                .thenReturn(Optional.empty());
        when(taskFileRepository.save(any(TaskFile.class)))
                .thenThrow(new DataIntegrityViolationException("fk: task deleted"));

        mockMvc.perform(post("/api/tasks/{id}/files/upload", taskId)
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(uploadPayload(FILE_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verify(metadataStore).release(eq(metadata), eq(taskId), anyString());
        verify(fileStorage, org.mockito.Mockito.never()).delete(anyString());
    }

    @Test
    void putFkConflictCleansNewFileAndReturns404() throws Exception {
        long taskId = taskWithItem();
        when(fileStorage.allocate(".xlsx"))
                .thenReturn(new com.example.configmgr.file.StoredFile("r113-put-key.xlsx",
                        java.nio.file.Path.of("/tmp/r113-put.xlsx")));
        when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(anyLong(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        when(taskFileRepository.saveAndFlush(any(TaskFile.class)))
                .thenThrow(new DataIntegrityViolationException("fk: task deleted"));

        mockMvc.perform(put("/api/tasks/{id}/files/{defCode}", taskId, DEF_CODE)
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("x".getBytes()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verify(fileStorage).delete("r113-put-key.xlsx");
    }

    private String uploadPayload(String fileId) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                new FileController.UploadRequest("EXCEL", List.of(fileId), List.of(DEF_CODE)));
    }

    private void ensureDefinition() {
        if (!this.definitionService.findAll().stream().anyMatch(def -> DEF_CODE.equals(def.getCode()))) {
            com.example.configmgr.definition.entity.ConfigDefinition definition =
                    new com.example.configmgr.definition.entity.ConfigDefinition();
            definition.setCode(DEF_CODE);
            definition.setName("R113 上传定义");
            definition.setLevel(com.example.configmgr.definition.entity.ConfigDefinition.ConfigLevel.GLOBAL);
            this.definitionService.save(definition);
        }
    }

    private long taskWithItem() {
        Task task = taskService.create(Task.TaskType.EXPORT, "R113-FILE-TASK");
        TaskItem item = new TaskItem();
        item.setTaskId(task.getId());
        item.setDefCode(DEF_CODE);
        taskItemRepository.save(item);
        return task.getId();
    }
}
