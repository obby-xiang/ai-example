package com.example.configmgr.task.controller;

import ch.qos.logback.classic.Level;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.TestLogCapture;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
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
        "spring.datasource.url=jdbc:h2:mem:task-a-review-controller;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/task-a-review-controller-files"
})
class ReviewControllerTest {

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

    private static final String REVIEW_DEF = "TA_REVIEW_CTRL_DEF";

    @Test
    void reviewersEndpointReturnsConfiguredTenCandidatesWithoutIdentity() throws Exception {
        mockMvc.perform(get("/api/reviewers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(10))
                .andExpect(jsonPath("$.data[0].id").value("101"))
                .andExpect(jsonPath("$.data[0].name").value("复核人01"))
                .andExpect(jsonPath("$.data[9].id").value("110"))
                .andExpect(jsonPath("$.data[9].name").value("复核人10"));
    }

    @Test
    void reviewerFieldsDeclareExplicitJsonPropertyAndSerializeIdAndName() throws Exception {
        Field idField = Reviewer.class.getDeclaredField("id");
        Field nameField = Reviewer.class.getDeclaredField("name");
        JsonProperty idAnnotation = idField.getAnnotation(JsonProperty.class);
        JsonProperty nameAnnotation = nameField.getAnnotation(JsonProperty.class);
        assertThat(idAnnotation).isNotNull();
        assertThat(idAnnotation.value()).isEqualTo("id");
        assertThat(nameAnnotation).isNotNull();
        assertThat(nameAnnotation.value()).isEqualTo("name");

        Reviewer reviewer = new Reviewer();
        reviewer.setId("101");
        reviewer.setName("复核人01");
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(reviewer));
        assertThat(node.size()).isEqualTo(2);
        assertThat(node.path("id").asText()).isEqualTo("101");
        assertThat(node.path("name").asText()).isEqualTo("复核人01");
    }

    @Test
    void newTaskHasNoReviewStatusUntilAssigned() throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, "review-controller-unassigned").getId();

        mockMvc.perform(authed(get("/api/tasks/{id}", taskId), 101))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").doesNotExist());
    }

    @Test
    void reviewWriteEndpointsRequireIdentityHeaders() throws Exception {
        mockMvc.perform(post("/api/tasks/{id}/reviewer", 1L)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));
        mockMvc.perform(post("/api/tasks/{id}/review/reject", 1L)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));
        mockMvc.perform(post("/api/tasks/{id}/review/approve", 1L))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));
    }

    @Test
    void assignAndRejectReturnTaskEnvelopeAndAcceptStringReviewerId() throws Exception {
        long taskId = assignableTask("review-controller-assign");

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":\"102\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.reviewerName").value("复核人02"));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", taskId), 102))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("REJECTED"))
                .andExpect(jsonPath("$.data.rejectReason").doesNotExist())
                .andExpect(jsonPath("$.data.currentStep").value("UPLOAD"));
    }

    @Test
    void assignAcceptsExactIntegerFloatReviewerId() throws Exception {
        long taskId = assignableTask("review-controller-float-integral");

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102.0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.reviewerName").value("复核人02"));
    }

    @Test
    void assignRejectsFractionalOverflowAndNonIntegerReviewerIds() throws Exception {
        long taskId = assignableTask("review-controller-invalid-reviewer");
        for (String body : List.of(
                "{\"reviewerId\":102.9}",
                "{\"reviewerId\":\"102.0\"}",
                "{\"reviewerId\":9223372036854775808}",
                "{\"reviewerId\":\"9223372036854775808\"}",
                "{\"reviewerId\":true}",
                "{\"reviewerId\":null}",
                "{\"reviewerId\":\"\"}")) {
            mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("REVIEWER_INVALID"));
        }
    }

    @Test
    void approveReturnsCreatedPublishJobAndApprovedTask() throws Exception {
        long taskId = assignableTask("review-controller-approve");
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk());

        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", taskId), 102))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.jobType").value("PUBLISH"))
                .andExpect(jsonPath("$.data.taskId").value(String.valueOf(taskId)));

        mockMvc.perform(authed(get("/api/tasks/{id}", taskId), 102))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("APPROVED"))
                .andExpect(jsonPath("$.data.currentStep").value("PUBLISH"))
                .andExpect(jsonPath("$.data.reviewedAt").exists());
    }

    @Test
    void forbiddenReviewDecisionReturns403WithoutWarnStack() throws Exception {
        long taskId = assignableTask("review-controller-forbidden-log");
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk());

        try (TestLogCapture logs = TestLogCapture.attachTo(ReviewController.class)) {
            mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", taskId), 101)
                            .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("REVIEWER_FORBIDDEN"));
            mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", taskId), 101))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("REVIEWER_FORBIDDEN"));

            assertThat(logs.events(Level.WARN))
                    .noneMatch(event -> event.getThrowableProxy() != null);
        }
    }

    @Test
    void forbiddenReviewDecisionUsesBilingualErrorBodyByRequestLocale() throws Exception {
        long taskId = assignableTask("review-controller-forbidden-i18n");
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk());

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", taskId), 101)
                        .header("Accept-Language", "zh-CN")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("REVIEWER_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("只有任务指定的复核人可以驳回或通过"));
        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", taskId), 101)
                        .header("Accept-Language", "en-US")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REVIEWER_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("Only the designated reviewer can reject or approve this task"));
        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", taskId), 101)
                        .header("Accept-Language", "en-US"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REVIEWER_FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("Only the designated reviewer can reject or approve this task"));
    }

    private long assignableTask(String title) throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, title).getId();
        taskService.selectDefs(taskId, List.of(REVIEW_DEF));
        String resultJson = seedUploadSnapshot(taskId, REVIEW_DEF, "snapshot-v1".getBytes(StandardCharsets.UTF_8));
        saveJob(taskId, Job.JobType.PRECHECK, resultJson);
        return taskId;
    }

    private Job saveJob(long taskId, Job.JobType type, String resultJson) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(Job.JobStatus.COMPLETED);
        job.setErrorCount(0);
        job.setResultJson(resultJson);
        return jobRepository.saveAndFlush(job);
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

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder builder, long userId) {
        return builder.header("X-Tenant-Id", "1").header("X-User-Id", String.valueOf(userId));
    }
}
