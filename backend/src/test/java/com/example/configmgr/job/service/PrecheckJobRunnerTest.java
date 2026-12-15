package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.definition.service.DependencyResolver;
import com.example.configmgr.excel.ExcelReader;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSseService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 预检执行器的异常收敛边界：依赖环必须由 {@code run} 自己的 catch 收敛为 FAILED，
 * 不能在进入 {@code try} 前逃逸并把作业悬置在 PENDING。
 */
@ExtendWith(MockitoExtension.class)
class PrecheckJobRunnerTest {

    @Mock
    private DefinitionService definitionService;
    @Mock
    private DependencyResolver dependencyResolver;
    @Mock
    private TaskItemRepository taskItemRepository;
    @Mock
    private TaskFileRepository taskFileRepository;
    @Mock
    private ValidationIssueRepository issueRepository;
    @Mock
    private ExcelReader excelReader;
    @Mock
    private FileStorageService fileStorage;
    @Mock
    private TaskSseService taskSseService;
    @Mock
    private AppProperties appProperties;
    @Mock
    private JobCancellationRegistry cancellationRegistry;
    @Mock
    private TaskService taskService;
    @Mock
    private JobProgressService progressService;
    @Mock
    private JobTerminalWriter terminalWriter;
    @Mock
    private JobRepository jobRepository;
    @Mock
    private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Mock
    private EntityManager entityManager;

    @InjectMocks
    private PrecheckJobRunner runner;

    @Test
    void dependencySortFailureIsConvergedByRunCatch() {
        Job job = new Job();
        job.setId(11L);
        job.setTaskId(22L);
        job.setJobType(Job.JobType.PRECHECK);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A")))
                .thenThrow(new IllegalStateException("configuration definitions form a dependency cycle"));

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0), anyMap());
        verify(progressService, never()).markRunning(anyLong(), anyInt());
    }

    @Test
    void referenceValuesMergePublishedAndStagingRows() throws Exception {
        Job job = precheckJob();
        ConfigDataRow published = publishedRow("{\"code\":\"VAL-PUBLISHED\"}");
        ConfigStagingRow staging = stagingRow("{\"code\":\"VAL-STAGING\"}");
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL-STAGING")));
        stubQuery(ConfigDataRow.class, List.of(published));
        stubQuery(ConfigStagingRow.class, List.of(staging));

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void referenceValuesAtFiftyThousandPublishedRowsAreAllowed() throws Exception {
        Job job = precheckJob();
        List<ConfigDataRow> published = Collections.nCopies(50_000,
                publishedRow("{\"code\":\"VAL\"}"));
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL")));
        stubQuery(ConfigDataRow.class, published);
        stubQuery(ConfigStagingRow.class, List.of());

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void referenceBudgetOverFiftyThousandFailsWithoutPartialReferenceConclusion() throws Exception {
        Job job = precheckJob();
        List<ConfigDataRow> published = Collections.nCopies(50_001,
                publishedRow("{\"code\":\"VAL\"}"));
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL")));
        stubQuery(ConfigDataRow.class, published);

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).completeNow(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
        verify(this.terminalWriter, never()).complete(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void referenceDatabaseFailurePropagatesIntoFailureExit() throws Exception {
        Job job = precheckJob();
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL")));
        stubFailingQuery(ConfigDataRow.class, "db down");

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).completeNow(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
        verify(this.terminalWriter, never()).complete(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void referenceInvalidJsonPropagatesIntoFailureExit() throws Exception {
        Job job = precheckJob();
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL")));
        stubQuery(ConfigDataRow.class, List.of(publishedRow("{not-json")));

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).completeNow(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
        verify(this.terminalWriter, never()).complete(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void multipleReferenceFieldsShareOneItemReferenceBudget() throws Exception {
        Job job = precheckJob();
        List<ConfigDataRow> published = Collections.nCopies(30_000,
                publishedRow("{\"code\":\"VAL\"}"));
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL", "ref2", "VAL")),
                twoReferenceDefinition());
        stubQuery(ConfigDataRow.class, published);
        stubQuery(ConfigStagingRow.class, List.of());

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).completeNow(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void multipleReferenceFieldsSharePublishedAndStagingBudget() throws Exception {
        Job job = precheckJob();
        List<ConfigDataRow> published = Collections.nCopies(25_000,
                publishedRow("{\"code\":\"VAL\"}"));
        List<ConfigStagingRow> staging = Collections.nCopies(25_000,
                stagingRow("{\"code\":\"VAL-STAGING\"}"));
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL", "ref2", "VAL")),
                twoReferenceDefinition());
        stubQuery(ConfigDataRow.class, published);
        stubQuery(ConfigStagingRow.class, staging);

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).completeNow(eq(job), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void multipleReferenceFieldsCombinedFiftyThousandRowsAreAllowed() throws Exception {
        Job job = precheckJob();
        List<ConfigDataRow> published = Collections.nCopies(25_000,
                publishedRow("{\"code\":\"VAL\"}"));
        stubPrecheckRun(List.of(Map.of("code", "K1", "ref", "VAL", "ref2", "VAL")),
                twoReferenceDefinition());
        stubQuery(ConfigDataRow.class, published);
        stubQuery(ConfigStagingRow.class, List.of());

        this.runner.run(job);

        verify(this.issueRepository, never()).save(any(ValidationIssue.class));
        verify(this.terminalWriter).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0),
                anyInt(), anyInt(), anyMap());
        verify(this.terminalWriter, never()).completeNow(any(), any(), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void ordinaryBusinessIssueStillUsesNormalCommitPath() throws Exception {
        Job job = precheckJob();
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        when(this.taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(this.dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        when(this.progressService.startItem(11L, "A")).thenReturn(1L);
        when(this.definitionService.findByCode("A")).thenReturn(referenceDefinition());
        when(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, "A", "UPLOAD"))
                .thenReturn(Optional.empty());
        when(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, "A", "EXPORT"))
                .thenReturn(Optional.empty());

        this.runner.run(job);

        ArgumentCaptor<ValidationIssue> issue = ArgumentCaptor.forClass(ValidationIssue.class);
        verify(this.issueRepository).save(issue.capture());
        assertThat(issue.getValue().getMessage()).contains("未找到上传文件");
        verify(this.terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), anyInt(), anyInt(),
                anyMap());
        verify(this.terminalWriter, never()).completeNow(any(), any(), anyInt(), anyInt(),
                anyInt(), anyInt(), anyMap());
    }

    @Test
    void runDeclaresRepeatableReadTransaction() throws Exception {
        Transactional tx = PrecheckJobRunner.class.getMethod("run", Job.class)
                .getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.isolation()).isEqualTo(Isolation.REPEATABLE_READ);
    }

    private Job precheckJob() {
        Job job = new Job();
        job.setId(11L);
        job.setTaskId(22L);
        job.setJobType(Job.JobType.PRECHECK);
        return job;
    }

    private static ConfigDataRow publishedRow(String dataJson) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode("R");
        row.setScopeType("GLOBAL");
        row.setRowKey("r1");
        row.setDataJson(dataJson);
        return row;
    }

    private static ConfigStagingRow stagingRow(String dataJson) {
        ConfigStagingRow row = new ConfigStagingRow();
        row.setTaskId(22L);
        row.setDefCode("R");
        row.setRowKey("s1");
        row.setDataJson(dataJson);
        return row;
    }

    private void stubPrecheckRun(List<Map<String, Object>> excelRows) throws Exception {
        stubPrecheckRun(excelRows, referenceDefinition());
    }

    private void stubPrecheckRun(List<Map<String, Object>> excelRows, ConfigDefinition definition)
            throws Exception {
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        when(this.taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(this.dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        when(this.progressService.startItem(11L, "A")).thenReturn(1L);
        when(this.definitionService.findByCode("A")).thenReturn(definition);
        TaskFile upload = new TaskFile();
        upload.setStoragePath("upload.xlsx");
        when(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, "A", "UPLOAD"))
                .thenReturn(Optional.of(upload));
        when(this.fileStorage.read("upload.xlsx")).thenReturn(new byte[]{1});
        when(this.fileStorage.digest("upload.xlsx"))
                .thenReturn(new FileStorageService.FileDigest("abc", 1L));
        when(this.excelReader.read(eq(definition), any(byte[].class))).thenReturn(excelRows);
        AppProperties properties = new AppProperties();
        properties.getJob().setDemoBatchDelayMs(0);
        when(this.appProperties.getJob()).thenReturn(properties.getJob());
    }

    private static ConfigDefinition referenceDefinition() {
        ConfigField code = new ConfigField();
        code.setCode("code");
        code.setLabel("编码");
        code.setFieldType(ConfigField.FieldType.STRING);
        code.setKey(true);
        ConfigField ref = new ConfigField();
        ref.setCode("ref");
        ref.setLabel("引用");
        ref.setFieldType(ConfigField.FieldType.REFERENCE);
        ref.setRefDefCode("R");
        ref.setRefFieldCode("code");
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("A");
        definition.setName("A");
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setFields(new ArrayList<>(List.of(code, ref)));
        return definition;
    }

    private static ConfigDefinition twoReferenceDefinition() {
        ConfigDefinition definition = referenceDefinition();
        ConfigField ref2 = new ConfigField();
        ref2.setCode("ref2");
        ref2.setLabel("引用2");
        ref2.setFieldType(ConfigField.FieldType.REFERENCE);
        ref2.setRefDefCode("R");
        ref2.setRefFieldCode("code");
        definition.getFields().add(ref2);
        return definition;
    }

    @SuppressWarnings("unchecked")
    private <T> void stubQuery(Class<T> type, List<T> rows) {
        ReflectionTestUtils.setField(this.runner, "entityManager", this.entityManager);
        TypedQuery<T> query = mock(TypedQuery.class);
        when(this.entityManager.createQuery(anyString(), eq(type))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        int[] offset = {0};
        int[] limit = {0};
        doAnswer(invocation -> {
            offset[0] = invocation.getArgument(0);
            return query;
        }).when(query).setFirstResult(anyInt());
        doAnswer(invocation -> {
            limit[0] = invocation.getArgument(0);
            return query;
        }).when(query).setMaxResults(anyInt());
        when(query.getResultList()).thenAnswer(invocation -> {
            int from = Math.min(offset[0], rows.size());
            int to = Math.min(from + limit[0], rows.size());
            return new ArrayList<>(rows.subList(from, to));
        });
    }

    @SuppressWarnings("unchecked")
    private <T> void stubFailingQuery(Class<T> type, String message) {
        ReflectionTestUtils.setField(this.runner, "entityManager", this.entityManager);
        TypedQuery<T> query = mock(TypedQuery.class);
        when(this.entityManager.createQuery(anyString(), eq(type))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.setFirstResult(anyInt())).thenReturn(query);
        when(query.setMaxResults(anyInt())).thenReturn(query);
        when(query.getResultList()).thenThrow(new IllegalStateException(message));
    }
}
