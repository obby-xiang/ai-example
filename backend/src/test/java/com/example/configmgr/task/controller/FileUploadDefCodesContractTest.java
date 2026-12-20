package com.example.configmgr.task.controller;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 导入侧两段上传契约：先 POST /api/files 取得字符串 fileId，再 JSON 上传 kind + fileIds + defCodes。
 * 文件名匹配只用请求携带的 defCodes；不写 task_items；非法请求不落任何 task_files。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:file-upload-defcodes;DB_CLOSE_DELAY=-1"
})
class FileUploadDefCodesContractTest {

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private static final Path STORAGE_ROOT = createStorageRoot();

    @DynamicPropertySource
    static void storagePath(DynamicPropertyRegistry registry) {
        registry.add("app.file.storage-path", STORAGE_ROOT::toString);
    }

    @AfterAll
    static void removeStorageRoot() throws IOException {
        if (!Files.exists(STORAGE_ROOT)) {
            return;
        }
        try (var walk = Files.walk(STORAGE_ROOT)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private DefinitionService definitionService;

    @Test
    void uploadMatchesRequestDefCodesWithoutAnyTaskItem() throws Exception {
        String code = "DEFCODES_SINGLE";
        define(code);
        long taskId = importTask("单文件-defCodes");
        String fileId = uploadGeneral(new MockMultipartFile("file", code + "_2026.xlsx", XLSX, "x".getBytes()));

        uploadJson(taskId, "EXCEL", List.of(fileId), List.of(code))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.defCode").value(code))
                .andExpect(jsonPath("$.data.count").value(1));

        assertThat(taskFileRepository.findByTaskId(taskId)).hasSize(1).allSatisfy(tf -> {
            assertThat(tf.getDefCode()).isEqualTo(code);
            assertThat(tf.getFileType()).isEqualTo("UPLOAD");
            assertThat(tf.getStoragePath()).isEqualTo(fileId);
        });
        assertThat(taskItemRepository.findByTaskIdOrderBySortOrder(taskId)).isEmpty();
    }

    @Test
    void zipUploadMatchesEveryRequestedCodeAndKeepsLongestPrefixRule() throws Exception {
        define("DEFCODES_BASE");
        define("DEFCODES_BASE_LONG");
        define("DEFCODES_OTHER");
        long taskId = importTask("ZIP-defCodes");
        byte[] zip = zipOf("DEFCODES_BASE_LONG-2026.xlsx", "DEFCODES_OTHER_2026.xlsx", "NOT_AN_EXCEL.txt");
        String fileId = uploadGeneral(new MockMultipartFile("file", "batch.zip", "application/zip", zip));

        uploadJson(taskId, "ZIP", List.of(fileId),
                List.of("DEFCODES_BASE", "DEFCODES_BASE_LONG", "DEFCODES_OTHER"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(2))
                .andExpect(jsonPath("$.data.matchedFiles[0].defCode").value("DEFCODES_BASE_LONG"))
                .andExpect(jsonPath("$.data.matchedFiles[1].defCode").value("DEFCODES_OTHER"))
                .andExpect(jsonPath("$.data.unmatchedFiles[0]").value(containsString("NOT_AN_EXCEL.txt")));

        assertThat(taskFileRepository.findByTaskId(taskId)).hasSize(2);
        assertThat(taskItemRepository.findByTaskIdOrderBySortOrder(taskId)).isEmpty();
    }

    @Test
    void uppercaseExtensionsAndDefCodeMatchingUseRootLocale() throws Exception {
        String code = "locale_title";
        define(code);
        long singleTask = importTask("tr-TR 单文件");
        String singleId = uploadGeneral(new MockMultipartFile("file", "LOCALE_TITLE_2026.XLSX", XLSX,
                "x".getBytes(StandardCharsets.UTF_8)));
        long zipTask = importTask("tr-TR ZIP");
        String zipId = uploadGeneral(new MockMultipartFile("file", "BATCH_TR_UPPER.ZIP", "application/zip",
                zipOf("LOCALE_TITLE_2026.XLSX")));

        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            uploadJson(singleTask, "EXCEL", List.of(singleId), List.of(code))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.defCode").value(code));
            uploadJson(zipTask, "ZIP", List.of(zipId), List.of(code))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.matchedFiles[0].defCode").value(code));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    void unknownDefCodeIsRejectedBeforeAnyBusinessWrite() throws Exception {
        long taskId = importTask("未知编码");
        String fileId = uploadGeneral(new MockMultipartFile("file", "DEFCODES_UNKNOWN.xlsx", XLSX, "x".getBytes()));

        uploadJson(taskId, "EXCEL", List.of(fileId), List.of("DEFCODES_UNKNOWN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("请求参数不合法"))
                .andExpect(jsonPath("$.message").value(not(containsString("DEFCODES_UNKNOWN"))));

        assertThat(taskFileRepository.findByTaskId(taskId)).isEmpty();
    }

    @Test
    void filenameMatchingNoRequestedCodeIsRejected() throws Exception {
        define("DEFCODES_ONLY_ALLOWED");
        long taskId = importTask("文件名不匹配");
        String fileId = uploadGeneral(new MockMultipartFile("file", "SOMETHING_ELSE.xlsx", XLSX, "x".getBytes()));

        uploadJson(taskId, "EXCEL", List.of(fileId), List.of("DEFCODES_ONLY_ALLOWED"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        assertThat(taskFileRepository.findByTaskId(taskId)).isEmpty();
    }

    @Test
    void missingOrBlankDefCodesIsRejectedBeforeAnyBusinessWrite() throws Exception {
        String code = "DEFCODES_REQUIRED";
        define(code);
        long taskId = importTask("必填 defCodes");
        TaskItem item = new TaskItem();
        item.setTaskId(taskId);
        item.setDefCode(code);
        taskItemRepository.save(item);
        String fileId = uploadGeneral(new MockMultipartFile("file", code + ".xlsx", XLSX, "x".getBytes()));

        uploadJson(taskId, "EXCEL", List.of(fileId), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("请求参数不合法"))
                .andExpect(jsonPath("$.message").value(not(containsString("defCodes is required"))));
        uploadJson(taskId, "EXCEL", List.of(fileId), List.of("  "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("请求参数不合法"));

        assertThat(taskFileRepository.findByTaskId(taskId)).isEmpty();
        assertThat(taskItemRepository.findByTaskIdOrderBySortOrder(taskId)).hasSize(1)
                .allSatisfy(saved -> assertThat(saved.getDefCode()).isEqualTo(code));
    }

    @Test
    void excelReplayReturnsCompleteFirstResponseFields() throws Exception {
        String code = "DEFCODES_REPLAY_EXCEL";
        define(code);
        long taskId = importTask("EXCEL-replay");
        String fileId = uploadGeneral(new MockMultipartFile("file", code + "_2026.xlsx", XLSX,
                "x".getBytes(StandardCharsets.UTF_8)));

        JsonNode first = uploadData(taskId, "EXCEL", List.of(fileId), List.of(code));
        JsonNode replay = uploadData(taskId, "EXCEL", List.of(fileId), List.of(code));

        assertThat(replay).isEqualTo(first);
        assertThat(replay.path("defCode").asText()).isEqualTo(code);
        assertThat(replay.path("fileName").asText()).isEqualTo(code + "_2026.xlsx");
        assertThat(replay.path("matchedFiles")).hasSize(1);
        assertThat(replay.path("matchedFiles").get(0).path("defCode").asText()).isEqualTo(code);
        assertThat(replay.path("matchedFiles").get(0).path("fileName").asText()).isEqualTo(code + "_2026.xlsx");
        assertThat(replay.path("unmatchedFiles")).isEmpty();
        assertThat(replay.path("count").asInt()).isEqualTo(1);
    }

    @Test
    void zipReplayPreservesMatchedAndUnmatchedFirstResponse() throws Exception {
        String code = "DEFCODES_REPLAY_ZIP";
        define(code);
        long taskId = importTask("ZIP-replay");
        byte[] zip = zipOf(code + "-2026.xlsx", "NOT_AN_EXCEL.txt");
        String fileId = uploadGeneral(new MockMultipartFile("file", "batch-replay.zip", "application/zip", zip));

        JsonNode first = uploadData(taskId, "ZIP", List.of(fileId), List.of(code));
        assertThat(first.path("unmatchedFiles")).hasSize(1);
        assertThat(first.path("unmatchedFiles").get(0).asText()).contains("NOT_AN_EXCEL.txt");
        JsonNode replay = uploadData(taskId, "ZIP", List.of(fileId), List.of(code));

        assertThat(replay).isEqualTo(first);
        assertThat(replay.path("matchedFiles")).hasSize(1);
        assertThat(replay.path("matchedFiles").get(0).path("defCode").asText()).isEqualTo(code);
        assertThat(replay.path("unmatchedFiles")).hasSize(1);
        assertThat(replay.path("unmatchedFiles").get(0).asText()).contains("NOT_AN_EXCEL.txt");
        assertThat(replay.path("count").asInt()).isEqualTo(1);
    }

    // ---------- helpers ----------

    private JsonNode uploadData(long taskId, String kind, List<String> fileIds, List<String> defCodes)
            throws Exception {
        String body = uploadJson(taskId, kind, fileIds, defCodes)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return AiJsonUtils.OBJECT_MAPPER.readTree(body).path("data");
    }

    private String uploadGeneral(MockMultipartFile file) throws Exception {
        MockMultipartHttpServletRequestBuilder builder = multipart("/api/files");
        builder.header("X-Tenant-Id", "1");
        builder.header("X-User-Id", "101");
        builder.file(file);
        String body = this.mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode root = AiJsonUtils.OBJECT_MAPPER.readTree(body);
        String fileId = root.path("data").asText();
        assertThat(fileId).isNotBlank();
        return fileId;
    }

    private org.springframework.test.web.servlet.ResultActions uploadJson(long taskId, String kind,
                                                                        List<String> fileIds, List<String> defCodes)
            throws Exception {
        String payload = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                new FileController.UploadRequest(kind, fileIds, defCodes));
        return this.mockMvc.perform(post("/api/tasks/{taskId}/files/upload", taskId)
                .header("X-Tenant-Id", "1")
                .header("X-User-Id", "101")
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload));
    }

    private long importTask(String title) {
        return taskService.create(Task.TaskType.IMPORT, "DEFCODES-" + title).getId();
    }

    private void define(String code) {
        ConfigField key = new ConfigField();
        key.setCode("k");
        key.setLabel("主键");
        key.setFieldType(ConfigField.FieldType.STRING);
        key.setRequired(true);
        key.setKey(true);
        ConfigDefinition def = new ConfigDefinition();
        def.setCode(code);
        def.setName("上传匹配-" + code);
        def.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        def.setSortOrder(97);
        def.setFields(new ArrayList<>(List.of(key)));
        definitionService.save(def);
    }

    private static byte[] zipOf(String... entryNames) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos, StandardCharsets.UTF_8)) {
            for (String name : entryNames) {
                zos.putNextEntry(new ZipEntry(name));
                zos.write(("content:" + name).getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static Path createStorageRoot() {
        try {
            return Files.createTempDirectory("defcodes-contract-storage-");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
