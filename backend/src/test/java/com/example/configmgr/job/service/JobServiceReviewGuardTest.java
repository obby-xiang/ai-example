package com.example.configmgr.job.service;

import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.gate.ImportPrecheckFacts;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:task-a-job-guard;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/task-a-job-guard-files"
})
class JobServiceReviewGuardTest {

    private static final String DEF = "TA_REVIEW_DEF";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private TaskService taskService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private FileStorageService fileStorage;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private JobService jobService;
    @Autowired
    private ExcelWriter excelWriter;

    @Test
    void rejectedUploadStepCreatesNewPrecheckAndAllowsReviewAssignment() throws Exception {
        ensureDefinition();
        long taskId = taskService.create(Task.TaskType.IMPORT, "guard-rejected-new-precheck").getId();
        taskService.selectDefs(taskId, List.of(DEF));
        String oldResultJson = seedValidUploadForPrecheck(taskId, "v1");
        Job oldPrecheck = saveJob(taskId, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED, 0);
        oldPrecheck.setResultJson(oldResultJson);
        jobRepository.saveAndFlush(oldPrecheck);
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk());
        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", taskId), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"重做\"}"))
                .andExpect(status().isOk());

        List<TaskFile> uploads = taskFileRepository.findByTaskIdAndFileType(taskId, "UPLOAD");
        ImportPrecheckFacts.LaunchSnapshot snapshot = ImportPrecheckFacts.launch(taskId, List.of(DEF),
                uploads, fileStorage);
        Job created = jobService.createAndStartPrecheck(taskId, ImportPrecheckFacts.launchFactsHash(snapshot), null);
        assertThat(created.getJobType()).isEqualTo(Job.JobType.PRECHECK);
        Job finished = awaitTerminal(created.getId());
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(finished.getErrorCount()).isZero();

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.reviewStatus").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.data.reviewPrecheckJobId").value(String.valueOf(created.getId())));
    }

    private Job awaitTerminal(Long jobId) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Job job = jobRepository.findById(jobId).orElseThrow();
            if (job.getStatus() != Job.JobStatus.PENDING && job.getStatus() != Job.JobStatus.RUNNING) {
                return job;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("job did not reach terminal state: " + jobId);
    }

    private String seedValidUploadForPrecheck(long taskId, String key) throws Exception {
        ConfigDefinition def = definitionService.findByCode(DEF);
        StoredFile stored = fileStorage.allocate(".xlsx");
        excelWriter.write(def, List.of(Map.of("k", key)), stored.pathString());
        TaskFile file = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, DEF, "UPLOAD")
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(DEF);
        file.setFileType("UPLOAD");
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(DEF + ".xlsx");
        TaskFile saved = taskFileRepository.saveAndFlush(file);
        FileStorageService.FileDigest digest = fileStorage.digest(stored.key());
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                Map.of(DEF, Map.of("UPLOAD", Map.of("sha256", digest.sha256(), "size", digest.size(),
                        "version", saved.getVersion(), "storageKey", saved.getStoragePath(),
                        "stagingRowCount", 0))));
    }

    @Test
    void retiredImportJobTypeReturns409WithoutPersistingPendingRow() throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, "guard-import-retired").getId();
        long before = jobRepository.count();

        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"IMPORT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_TYPE_RETIRED"));
        assertThat(jobRepository.count()).isEqualTo(before);
        assertThat(jobRepository.findByTaskId(taskId)).isEmpty();
    }

    @Test
    void directPublishRejectedWhenUnassignedPendingOrRejected() throws Exception {
        long taskId = assignableTask("guard-publish-not-approved");
        long jobsBefore = jobRepository.count();

        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_NOT_APPROVED"));
        assertThat(jobRepository.count()).isEqualTo(jobsBefore);

        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk());
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", taskId), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_NOT_APPROVED"));

        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", taskId), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"退回\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", taskId), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_NOT_APPROVED"));
        assertThat(jobRepository.count()).isEqualTo(jobsBefore);
    }

    @Test
    void pendingReviewLocksInputsNewJobsFilesAndStepWrites() throws Exception {
        ensureDefinition();
        long taskId = assignableTask("guard-pending-lock");
        taskService.selectDefs(taskId, List.of(DEF));
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk());

        mockMvc.perform(authed(post("/api/tasks/{id}/select-defs", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"defCodes\":[\"" + DEF + "\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(put("/api/tasks/{id}/import-mode", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"MERGE\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(put("/api/tasks/{id}/step", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"step\":\"UPLOAD\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));

        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PRECHECK\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"IMPORT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_TYPE_RETIRED"));

        String uploadFileId = uploadGeneral("x", DEF + ".xlsx", 101);
        mockMvc.perform(authed(post("/api/tasks/{id}/files/upload", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(uploadPayload(List.of(uploadFileId))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(put("/api/tasks/{id}/files/{defCode}", taskId, DEF), 101)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content("x".getBytes()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(put("/api/tasks/{id}/files/{defCode}/upload", taskId, DEF), 101)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content("x".getBytes()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
    }

    @Test
    void approvedSnapshotRequiredAndInputRemainsLockedUntilReviewChanges() throws Exception {
        ensureDefinition();
        long validTask = assignableTask("guard-approved-valid");
        JobBinding valid = latestBinding(validTask);
        markApproved(validTask, 101, 102, valid.precheckId());
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", validTask), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.jobType").value("PUBLISH"));

        long failedBoundTask = assignableTask("guard-approved-failed-job");
        JobBinding failedBound = latestBinding(failedBoundTask);
        markApproved(failedBoundTask, 101, 102, failedBound.precheckId());
        jdbcTemplate.update("UPDATE JOBS SET STATUS = 'FAILED', ERROR_COUNT = 1 WHERE ID = ?",
                failedBound.precheckId());
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", failedBoundTask), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));

        long stalePrecheckTask = assignableTask("guard-approved-stale-precheck");
        JobBinding stalePrecheck = latestBinding(stalePrecheckTask);
        markApproved(stalePrecheckTask, 101, 102, stalePrecheck.precheckId());
        saveJob(stalePrecheckTask, Job.JobType.PRECHECK, Job.JobStatus.FAILED, 1);
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", stalePrecheckTask), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));

        long lockedTask = assignableTask("guard-approved-input-lock");
        ensureDefinition();
        taskService.selectDefs(lockedTask, List.of(DEF));
        JobBinding locked = latestBinding(lockedTask);
        markApproved(lockedTask, 101, 102, locked.precheckId());
        mockMvc.perform(authed(post("/api/tasks/{id}/select-defs", lockedTask), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"defCodes\":[\"" + DEF + "\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", lockedTask), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PRECHECK\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_LOCKED"));
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", lockedTask), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"IMPORT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_TYPE_RETIRED"));
    }

    @Test
    void rejectedTaskAllowsInputAgain() throws Exception {
        ensureDefinition();
        long taskId = assignableTask("guard-rejected-unlocked");
        mockMvc.perform(authed(post("/api/tasks/{id}/reviewer", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewerId\":102}"))
                .andExpect(status().isOk());
        mockMvc.perform(authed(post("/api/tasks/{id}/review/reject", taskId), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"重做\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(authed(post("/api/tasks/{id}/select-defs", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"defCodes\":[\"" + DEF + "\"]}"))
                .andExpect(status().isOk());
        mockMvc.perform(authed(put("/api/tasks/{id}/import-mode", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"MERGE\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void uploadOnlyEndpointsNeverFallBackToOrWriteExport() throws Exception {
        ensureDefinition();
        long taskId = taskService.create(Task.TaskType.IMPORT, "guard-upload-only").getId();
        String firstFileId = uploadGeneral("v1", DEF + ".xlsx", 101);
        mockMvc.perform(authed(post("/api/tasks/{id}/files/upload", taskId), 101)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(uploadPayload(List.of(firstFileId))))
                .andExpect(status().isOk());

        mockMvc.perform(authed(get("/api/tasks/{id}/files/{defCode}/upload", taskId, DEF), 101))
                .andExpect(status().isOk())
                .andExpect(content().bytes("v1".getBytes()));
        mockMvc.perform(authed(put("/api/tasks/{id}/files/{defCode}/upload", taskId, DEF), 101)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("v2".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk());
        mockMvc.perform(authed(get("/api/tasks/{id}/files/{defCode}/upload", taskId, DEF), 101))
                .andExpect(status().isOk())
                .andExpect(content().bytes("v2".getBytes(StandardCharsets.UTF_8)));
        assertThat(taskFileRepository.findByTaskId(taskId))
                .hasSize(1)
                .allSatisfy(tf -> assertThat(tf.getFileType()).isEqualTo("UPLOAD"));

        long exportOnlyTask = taskService.create(Task.TaskType.IMPORT, "guard-export-only").getId();
        StoredFile stored = fileStorage.allocate(".xlsx");
        fileStorage.write(stored.path(), "export-body".getBytes(StandardCharsets.UTF_8));
        TaskFile export = new TaskFile();
        export.setTaskId(exportOnlyTask);
        export.setDefCode(DEF);
        export.setFileType("EXPORT");
        export.setStoragePath(stored.key());
        export.setOriginalPath(stored.key());
        export.setFileName(DEF + ".xlsx");
        export = taskFileRepository.saveAndFlush(export);
        String exportKey = export.getStoragePath();

        mockMvc.perform(authed(get("/api/tasks/{id}/files/{defCode}/upload", exportOnlyTask, DEF), 101))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        mockMvc.perform(authed(get("/api/tasks/{id}/files/{defCode}", exportOnlyTask, DEF), 101))
                .andExpect(status().isOk())
                .andExpect(content().bytes("export-body".getBytes(StandardCharsets.UTF_8)));
        mockMvc.perform(authed(put("/api/tasks/{id}/files/{defCode}/upload", exportOnlyTask, DEF), 101)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content("hack".getBytes()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));

        List<TaskFile> files = taskFileRepository.findByTaskId(exportOnlyTask);
        assertThat(files).hasSize(1);
        assertThat(files.getFirst().getFileType()).isEqualTo("EXPORT");
        assertThat(files.getFirst().getStoragePath()).isEqualTo(exportKey);
        assertThat(fileStorage.read(exportKey)).isEqualTo("export-body".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void publishRejectedWhenUploadOrSelectionDriftedAfterApproval() throws Exception {
        long uploadDriftTask = assignableTask("guard-approved-upload-drift");
        JobBinding uploadBinding = latestBinding(uploadDriftTask);
        markApproved(uploadDriftTask, 101, 102, uploadBinding.precheckId());
        TaskFile upload = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(uploadDriftTask, DEF, "UPLOAD")
                .orElseThrow();
        fileStorage.write(fileStorage.resolve(upload.getStoragePath()),
                "drifted-after-approval".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", uploadDriftTask), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));

        long selectionDriftTask = assignableTask("guard-approved-selection-drift");
        JobBinding selectionBinding = latestBinding(selectionDriftTask);
        markApproved(selectionDriftTask, 101, 102, selectionBinding.precheckId());
        jdbcTemplate.update("DELETE FROM TASK_ITEMS WHERE TASK_ID = ?", selectionDriftTask);
        mockMvc.perform(authed(post("/api/tasks/{id}/jobs", selectionDriftTask), 102)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"jobType\":\"PUBLISH\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVIEW_IMPORT_STALE"));
    }

    private long assignableTask(String title) throws Exception {
        long taskId = taskService.create(Task.TaskType.IMPORT, title).getId();
        taskService.selectDefs(taskId, List.of(DEF));
        String resultJson = seedUploadSnapshot(taskId, DEF, "snapshot-v1".getBytes(StandardCharsets.UTF_8));
        Job precheck = saveJob(taskId, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED, 0);
        precheck.setResultJson(resultJson);
        jobRepository.saveAndFlush(precheck);
        return taskId;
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

    private Job saveJob(long taskId, Job.JobType type, Job.JobStatus status, int errorCount) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(status);
        job.setErrorCount(errorCount);
        return jobRepository.saveAndFlush(job);
    }

    private JobBinding latestBinding(long taskId) {
        Job precheck = jobRepository
                .findTopByTaskIdAndJobTypeOrderByCreatedAtDescIdDesc(taskId, Job.JobType.PRECHECK)
                .orElseThrow();
        return new JobBinding(precheck.getId());
    }

    private void markApproved(long taskId, long submitterId, long reviewerId, long precheckId) {
        jdbcTemplate.update("UPDATE TASKS SET REVIEW_STATUS = 'APPROVED', REVIEWER_ID = ?, REVIEWER_NAME = ?, "
                        + "SUBMITTER_ID = ?, REVIEW_PRECHECK_JOB_ID = ? WHERE ID = ?",
                reviewerId, "复核人02", submitterId, precheckId, taskId);
    }

    private void ensureDefinition() {
        try {
            definitionService.findByCode(DEF);
            return;
        } catch (ResourceNotFoundException ignored) {
            ConfigField key = new ConfigField();
            key.setCode("k");
            key.setLabel("主键");
            key.setFieldType(ConfigField.FieldType.STRING);
            key.setRequired(true);
            key.setKey(true);
            ConfigDefinition def = new ConfigDefinition();
            def.setCode(DEF);
            def.setName("复核门禁上传测试");
            def.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
            def.setSortOrder(97);
            def.setFields(new ArrayList<>(List.of(key)));
            definitionService.save(def);
        }
    }

    private static MockHttpServletRequestBuilder authed(MockHttpServletRequestBuilder builder, long userId) {
        return builder.header("X-Tenant-Id", "1").header("X-User-Id", String.valueOf(userId));
    }

    private String uploadGeneral(String content, String filename, long userId) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename,
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                content.getBytes(StandardCharsets.UTF_8));
        String body = mockMvc.perform(authed(multipart("/api/files").file(file), userId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return AiJsonUtils.OBJECT_MAPPER.readTree(body).path("data").asText();
    }

    private static String uploadPayload(List<String> fileIds) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(
                new com.example.configmgr.task.controller.FileController.UploadRequest("EXCEL", fileIds, List.of(DEF)));
    }

    private record JobBinding(long precheckId) {
    }
}
