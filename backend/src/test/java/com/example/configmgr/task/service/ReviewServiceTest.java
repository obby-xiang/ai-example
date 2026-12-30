package com.example.configmgr.task.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:task-a-review-service;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/task-a-review-service-files"
})
class ReviewServiceTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private FileStorageService fileStorage;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private ReviewService reviewService;
    @Autowired
    private ToolPreflightService toolPreflightService;

    @MockitoSpyBean
    private JobService jobService;

    private static final String REVIEW_DEF = "TA_REVIEW_SVC_DEF";

    @Test
    void assignRejectsSelfInvalidCandidateMissingIdentityAndIncompleteJobs() throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, "review-assign-guards").getId();

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":101}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REVIEWER_SELF_NOT_ALLOWED"));

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":999}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REVIEWER_INVALID"));

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REVIEWER_INVALID"));

        mockMvc.perform(post("/api/tasks/{id}/reviewer", taskId)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
    }

    @Test
    void assignWritesBindingAndPendingReviewState() throws Exception {
        TaskSeed seed = assignableTask("review-assign-state");

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.reviewerId").value("102"))
                .andExpect(jsonPath("$.data.reviewerName").value("复核人02"))
                .andExpect(jsonPath("$.data.submitterId").value("101"))
                .andExpect(jsonPath("$.data.reviewPrecheckJobId").value(String.valueOf(seed.precheckId())))
                .andExpect(jsonPath("$.data.reviewImportJobId").doesNotExist())
                .andExpect(jsonPath("$.data.currentStep").value("REVIEW"))
                .andExpect(jsonPath("$.data.reviewedAt").doesNotExist());
    }

    @Test
    void assignAllowsCompletedTaskAfterPrecheckButRejectsAfterSuccessfulPublish() throws Exception {
        TaskSeed completedTask = assignableTask("review-assign-completed-task");
        jdbcTemplate.update("UPDATE TASKS SET STATUS = 'COMPLETED' WHERE ID = ?", completedTask.taskId());
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", completedTask.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.reviewPrecheckJobId").value(String.valueOf(completedTask.precheckId())));

        TaskSeed publishedTask = assignableTask("review-assign-published");
        saveJob(publishedTask.taskId(), Job.JobType.PUBLISH, Job.JobStatus.COMPLETED, 0);
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", publishedTask.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
    }

    @Test
    void rejectClearsReviewerBindingsAndRequiresFreshPrecheckAndImportRound() throws Exception {
        TaskSeed seed = assignableTask("review-reject-round");
        assign(seed.taskId(), 101, 102);

        MvcResult rejected = mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", seed.taskId()), 102)
                        .contentType("application/json;charset=UTF-8")
                        .content("{\"reason\":\"数据有误\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("REJECTED"))
                .andExpect(jsonPath("$.data.rejectReason").value("数据有误"))
                .andExpect(jsonPath("$.data.currentStep").value("UPLOAD"))
                .andExpect(jsonPath("$.data.reviewerId").doesNotExist())
                .andExpect(jsonPath("$.data.reviewerName").doesNotExist())
                .andExpect(jsonPath("$.data.submitterId").doesNotExist())
                .andExpect(jsonPath("$.data.reviewedAt").doesNotExist())
                .andExpect(jsonPath("$.data.reviewPrecheckJobId").doesNotExist())
                .andExpect(jsonPath("$.data.reviewImportJobId").doesNotExist())
                .andExpect(jsonPath("$.data.rejectedImportJobId").doesNotExist())
                .andExpect(jsonPath("$.data.rejectedAt").exists())
                .andReturn();

        String rejectedAtText = AiJsonUtils.OBJECT_MAPPER.readTree(rejected.getResponse().getContentAsString())
                .path("data").path("rejectedAt").asText();
        LocalDateTime rejectedAt = LocalDateTime.parse(rejectedAtText,
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertThat(rejectedAt).isNotNull();

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));

        Job newPrecheck = saveCompletedPrecheckWithSnapshot(seed.taskId());
        setCreatedAt(newPrecheck.getId(), rejectedAt.plusSeconds(2));
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.reviewPrecheckJobId").value(String.valueOf(newPrecheck.getId())))
                .andExpect(jsonPath("$.data.reviewImportJobId").doesNotExist());
    }

    @Test
    void onlyDesignatedReviewerCanRejectOrApproveAndRepeatIsConflict() throws Exception {
        TaskSeed seed = assignableTask("review-reviewer-identity");
        assign(seed.taskId(), 101, 102);

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REVIEWER_FORBIDDEN"));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", seed.taskId()), 101))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REVIEWER_FORBIDDEN"));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", seed.taskId()), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"退回修改\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", seed.taskId()), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"再次退回\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", seed.taskId()), 102))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
    }

    @Test
    void approveCreatesPublishAndMarksApproved() throws Exception {
        TaskSeed seed = assignableTask("review-approve-ok");
        assign(seed.taskId(), 101, 102);
        Job publish = new Job();
        publish.setId(777L);
        publish.setTaskId(seed.taskId());
        publish.setJobType(Job.JobType.PUBLISH);
        doReturn(publish).when(jobService).createAndStart(eq(seed.taskId()), eq(Job.JobType.PUBLISH));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", seed.taskId()), 102))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value("777"))
                .andExpect(jsonPath("$.data.jobType").value("PUBLISH"));

        verify(jobService).createAndStart(seed.taskId(), Job.JobType.PUBLISH);
        mockMvc.perform(authed(get("/api/tasks/{id}", seed.taskId()), 102))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("APPROVED"))
                .andExpect(jsonPath("$.data.currentStep").value("PUBLISH"))
                .andExpect(jsonPath("$.data.reviewedAt").exists());

        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", seed.taskId()), 102))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
    }

    @Test
    void approveRejectsStaleSnapshotAfterNewPrecheck() throws Exception {
        TaskSeed precheckStale = assignableTask("review-stale-precheck");
        assign(precheckStale.taskId(), 101, 102);
        saveJob(precheckStale.taskId(), Job.JobType.PRECHECK, Job.JobStatus.FAILED, 1);
        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", precheckStale.taskId()), 102))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));

        TaskSeed newRound = assignableTask("review-stale-new-precheck");
        assign(newRound.taskId(), 101, 102);
        saveCompletedPrecheckWithSnapshot(newRound.taskId());
        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", newRound.taskId()), 102))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));

        mockMvc.perform(authed(get("/api/tasks/{id}", newRound.taskId()), 102))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"));
    }

    @Test
    void approveRollsBackWhenPublishJobCreationFails() throws Exception {
        TaskSeed seed = assignableTask("review-approve-rollback");
        assign(seed.taskId(), 101, 102);
        doThrow(new ConflictException("JOB_ALREADY_RUNNING", "publish could not start"))
                .when(jobService).createAndStart(eq(seed.taskId()), eq(Job.JobType.PUBLISH));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", seed.taskId()), 102))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_ALREADY_RUNNING"));

        mockMvc.perform(authed(get("/api/tasks/{id}", seed.taskId()), 102))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.currentStep").value("REVIEW"))
                .andExpect(jsonPath("$.data.reviewedAt").doesNotExist());
    }

    @Test
    void approvedTaskRejectsInputChangesWithReviewLocked() throws Exception {
        TaskSeed seed = assignableTask("review-approved-lock");
        assign(seed.taskId(), 101, 102);
        Job publish = new Job();
        publish.setId(778L);
        publish.setTaskId(seed.taskId());
        publish.setJobType(Job.JobType.PUBLISH);
        doReturn(publish).when(jobService).createAndStart(eq(seed.taskId()), eq(Job.JobType.PUBLISH));
        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", seed.taskId()), 102))
                .andExpect(status().isCreated());

        mockMvc.perform(authed(post("/api/tasks/{id}/select-defs", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"defCodes\":[\"SYS_PARAM\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(put("/api/tasks/{id}/import-mode", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"MERGE\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(put("/api/tasks/{id}/step", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"step\":\"UPLOAD\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
    }

    @Test
    void stepEndpointRejectsClientWritesToReviewAndPublish() throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, "review-step-write").getId();

        mockMvc.perform(authed(put("/api/tasks/{id}/step", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"step\":\"REVIEW\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("STEP_INVALID"));
        mockMvc.perform(authed(put("/api/tasks/{id}/step", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"step\":\"PUBLISH\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("STEP_INVALID"));
        assertThat(taskRepository.findById(taskId).orElseThrow().getCurrentStep()).isEqualTo("UPLOAD");
    }

    @Test
    void assignRejectsWhenUploadOrSelectionDriftedAfterPrecheckRound() throws Exception {
        TaskSeed uploadDrift = assignableTask("review-assign-upload-drift");
        TaskFile upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(uploadDrift.taskId(), REVIEW_DEF, "UPLOAD")
                .orElseThrow();
        fileStorage.write(fileStorage.resolve(upload.getStoragePath()),
                "drifted-upload".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", uploadDrift.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));

        TaskSeed selectionDrift = assignableTask("review-assign-selection-drift");
        taskService.selectDefs(selectionDrift.taskId(), List.of(REVIEW_DEF, "TA_REVIEW_EXTRA_DEF"));
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", selectionDrift.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));
    }

    @Test
    void approveRejectsWhenUploadOrSelectionDriftedAfterAssignment() throws Exception {
        TaskSeed uploadDrift = assignableTask("review-approve-upload-drift");
        assign(uploadDrift.taskId(), 101, 102);
        Job publish = new Job();
        publish.setId(779L);
        publish.setTaskId(uploadDrift.taskId());
        publish.setJobType(Job.JobType.PUBLISH);
        doReturn(publish).when(jobService).createAndStart(eq(uploadDrift.taskId()), eq(Job.JobType.PUBLISH));
        TaskFile upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(uploadDrift.taskId(), REVIEW_DEF, "UPLOAD")
                .orElseThrow();
        fileStorage.write(fileStorage.resolve(upload.getStoragePath()),
                "drifted-after-assign".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", uploadDrift.taskId()), 102))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));

        TaskSeed selectionDrift = assignableTask("review-approve-selection-drift");
        assign(selectionDrift.taskId(), 101, 102);
        Job publishTwo = new Job();
        publishTwo.setId(780L);
        publishTwo.setTaskId(selectionDrift.taskId());
        publishTwo.setJobType(Job.JobType.PUBLISH);
        doReturn(publishTwo).when(jobService)
                .createAndStart(eq(selectionDrift.taskId()), eq(Job.JobType.PUBLISH));
        jdbcTemplate.update("DELETE FROM TASK_ITEMS WHERE TASK_ID = ?", selectionDrift.taskId());
        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", selectionDrift.taskId()), 102))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));
    }

    @Test
    void rejectRejectsInvalidOrOverlongReasonAsBadRequest() throws Exception {
        TaskSeed seed = assignableTask("review-reject-reason-validation");
        assign(seed.taskId(), 101, 102);

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", seed.taskId()), 102)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"" + "x".repeat(1001) + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REASON_TOO_LONG"));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", seed.taskId()), 102)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":{\"nested\":1}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    void assignRepeatForSameSubmitterReviewerAndBoundPrecheckConflictsWithoutRewriting() throws Exception {
        TaskSeed seed = assignableTask("review-assign-repeat-conflict");

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.reviewerId").value("102"));
        Task afterFirst = taskRepository.findById(seed.taskId()).orElseThrow();
        assertThat(afterFirst.getReviewStatus().name()).isEqualTo("PENDING_REVIEW");

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));

        Task afterRepeat = taskRepository.findById(seed.taskId()).orElseThrow();
        assertThat(afterRepeat.getVersion()).isEqualTo(afterFirst.getVersion());
        assertThat(afterRepeat.getReviewStatus()).isEqualTo(afterFirst.getReviewStatus());
        assertThat(afterRepeat.getReviewerId()).isEqualTo(afterFirst.getReviewerId()).isEqualTo(102L);
        assertThat(afterRepeat.getReviewPrecheckJobId()).isEqualTo(seed.precheckId());
        assertThat(afterRepeat.getCurrentStep()).isEqualTo("REVIEW");
    }

    @Test
    void assignDuplicateWithDifferentReviewerSubmitterOrLaterStateConflicts() throws Exception {
        TaskSeed seed = assignableTask("review-assign-conflict-identity");
        assign(seed.taskId(), 101, 102);

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", seed.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":103}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
        mockMvc.perform(post("/api/tasks/{id}/reviewer", seed.taskId())
                        .header("X-Tenant-Id", "2").header("X-User-Id", "201")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));

        TaskSeed approved = assignableTask("review-assign-conflict-approved");
        assign(approved.taskId(), 101, 102);
        Job publish = new Job();
        publish.setId(781L);
        publish.setTaskId(approved.taskId());
        publish.setJobType(Job.JobType.PUBLISH);
        doReturn(publish).when(jobService).createAndStart(eq(approved.taskId()), eq(Job.JobType.PUBLISH));
        mockMvc.perform(authed(post("/api/tasks/{id}/review/approve", approved.taskId()), 102))
                .andExpect(status().isCreated());
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", approved.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
    }

    @Test
    void assignDuplicateAfterAssignmentWithDriftOrNewPrecheckRoundConflicts() throws Exception {
        TaskSeed drifted = assignableTask("review-assign-repeat-drift");
        assign(drifted.taskId(), 101, 102);
        TaskFile upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(drifted.taskId(), REVIEW_DEF, "UPLOAD")
                .orElseThrow();
        fileStorage.write(fileStorage.resolve(upload.getStoragePath()),
                "drifted-after-assign".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", drifted.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));

        TaskSeed nextRound = assignableTask("review-assign-repeat-next-round");
        assign(nextRound.taskId(), 101, 102);
        saveCompletedPrecheckWithSnapshot(nextRound.taskId());
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", nextRound.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
    }

    @Test
    void inspectAssignmentReportsReadyWithoutWritingTaskOrLocking() throws Exception {
        TaskSeed seed = assignableTask("review-inspect-ready");
        Task before = taskRepository.findById(seed.taskId()).orElseThrow();

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            ReviewService.AssignmentInspection inspection = this.reviewService.inspectAssignment(seed.taskId(), 102L);

            assertThat(inspection.status()).isEqualTo(ReviewService.AssignmentStatus.READY);
            assertThat(inspection.task().getId()).isEqualTo(seed.taskId());
            assertThat(inspection.precheck().getId()).isEqualTo(seed.precheckId());
        }
        Task after = taskRepository.findById(seed.taskId()).orElseThrow();
        assertThat(after.getVersion()).isEqualTo(before.getVersion());
        assertThat(after.getReviewStatus()).isNull();
        assertThat(after.getReviewerId()).isNull();
        assertThat(after.getReviewPrecheckJobId()).isNull();
    }

    @Test
    void inspectAssignmentRejectsAssignedTaskAndPreservesBusinessConflictCodes() throws Exception {
        TaskSeed seed = assignableTask("review-inspect-assigned-conflict");
        assign(seed.taskId(), 101, 102);
        Task assigned = taskRepository.findById(seed.taskId()).orElseThrow();

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.reviewService.inspectAssignment(seed.taskId(), 102L))
                    .isInstanceOfSatisfying(ConflictException.class,
                            ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.REVIEW_STATE_INVALID));
            assertThat(taskRepository.findById(seed.taskId()).orElseThrow().getVersion())
                    .isEqualTo(assigned.getVersion());

            assertThatThrownBy(() -> this.reviewService.inspectAssignment(seed.taskId(), 103L))
                    .isInstanceOfSatisfying(ConflictException.class,
                            ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.REVIEW_STATE_INVALID));
            assertThatThrownBy(() -> this.reviewService.inspectAssignment(seed.taskId(), 999L))
                    .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                            ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.REVIEWER_INVALID));
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 201L)) {
            assertThatThrownBy(() -> this.reviewService.inspectAssignment(seed.taskId(), 102L))
                    .isInstanceOfSatisfying(ConflictException.class,
                            ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.REVIEW_STATE_INVALID));
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 102L)) {
            assertThatThrownBy(() -> this.reviewService.inspectAssignment(seed.taskId(), 102L))
                    .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                            ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED));
        }
        TaskSeed drifted = assignableTask("review-inspect-drift");
        TaskFile upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(drifted.taskId(), REVIEW_DEF, "UPLOAD").orElseThrow();
        fileStorage.write(fileStorage.resolve(upload.getStoragePath()),
                "drifted-inspect".getBytes(StandardCharsets.UTF_8));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.reviewService.inspectAssignment(drifted.taskId(), 102L))
                    .isInstanceOfSatisfying(ConflictException.class,
                            ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.REVIEW_IMPORT_STALE));
        }
    }

    @Test
    void reviewReadinessPropagatesSnapshotInfrastructureFailure() throws Exception {
        TaskSeed seed = assignableTask("readiness-infra-error");
        doThrow(new IllegalStateException("review snapshot storage unavailable"))
                .when(this.jobService).reviewImportConflict(eq(seed.taskId()), any(Job.class));
        try {
            assertThatThrownBy(() -> this.reviewService.reviewReadiness(seed.taskId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("review snapshot storage unavailable");
        } finally {
            doCallRealMethod().when(this.jobService).reviewImportConflict(any(), any());
        }
    }

    @Test
    void reviewReadinessMapsEveryStateFamilyWithoutFakingReady() throws Exception {
        TaskSeed ready = assignableTask("readiness-ready");
        ReviewService.ReviewReadiness readyResult = reviewService.reviewReadiness(ready.taskId());
        assertThat(readyResult.ready()).isTrue();
        assertThat(readyResult.blockReason()).isEqualTo(ReviewService.ReviewBlockReason.READY);
        assertThat(readyResult.errorCode()).isNull();
        assertThat(readyResult.precheck()).isNotNull();
        assertThat(readyResult.precheck().getId()).isEqualTo(ready.precheckId());

        assertBlocked(reviewService.reviewReadiness(taskService.create(Task.TaskType.EXPORT, "readiness-export").getId()),
                ReviewService.ReviewBlockReason.NOT_IMPORT, ErrorCodes.REVIEW_STATE_INVALID);
        assertBlocked(reviewService.reviewReadiness(999_999L), ReviewService.ReviewBlockReason.NOT_IMPORT,
                ErrorCodes.REVIEW_STATE_INVALID);
        assertBlocked(reviewService.reviewReadiness((Long) null), ReviewService.ReviewBlockReason.NOT_IMPORT,
                ErrorCodes.REVIEW_STATE_INVALID);
        assertBlocked(reviewService.reviewReadiness(0L), ReviewService.ReviewBlockReason.NOT_IMPORT,
                ErrorCodes.REVIEW_STATE_INVALID);

        TaskSeed pending = assignableTask("readiness-pending-review");
        assign(pending.taskId(), 101, 102);
        assertBlocked(reviewService.reviewReadiness(pending.taskId()),
                ReviewService.ReviewBlockReason.PENDING_REVIEW, ErrorCodes.REVIEW_STATE_INVALID);

        TaskSeed approved = assignableTask("readiness-approved");
        assign(approved.taskId(), 101, 102);
        jdbcTemplate.update("UPDATE TASKS SET REVIEW_STATUS = 'APPROVED' WHERE ID = ?", approved.taskId());
        assertBlocked(reviewService.reviewReadiness(approved.taskId()),
                ReviewService.ReviewBlockReason.APPROVED, ErrorCodes.REVIEW_STATE_INVALID);

        TaskSeed published = assignableTask("readiness-published");
        saveJob(published.taskId(), Job.JobType.PUBLISH, Job.JobStatus.COMPLETED, 0);
        assertBlocked(reviewService.reviewReadiness(published.taskId()),
                ReviewService.ReviewBlockReason.PUBLISHED, ErrorCodes.REVIEW_STATE_INVALID);

        TaskSeed cancelled = assignableTask("readiness-cancelled");
        jdbcTemplate.update("UPDATE TASKS SET STATUS = 'CANCELLED' WHERE ID = ?", cancelled.taskId());
        assertBlocked(reviewService.reviewReadiness(cancelled.taskId()),
                ReviewService.ReviewBlockReason.CANCELLED, ErrorCodes.REVIEW_STATE_INVALID);

        long noPrecheck = taskService.create(Task.TaskType.IMPORT, "readiness-no-precheck").getId();
        assertBlocked(reviewService.reviewReadiness(noPrecheck),
                ReviewService.ReviewBlockReason.NO_PRECHECK, ErrorCodes.REVIEW_STATE_INVALID);

        long pendingPrecheck = taskService.create(Task.TaskType.IMPORT, "readiness-precheck-pending").getId();
        saveJob(pendingPrecheck, Job.JobType.PRECHECK, Job.JobStatus.PENDING, 0);
        assertBlocked(reviewService.reviewReadiness(pendingPrecheck),
                ReviewService.ReviewBlockReason.PRECHECK_PENDING, ErrorCodes.REVIEW_STATE_INVALID);

        long runningPrecheck = taskService.create(Task.TaskType.IMPORT, "readiness-precheck-running").getId();
        saveJob(runningPrecheck, Job.JobType.PRECHECK, Job.JobStatus.RUNNING, 0);
        assertBlocked(reviewService.reviewReadiness(runningPrecheck),
                ReviewService.ReviewBlockReason.PRECHECK_RUNNING, ErrorCodes.REVIEW_STATE_INVALID);

        long failedPrecheck = taskService.create(Task.TaskType.IMPORT, "readiness-precheck-failed").getId();
        saveJob(failedPrecheck, Job.JobType.PRECHECK, Job.JobStatus.FAILED, 0);
        assertBlocked(reviewService.reviewReadiness(failedPrecheck),
                ReviewService.ReviewBlockReason.PRECHECK_FAILED, ErrorCodes.REVIEW_STATE_INVALID);

        long errorPrecheck = taskService.create(Task.TaskType.IMPORT, "readiness-precheck-errors").getId();
        saveJob(errorPrecheck, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED, 2);
        assertBlocked(reviewService.reviewReadiness(errorPrecheck),
                ReviewService.ReviewBlockReason.PRECHECK_ERRORS, ErrorCodes.REVIEW_STATE_INVALID);

        TaskSeed staleRound = assignableTask("readiness-stale-round");
        assign(staleRound.taskId(), 101, 102);
        setCreatedAt(staleRound.precheckId(), LocalDateTime.now().minusMinutes(5));
        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", staleRound.taskId()), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"redo\"}"))
                .andExpect(status().isOk());
        assertBlocked(reviewService.reviewReadiness(staleRound.taskId()),
                ReviewService.ReviewBlockReason.STALE_ROUND, ErrorCodes.REVIEW_STATE_INVALID);

        TaskSeed drift = assignableTask("readiness-input-drift");
        TaskFile upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(drift.taskId(), REVIEW_DEF, "UPLOAD").orElseThrow();
        fileStorage.write(fileStorage.resolve(upload.getStoragePath()),
                "drifted-readiness".getBytes(StandardCharsets.UTF_8));
        assertBlocked(reviewService.reviewReadiness(drift.taskId()),
                ReviewService.ReviewBlockReason.INPUT_DRIFT, ErrorCodes.REVIEW_IMPORT_STALE);
    }

    @Test
    void reviewReadinessTreatsApprovedTaskWithSuccessfulPublishAsPublished() throws Exception {
        long taskId = approvedTaskWithCompletedPublish("readiness-approved-published");

        assertBlocked(reviewService.reviewReadiness(taskId),
                ReviewService.ReviewBlockReason.PUBLISHED, ErrorCodes.REVIEW_STATE_INVALID);
    }

    @Test
    void startReviewPreflightForRealApprovedPublishedTaskReportsPublishedDetail() throws Exception {
        long taskId = approvedTaskWithCompletedPublish("readiness-approved-published-preflight");
        AiContext context = AiContext.of("import", "IMPORT", "REVIEW", taskId, "COMPLETED", Map.of());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
                new TenantUser(1L, 101L), RequestContext.ZH)) {
            ToolPreflightService.PreflightReport report = toolPreflightService.inspect("start_review", "{}", context);
            ToolPreflightService.PreflightReport.Check assignment = report.checks().stream()
                    .filter(check -> ToolPreflightService.CheckCode.REVIEW_ASSIGNMENT.code().equals(check.code()))
                    .findFirst().orElseThrow();

            assertThat(report.pass()).isFalse();
            assertThat(report.isExpectedReviewStateConflict()).isTrue();
            assertThat(assignment.pass()).isFalse();
            assertThat(assignment.args())
                    .containsEntry("reviewBlockReason", "PUBLISHED")
                    .containsEntry("errorCode", ErrorCodes.REVIEW_STATE_INVALID);
            assertThat(assignment.detail())
                    .contains("已发布", "无需重试")
                    .doesNotContain("已通过复核", "修正后重试", "重新上传");
            assertThat(report.failureMessage())
                    .contains("已发布", "无需重试")
                    .doesNotContain("已通过复核", "修正后重试", "重新上传");
        }
    }

    private long approvedTaskWithCompletedPublish(String title) throws Exception {
        TaskSeed seed = assignableTask(title);
        assign(seed.taskId(), 101, 102);
        jdbcTemplate.update("UPDATE TASKS SET REVIEW_STATUS = 'APPROVED' WHERE ID = ?", seed.taskId());
        saveJob(seed.taskId(), Job.JobType.PUBLISH, Job.JobStatus.COMPLETED, 0);
        return seed.taskId();
    }

    @Test
    void reviewReadinessAndAssignmentShareRunnerStateAndPropagateUnknown() throws Exception {
        TaskSeed seed = assignableTask("readiness-runner");
        Task before = taskRepository.findById(seed.taskId()).orElseThrow();
        doReturn(JobService.RunnerState.ALIVE).when(jobService).runnerState(seed.taskId());
        try {
            assertBlocked(reviewService.reviewReadiness(seed.taskId()),
                    ReviewService.ReviewBlockReason.IN_FLIGHT, ErrorCodes.JOB_ALREADY_RUNNING);
            mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", seed.taskId()), 101)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value(ErrorCodes.JOB_ALREADY_RUNNING));
            Task after = taskRepository.findById(seed.taskId()).orElseThrow();
            assertThat(after.getVersion()).isEqualTo(before.getVersion());
            assertThat(after.getReviewStatus()).isNull();
            assertThat(after.getReviewerId()).isNull();
            assertThat(after.getReviewPrecheckJobId()).isNull();

            doReturn(JobService.RunnerState.UNKNOWN).when(jobService).runnerState(seed.taskId());
            assertThatThrownBy(() -> reviewService.reviewReadiness(seed.taskId()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("runner state is unavailable");
        } finally {
            doCallRealMethod().when(jobService).runnerState(any());
        }
    }

    private static void assertBlocked(ReviewService.ReviewReadiness readiness,
                                      ReviewService.ReviewBlockReason blockReason, String errorCode) {
        assertThat(readiness.ready()).isFalse();
        assertThat(readiness.blockReason()).isEqualTo(blockReason);
        assertThat(readiness.errorCode()).isEqualTo(errorCode);
        assertThat(readiness.precheck()).isNull();
    }

    @Test
    void assignDuplicateAfterTaskCancelledOrSuccessfulPublishConflicts() throws Exception {
        TaskSeed cancelled = assignableTask("review-assign-idempotent-cancelled");
        assign(cancelled.taskId(), 101, 102);
        jdbcTemplate.update("UPDATE TASKS SET STATUS = 'CANCELLED' WHERE ID = ?", cancelled.taskId());
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", cancelled.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));

        TaskSeed published = assignableTask("review-assign-idempotent-published");
        assign(published.taskId(), 101, 102);
        saveJob(published.taskId(), Job.JobType.PUBLISH, Job.JobStatus.COMPLETED, 0);
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", published.taskId()), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_STATE_INVALID"));
    }

    private TaskSeed assignableTask(String title) throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, title).getId();
        taskService.selectDefs(taskId, List.of(REVIEW_DEF));
        String resultJson = seedUploadSnapshot(taskId, REVIEW_DEF, "snapshot-v1".getBytes(StandardCharsets.UTF_8));
        Job precheck = saveJob(taskId, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED, 0);
        precheck.setResultJson(resultJson);
        precheck = jobRepository.saveAndFlush(precheck);
        return new TaskSeed(taskId, precheck.getId());
    }

    private Job saveCompletedPrecheckWithSnapshot(long taskId) throws Exception {
        TaskFile upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, REVIEW_DEF, "UPLOAD")
                .orElseThrow();
        Job precheck = saveJob(taskId, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED, 0);
        precheck.setResultJson(snapshotFingerprint(REVIEW_DEF, upload.getStoragePath(), upload.getVersion()));
        return jobRepository.saveAndFlush(precheck);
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
        return snapshotFingerprint(defCode, stored.key(), saved.getVersion());
    }

    private String snapshotFingerprint(String defCode, String storageKey, Long version) throws Exception {
        FileStorageService.FileDigest digest = fileStorage.digest(storageKey);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                Map.of(defCode, Map.of("UPLOAD", Map.of("sha256", digest.sha256(), "size", digest.size(),
                        "version", version, "storageKey", storageKey, "stagingRowCount", 0))));
    }

    private Job saveJob(long taskId, Job.JobType type, Job.JobStatus status, int errorCount) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(status);
        job.setErrorCount(errorCount);
        return jobRepository.saveAndFlush(job);
    }

    private void setCreatedAt(long jobId, LocalDateTime time) {
        jdbcTemplate.update("UPDATE JOBS SET CREATED_AT = ? WHERE ID = ?", Timestamp.valueOf(time), jobId);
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

    private record TaskSeed(long taskId, long precheckId) {
    }
}
