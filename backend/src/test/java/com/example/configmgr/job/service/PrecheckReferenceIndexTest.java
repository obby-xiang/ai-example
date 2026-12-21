package com.example.configmgr.job.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.entity.PrecheckReferenceValue;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.data.repo.PrecheckReferenceValueRepository;
import com.example.configmgr.data.repo.ReferenceValueRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:k31-precheck-reference-index;DB_CLOSE_DELAY=-1",
        "spring.data.redis.port=1",
        "app.job.runner-active-store=memory",
        "app.job.watchdog.scan-period=1h",
        "app.job.demo-batch-delay-ms=0",
        "app.job.batch-size=10",
        "app.file.storage-path=./target/k31-precheck-reference-index-files"
})
class PrecheckReferenceIndexTest {

    @Autowired private TaskService taskService;
    @Autowired private DefinitionService definitionService;
    @Autowired private ConfigDataService configDataService;
    @Autowired private ConfigStagingRowRepository stagingRowRepository;
    @Autowired private ReferenceValueRepository legacyLookup;
    @Autowired private JobRepository jobRepository;
    @Autowired private ValidationIssueRepository issueRepository;
    @Autowired private TaskFileRepository taskFileRepository;
    @Autowired private ExcelWriter excelWriter;
    @Autowired private FileStorageService fileStorage;
    @Autowired private PrecheckJobRunner precheckJobRunner;
    @Autowired private JdbcTemplate jdbcTemplate;
    @MockitoSpyBean private ConfigDataRowRepository dataRowRepository;
    @MockitoSpyBean private PrecheckReferenceIndexService referenceIndexService;
    @MockitoSpyBean private PrecheckReferenceValueRepository referenceValueRepository;
    @MockitoSpyBean private JobHeartbeatRegistry heartbeatRegistry;

    @BeforeEach
    void clearSpyInvocations() {
        clearInvocations(this.dataRowRepository, this.referenceIndexService,
                this.referenceValueRepository, this.heartbeatRegistry);
    }

    @Test
    void publishedPairIsIndexedOnceAcrossManySourceBatchesAndJobIndexIsCleared() throws Exception {
        ConfigDefinition target = globalDef("REF_ONCE_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_ONCE_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_ONCE_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_ONCE_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-once");
        this.taskService.selectDefs(task.getId(), List.of("REF_ONCE_TARGET", "REF_ONCE_SOURCE"));
        upload(task.getId(), target, List.of(row("code", "STG")));
        List<Map<String, Object>> sourceRows = IntStream.range(0, 120)
                .mapToObj(i -> row("k", "K" + i, "ref", i % 2 == 0 ? "PUB" : "STG"))
                .toList();
        upload(task.getId(), source, sourceRows);

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(job.getErrorCount()).isZero();
        verify(this.dataRowRepository, times(1))
                .findByDefCodeAndIdGreaterThanOrderByIdAsc(eq("REF_ONCE_TARGET"), anyLong(), any(Pageable.class));
        verify(this.referenceIndexService, times(1)).indexPublishedPair(
                eq(job.getId()), eq(task.getId()), eq("REF_ONCE_TARGET"), eq("code"));
        verify(this.referenceIndexService, atLeastOnce()).indexStagedRows(
                eq(job.getId()), eq(task.getId()), any());
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
    }

    @Test
    void publishedIndexPreservesScalarSemanticsAndLongUnicodeValues() throws Exception {
        ConfigDefinition target = globalDef("REF_SCALAR_TARGET", keyField("code", "编码"),
                stringField("v", "值"));
        this.definitionService.save(target);
        ConfigDataRow nullRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_NULL",
                row("code", "R_NULL", "v", null));
        ConfigDataRow missingRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_MISSING",
                row("code", "R_MISSING"));
        ConfigDataRow blankRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_BLANK",
                row("code", "R_BLANK", "v", "   "));
        ConfigDataRow literalNullRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_LITERAL",
                row("code", "R_LITERAL", "v", "null"));
        ConfigDataRow numberRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_NUMBER",
                row("code", "R_NUMBER", "v", 12345));
        ConfigDataRow boolRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_BOOL",
                row("code", "R_BOOL", "v", true));
        String longValue = "长".repeat(1500) + "-\\\"\n\t" + "x".repeat(3000);
        ConfigDataRow longRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_LONG",
                row("code", "R_LONG", "v", longValue));
        String unicode = "中文🙂\"\\/<>&%_-#";
        ConfigDataRow unicodeRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_UNICODE",
                row("code", "R_UNICODE", "v", unicode));
        ConfigDataRow mapRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_MAP",
                row("code", "R_MAP", "v", Map.of("a", 1)));
        ConfigDataRow listRow = this.configDataService.save("REF_SCALAR_TARGET", "GLOBAL", null, "R_LIST",
                row("code", "R_LIST", "v", List.of(1, 2)));

        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-scalar");
        Job job = saveJob(task.getId(), Job.JobStatus.RUNNING);
        int indexed = this.referenceIndexService.indexPublishedPair(
                job.getId(), task.getId(), "REF_SCALAR_TARGET", "v");

        assertThat(indexed).isEqualTo(5);
        List<Long> indexedRowIds = this.jdbcTemplate.queryForList(
                "SELECT source_row_id FROM precheck_reference_values WHERE job_id = ? AND def_code = ? "
                        + "AND field_code = ? AND source_type = ? ORDER BY source_row_id",
                Long.class, job.getId(), "REF_SCALAR_TARGET", "v", "PUBLISHED");
        assertThat(indexedRowIds).containsExactlyInAnyOrder(literalNullRow.getId(), numberRow.getId(),
                boolRow.getId(), longRow.getId(), unicodeRow.getId());
        assertThat(indexedRowIds).doesNotContain(nullRow.getId(), missingRow.getId(), blankRow.getId(),
                mapRow.getId(), listRow.getId());

        Set<String> found = this.legacyLookup.findExisting(true, job.getId(), "REF_SCALAR_TARGET", "v",
                List.of("null", "12345", "true", longValue, unicode, "", "   ", "R_NULL", "R_MISSING"));
        assertThat(found).containsExactlyInAnyOrder("null", "12345", "true", longValue, unicode);
        Long storedLength = this.jdbcTemplate.queryForObject(
                "SELECT CHAR_LENGTH(field_value) FROM precheck_reference_values WHERE job_id = ? "
                        + "AND source_row_id = ? AND field_code = ?",
                Long.class, job.getId(), longRow.getId(), "v");
        assertThat(storedLength).isEqualTo((long) longValue.length());
    }

    @Test
    void publishedIndexSkipsLiteralNullJsonRowAndKeepsObjectRows(CapturedOutput output) throws Exception {
        ConfigDefinition target = globalDef("REF_NULL_JSON_TARGET", keyField("code", "编码"));
        this.definitionService.save(target);
        ConfigDataRow valid = this.configDataService.save("REF_NULL_JSON_TARGET", "GLOBAL", null, "VALID",
                row("code", "VALID"));
        ConfigDataRow literalNull = new ConfigDataRow();
        literalNull.setDefCode("REF_NULL_JSON_TARGET");
        literalNull.setScopeType("GLOBAL");
        literalNull.setRowKey("NULL_JSON");
        literalNull.setDataJson("null");
        this.dataRowRepository.saveAndFlush(literalNull);
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-null-json-published");
        Job job = saveJob(task.getId(), Job.JobStatus.RUNNING);

        int indexed = this.referenceIndexService.indexPublishedPair(
                job.getId(), task.getId(), "REF_NULL_JSON_TARGET", "code");

        assertThat(indexed).isEqualTo(1);
        assertThat(this.legacyLookup.findExisting(false, job.getId(), "REF_NULL_JSON_TARGET", "code",
                List.of("VALID", "NULL_JSON"))).containsExactly("VALID");
        assertThat(this.jdbcTemplate.queryForList(
                "SELECT source_row_id FROM precheck_reference_values WHERE job_id = ? AND source_type = ? "
                        + "AND field_code = ?",
                Long.class, job.getId(), "PUBLISHED", "code"))
                .containsExactly(valid.getId())
                .doesNotContain(literalNull.getId());
        assertThat(output.getOut())
                .contains("Stored row JSON is literal null")
                .contains("skipping published index row");
    }

    @Test
    void stagedIndexSkipsLiteralNullJsonRowAndKeepsObjectRows(CapturedOutput output) throws Exception {
        ConfigDefinition target = globalDef("REF_NULL_JSON_STAGED_TARGET", keyField("code", "编码"));
        this.definitionService.save(target);
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-null-json-staged");
        Job job = saveJob(task.getId(), Job.JobStatus.RUNNING);
        ConfigStagingRow literalNull = stagingRow(task.getId(), "REF_NULL_JSON_STAGED_TARGET", "S_NULL", "null");
        ConfigStagingRow valid = stagingRow(task.getId(), "REF_NULL_JSON_STAGED_TARGET", "S_VALID",
                "{\"code\":\"STAGED_VALID\"}");
        List<ConfigStagingRow> saved = this.stagingRowRepository.saveAllAndFlush(List.of(literalNull, valid));

        int indexed = this.referenceIndexService.indexStagedRows(job.getId(), task.getId(), saved);

        assertThat(indexed).isEqualTo(1);
        assertThat(this.legacyLookup.findExisting(true, job.getId(), "REF_NULL_JSON_STAGED_TARGET", "code",
                List.of("STAGED_VALID"))).containsExactly("STAGED_VALID");
        assertThat(output.getOut())
                .contains("Stored row JSON is literal null")
                .contains("skipping staged index row");
    }

    @Test
    void publishedIndexPagesByKeysetPastFiveHundredRows() throws Exception {
        ConfigDefinition target = globalDef("REF_KEYSET_TARGET", keyField("code", "编码"));
        this.definitionService.save(target);
        List<ConfigDataRow> rows = new ArrayList<>();
        for (int i = 0; i < 505; i++) {
            ConfigDataRow data = new ConfigDataRow();
            data.setDefCode("REF_KEYSET_TARGET");
            data.setScopeType("GLOBAL");
            data.setRowKey("K" + i);
            data.setDataJson(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(row("code", "K" + i)));
            rows.add(data);
        }
        this.dataRowRepository.saveAllAndFlush(rows);
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-keyset");
        Job job = saveJob(task.getId(), Job.JobStatus.RUNNING);

        int indexed = this.referenceIndexService.indexPublishedPair(
                job.getId(), task.getId(), "REF_KEYSET_TARGET", "code");

        assertThat(indexed).isEqualTo(505);
        verify(this.dataRowRepository, times(2))
                .findByDefCodeAndIdGreaterThanOrderByIdAsc(eq("REF_KEYSET_TARGET"), anyLong(), any(Pageable.class));
        Set<String> found = this.legacyLookup.findExisting(false, job.getId(), "REF_KEYSET_TARGET", "code",
                List.of("K0", "K499", "K504", "K999"));
        assertThat(found).containsExactlyInAnyOrder("K0", "K499", "K504");
    }

    @Test
    void stagedIndexIsScopedToJobAndSourceFilterSeparatesPublishedFromStaged() throws Exception {
        ConfigDefinition target = globalDef("REF_STAGED_TARGET", keyField("code", "编码"),
                stringField("num", "数字"), stringField("literalNull", "字面空"));
        this.definitionService.save(target);
        Task taskA = this.taskService.create(Task.TaskType.IMPORT, "ref-staged-a");
        Task taskB = this.taskService.create(Task.TaskType.IMPORT, "ref-staged-b");
        Job jobA = saveJob(taskA.getId(), Job.JobStatus.RUNNING);
        Job jobB = saveJob(taskB.getId(), Job.JobStatus.RUNNING);

        ConfigDataRow published = this.configDataService.save("REF_STAGED_TARGET", "GLOBAL", null, "PUB_KEEP",
                row("code", "PUB_KEEP"));
        Map<String, Object> stagedData = new LinkedHashMap<>();
        stagedData.put("code", "STAGED_VAL");
        stagedData.put("num", 7);
        stagedData.put("bool", true);
        stagedData.put("literalNull", "null");
        stagedData.put("blank", "   ");
        stagedData.put("nil", null);
        stagedData.put("nested", Map.of("a", 1));
        ConfigStagingRow staged = stagingRow(taskA.getId(), "REF_STAGED_TARGET", "S1",
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(stagedData));
        List<ConfigStagingRow> saved = this.stagingRowRepository.saveAllAndFlush(List.of(staged));
        assertThat(saved).hasSize(1).allSatisfy(row -> assertThat(row.getId()).isNotNull());

        int stagedCount = this.referenceIndexService.indexStagedRows(
                jobA.getId(), taskA.getId(), saved);
        int publishedCount = this.referenceIndexService.indexPublishedPair(
                jobA.getId(), taskA.getId(), "REF_STAGED_TARGET", "code");

        assertThat(stagedCount).isEqualTo(4);
        assertThat(publishedCount).isEqualTo(1);
        assertThat(this.legacyLookup.findExisting(false, jobA.getId(), "REF_STAGED_TARGET", "code",
                List.of("PUB_KEEP", "STAGED_VAL"))).containsExactly("PUB_KEEP");
        assertThat(this.legacyLookup.findExisting(true, jobA.getId(), "REF_STAGED_TARGET", "code",
                List.of("PUB_KEEP", "STAGED_VAL"))).containsExactlyInAnyOrder("PUB_KEEP", "STAGED_VAL");
        assertThat(this.legacyLookup.findExisting(true, jobB.getId(), "REF_STAGED_TARGET", "code",
                List.of("PUB_KEEP", "STAGED_VAL"))).isEmpty();
        assertThat(this.legacyLookup.findExisting(true, jobA.getId(), "REF_STAGED_TARGET", "num",
                List.of("7"))).containsExactly("7");
        assertThat(this.legacyLookup.findExisting(true, jobA.getId(), "REF_STAGED_TARGET", "literalNull",
                List.of("null"))).containsExactly("null");
        List<Long> sourceRowIds = this.jdbcTemplate.queryForList(
                "SELECT source_row_id FROM precheck_reference_values WHERE job_id = ? AND source_type = ? "
                        + "AND field_code = ?",
                Long.class, jobA.getId(), "STAGED", "code");
        assertThat(sourceRowIds).containsExactly(saved.getFirst().getId());
        assertThat(this.referenceValueRepository.countByJobId(jobB.getId())).isZero();
        assertThat(published.getId()).isNotNull();
    }

    @Test
    void uniqueConstraintRejectsDuplicateRowFieldIndex() throws Exception {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-unique");
        Job job = saveJob(task.getId(), Job.JobStatus.RUNNING);
        PrecheckReferenceValue first = indexValue(job.getId(), task.getId(), "PUBLISHED", 11L, "DUP", "f", "v");
        this.referenceValueRepository.saveAndFlush(first);
        PrecheckReferenceValue duplicate = indexValue(job.getId(), task.getId(), "PUBLISHED", 11L,
                "DUP", "f", "other");

        assertThatThrownBy(() -> this.referenceValueRepository.saveAndFlush(duplicate))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isEqualTo(1);
    }

    @Test
    void indexStagedRowsRejectsSavedRowsWithoutId() {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-no-id");
        Job job = saveJob(task.getId(), Job.JobStatus.RUNNING);
        ConfigStagingRow row = stagingRow(task.getId(), "REF_NO_ID", "N1", "{\"a\":\"b\"}");

        assertThatThrownBy(() -> this.referenceIndexService.indexStagedRows(
                job.getId(), task.getId(), List.of(row)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("id");
    }

    @Test
    void newPrecheckFailsClosedWhenOldTaskJobRunningAndKeepsOldIndexAndStaging(CapturedOutput output)
            throws Exception {
        ConfigDefinition target = globalDef("REF_RUNNING_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_RUNNING_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_RUNNING_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_RUNNING_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-running-old");
        this.taskService.selectDefs(task.getId(), List.of("REF_RUNNING_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        Job oldJob = saveJob(task.getId(), Job.JobStatus.RUNNING);
        this.referenceValueRepository.saveAndFlush(indexValue(oldJob.getId(), task.getId(), "PUBLISHED",
                999L, "REF_RUNNING_TARGET", "code", "OLD"));
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_OLD_STAGING", "OLD_ROW", "{}"));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isEqualTo(1);
        assertThat(this.referenceValueRepository.countByJobId(oldJob.getId())).isEqualTo(1);
        assertThat(this.legacyLookup.findExisting(true, oldJob.getId(), "REF_RUNNING_TARGET", "code",
                List.of("OLD"))).containsExactly("OLD");
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_OLD_STAGING");
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
        assertThat(output.getOut())
                .contains("Precheck task cleanup blocked")
                .contains("blockingJobId=" + oldJob.getId());
    }

    @Test
    void newPrecheckFailsClosedWhenTerminalOldJobRunnerAliveAndKeepsOldState() throws Exception {
        ConfigDefinition target = globalDef("REF_ALIVE_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_ALIVE_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_ALIVE_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_ALIVE_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-alive-old");
        this.taskService.selectDefs(task.getId(), List.of("REF_ALIVE_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        Job oldJob = saveJob(task.getId(), Job.JobStatus.FAILED);
        this.referenceValueRepository.saveAndFlush(indexValue(oldJob.getId(), task.getId(), "PUBLISHED",
                998L, "REF_ALIVE_TARGET", "code", "OLD"));
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_OLD_STAGING", "OLD_ROW", "{}"));
        when(this.heartbeatRegistry.isRunnerAlive(oldJob.getId())).thenReturn(true);

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(this.referenceValueRepository.countByJobId(oldJob.getId())).isEqualTo(1);
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_OLD_STAGING");
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
    }

    @Test
    void newPrecheckFailsClosedWhenOldJobHeartbeatUnavailableAndKeepsOldState(CapturedOutput output)
            throws Exception {
        ConfigDefinition target = globalDef("REF_UNAVAILABLE_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_UNAVAILABLE_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_UNAVAILABLE_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_UNAVAILABLE_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-unavailable-old");
        this.taskService.selectDefs(task.getId(), List.of("REF_UNAVAILABLE_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        Job oldJob = saveJob(task.getId(), Job.JobStatus.CANCELLED);
        this.referenceValueRepository.saveAndFlush(indexValue(oldJob.getId(), task.getId(), "PUBLISHED",
                997L, "REF_UNAVAILABLE_TARGET", "code", "OLD"));
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_OLD_STAGING", "OLD_ROW", "{}"));
        when(this.heartbeatRegistry.isRunnerAlive(oldJob.getId()))
                .thenThrow(new JobHeartbeatRegistry.RunnerActiveStateUnavailableException(
                        oldJob.getId(), "Redis unavailable"));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(this.referenceValueRepository.countByJobId(oldJob.getId())).isEqualTo(1);
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_OLD_STAGING");
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
        assertThat(output.getOut())
                .contains("Precheck reference index cleanup skipped")
                .contains("Precheck task cleanup blocked")
                .contains("jobId=" + oldJob.getId());
    }

    @Test
    void newPrecheckFailsClosedWhenOldRunningJobHasNoIndexRowsAndKeepsStaging() throws Exception {
        ConfigDefinition target = globalDef("REF_NO_INDEX_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_NO_INDEX_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_NO_INDEX_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_NO_INDEX_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-no-index-old");
        this.taskService.selectDefs(task.getId(), List.of("REF_NO_INDEX_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        Job oldJob = saveJob(task.getId(), Job.JobStatus.RUNNING);
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_OLD_STAGING", "OLD_ROW", "{}"));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(this.referenceValueRepository.countByJobId(oldJob.getId())).isZero();
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_OLD_STAGING");
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
    }

    @Test
    void newPrecheckCleansOldTaskStateOnlyWhenAllOtherJobsExited() throws Exception {
        ConfigDefinition target = globalDef("REF_CLEAN_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_CLEAN_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_CLEAN_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_CLEAN_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-clean-old");
        this.taskService.selectDefs(task.getId(), List.of("REF_CLEAN_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        Job oldCompleted = saveJob(task.getId(), Job.JobStatus.COMPLETED);
        Job oldCancelled = saveJob(task.getId(), Job.JobStatus.CANCELLED);
        this.referenceValueRepository.saveAndFlush(indexValue(oldCompleted.getId(), task.getId(), "PUBLISHED",
                995L, "REF_CLEAN_TARGET", "code", "OLD1"));
        this.referenceValueRepository.saveAndFlush(indexValue(oldCancelled.getId(), task.getId(), "PUBLISHED",
                996L, "REF_CLEAN_TARGET", "code", "OLD2"));
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_OLD_STAGING", "OLD_ROW", "{}"));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(job.getErrorCount()).isZero();
        assertThat(this.referenceValueRepository.countByJobId(oldCompleted.getId())).isZero();
        assertThat(this.referenceValueRepository.countByJobId(oldCancelled.getId())).isZero();
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_CLEAN_SOURCE");
    }

    @Test
    void newPrecheckChecksAllPagedTaskJobsBeforeCleaningOldState() throws Exception {
        ConfigDefinition target = globalDef("REF_PAGED_CLEAN_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_PAGED_CLEAN_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_PAGED_CLEAN_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_PAGED_CLEAN_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-paged-clean");
        this.taskService.selectDefs(task.getId(), List.of("REF_PAGED_CLEAN_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        for (int i = 0; i < 199; i++) {
            this.jdbcTemplate.update("INSERT INTO jobs (task_id, job_type, status) VALUES (?, 'PRECHECK', 'COMPLETED')",
                    task.getId());
        }
        Job oldIndexed = saveJob(task.getId(), Job.JobStatus.COMPLETED);
        this.referenceValueRepository.saveAndFlush(indexValue(oldIndexed.getId(), task.getId(), "PUBLISHED",
                994L, "REF_PAGED_CLEAN_TARGET", "code", "OLD"));
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_OLD_STAGING", "OLD_ROW", "{}"));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.referenceValueRepository.countByJobId(oldIndexed.getId())).isZero();
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_PAGED_CLEAN_SOURCE");
    }

    @Test
    void newPrecheckFailsClosedWhenLaterPagedTaskJobIsBlockedWithoutDeletingOldState() throws Exception {
        ConfigDefinition target = globalDef("REF_PAGED_BLOCK_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_PAGED_BLOCK_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_PAGED_BLOCK_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_PAGED_BLOCK_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-paged-block");
        this.taskService.selectDefs(task.getId(), List.of("REF_PAGED_BLOCK_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        for (int i = 0; i < 199; i++) {
            this.jdbcTemplate.update("INSERT INTO jobs (task_id, job_type, status) VALUES (?, 'PRECHECK', 'COMPLETED')",
                    task.getId());
        }
        Job oldIndexed = saveJob(task.getId(), Job.JobStatus.COMPLETED);
        saveJob(task.getId(), Job.JobStatus.RUNNING);
        this.referenceValueRepository.saveAndFlush(indexValue(oldIndexed.getId(), task.getId(), "PUBLISHED",
                993L, "REF_PAGED_BLOCK_TARGET", "code", "OLD"));
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_OLD_STAGING", "OLD_ROW", "{}"));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isEqualTo(1);
        assertThat(this.referenceValueRepository.countByJobId(oldIndexed.getId())).isEqualTo(1);
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_OLD_STAGING");
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
    }

    @Test
    void referenceIndexQueryFailureFailsPrecheckWithoutReferenceNotFoundIssue(CapturedOutput output)
            throws Exception {
        ConfigDefinition target = globalDef("REF_QUERY_FAIL_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_QUERY_FAIL_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_QUERY_FAIL_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_QUERY_FAIL_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-query-fail");
        this.taskService.selectDefs(task.getId(), List.of("REF_QUERY_FAIL_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "PUB")));
        doThrow(new DataAccessResourceFailureException("simulated query failure"))
                .when(this.referenceValueRepository)
                .findExistingValues(anyLong(), anyString(), anyString(), anyCollection(), anyCollection());

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isGreaterThanOrEqualTo(1);
        List<ValidationIssue> issues = this.issueRepository
                .findByJobIdAndDefCode(job.getId(), "REF_QUERY_FAIL_SOURCE");
        assertThat(issues).isNotEmpty();
        assertThat(issues).noneMatch(issue -> issue.getMessage().contains("不存在"));
        assertThat(issues).anyMatch(issue -> issue.getMessage().contains("检查过程出错"));
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
        assertThat(output.getOut())
                .contains("Reference index query failed")
                .contains("jobId=" + job.getId());
    }

    @Test
    void publishedIndexBuildFailureFailsPrecheckWithoutJsonFallback() throws Exception {
        ConfigDefinition target = globalDef("REF_BAD_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_BAD_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_BAD_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        ConfigDataRow broken = new ConfigDataRow();
        broken.setDefCode("REF_BAD_TARGET");
        broken.setScopeType("GLOBAL");
        broken.setRowKey("BROKEN");
        broken.setDataJson("{not-json");
        this.dataRowRepository.saveAndFlush(broken);
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-bad-json");
        this.taskService.selectDefs(task.getId(), List.of("REF_BAD_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "BROKEN")));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isGreaterThanOrEqualTo(1);
        verify(this.referenceIndexService, times(1)).indexPublishedPair(
                eq(job.getId()), eq(task.getId()), eq("REF_BAD_TARGET"), eq("code"));
        assertThat(this.issueRepository.findByJobIdAndDefCode(job.getId(), "REF_BAD_SOURCE")).isNotEmpty();
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
    }

    @Test
    void failedPrecheckClearsJobIndexesAfterValidation() throws Exception {
        ConfigDefinition target = globalDef("REF_FAIL_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_FAIL_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_FAIL_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_FAIL_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-fail");
        this.taskService.selectDefs(task.getId(), List.of("REF_FAIL_SOURCE"));
        upload(task.getId(), source, List.of(row("k", "K1", "ref", "MISSING_REF")));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isEqualTo(1);
        verify(this.referenceIndexService, times(1)).indexPublishedPair(
                eq(job.getId()), eq(task.getId()), eq("REF_FAIL_TARGET"), eq("code"));
        List<ValidationIssue> issues = this.issueRepository.findByJobIdAndDefCode(job.getId(), "REF_FAIL_SOURCE");
        assertThat(issues).singleElement()
                .satisfies(issue -> assertThat(issue.getMessage()).contains("MISSING_REF"));
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
    }

    @Test
    void exportPrecheckValidatesAgainstPublishedOnlyAndKeepsStaging() throws Exception {
        ConfigDefinition target = globalDef("REF_EXPORT_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_EXPORT_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_EXPORT_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_EXPORT_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.EXPORT, "ref-export");
        this.taskService.selectDefs(task.getId(), List.of("REF_EXPORT_SOURCE"));
        putFile(task.getId(), source, "EXPORT", List.of(
                row("k", "E1", "ref", "PUB"),
                row("k", "E2", "ref", "STAGED_ONLY")));
        this.stagingRowRepository.saveAndFlush(stagingRow(task.getId(), "REF_EXPORT_TARGET", "S1",
                "{\"code\":\"STAGED_ONLY\"}"));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isEqualTo(1);
        List<ValidationIssue> issues = this.issueRepository.findByJobIdAndDefCode(job.getId(), "REF_EXPORT_SOURCE");
        assertThat(issues).singleElement().satisfies(issue -> {
            assertThat(issue.getRowIndex()).isEqualTo(3);
            assertThat(issue.getMessage()).contains("STAGED_ONLY").doesNotContain("PUB");
        });
        assertThat(this.stagingRowRepository.findByTaskId(task.getId()))
                .extracting(ConfigStagingRow::getDefCode).containsExactly("REF_EXPORT_TARGET");
    }

    @Test
    void importExportFallbackUsesPublishedOnlyAndDoesNotStage() throws Exception {
        ConfigDefinition target = globalDef("REF_FALLBACK_TARGET", keyField("code", "编码"));
        ConfigDefinition source = globalDef("REF_FALLBACK_SOURCE", keyField("k", "键"),
                refField("ref", "引用", "REF_FALLBACK_TARGET", "code"));
        this.definitionService.save(target);
        this.definitionService.save(source);
        this.configDataService.save("REF_FALLBACK_TARGET", "GLOBAL", null, "PUB", row("code", "PUB"));
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-fallback");
        this.taskService.selectDefs(task.getId(), List.of("REF_FALLBACK_SOURCE"));
        putFile(task.getId(), source, "EXPORT", List.of(
                row("k", "E1", "ref", "PUB"),
                row("k", "E2", "ref", "STAGED_ONLY")));

        Job job = runPrecheck(task.getId());

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isEqualTo(1);
        assertThat(this.issueRepository.findByJobIdAndDefCode(job.getId(), "REF_FALLBACK_SOURCE"))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.getRowIndex()).isEqualTo(3);
                    assertThat(issue.getMessage()).contains("STAGED_ONLY");
                });
        assertThat(this.stagingRowRepository.findByTaskId(task.getId())).isEmpty();
    }

    @Test
    void deletingTaskCascadesReferenceIndexes() throws Exception {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "ref-cascade");
        Job job = saveJob(task.getId(), Job.JobStatus.COMPLETED);
        this.referenceValueRepository.saveAndFlush(indexValue(
                job.getId(), task.getId(), "PUBLISHED", 1L, "REF_CASCADE", "f", "v"));
        assertThat(this.referenceValueRepository.countByTaskId(task.getId())).isEqualTo(1);

        this.jdbcTemplate.update("DELETE FROM tasks WHERE id = ?", task.getId());

        assertThat(this.referenceValueRepository.countByTaskId(task.getId())).isZero();
        assertThat(this.referenceValueRepository.countByJobId(job.getId())).isZero();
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

    private ConfigField stringField(String code, String label) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.STRING);
        field.setRequired(false);
        field.setKey(false);
        return field;
    }

    private ConfigField refField(String code, String label, String refDefCode, String refFieldCode) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.REFERENCE);
        field.setRefDefCode(refDefCode);
        field.setRefFieldCode(refFieldCode);
        field.setRequired(false);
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

    private Job saveJob(Long taskId, Job.JobStatus status) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.PRECHECK);
        job.setStatus(status);
        return this.jobRepository.saveAndFlush(job);
    }

    private PrecheckReferenceValue indexValue(Long jobId, Long taskId, String sourceType, Long sourceRowId,
                                              String defCode, String fieldCode, String fieldValue) {
        PrecheckReferenceValue value = new PrecheckReferenceValue();
        value.setJobId(jobId);
        value.setTaskId(taskId);
        value.setSourceType(sourceType);
        value.setSourceRowId(sourceRowId);
        value.setDefCode(defCode);
        value.setFieldCode(fieldCode);
        value.setFieldValue(fieldValue);
        return value;
    }

    private ConfigStagingRow stagingRow(Long taskId, String defCode, String rowKey, String dataJson) {
        ConfigStagingRow row = new ConfigStagingRow();
        row.setTaskId(taskId);
        row.setDefCode(defCode);
        row.setRowKey(rowKey);
        row.setScopeType("GLOBAL");
        row.setDataJson(dataJson);
        return row;
    }

    private void upload(Long taskId, ConfigDefinition def, List<Map<String, Object>> rows) throws Exception {
        putFile(taskId, def, "UPLOAD", rows);
    }

    private void putFile(Long taskId, ConfigDefinition def, String fileType,
                         List<Map<String, Object>> rows) throws Exception {
        StoredFile stored = this.fileStorage.allocate(".xlsx");
        this.excelWriter.write(def, rows, stored.pathString());
        TaskFile file = this.taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, def.getCode(), fileType)
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(def.getCode());
        file.setFileType(fileType);
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(def.getCode() + ".xlsx");
        file.setRowCount(rows.size());
        this.taskFileRepository.saveAndFlush(file);
    }

    private Job runPrecheck(Long taskId) {
        Job job = saveJob(taskId, Job.JobStatus.PENDING);
        this.precheckJobRunner.run(job);
        return this.jobRepository.findById(job.getId()).orElseThrow();
    }
}
