package com.example.configmgr.task.controller;

import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.InputStream;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R1-13 / I-4：任务删除后的子表写入必须映射 404，并且写盘失败要清理已写文件。
 *
 * <p>FileStorageService / TaskFileRepository 用 Mockito 替身，以便精确断言“写盘前未调用”和
 * “FK 冲突后 delete(path) 被调用”；任务存在性与条目匹配仍走真实 H2。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:r113-file-task-gone;DB_CLOSE_DELAY=-1",
        "app.file.storage-path=${java.io.tmpdir}/r113-file-task-gone"
})
class FileControllerTaskGoneTest {

    private static final String DEF_CODE = "R113_UPLOAD";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private DefinitionService definitionService;

    @BeforeEach
    void defineUploadCode() {
        ConfigField key = new ConfigField();
        key.setCode("k");
        key.setLabel("主键");
        key.setFieldType(ConfigField.FieldType.STRING);
        key.setRequired(true);
        key.setKey(true);
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(DEF_CODE);
        definition.setName("上传匹配-" + DEF_CODE);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setSortOrder(96);
        definition.setFields(new java.util.ArrayList<>(java.util.List.of(key)));
        try {
            definitionService.findByCode(DEF_CODE);
        }
        catch (ResourceNotFoundException absent) {
            definitionService.save(definition);
        }
    }

    @MockitoBean
    private FileStorageService fileStorage;
    @MockitoBean
    private TaskFileRepository taskFileRepository;

    @Test
    void uploadOnMissingTaskReturns404BeforeWriting() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", DEF_CODE + ".xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "x".getBytes());

        mockMvc.perform(multipart("/api/tasks/{id}/files/upload", 999_999L).file(file)
                        .param("defCodes", DEF_CODE)
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verifyNoInteractions(fileStorage);
    }

    @Test
    void putOnMissingTaskReturns404BeforeWriting() throws Exception {
        mockMvc.perform(put("/api/tasks/{id}/files/{defCode}", 999_999L, DEF_CODE)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("x".getBytes())
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verifyNoInteractions(fileStorage);
    }

    @Test
    void uploadFkConflictCleansWrittenFileAndReturns404() throws Exception {
        long taskId = taskWithItem();
        when(fileStorage.store(any(InputStream.class), anyString()))
                .thenReturn(new StoredFile("r113-upload-key.xlsx", java.nio.file.Path.of("/tmp/r113-upload.xlsx")));
        when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(anyLong(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        when(taskFileRepository.save(any(TaskFile.class)))
                .thenThrow(new DataIntegrityViolationException("fk: task deleted"));

        MockMultipartFile file = new MockMultipartFile("file", DEF_CODE + ".xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "x".getBytes());

        mockMvc.perform(multipart("/api/tasks/{id}/files/upload", taskId).file(file)
                        .param("defCodes", DEF_CODE)
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verify(fileStorage).delete("r113-upload-key.xlsx");
    }

    @Test
    void putFkConflictCleansNewFileAndReturns404() throws Exception {
        long taskId = taskWithItem();
        when(fileStorage.allocate(".xlsx"))
                .thenReturn(new StoredFile("r113-put-key.xlsx", java.nio.file.Path.of("/tmp/r113-put.xlsx")));
        when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(anyLong(), anyString(), anyString()))
                .thenReturn(Optional.empty());
        when(taskFileRepository.saveAndFlush(any(TaskFile.class)))
                .thenThrow(new DataIntegrityViolationException("fk: task deleted"));

        mockMvc.perform(put("/api/tasks/{id}/files/{defCode}", taskId, DEF_CODE)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("x".getBytes())
                        .header("X-Tenant-Id", "1").header("X-User-Id", "101"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        verify(fileStorage).delete("r113-put-key.xlsx");
    }

    /**
     * SW-7：身份门在参数/存储之前失败关闭 —— 无租户/用户头时 400 {@code TENANT_IDENTITY_REQUIRED}，
     * 不进入 fileStorage、也不进入 defCodes/任务参数分支。
     */
    @Test
    void fileEndpointsWithoutIdentityAreRejectedBeforeStorageOrParameters() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", DEF_CODE + ".xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "x".getBytes());

        mockMvc.perform(multipart("/api/tasks/{id}/files/upload", 999_999L).file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));

        mockMvc.perform(get("/api/tasks/{id}/files/{defCode}", 999_999L, DEF_CODE))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));

        verifyNoInteractions(fileStorage);
    }

    private long taskWithItem() {
        Task task;
        try (com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable ignored =
                     com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L)) {
            task = taskService.create(Task.TaskType.EXPORT, "R113-FILE-TASK");
        }
        TaskItem item = new TaskItem();
        item.setTaskId(task.getId());
        item.setDefCode(DEF_CODE);
        taskItemRepository.save(item);
        return task.getId();
    }
}
