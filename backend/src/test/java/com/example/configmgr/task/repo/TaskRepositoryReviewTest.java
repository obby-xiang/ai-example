package com.example.configmgr.task.repo;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:task-a-repo-review;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/task-a-repo-review-files"
})
class TaskRepositoryReviewTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TaskService taskService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private FileStorageService fileStorage;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private static final String REVIEW_DEF = "TA_REVIEW_REPO_DEF";

    @Test
    void pendingMineFiltersByCurrentIdentityAcrossPages() throws Exception {
        List<Long> for102 = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long taskId = assignableTask("repo-mine-102-" + i);
            assign(taskId, 101, 102);
            for102.add(taskId);
        }
        List<Long> for101 = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            long taskId = assignableTask("repo-mine-101-" + i);
            assign(taskId, 102, 101);
            for101.add(taskId);
        }
        long for103 = assignableTask("repo-mine-103");
        assign(for103, 101, 103);
        assignableTask("repo-unassigned-1");
        assignableTask("repo-unassigned-2");

        List<String> page0 = pendingMinePage(102, 0, 2, "repo-mine-102-0");
        List<String> page1 = pendingMinePage(102, 1, 2, "repo-mine-102-1");
        List<String> page2 = pendingMinePage(102, 2, 2, "repo-mine-102-2");
        List<String> allIds = new ArrayList<>();
        allIds.addAll(page0);
        allIds.addAll(page1);
        allIds.addAll(page2);
        assertThat(page0).hasSize(2);
        assertThat(page1).hasSize(2);
        assertThat(page2).hasSize(1);
        assertThat(allIds).doesNotHaveDuplicates();
        assertThat(allIds).containsExactlyInAnyOrderElementsOf(
                for102.stream().map(String::valueOf).toList());
        assertThat(allIds).doesNotContain(String.valueOf(for103));

        MvcResult mine101 = mockMvc.perform(authed(get("/api/tasks")
                        .param("review", "PENDING_MINE").param("page", "0").param("size", "10"), 101))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(3))
                .andReturn();
        JsonNode content101 = AiJsonUtils.OBJECT_MAPPER.readTree(
                mine101.getResponse().getContentAsString()).path("data").path("content");
        List<String> ids101 = new ArrayList<>();
        for (JsonNode row : content101) {
            JsonNode task = row.path("task");
            assertThat(task.path("reviewStatus").asText()).isEqualTo("PENDING_REVIEW");
            assertThat(task.path("reviewerId").asText()).isEqualTo("101");
            ids101.add(task.path("id").asText());
        }
        assertThat(ids101).containsExactlyInAnyOrderElementsOf(
                for101.stream().map(String::valueOf).toList());

        mockMvc.perform(get("/api/tasks").param("review", "PENDING_MINE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));
    }

    private List<String> pendingMinePage(long userId, int page, int size, String titlePrefix) throws Exception {
        MvcResult result = mockMvc.perform(authed(get("/api/tasks")
                        .param("review", "PENDING_MINE")
                        .param("keyword", titlePrefix.substring(0, titlePrefix.length() - 1))
                        .param("page", String.valueOf(page))
                        .param("size", String.valueOf(size)), userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(5))
                .andReturn();
        JsonNode content = AiJsonUtils.OBJECT_MAPPER.readTree(
                result.getResponse().getContentAsString()).path("data").path("content");
        List<String> ids = new ArrayList<>();
        for (JsonNode row : content) {
            JsonNode task = row.path("task");
            assertThat(task.path("reviewStatus").asText()).isEqualTo("PENDING_REVIEW");
            assertThat(task.path("reviewerId").asText()).isEqualTo("102");
            ids.add(task.path("id").asText());
        }
        return ids;
    }

    private long assignableTask(String title) throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, title).getId();
        taskService.selectDefs(taskId, List.of(REVIEW_DEF));
        String resultJson = seedUploadSnapshot(taskId, REVIEW_DEF, "snapshot-v1".getBytes(StandardCharsets.UTF_8));
        saveJob(taskId, Job.JobType.PRECHECK, resultJson);
        return taskId;
    }

    @Test
    void v12DropsImportReviewColumnsAndTaskJsonOmitsLegacyFields() throws Exception {
        Integer removed = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'TASKS' "
                        + "AND COLUMN_NAME IN ('REJECTED_IMPORT_JOB_ID', 'REVIEW_IMPORT_JOB_ID')", Integer.class);
        Integer retained = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'TASKS' "
                        + "AND COLUMN_NAME IN ('REJECTED_AT', 'REVIEW_PRECHECK_JOB_ID')", Integer.class);
        assertThat(removed).isZero();
        assertThat(retained).isEqualTo(2);
        long taskId = taskService.create(Task.TaskType.IMPORT, "repo-legacy-columns").getId();
        Task task = taskService.findById(taskId);
        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(task);
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(json);
        assertThat(node.has("reviewImportJobId")).isFalse();
        assertThat(node.has("rejectedImportJobId")).isFalse();
    }

    private void saveJob(long taskId, Job.JobType type, String resultJson) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(Job.JobStatus.COMPLETED);
        job.setErrorCount(0);
        job.setResultJson(resultJson);
        jobRepository.saveAndFlush(job);
    }

    private String seedUploadSnapshot(long taskId, String defCode, byte[] content) throws Exception {
        StoredFile stored = fileStorage.allocate(".xlsx");
        fileStorage.write(stored.path(), content);
        TaskFile file = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(defCode);
        file.setFileType("UPLOAD");
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(defCode + ".xlsx");
        TaskFile saved = taskFileRepository.saveAndFlush(file);
        FileStorageService.FileDigest digest = fileStorage.digest(stored.key());
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                Map.of(defCode, Map.of("UPLOAD", Map.of("sha256", digest.sha256(), "size", digest.size(),
                        "version", saved.getVersion(), "storageKey", saved.getStoragePath(),
                        "stagingRowCount", 0))));
    }

    private void assign(long taskId, long caller, long reviewerId) throws Exception {
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), caller)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewerId\":" + reviewerId + "}"))
                .andExpect(status().isOk());
    }

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder builder, long userId) {
        return builder.header("X-Tenant-Id", "1").header("X-User-Id", String.valueOf(userId));
    }
}
