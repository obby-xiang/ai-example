package com.example.configmgr.job.service;

import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.controller.JobController;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:k31-import-staging-direct;DB_CLOSE_DELAY=-1",
        "spring.data.redis.port=1",
        "app.job.runner-active-store=memory",
        "app.job.watchdog.scan-period=1h",
        "app.job.demo-batch-delay-ms=0",
        "app.job.batch-size=2",
        "app.file.storage-path=./target/k31-import-staging-files"
})
class ImportStagingBackendDirectTest {

    @Autowired private TaskService taskService;
    @Autowired private JobService jobService;
    @Autowired private DefinitionService definitionService;
    @Autowired private ConfigDataService configDataService;
    @Autowired private ConfigDataRowRepository dataRowRepository;
    @Autowired private ConfigStagingRowRepository stagingRowRepository;
    @Autowired private TaskItemRepository taskItemRepository;
    @Autowired private TaskFileRepository taskFileRepository;
    @Autowired private TaskRepository taskRepository;
    @Autowired private JobRepository jobRepository;
    @Autowired private ValidationIssueRepository issueRepository;
    @Autowired private PrecheckJobRunner precheckJobRunner;
    @Autowired private ImportJobRunner importJobRunner;
    @Autowired private PublishJobRunner publishJobRunner;
    @Autowired private ExcelWriter excelWriter;
    @Autowired private FileStorageService fileStorage;
    @Autowired private JobController jobController;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void precheckStreamsStagingWithSourceRowsRequiredDuplicateReferencesAndWholeTaskReplace() throws Exception {
        ConfigDefinition target = globalDef("K31_REF_TARGET", keyField("code", "编码"));
        definitionService.save(target);
        ConfigField ref = new ConfigField();
        ref.setCode("ref");
        ref.setLabel("引用");
        ref.setFieldType(ConfigField.FieldType.REFERENCE);
        ref.setRefDefCode("K31_REF_TARGET");
        ref.setRefFieldCode("code");
        ref.setRequired(false);
        ConfigDefinition source = globalDef("K31_STAGE_SOURCE",
                keyField("k", "键"), requiredField("name", "名称"), ref);
        definitionService.save(source);
        configDataService.save("K31_REF_TARGET", "GLOBAL", null, "OK1", row("code", "OK1"));
        configDataService.save("K31_STAGE_SOURCE", "GLOBAL", null, "C", row("k", "C", "name", "旧值"));

        Task task = taskService.create(Task.TaskType.IMPORT, "k31-precheck-stream");
        taskService.selectDefs(task.getId(), List.of("K31_REF_TARGET", "K31_STAGE_SOURCE"));
        upload(task.getId(), target, List.of(row("code", "STAGED_REF")));
        upload(task.getId(), source, List.of(
                row("k", "A", "name", "Alice", "ref", "OK1"),
                row("k", "A", "name", "Bob", "ref", "STAGED_REF"),
                row("k", "B", "name", "Carol", "ref", "MISSING"),
                row("k", "C", "name", "New", "ref", "OK1")));
        ConfigStagingRow old = new ConfigStagingRow();
        old.setTaskId(task.getId());
        old.setDefCode("OLD_DEF");
        old.setRowKey("old");
        old.setScopeType("GLOBAL");
        old.setDataJson("{}");
        stagingRowRepository.save(old);

        Job job = runJob(Job.JobType.PRECHECK, task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isEqualTo(2);
        assertThat(stagingRowRepository.findDistinctDefCodesByTaskId(task.getId()))
                .containsExactlyInAnyOrder("K31_REF_TARGET", "K31_STAGE_SOURCE");
        List<ConfigStagingRow> sourceRows = stagingRowRepository
                .findByTaskIdAndDefCodeOrderByIdAsc(task.getId(), "K31_STAGE_SOURCE",
                        org.springframework.data.domain.PageRequest.of(0, 20)).getContent();
        assertThat(sourceRows).extracting(ConfigStagingRow::getSourceRowIndex)
                .containsExactly(2, 3, 4, 5);
        assertThat(sourceRows).extracting(ConfigStagingRow::getRowKey)
                .containsExactly("A", "A", "B", "C");
        assertThat(sourceRows).allSatisfy(sr -> assertThat(sr.getCreatedAt()).isNotNull());
        assertThat(sourceRows.getLast().getBaseVersion()).isEqualTo(1L);
        assertThat(sourceRows.get(0).getBaseVersion()).isNull();

        List<ValidationIssue> issues = issueRepository.findByJobIdAndDefCode(job.getId(), "K31_STAGE_SOURCE");
        assertThat(issues).anySatisfy(issue -> {
            assertThat(issue.getMessage()).contains("主键重复").contains("第 2 行已存在");
            assertThat(issue.getRowIndex()).isEqualTo(3);
        });
        assertThat(issues).anySatisfy(issue -> {
            assertThat(issue.getMessage()).contains("MISSING").contains("不存在");
            assertThat(issue.getRowIndex()).isEqualTo(4);
        });

        JsonNode summary = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                .readTree(job.getResultJson());
        JsonNode uploadEntry = summary.path("K31_STAGE_SOURCE").path("UPLOAD");
        assertThat(uploadEntry.has("sha256")).isTrue();
        assertThat(uploadEntry.has("size")).isTrue();
        assertThat(uploadEntry.has("version")).isTrue();
        assertThat(uploadEntry.has("storageKey")).isTrue();
        assertThat(uploadEntry.has("storagePath")).isFalse();

        ConflictException blocked = jobService.precheckConflict(task.getId(), Job.JobType.IMPORT);
        assertThat(blocked).isNotNull();
        assertThat(blocked.getCode()).isEqualTo(ErrorCodes.PRECHECK_NOT_PASSED);
    }

    @Test
    void importConsumesPrecheckStagingWithoutReadingOrRewritingUpload() throws Exception {
        ConfigDefinition def = globalDef("K31_IMPORT_ONLY", keyField("code", "编码"), requiredField("name", "名称"));
        definitionService.save(def);
        Task task = taskService.create(Task.TaskType.IMPORT, "k31-import-only");
        taskService.selectDefs(task.getId(), List.of("K31_IMPORT_ONLY"));
        TaskFile file = upload(task.getId(), def, List.of(row("code", "A", "name", "一")));
        Job precheck = runJob(Job.JobType.PRECHECK, task.getId());
        assertThat(precheck.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        List<ConfigStagingRow> before = stagingRowRepository
                .findByTaskIdAndDefCodeOrderByIdAsc(task.getId(), "K31_IMPORT_ONLY", PageRequest.of(0, 20))
                .getContent();
        assertThat(before).hasSize(1);

        fileStorage.delete(file.getStoragePath());
        assertThat(Files.exists(fileStorage.resolve(file.getStoragePath()))).isFalse();

        Job imported = runJob(Job.JobType.IMPORT, task.getId());

        assertThat(imported.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        List<ConfigStagingRow> after = stagingRowRepository
                .findByTaskIdAndDefCodeOrderByIdAsc(task.getId(), "K31_IMPORT_ONLY", PageRequest.of(0, 20))
                .getContent();
        assertThat(after).hasSize(1);
        assertThat(after.getFirst().getId()).isEqualTo(before.getFirst().getId());
        assertThat(after.getFirst().getStatus()).isEqualTo("STAGED");
        assertThat(after.getFirst().getSourceRowIndex()).isEqualTo(2);
        assertThat(taskItemRepository.findByTaskIdAndDefCode(task.getId(), "K31_IMPORT_ONLY")
                .orElseThrow().getStatus()).isEqualTo("IMPORTED");
    }

    @Test
    void gateDetectsVersionStorageKeyDigestSelectionAndStagingDrift() throws Exception {
        ConfigDefinition def = globalDef("K31_GATE_DEF", keyField("code", "编码"));
        definitionService.save(def);
        Task task = taskService.create(Task.TaskType.IMPORT, "k31-gate");
        taskService.selectDefs(task.getId(), List.of("K31_GATE_DEF"));
        TaskFile upload = upload(task.getId(), def, List.of(row("code", "A")));
        Job precheck = runJob(Job.JobType.PRECHECK, task.getId());
        assertThat(precheck.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(jobService.precheckConflict(task.getId(), Job.JobType.IMPORT)).isNull();
        Job importJob = saveCompletedImport(task.getId());
        assertThat(jobService.reviewImportConflict(task.getId(), precheck)).isNull();

        byte[] sameContent = Files.readAllBytes(fileStorage.resolve(upload.getStoragePath()));
        StoredFile replacement = fileStorage.allocate(".xlsx");
        fileStorage.write(replacement.path(), sameContent);
        upload.setStoragePath(replacement.key());
        upload.setOriginalPath(replacement.key());
        TaskFile resaved = taskFileRepository.saveAndFlush(upload);
        assertThat(resaved.getVersion()).isGreaterThan(1L);

        ConflictException versionDrift = jobService.precheckConflict(task.getId(), Job.JobType.IMPORT);
        assertThat(versionDrift).isNotNull();
        assertThat(versionDrift.getCode()).isEqualTo(ErrorCodes.PRECHECK_STALE);
        assertThat(jobService.precheckConflict(task.getId(), Job.JobType.PUBLISH).getCode())
                .isEqualTo(ErrorCodes.PRECHECK_STALE);
        assertThat(jobService.reviewImportConflict(task.getId(), precheck).getCode())
                .isEqualTo(ErrorCodes.REVIEW_IMPORT_STALE);

        Task digestTask = taskService.create(Task.TaskType.IMPORT, "k31-gate-digest");
        taskService.selectDefs(digestTask.getId(), List.of("K31_GATE_DEF"));
        TaskFile digestFile = upload(digestTask.getId(), def, List.of(row("code", "A")));
        assertThat(runJob(Job.JobType.PRECHECK, digestTask.getId()).getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        fileStorage.write(fileStorage.resolve(digestFile.getStoragePath()), "changed".getBytes(StandardCharsets.UTF_8));
        assertThat(jobService.precheckConflict(digestTask.getId(), Job.JobType.IMPORT).getCode())
                .isEqualTo(ErrorCodes.PRECHECK_STALE);

        Task selectionTask = taskService.create(Task.TaskType.IMPORT, "k31-gate-selection");
        taskService.selectDefs(selectionTask.getId(), List.of("K31_GATE_DEF"));
        upload(selectionTask.getId(), def, List.of(row("code", "A")));
        assertThat(runJob(Job.JobType.PRECHECK, selectionTask.getId()).getStatus())
                .isEqualTo(Job.JobStatus.COMPLETED);
        taskService.selectDefs(selectionTask.getId(), List.of("K31_GATE_DEF"));
        ConfigStagingRow stale = new ConfigStagingRow();
        stale.setTaskId(selectionTask.getId());
        stale.setDefCode("K31_OTHER_DEF");
        stale.setRowKey("x");
        stale.setScopeType("GLOBAL");
        stale.setDataJson("{}");
        stagingRowRepository.save(stale);
        assertThat(jobService.precheckConflict(selectionTask.getId(), Job.JobType.IMPORT).getCode())
                .isEqualTo(ErrorCodes.PRECHECK_STALE);
        assertThat(importJob.getId()).isNotNull();
    }

    @Test
    void gateRejectsLegacyStoragePathAliasAndRequiresStorageKey() throws Exception {
        ConfigDefinition def = globalDef("K31_STORAGE_KEY_ONLY", keyField("code", "编码"));
        definitionService.save(def);
        Task task = taskService.create(Task.TaskType.IMPORT, "k31-storage-key-only");
        taskService.selectDefs(task.getId(), List.of("K31_STORAGE_KEY_ONLY"));
        upload(task.getId(), def, List.of(row("code", "A")));
        Job precheck = runJob(Job.JobType.PRECHECK, task.getId());
        assertThat(precheck.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        com.fasterxml.jackson.databind.node.ObjectNode summary =
                (com.fasterxml.jackson.databind.node.ObjectNode) com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                        .readTree(precheck.getResultJson());
        com.fasterxml.jackson.databind.node.ObjectNode entry =
                (com.fasterxml.jackson.databind.node.ObjectNode) summary.path("K31_STORAGE_KEY_ONLY").path("UPLOAD");
        String key = entry.path("storageKey").asText();
        entry.remove("storageKey");
        entry.put("storagePath", key);
        precheck.setResultJson(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                .writeValueAsString(summary));
        jobRepository.saveAndFlush(precheck);

        ConflictException conflict = jobService.precheckConflict(task.getId(), Job.JobType.IMPORT);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCodes.PRECHECK_STALE);
    }

    @Test
    void gateRejectsWhenSameRoundStagingCountChanges() throws Exception {
        ConfigDefinition def = globalDef("K31_GATE_COUNT", keyField("code", "编码"));
        definitionService.save(def);
        Task task = taskService.create(Task.TaskType.IMPORT, "k31-gate-count");
        taskService.selectDefs(task.getId(), List.of("K31_GATE_COUNT"));
        upload(task.getId(), def, List.of(row("code", "A")));
        Job precheck = runJob(Job.JobType.PRECHECK, task.getId());
        assertThat(precheck.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(jobService.precheckConflict(task.getId(), Job.JobType.IMPORT)).isNull();

        jdbcTemplate.update("DELETE FROM config_staging_rows WHERE task_id = ? AND def_code = ?",
                task.getId(), "K31_GATE_COUNT");

        ConflictException conflict = jobService.precheckConflict(task.getId(), Job.JobType.IMPORT);
        assertThat(conflict).isNotNull();
        assertThat(conflict.getCode()).isEqualTo(ErrorCodes.PRECHECK_STALE);
        assertThat(jobService.precheckConflict(task.getId(), Job.JobType.PUBLISH).getCode())
                .isEqualTo(ErrorCodes.PRECHECK_STALE);
        ConflictException review = jobService.reviewImportConflict(task.getId(), precheck);
        assertThat(review).isNotNull();
        assertThat(review.getCode()).isEqualTo(ErrorCodes.REVIEW_IMPORT_STALE);
    }

    @Test
    void stagingRowCountMissingOrInvalidAlwaysFailsImportPublishAndReview(CapturedOutput output) throws Exception {
        ConfigDefinition def = globalDef("K31_GATE_COUNT_META", keyField("code", "编码"));
        definitionService.save(def);
        Task task = taskService.create(Task.TaskType.IMPORT, "k31-gate-count-meta");
        taskService.selectDefs(task.getId(), List.of("K31_GATE_COUNT_META"));
        upload(task.getId(), def, List.of());
        Job precheck = runJob(Job.JobType.PRECHECK, task.getId());
        assertThat(precheck.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(jobService.precheckConflict(task.getId(), Job.JobType.IMPORT)).isNull();
        ObjectNode original = (ObjectNode) com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                .readTree(precheck.getResultJson());

        List<Consumer<ObjectNode>> mutations = List.of(
                entry -> entry.remove("stagingRowCount"),
                entry -> entry.putNull("stagingRowCount"),
                entry -> entry.put("stagingRowCount", true),
                entry -> entry.putObject("stagingRowCount"),
                entry -> entry.put("stagingRowCount", "abc"),
                entry -> entry.put("stagingRowCount", -1),
                entry -> entry.put("stagingRowCount", 1.5),
                entry -> entry.put("stagingRowCount", "1.5"));
        for (Consumer<ObjectNode> mutation : mutations) {
            ObjectNode summary = original.deepCopy();
            ObjectNode entry = (ObjectNode) summary.path("K31_GATE_COUNT_META").path("UPLOAD");
            mutation.accept(entry);
            Job row = jobRepository.findById(precheck.getId()).orElseThrow();
            row.setResultJson(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                    .writeValueAsString(summary));
            jobRepository.saveAndFlush(row);

            assertThat(jobService.precheckConflict(task.getId(), Job.JobType.IMPORT).getCode())
                    .isEqualTo(ErrorCodes.PRECHECK_STALE);
            assertThat(jobService.precheckConflict(task.getId(), Job.JobType.PUBLISH).getCode())
                    .isEqualTo(ErrorCodes.PRECHECK_STALE);
            ConflictException review = jobService.reviewImportConflict(task.getId(),
                    jobRepository.findById(precheck.getId()).orElseThrow());
            assertThat(review).isNotNull();
            assertThat(review.getCode()).isEqualTo(ErrorCodes.REVIEW_IMPORT_STALE);
        }
        assertThat(output.getOut())
                .contains("Invalid integer metadata field=stagingRowCount")
                .contains("precheckGate")
                .contains("taskId=" + task.getId())
                .contains("defCode=K31_GATE_COUNT_META")
                .contains("NumberFormatException");
    }

    @Test
    void precheckDoesNotStageExportFallbackAndExportTaskSkipsStagingPath() throws Exception {
        ConfigDefinition def = globalDef("K31_FALLBACK", keyField("code", "编码"));
        definitionService.save(def);
        Task importTask = taskService.create(Task.TaskType.IMPORT, "k31-fallback-import");
        taskService.selectDefs(importTask.getId(), List.of("K31_FALLBACK"));
        stagingRowRepository.save(manualStaging(importTask.getId(), "K31_OLD"));
        putFile(importTask.getId(), def, "EXPORT", List.of(row("code", "A")));
        Job importPrecheck = runJob(Job.JobType.PRECHECK, importTask.getId());
        assertThat(importPrecheck.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(stagingRowRepository.findByTaskId(importTask.getId())).isEmpty();
        JsonNode importSummary = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                .readTree(importPrecheck.getResultJson()).path("K31_FALLBACK");
        assertThat(importSummary.has("EXPORT")).isTrue();
        assertThat(importSummary.has("UPLOAD")).isFalse();
        assertThat(jobService.precheckConflict(importTask.getId(), Job.JobType.IMPORT).getCode())
                .isEqualTo(ErrorCodes.PRECHECK_STALE);

        Task exportTask = taskService.create(Task.TaskType.EXPORT, "k31-fallback-export");
        taskService.selectDefs(exportTask.getId(), List.of("K31_FALLBACK"));
        stagingRowRepository.save(manualStaging(exportTask.getId(), "K31_EXPORT_OLD"));
        putFile(exportTask.getId(), def, "EXPORT", List.of(row("code", "B")));
        Job exportPrecheck = runJob(Job.JobType.PRECHECK, exportTask.getId());
        assertThat(exportPrecheck.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(stagingRowRepository.findByTaskId(exportTask.getId()))
                .extracting(ConfigStagingRow::getDefCode)
                .containsExactly("K31_EXPORT_OLD");
    }

    @Test
    void diffReturnsItemSummaryAndStablePagedRows() throws Exception {
        ConfigDefinition firstDef = globalDef("K31_DIFF_A", keyField("code", "编码"));
        ConfigDefinition secondDef = globalDef("K31_DIFF_B", keyField("code", "编码"));
        definitionService.save(firstDef);
        definitionService.save(secondDef);
        Task task = taskService.create(Task.TaskType.IMPORT, "k31-diff");
        taskService.selectDefs(task.getId(), List.of("K31_DIFF_A", "K31_DIFF_B"));
        Job job = new Job();
        job.setTaskId(task.getId());
        job.setJobType(Job.JobType.PRECHECK);
        job.setStatus(Job.JobStatus.COMPLETED);
        job = jobRepository.save(job);
        for (int i = 0; i < 3; i++) {
            saveStaging(task.getId(), "K31_DIFF_A", "R" + i, "{}", null);
        }
        saveStaging(task.getId(), "K31_DIFF_B", "B1", "{}", null);

        JobController.DiffSummary summary = jobController.getDiff(job.getId()).getData();
        assertThat(summary.items()).extracting(JobController.DiffItem::defCode)
                .containsExactly("K31_DIFF_A", "K31_DIFF_B");
        assertThat(summary.items()).extracting(JobController.DiffItem::rowCount)
                .containsExactly(3L, 1L);

        Page<ConfigStagingRow> page = jobController
                .getDiffRows(job.getId(), "K31_DIFF_A", 0, 2).getData();
        assertThat(page.getTotalElements()).isEqualTo(3);
        assertThat(page.getContent()).extracting(ConfigStagingRow::getRowKey).containsExactly("R0", "R1");
        Page<ConfigStagingRow> secondPage = jobController
                .getDiffRows(job.getId(), "K31_DIFF_A", 1, 2).getData();
        assertThat(secondPage.getContent()).extracting(ConfigStagingRow::getRowKey).containsExactly("R2");
    }

    @Test
    void publishReplacePagesStagingDeletesRangeAndProtectsConcurrentRows() throws Exception {
        ConfigDefinition def = globalDef("K31_PUBLISH_REPLACE", keyField("k", "键"), requiredField("v", "值"));
        definitionService.save(def);
        configDataService.save("K31_PUBLISH_REPLACE", "GLOBAL", null, "KEEP",
                row("k", "KEEP", "v", "old"));
        configDataService.save("K31_PUBLISH_REPLACE", "GLOBAL", null, "DELETE_1",
                row("k", "DELETE_1", "v", "old"));
        configDataService.save("K31_PUBLISH_REPLACE", "GLOBAL", null, "DELETE_2",
                row("k", "DELETE_2", "v", "old"));
        configDataService.save("K31_PUBLISH_REPLACE", "GLOBAL", null, "PROTECTED",
                row("k", "PROTECTED", "v", "concurrent"));
        jdbcTemplate.update("UPDATE config_data_rows SET updated_at = TIMESTAMP '2020-01-01 00:00:00' "
                + "WHERE def_code = ?", "K31_PUBLISH_REPLACE");
        Long keepVersion = dataRowRepository
                .findRow("K31_PUBLISH_REPLACE", "GLOBAL", null, "KEEP").orElseThrow().getVersion();

        Task task = taskService.create(Task.TaskType.IMPORT, "k31-publish-replace");
        taskService.selectDefs(task.getId(), List.of("K31_PUBLISH_REPLACE"));
        taskService.setImportMode(task.getId(), "REPLACE");
        saveStaging(task.getId(), "K31_PUBLISH_REPLACE", "KEEP",
                "{\"k\":\"KEEP\",\"v\":\"new\"}", keepVersion);
        for (int i = 0; i < 5; i++) {
            saveStaging(task.getId(), "K31_PUBLISH_REPLACE", "NEW_" + i,
                    "{\"k\":\"NEW_" + i + "\",\"v\":\"n\"}", null);
        }
        jdbcTemplate.update("UPDATE config_staging_rows SET created_at = TIMESTAMP '2026-01-01 00:00:00' "
                + "WHERE task_id = ?", task.getId());
        jdbcTemplate.update("UPDATE config_data_rows SET updated_at = TIMESTAMP '2099-01-01 00:00:00' "
                + "WHERE def_code = ? AND row_key = ?", "K31_PUBLISH_REPLACE", "PROTECTED");
        jdbcTemplate.update("UPDATE config_data_rows SET updated_at = TIMESTAMP '2020-01-01 00:00:00' "
                + "WHERE def_code = ? AND row_key IN ('KEEP', 'DELETE_1', 'DELETE_2')", "K31_PUBLISH_REPLACE");

        Job job = runJob(Job.JobType.PUBLISH, task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isEqualTo(1);
        assertThat(dataRowRepository.findRow("K31_PUBLISH_REPLACE", "GLOBAL", null, "KEEP").orElseThrow()
                .getDataJson()).contains("new");
        assertThat(dataRowRepository.findRow("K31_PUBLISH_REPLACE", "GLOBAL", null, "DELETE_1")).isEmpty();
        assertThat(dataRowRepository.findRow("K31_PUBLISH_REPLACE", "GLOBAL", null, "DELETE_2")).isEmpty();
        assertThat(dataRowRepository.findRow("K31_PUBLISH_REPLACE", "GLOBAL", null, "PROTECTED")).isPresent();
        for (int i = 0; i < 5; i++) {
            assertThat(dataRowRepository.findRow("K31_PUBLISH_REPLACE", "GLOBAL", null, "NEW_" + i)).isPresent();
        }
        assertThat(stagingRowRepository.findByTaskIdAndDefCodeOrderByIdAsc(
                        task.getId(), "K31_PUBLISH_REPLACE", PageRequest.of(0, 20)).getContent())
                .hasSize(6)
                .allSatisfy(sr -> assertThat(sr.getStatus()).isEqualTo("PUBLISHED"));
        assertThat(issueRepository.findByJobIdAndDefCode(job.getId(), "K31_PUBLISH_REPLACE"))
                .singleElement()
                .satisfies(issue -> assertThat(issue.getMessage()).contains("PROTECTED").contains("范围"));
    }

    @Test
    void publishBaseVersionConflictWritesIssueAndKeepsPublishedRow() throws Exception {
        ConfigDefinition def = globalDef("K31_PUBLISH_CONFLICT", keyField("k", "键"));
        definitionService.save(def);
        configDataService.save("K31_PUBLISH_CONFLICT", "GLOBAL", null, "A", row("k", "A"));
        Task task = taskService.create(Task.TaskType.IMPORT, "k31-publish-conflict");
        taskService.selectDefs(task.getId(), List.of("K31_PUBLISH_CONFLICT"));
        saveStaging(task.getId(), "K31_PUBLISH_CONFLICT", "A", "{\"k\":\"A\"}", 99L);

        Job job = runJob(Job.JobType.PUBLISH, task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(issueRepository.findByJobIdAndDefCode(job.getId(), "K31_PUBLISH_CONFLICT"))
                .singleElement()
                .satisfies(issue -> assertThat(issue.getMessage()).contains("发布冲突").contains("A"));
    }

    private ConfigDefinition globalDef(String code, ConfigField... fields) {
        ConfigDefinition def = new ConfigDefinition();
        def.setCode(code);
        def.setName(code);
        def.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        def.setFields(new ArrayList<>(List.of(fields)));
        return def;
    }

    private ConfigField keyField(String code, String label) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.STRING);
        field.setRequired(true);
        field.setKey(true);
        return field;
    }

    private ConfigField requiredField(String code, String label) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.STRING);
        field.setRequired(true);
        field.setKey(false);
        return field;
    }

    private Map<String, Object> row(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    private TaskFile upload(Long taskId, ConfigDefinition def, List<Map<String, Object>> rows) throws Exception {
        return putFile(taskId, def, "UPLOAD", rows);
    }

    private TaskFile putFile(Long taskId, ConfigDefinition def, String fileType,
                             List<Map<String, Object>> rows) throws Exception {
        StoredFile stored = fileStorage.allocate(".xlsx");
        excelWriter.write(def, rows, stored.pathString());
        TaskFile file = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, def.getCode(), fileType)
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(def.getCode());
        file.setFileType(fileType);
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(def.getCode() + ".xlsx");
        file.setRowCount(rows.size());
        return taskFileRepository.saveAndFlush(file);
    }

    private ConfigStagingRow manualStaging(Long taskId, String defCode) {
        ConfigStagingRow sr = new ConfigStagingRow();
        sr.setTaskId(taskId);
        sr.setDefCode(defCode);
        sr.setRowKey("old");
        sr.setScopeType("GLOBAL");
        sr.setDataJson("{}");
        return sr;
    }

    private ConfigStagingRow saveStaging(Long taskId, String defCode, String rowKey,
                                         String dataJson, Long baseVersion) {
        ConfigStagingRow sr = new ConfigStagingRow();
        sr.setTaskId(taskId);
        sr.setDefCode(defCode);
        sr.setRowKey(rowKey);
        sr.setScopeType("GLOBAL");
        sr.setScopeKey(null);
        sr.setDataJson(dataJson == null ? "{}" : dataJson);
        sr.setBaseVersion(baseVersion);
        sr.setSourceRowIndex(2);
        return stagingRowRepository.saveAndFlush(sr);
    }

    private Job saveCompletedImport(Long taskId) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.IMPORT);
        job.setStatus(Job.JobStatus.COMPLETED);
        job.setErrorCount(0);
        return jobRepository.saveAndFlush(job);
    }

    private Job runJob(Job.JobType type, Long taskId) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(Job.JobStatus.PENDING);
        job = jobRepository.save(job);
        switch (type) {
            case PRECHECK -> precheckJobRunner.run(job);
            case IMPORT -> importJobRunner.run(job);
            case PUBLISH -> publishJobRunner.run(job);
            default -> throw new IllegalArgumentException("unsupported " + type);
        }
        return jobRepository.findById(job.getId()).orElseThrow();
    }
}
