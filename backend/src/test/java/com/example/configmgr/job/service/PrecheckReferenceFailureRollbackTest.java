package com.example.configmgr.job.service;

import com.example.configmgr.ai.tenant.TenantContextExtension;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(TenantContextExtension.class)
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:bounded-precheck-rollback;DB_CLOSE_DELAY=-1",
        "spring.data.redis.port=1",
        "app.job.runner-active-store=memory",
        "app.task.sse.cross-instance-store=memory",
        "app.job.watchdog.scan-period=1h",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=${java.io.tmpdir}/bounded-precheck-rollback-files"
})
class PrecheckReferenceFailureRollbackTest {

    private static final String DEF = "RB_ORDER";
    private static final String REF1 = "RB_REF1";
    private static final String REF2 = "RB_REF2";

    @Autowired
    private PrecheckJobRunner precheckJobRunner;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskService taskService;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private ExcelWriter excelWriter;
    @Autowired
    private FileStorageService fileStorage;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanSlate() {
        this.jdbcTemplate.update("DELETE FROM validation_issues");
        this.jdbcTemplate.update("DELETE FROM job_items");
        this.jdbcTemplate.update("DELETE FROM jobs");
        this.jdbcTemplate.update("DELETE FROM task_files");
        this.jdbcTemplate.update("DELETE FROM task_items");
        this.jdbcTemplate.update("DELETE FROM config_staging_rows");
        this.jdbcTemplate.update("DELETE FROM config_data_rows");
        this.jdbcTemplate.update("DELETE FROM tasks");
        this.jdbcTemplate.update("DELETE FROM config_fields");
        this.jdbcTemplate.update("DELETE FROM config_definitions");
    }

    @Test
    void secondReferenceFieldSystemFailureRollsBackFirstFieldIssueAndPersistsFailedJob() throws Exception {
        saveReferenceDefinition(REF1);
        saveReferenceDefinition(REF2);
        saveOrderDefinition();
        publishedRow(REF1, "{\"code\":\"EXISTS\"}");
        publishedRow(REF2, "{not-json");
        long taskId = importTask();
        upload(taskId, List.of(row("A1", "MISSING", "ANY")));
        Job job = runPrecheck(taskId);

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(job.getErrorCount()).isGreaterThan(0);
        List<ValidationIssue> issues = this.jdbcTemplate.query(
                "SELECT message FROM validation_issues WHERE job_id = ?",
                (rs, rowNum) -> {
                    ValidationIssue issue = new ValidationIssue();
                    issue.setMessage(rs.getString("message"));
                    return issue;
                }, job.getId());
        assertThat(issues).isEmpty();
    }

    @Test
    void ordinaryReferenceBusinessIssueStillPersists() throws Exception {
        saveReferenceDefinition(REF1);
        saveReferenceDefinition(REF2);
        saveOrderDefinition();
        publishedRow(REF1, "{\"code\":\"EXISTS\"}");
        publishedRow(REF2, "{\"code\":\"ANY\"}");
        long taskId = importTask();
        upload(taskId, List.of(row("A1", "MISSING", "ANY")));
        Job job = runPrecheck(taskId);

        assertThat(job.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        List<String> messages = this.jdbcTemplate.queryForList(
                "SELECT message FROM validation_issues WHERE job_id = ?", String.class, job.getId());
        assertThat(messages).hasSize(1);
        assertThat(messages.getFirst()).contains("不存在");
    }

    private long importTask() {
        Task task = this.taskService.create(Task.TaskType.IMPORT, "有界读取预检回滚");
        this.taskService.selectDefs(task.getId(), List.of(DEF));
        return task.getId();
    }

    private void saveOrderDefinition() {
        ConfigField code = stringField("code", "编码", true);
        ConfigField ref1 = referenceField("ref1", "引用1", REF1);
        ConfigField ref2 = referenceField("ref2", "引用2", REF2);
        saveDefinition(DEF, List.of(code, ref1, ref2));
    }

    private void saveReferenceDefinition(String code) {
        saveDefinition(code, List.of(stringField("code", "编码", true)));
    }

    private void saveDefinition(String code, List<ConfigField> fields) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName(code);
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setFields(new ArrayList<>(fields));
        this.definitionService.save(definition);
    }

    private static ConfigField stringField(String code, String label, boolean key) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.STRING);
        field.setRequired(key);
        field.setKey(key);
        return field;
    }

    private static ConfigField referenceField(String code, String label, String refDefCode) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.REFERENCE);
        field.setRefDefCode(refDefCode);
        field.setRefFieldCode("code");
        return field;
    }

    private void publishedRow(String defCode, String dataJson) {
        ConfigDataRow dataRow = new ConfigDataRow();
        dataRow.setDefCode(defCode);
        dataRow.setScopeType("GLOBAL");
        dataRow.setRowKey("r-" + defCode);
        dataRow.setDataJson(dataJson);
        this.dataRowRepository.save(dataRow);
    }

    private static Map<String, Object> row(String code, String ref1, String ref2) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("code", code);
        row.put("ref1", ref1);
        row.put("ref2", ref2);
        return row;
    }

    private void upload(long taskId, List<Map<String, Object>> rows) throws Exception {
        ConfigDefinition definition = this.definitionService.findByCode(DEF);
        StoredFile stored = this.fileStorage.allocate(".xlsx");
        this.excelWriter.write(definition, rows, stored.pathString());
        TaskFile file = new TaskFile();
        file.setTaskId(taskId);
        file.setDefCode(DEF);
        file.setFileType("UPLOAD");
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(DEF + ".xlsx");
        file.setRowCount(rows.size());
        this.taskFileRepository.save(file);
    }

    private Job runPrecheck(long taskId) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.PRECHECK);
        job.setStatus(Job.JobStatus.PENDING);
        job = this.jobRepository.save(job);
        this.precheckJobRunner.run(job);
        return this.jobRepository.findById(job.getId()).orElseThrow();
    }
}
