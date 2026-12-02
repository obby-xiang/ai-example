package com.example.configmgr.job.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:htax-export-tax-unit;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/htax-export-tax-unit-files"
})
class TaxUnitExportExecutionTest {

    private static final String DEF_040 = "MERP_HTAX_SS_040";
    private static final String DEF_050 = "MERP_HTAX_SS_050";
    private static final String DEF_115 = "MERP_HTAX_SS_115";

    @Autowired
    private TaskService taskService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;
    @Autowired
    private ExportJobRunner exportJobRunner;
    @Autowired
    private ExportFilterConditionValidator conditionValidator;
    @Autowired
    private ValidationIssueRepository issueRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @MockitoBean
    private ExportJobInputStore inputStore;
    @MockitoBean
    private ExcelWriter excelWriter;

    private final Map<String, List<Map<String, Object>>> exported = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        this.jdbcTemplate.update("DELETE FROM validation_issues");
        this.jdbcTemplate.update("DELETE FROM task_files");
        this.jdbcTemplate.update("DELETE FROM job_items");
        this.jdbcTemplate.update("DELETE FROM jobs");
        this.jdbcTemplate.update("DELETE FROM task_items");
        this.jdbcTemplate.update("DELETE FROM tasks");
        this.jdbcTemplate.update("DELETE FROM config_data_rows");
        this.exported.clear();
        doAnswer(invocation -> {
            ConfigDefinition definition = invocation.getArgument(0);
            List<Map<String, Object>> rows = invocation.getArgument(1);
            this.exported.put(definition.getCode(), new ArrayList<>(rows));
            return null;
        }).when(this.excelWriter).write(any(), anyList(), anyString());
    }

    @Test
    void singleConfigurationMapsPublicTaxUnitToActualRowField() {
        row(DEF_040, "TAX_UNIT", "R1", "{\"taxRegimeCode\":\"R1\",\"taxUnitCode\":\"TU0001\"}");
        row(DEF_040, "TAX_UNIT", "R2", "{\"taxRegimeCode\":\"R2\",\"taxUnitCode\":\"TU0002\"}");

        Job finished = runExport(List.of(new ExportJobInput.Item(DEF_040, commonCondition("TU0001"))));

        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.exported.get(DEF_040)).extracting(row -> row.get("taxRegimeCode")).containsExactly("R1");
        assertThat(rowCount(finished, DEF_040)).isEqualTo(1);
    }

    @Test
    void multiSelectUsesInAgainstActualTaxUnitCodes() {
        row(DEF_040, "TAX_UNIT", "R1", "{\"taxRegimeCode\":\"R1\",\"taxUnitCode\":\"TU0001\"}");
        row(DEF_040, "TAX_UNIT", "R2", "{\"taxRegimeCode\":\"R2\",\"taxUnitCode\":\"TU0002\"}");
        row(DEF_040, "TAX_UNIT", "R3", "{\"taxRegimeCode\":\"R3\",\"taxUnitCode\":\"TU0003\"}");

        Job finished = runExport(List.of(new ExportJobInput.Item(DEF_040, commonCondition("TU0001", "TU0002"))));

        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.exported.get(DEF_040)).extracting(row -> row.get("taxRegimeCode")).containsExactly("R1", "R2");
        assertThat(rowCount(finished, DEF_040)).isEqualTo(2);
    }

    @Test
    void multipleConfigurationsFilterTheirOwnRowsWithoutCrossConfigurationValues() {
        row(DEF_040, "TAX_UNIT", "R1", "{\"taxRegimeCode\":\"R1\",\"taxUnitCode\":\"TU0001\"}");
        row(DEF_040, "TAX_UNIT", "R2", "{\"taxRegimeCode\":\"R2\",\"taxUnitCode\":\"TU0002\"}");
        row(DEF_050, "TAX_UNIT", "C1", "{\"taxCategoryCode\":\"C1\",\"taxUnitCode\":\"TU0001\"}");
        row(DEF_050, "TAX_UNIT", "C2", "{\"taxCategoryCode\":\"C2\",\"taxUnitCode\":\"TU0002\"}");

        Job finished = runExport(List.of(
                new ExportJobInput.Item(DEF_040, commonCondition("TU0001")),
                new ExportJobInput.Item(DEF_050, commonCondition("TU0001"))));

        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.exported.get(DEF_040)).extracting(row -> row.get("taxRegimeCode")).containsExactly("R1");
        assertThat(this.exported.get(DEF_050)).extracting(row -> row.get("taxCategoryCode")).containsExactly("C1");
        assertThat(rowCount(finished, DEF_040)).isEqualTo(1);
        assertThat(rowCount(finished, DEF_050)).isEqualTo(1);
    }

    @Test
    void filteredNoMatchFailsWithoutFileAndDoesNotEraseOtherConfigurationResults() {
        row(DEF_040, "TAX_UNIT", "R1", "{\"taxRegimeCode\":\"R1\",\"taxUnitCode\":\"TU0001\"}");
        row(DEF_050, "TAX_UNIT", "C1", "{\"taxCategoryCode\":\"C1\",\"taxUnitCode\":\"TU0001\"}");
        row(DEF_050, "TAX_UNIT", "C2", "{\"taxCategoryCode\":\"C2\",\"taxUnitCode\":\"TU0002\"}");
        Map<String, Object> noMatch = Map.of("fields", List.of(Map.of(
                "fieldCode", "taxRegimeCode", "operator", "EQ", "value", "有效")));

        Job finished = runExport(List.of(
                new ExportJobInput.Item(DEF_040, noMatch),
                new ExportJobInput.Item(DEF_050, Map.of())));

        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(finished.getErrorCount()).isEqualTo(1);
        assertThat(finished.getProgress()).isEqualTo(3);
        assertThat(finished.getTotal()).isEqualTo(3);
        assertThat(finished.getProgress()).isLessThanOrEqualTo(finished.getTotal());
        assertThat(finished.getItems()).filteredOn(item -> "COMPLETED".equals(item.getStatus())).hasSize(1);
        assertThat(finished.getItems()).filteredOn(item -> "FAILED".equals(item.getStatus())).hasSize(1);
        assertThat(finished.getItems()).filteredOn(item -> DEF_040.equals(item.getDefCode()))
                .singleElement().satisfies(item -> {
                    assertThat(item.getStatus()).isEqualTo("FAILED");
                    assertThat(item.getProcessed()).isEqualTo(1);
                    assertThat(item.getTotal()).isEqualTo(1);
                });
        assertThat(finished.getItems()).filteredOn(item -> DEF_050.equals(item.getDefCode()))
                .singleElement().satisfies(item -> {
                    assertThat(item.getStatus()).isEqualTo("COMPLETED");
                    assertThat(item.getProcessed()).isEqualTo(2);
                    assertThat(item.getTotal()).isEqualTo(2);
                });
        assertThat(this.exported).doesNotContainKey(DEF_040);
        assertThat(this.exported.get(DEF_050)).extracting(row -> row.get("taxCategoryCode"))
                .containsExactly("C1", "C2");
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                finished.getTaskId(), DEF_040, "EXPORT")).isEmpty();
        assertThat(rowCount(finished, DEF_050)).isEqualTo(2);
        assertThat(this.issueRepository.findByJobIdAndDefCode(finished.getId(), DEF_040))
                .singleElement().satisfies(issue -> assertThat(issue.getMessage()).contains("没有符合条件的数据"));
    }

    @Test
    void emptyDefinitionWithoutConditionsKeepsHeaderOnlySuccess() {
        Job finished = runExport(List.of(new ExportJobInput.Item(DEF_040, Map.of())));

        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.exported.get(DEF_040)).isEmpty();
        assertThat(rowCount(finished, DEF_040)).isZero();
    }

    @Test
    void unsupportedDefinitionIsRejectedBeforeFilteringOrProducingAnEmptySuccess() {
        row(DEF_115, "GLOBAL", "VS1", "{\"valueSetCode\":\"VS1\"}");
        ExportJobInput.Item unsupported = new ExportJobInput.Item(DEF_115,
                Map.of("taxCalcCommunityCode", List.of("TU0001")));

        assertThatThrownBy(() -> this.conditionValidator.normalizeLaunchItem(unsupported))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持公共计税单元筛选")
                .hasMessageContaining("taxUnitCode");
        Job finished = runExport(List.of(new ExportJobInput.Item(DEF_115, commonCondition("TU0001"))));

        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(this.exported).doesNotContainKey(DEF_115);
        assertThat(this.issueRepository.findByJobIdAndDefCode(finished.getId(), DEF_115))
                .singleElement().satisfies(issue -> assertThat(issue.getMessage())
                        .contains("不支持公共计税单元筛选").contains("taxUnitCode"));
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                finished.getTaskId(), DEF_115, "EXPORT")).isEmpty();
    }

    @Test
    void noPublicConditionKeepsFullExport() {
        row(DEF_040, "TAX_UNIT", "R1", "{\"taxRegimeCode\":\"R1\",\"taxUnitCode\":\"TU0001\"}");
        row(DEF_040, "TAX_UNIT", "R2", "{\"taxRegimeCode\":\"R2\",\"taxUnitCode\":\"TU0002\"}");

        Job finished = runExport(List.of(new ExportJobInput.Item(DEF_040, Map.of())));

        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.exported.get(DEF_040)).hasSize(2);
        assertThat(rowCount(finished, DEF_040)).isEqualTo(2);
    }

    private Map<String, Object> commonCondition(String... codes) {
        return Map.of("fields", List.of(Map.of(
                "fieldCode", "taxCalcCommunityCode", "operator", "IN", "value", List.of(codes))));
    }

    private ConfigDataRow row(String defCode, String scopeType, String rowKey, String dataJson) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode(defCode);
        row.setScopeType(scopeType);
        row.setScopeKey("TAX_UNIT".equals(scopeType) ? rowKey : null);
        row.setRowKey(rowKey);
        row.setDataJson(dataJson);
        return this.dataRowRepository.save(row);
    }

    private Job runExport(List<ExportJobInput.Item> items) {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "HTAX公共计税单元导出");
        this.taskService.selectDefs(task.getId(), items.stream().map(ExportJobInput.Item::defCode).toList());
        Job job = new Job();
        job.setTaskId(task.getId());
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        job = this.jobRepository.save(job);
        ExportJobInput frozen = new ExportJobInput(task.getId(), items, 1L, "sha256:tax-unit-test");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }
        return this.jobRepository.findById(job.getId()).orElseThrow();
    }

    private int rowCount(Job job, String defCode) {
        return this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(job.getTaskId(), defCode, "EXPORT")
                .orElseThrow().getRowCount();
    }
}
