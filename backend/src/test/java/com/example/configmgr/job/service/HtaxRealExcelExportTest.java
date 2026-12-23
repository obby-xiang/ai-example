package com.example.configmgr.job.service;

import com.example.configmgr.ai.gate.LaunchNormalization;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:htax-real-excel-export;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/htax-real-excel-export-files"
})
class HtaxRealExcelExportTest {

    private static final String DEF_040 = "MERP_HTAX_SS_040";
    private static final String DEF_050 = "MERP_HTAX_SS_050";
    private static final String DEF_090 = "MERP_HTAX_SS_090";
    private static final String DEF_140 = "MERP_HTAX_SS_140";

    @Autowired
    private TaskService taskService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private ExportJobRunner exportJobRunner;
    @Autowired
    private ExportLaunchService exportLaunchService;
    @Autowired
    private ExportFilterConditionValidator conditionValidator;
    @Autowired
    private FileStorageService fileStorage;
    private ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @MockitoBean
    private ExportJobInputStore inputStore;
    @MockitoBean
    private AsyncJobExecutor asyncJobExecutor;

    private final AtomicReference<ExportJobInput> frozenInput = new AtomicReference<>();

    @BeforeEach
    void cleanTasks() {
        this.jdbcTemplate.update("DELETE FROM validation_issues");
        this.jdbcTemplate.update("DELETE FROM task_files");
        this.jdbcTemplate.update("DELETE FROM job_items");
        this.jdbcTemplate.update("DELETE FROM jobs");
        this.jdbcTemplate.update("DELETE FROM task_items");
        this.jdbcTemplate.update("DELETE FROM tasks");
        this.frozenInput.set(null);
        stubObservableInputStore();
    }

    private void stubObservableInputStore() {
        Map<String, String> storage = new HashMap<>();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(invocation -> storage.get(invocation.getArgument(0)));
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            storage.put(keys.getFirst(), invocation.getArgument(2));
            return 1L;
        });
        when(redis.expire(anyString(), any(Duration.class))).thenAnswer(invocation ->
                storage.containsKey(invocation.getArgument(0)));
        when(redis.delete(anyString())).thenAnswer(invocation ->
                storage.remove(invocation.getArgument(0)) != null);
        ExportJobInputStore delegate = new ExportJobInputStore(redis, new AppProperties());
        doAnswer(invocation -> {
            ExportJobInput frozen = delegate.freeze(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2), invocation.getArgument(3), invocation.getArgument(4),
                    invocation.getArgument(5));
            this.frozenInput.set(frozen);
            return frozen;
        }).when(this.inputStore).freeze(anyLong(), anyLong(), anyLong(), anyLong(),
                any(ExportFilterDraftStore.Draft.class), anyBoolean());
        when(this.inputStore.read(anyLong(), anyLong(), anyLong())).thenAnswer(invocation ->
                delegate.read(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
        doAnswer(invocation -> {
            delegate.renew(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(this.inputStore).renew(anyLong(), anyLong(), anyLong());
        doAnswer(invocation -> {
            delegate.delete(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(this.inputStore).delete(anyLong(), anyLong(), anyLong());
    }

    @Test
    void regimeCombinedCommonAndDedicatedConditionsAreRejectedAtLaunchWithoutCreatingJob() {
        assertLaunchRejectsDedicatedFields(List.of(DEF_040), List.of(item(DEF_040, Map.of(
                "taxCalcCommunityCode", List.of("0001"),
                "taxSystemType", "ITX",
                "enableFlag", "Y"))));
    }

    @Test
    void categoryMultipleTaxUnitsWithDedicatedEnableFlagIsRejectedAtLaunchWithoutCreatingJob() {
        assertLaunchRejectsDedicatedFields(List.of(DEF_050), List.of(item(DEF_050, Map.of(
                "taxCalcCommunityCode", List.of("0001", "0002"),
                "enableFlag", "Y"))));
    }

    @Test
    void sharedTaxUnitConditionFiltersEachConfigurationWithoutCrossingValues() throws Exception {
        Job job = runExport(List.of(DEF_040, DEF_050), """
                {"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0001"]}]}
                """);

        assertThat(excelCodes(job, DEF_040)).containsExactly("TR001", "TR002");
        assertThat(excelCodes(job, DEF_050)).containsExactly("TC001", "TC002");
    }

    @Test
    void dedicatedConditionsPerConfigurationAreRejectedAtLaunchWithoutCreatingJob() {
        assertLaunchRejectsDedicatedFields(List.of(DEF_040, DEF_050), List.of(
                item(DEF_040, Map.of("taxSystemType", "WHT")),
                item(DEF_050, Map.of("taxCategoryType", "VAT"))));
    }

    @Test
    void openTextCategoryTypeIsRejectedAtLaunchWithoutCreatingJob() {
        assertLaunchRejectsDedicatedFields(List.of(DEF_050), List.of(
                item(DEF_050, Map.of("taxCategoryType", "GST"))));
    }

    @Test
    void rateExportWithoutConditionsWritesSeededRowsToExcel() throws Exception {
        Job job = runExport(List.of(DEF_090), "{}");

        assertThat(excelCodes(job, DEF_090)).containsExactly("TRC001", "TRC002", "TRC003");
    }

    @Test
    void multipleConfigurationsWithoutConditionsWriteAllTheirRowsToSeparateExcelFiles() throws Exception {
        Job job = runExport(List.of(DEF_040, DEF_050), "{}");

        assertThat(excelCodes(job, DEF_040)).containsExactly("TR001", "TR002", "TR003", "TR004", "TR005");
        assertThat(excelCodes(job, DEF_050)).containsExactly("TC001", "TC002", "TC003", "TC004", "TC005");
    }

    @Test
    void taxUnitDefinitionsWithoutTaxUnitCodeKeepCommonConditionWhileGlobalDropsIt() {
        for (String defCode : List.of("MERP_HTAX_SS_150", "MERP_HTAX_SS_170", "MERP_HTAX_SS_210")) {
            LaunchNormalization normalized = this.conditionValidator.normalizeLaunchItems(List.of(
                    new ExportJobInput.Item(defCode, Map.of("taxCalcCommunityCode", List.of("0001")))));

            assertThat(normalized.conditionsDropped()).as(defCode).isFalse();
            assertThat(normalized.items().getFirst().conditions()).as(defCode).isEqualTo(Map.of("fields", List.of(
                    Map.of("fieldCode", "taxCalcCommunityCode", "operator", "IN", "value", List.of("0001")))));
        }
        for (String defCode : List.of("MERP_HTAX_SS_180", "MERP_HTAX_SS_190")) {
            LaunchNormalization normalized = this.conditionValidator.normalizeLaunchItems(List.of(
                    new ExportJobInput.Item(defCode, Map.of("taxCalcCommunityCode", List.of("0001")))));

            assertThat(normalized.conditionsDropped()).as(defCode).isTrue();
            assertThat(normalized.items().getFirst().conditions()).as(defCode).isEmpty();
        }
    }

    @Test
    void taxRuleExportFor0021WritesSeededRowToExcel() throws Exception {
        Job job = runExport(List.of(DEF_140), """
                {"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]}
                ]}
                """);

        assertThat(excelValues(job, DEF_140, 5)).containsExactly("TRULE0021");
    }

    private static ExportJobInput.Item item(String defCode, Map<String, Object> conditions) {
        return new ExportJobInput.Item(defCode, conditions);
    }

    private void assertLaunchRejectsDedicatedFields(List<String> defCodes, List<ExportJobInput.Item> items) {
        Task task = this.taskService.create(Task.TaskType.EXPORT, "HTAX真实Excel场景");
        this.taskService.selectDefs(task.getId(), defCodes);
        ExportJobInput submitted = new ExportJobInput(task.getId(), items, 7L, "stale-client-fingerprint");
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> this.exportLaunchService.launch(submitted))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unknown export filter field");
        }
        assertThat(this.jobRepository.findByTaskId(task.getId())).isEmpty();
        verify(this.inputStore, never()).freeze(anyLong(), anyLong(), anyLong(), anyLong(),
                any(ExportFilterDraftStore.Draft.class), anyBoolean());
        verify(this.asyncJobExecutor, never()).execute(any());
    }

    private Job runExport(List<String> defCodes, String conditions) throws Exception {
        JsonNode json = this.mapper.readTree(conditions);
        List<ExportJobInput.Item> items = this.conditionValidator.buildDraftItems(defCodes, json);
        Task task = this.taskService.create(Task.TaskType.EXPORT, "HTAX真实Excel场景");
        this.taskService.selectDefs(task.getId(), defCodes);
        ExportJobInput submitted = new ExportJobInput(task.getId(), items, 7L, "stale-client-fingerprint");
        Job job;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            job = this.exportLaunchService.launch(submitted).job();
        }
        ExportJobInput frozen = this.frozenInput.get();
        assertThat(frozen).isNotNull();
        assertThat(frozen.taskId()).isEqualTo(task.getId());
        assertThat(frozen.revision()).isEqualTo(7L);
        assertThat(frozen.fingerprint()).startsWith("sha256:").isNotEqualTo("stale-client-fingerprint");
        assertThat(frozen.items()).isEqualTo(items.stream().map(this.conditionValidator::normalizeLaunchItem).toList());
        assertThat(this.jobRepository.findByTaskId(task.getId())).hasSize(1);
        verify(this.inputStore, times(1)).freeze(anyLong(), anyLong(), anyLong(), anyLong(),
                any(ExportFilterDraftStore.Draft.class), anyBoolean());
        verify(this.asyncJobExecutor, times(1)).execute(job);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }
        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        verify(this.inputStore, times(1)).delete(1L, 101L, job.getId());
        return finished;
    }

    private List<String> excelCodes(Job job, String defCode) throws Exception {
        return excelValues(job, defCode, 0);
    }

    private List<String> excelValues(Job job, String defCode, int columnIndex) throws Exception {
        TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(job.getTaskId(), defCode, "EXPORT")
                .orElseThrow();
        byte[] content = this.fileStorage.read(file.getStoragePath());
        try (ByteArrayInputStream input = new ByteArrayInputStream(content); Workbook workbook = WorkbookFactory.create(input)) {
            Sheet sheet = workbook.getSheetAt(0);
            return java.util.stream.IntStream.rangeClosed(1, sheet.getLastRowNum())
                    .mapToObj(index -> sheet.getRow(index).getCell(columnIndex).getStringCellValue()).toList();
        }
    }
}
