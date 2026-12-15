package com.example.configmgr.job.service;

import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.junit.jupiter.api.extension.ExtendWith;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(TenantContextExtension.class)
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:export-frozen-input;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=${java.io.tmpdir}/export-frozen-input-files"
})
class ExportJobRunnerTest {

    @Autowired
    private TaskService taskService;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private TaskItemRepository taskItemRepository;
    @Autowired
    private ValidationIssueRepository issueRepository;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;
    @Autowired
    private ConfigDefinitionRepository definitionRepository;
    @Autowired
    private FileStorageService fileStorage;
    @Autowired
    private ExportJobRunner exportJobRunner;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @MockitoBean
    private ExportJobInputStore inputStore;

    @Test
    void readsOnlyFrozenJobInput() {
        seedCurrencyDefinition();
        Task task = this.taskService.create(Task.TaskType.EXPORT, "冻结输入唯一来源");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        ExportJobInput frozen = new ExportJobInput(task.getId(), List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "EQ", "value", "CNY"))))),
                3L, "sha256:frozen");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isPresent()
                .get().extracting(file -> file.getRowCount()).isEqualTo(1);
        verify(this.inputStore).read(1L, 101L, job.getId());
    }

    @Test
    void frozenItemsSurviveTaskSelectionChangesAfterLaunch() {
        seedCurrencyDefinition();
        Task task = this.taskService.create(Task.TaskType.EXPORT, "启动后改选仍执行冻结集");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        ExportJobInput frozen = new ExportJobInput(task.getId(), List.of(
                new ExportJobInput.Item("CURRENCY", Map.of())), 4L, "sha256:frozen-selection");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);
        new TransactionTemplate(this.transactionManager).executeWithoutResult(
                ignored -> this.taskItemRepository.deleteByTaskId(task.getId()));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isPresent();
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "ROLE_DICT", "EXPORT")).isEmpty();
    }

    @Test
    void failsWhenFrozenJobInputCannotBeRead() {
        seedCurrencyDefinition();
        Task task = this.taskService.create(Task.TaskType.EXPORT, "冻结输入读取失败");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        when(this.inputStore.read(1L, 101L, job.getId()))
                .thenThrow(new IllegalStateException("Failed to read export job input"));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.FAILED);
        assertThat(finished.getErrorCount()).isEqualTo(1);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isEmpty();
    }

    @Test
    void emptyFormExportsEverythingAndCleansUpFrozenInput() {
        seedCurrencyDefinition();
        Task task = this.taskService.create(Task.TaskType.EXPORT, "空表单全量与快照回收");
        this.taskService.selectDefs(task.getId(), List.of("CURRENCY"));
        Job job = job(task.getId());
        ExportJobInput frozen = new ExportJobInput(task.getId(), List.of(
                new ExportJobInput.Item("CURRENCY", Map.of())), 1L, "sha256:empty");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), "CURRENCY", "EXPORT")).isPresent()
                .get().extracting(file -> file.getRowCount()).isEqualTo(5);
        verify(this.inputStore).renew(1L, 101L, job.getId());
        verify(this.inputStore).delete(1L, 101L, job.getId());
    }

    @Test
    void zeroMatchConditionCompletesWithHeaderOnlyFile() throws Exception {
        String defCode = "C195_EMPTY_" + System.nanoTime();
        ConfigField codeField = new ConfigField();
        codeField.setCode("code");
        codeField.setLabel("代码");
        codeField.setFieldType(ConfigField.FieldType.STRING);
        codeField.setKey(true);
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(defCode);
        definition.setName("空筛选零行");
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setFields(List.of(codeField));
        this.definitionService.save(definition);
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode(defCode);
        row.setScopeType("GLOBAL");
        row.setRowKey("r1");
        row.setDataJson("{\"code\":\"USD\"}");
        this.dataRowRepository.save(row);

        Task task = this.taskService.create(Task.TaskType.EXPORT, "空筛选零行合法成功");
        this.taskService.selectDefs(task.getId(), List.of(defCode));
        Job job = job(task.getId());
        ExportJobInput frozen = new ExportJobInput(task.getId(), List.of(
                new ExportJobInput.Item(defCode, Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "EQ", "value", "NO_SUCH_DATA"))))),
                1L, "sha256:zero-match");
        when(this.inputStore.read(1L, 101L, job.getId())).thenReturn(frozen);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.exportJobRunner.run(job);
        }

        Job finished = this.jobRepository.findById(job.getId()).orElseThrow();
        assertThat(finished.getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
        assertThat(finished.getErrorCount()).isZero();
        assertThat(this.issueRepository.countByJobIdAndSeverity(job.getId(), ValidationIssue.Severity.ERROR)).isZero();
        TaskFile file = this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(
                task.getId(), defCode, "EXPORT").orElseThrow();
        assertThat(file.getRowCount()).isZero();
        try (InputStream input = Files.newInputStream(this.fileStorage.resolve(file.getStoragePath()));
             Workbook workbook = WorkbookFactory.create(input)) {
            assertThat(workbook.getSheetAt(0).getLastRowNum()).isZero();
            assertThat(workbook.getSheetAt(0).getRow(0)).isNotNull();
            assertThat(workbook.getSheetAt(0).getRow(1)).isNull();
        }
    }

    /**
     * 测试自有 CURRENCY 定义与 5 行业务数据（不依赖已删除的 glm 种子）：
     * 过滤器 code=CNY 命中 1 行；空表单全量命中 5 行。
     */
    private void seedCurrencyDefinition() {
        if (!this.definitionRepository.existsByCode("CURRENCY")) {
            ConfigField codeField = new ConfigField();
            codeField.setCode("code");
            codeField.setLabel("代码");
            codeField.setFieldType(ConfigField.FieldType.STRING);
            codeField.setKey(true);
            ConfigDefinition definition = new ConfigDefinition();
            definition.setCode("CURRENCY");
            definition.setName("币种");
            definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
            definition.setFields(List.of(codeField));
            this.definitionService.save(definition);
        }
        if (this.dataRowRepository.countByDefCode("CURRENCY") == 0) {
            for (String code : List.of("CNY", "USD", "EUR", "JPY", "GBP")) {
                ConfigDataRow row = new ConfigDataRow();
                row.setDefCode("CURRENCY");
                row.setScopeType("GLOBAL");
                row.setRowKey(code);
                row.setDataJson("{\"code\":\"" + code + "\"}");
                this.dataRowRepository.save(row);
            }
        }
    }

    private Job job(Long taskId) {
        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        return this.jobRepository.save(job);
    }
}
