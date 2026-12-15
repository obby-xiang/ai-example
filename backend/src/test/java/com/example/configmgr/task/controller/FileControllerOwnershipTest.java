package com.example.configmgr.task.controller;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B5a：文件控制器必须在任何仓储/文件系统访问前完成业务 owner 校验。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:b5a-file-ownership;DB_CLOSE_DELAY=-1",
        "app.file.storage-path=${java.io.tmpdir}/b5a-file-ownership"
})
class FileControllerOwnershipTest {

    private static final long TENANT_A = 1L;
    private static final long USER_A = 101L;
    private static final long TENANT_B = 2L;
    private static final long USER_B = 202L;
    private static final String DEF_CODE = "CURRENCY";
    private static final String STORAGE_KEY = "b5a-secret.xlsx";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TaskService taskService;
    @Autowired
    private DefinitionService definitionService;
    @MockitoSpyBean
    private TaskFileRepository taskFileRepository;
    @MockitoSpyBean
    private FileStorageService fileStorage;

    private Long taskId;

    @BeforeEach
    void setUp() {
        ensureDefinition();
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
            Task task = this.taskService.create(Task.TaskType.EXPORT, "B5A-file-owner");
            this.taskId = task.getId();
        }
        TaskFile file = new TaskFile();
        file.setTaskId(this.taskId);
        file.setDefCode(DEF_CODE);
        file.setFileType("EXPORT");
        file.setStoragePath(STORAGE_KEY);
        file.setFileName(DEF_CODE + ".xlsx");
        this.taskFileRepository.save(file);
    }

    @Test
    void downloadOtherOwnerReturns404WithoutReadingStorage() throws Exception {
        this.mockMvc.perform(get("/api/tasks/{id}/files/{code}", this.taskId, DEF_CODE)
                        .header("X-Tenant-Id", String.valueOf(TENANT_B))
                        .header("X-User-Id", String.valueOf(USER_B)))
                .andExpect(status().isNotFound());

        verify(this.fileStorage, never()).read(anyString());
    }

    @Test
    void uploadOtherOwnerReturns404WithoutWritingStorage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", DEF_CODE + ".xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "secret".getBytes());

        this.mockMvc.perform(multipart("/api/tasks/{id}/files/upload", this.taskId)
                        .file(file)
                        .param("defCodes", DEF_CODE)
                        .header("X-Tenant-Id", String.valueOf(TENANT_B))
                        .header("X-User-Id", String.valueOf(USER_B)))
                .andExpect(status().isNotFound());

        verify(this.fileStorage, never()).store(org.mockito.ArgumentMatchers.any(), anyString());
    }

    @Test
    void saveOtherOwnerReturns404WithoutWritingStorage() throws Exception {
        this.mockMvc.perform(put("/api/tasks/{id}/files/{code}", this.taskId, DEF_CODE)
                        .contentType("application/octet-stream")
                        .content("secret".getBytes())
                        .header("X-Tenant-Id", String.valueOf(TENANT_B))
                        .header("X-User-Id", String.valueOf(USER_B)))
                .andExpect(status().isNotFound());

        verify(this.fileStorage, never()).write(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void ownerDownloadReturnsBytesAndMime() throws Exception {
        doReturn("owned-bytes".getBytes()).when(this.fileStorage).read(STORAGE_KEY);

        this.mockMvc.perform(get("/api/tasks/{id}/files/{code}", this.taskId, DEF_CODE)
                        .header("X-Tenant-Id", String.valueOf(TENANT_A))
                        .header("X-User-Id", String.valueOf(USER_A)))
                .andExpect(status().isOk())
                .andExpect(content().contentType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .andExpect(content().bytes("owned-bytes".getBytes()));

        verify(this.fileStorage).read(STORAGE_KEY);
    }

    private void ensureDefinition() {
        try {
            this.definitionService.findByCode(DEF_CODE);
        } catch (ResourceNotFoundException absent) {
            ConfigField key = new ConfigField();
            key.setCode("k");
            key.setLabel("主键");
            key.setFieldType(ConfigField.FieldType.STRING);
            key.setRequired(true);
            key.setKey(true);
            ConfigDefinition definition = new ConfigDefinition();
            definition.setCode(DEF_CODE);
            definition.setName("B5A-" + DEF_CODE);
            definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
            definition.setSortOrder(99);
            definition.setFields(new java.util.ArrayList<>(java.util.List.of(key)));
            this.definitionService.save(definition);
        }
    }
}
