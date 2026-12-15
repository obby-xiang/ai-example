package com.example.configmgr.job.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSseService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExportJobRunnerBoundedReadTest {

    private static final long JOB_ID = 77L;
    private static final long TASK_ID = 1L;
    private static final String DEF_CODE = "D";

    private final DefinitionService definitionService = mock(DefinitionService.class);
    private final ConfigDataRowRepository dataRowRepository = mock(ConfigDataRowRepository.class);
    private final TaskService taskService = mock(TaskService.class);
    private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);
    private final ExcelWriter excelWriter = mock(ExcelWriter.class);
    private final FileStorageService fileStorage = mock(FileStorageService.class);
    private final TaskSseService taskSseService = mock(TaskSseService.class);
    private final AppProperties appProperties = new AppProperties();
    private final JobCancellationRegistry cancellationRegistry = mock(JobCancellationRegistry.class);
    private final JobProgressService progressService = mock(JobProgressService.class);
    private final JobTerminalWriter terminalWriter = mock(JobTerminalWriter.class);
    private final ValidationIssueRepository issueRepository = mock(ValidationIssueRepository.class);
    private final ConfigDataService configDataService = mock(ConfigDataService.class);
    private final JobHeartbeatRegistry heartbeatRegistry = mock(JobHeartbeatRegistry.class);
    private final ExportJobInputStore inputStore = mock(ExportJobInputStore.class);

    private final ExportJobRunner runner = new ExportJobRunner(this.definitionService, this.dataRowRepository,
            this.taskService, this.taskFileRepository, this.excelWriter, this.fileStorage,
            this.taskSseService, this.appProperties, this.cancellationRegistry,
            this.progressService, this.terminalWriter, this.issueRepository,
            this.configDataService, this.heartbeatRegistry, this.inputStore);

    @Test
    void exactlyFiftyThousandRowsExportsInOrderWithUnchangedDefTotalAndProgress() throws Exception {
        List<ConfigDataRow> rows = rows(50_000);
        stubHappyPath(rows);
        this.appProperties.getJob().setDemoBatchDelayMs(0);

        runJob();

        ArgumentCaptor<List<Map<String, Object>>> exported = listCaptor();
        verify(this.excelWriter).write(any(), exported.capture(), anyString());
        assertThat(exported.getValue()).hasSize(50_000);
        assertThat(exported.getValue().getFirst()).containsEntry("idx", 0);
        assertThat(exported.getValue().getLast()).containsEntry("idx", 49_999);
        verify(this.progressService).updateItem(1L, 0, 50_000);
        verify(this.progressService).finishItem(1L, "COMPLETED", 50_000, 50_000);
        ArgumentCaptor<com.example.configmgr.task.entity.TaskFile> saved = ArgumentCaptor.forClass(
                com.example.configmgr.task.entity.TaskFile.class);
        verify(this.taskFileRepository).save(saved.capture());
        assertThat(saved.getValue().getRowCount()).isEqualTo(50_000);
        verify(this.terminalWriter).complete(any(Job.class), eq(Job.JobStatus.COMPLETED), eq(0), eq(0),
                eq(50_000), eq(50_000), any(), eq("EXPORT"));
    }

    @Test
    void fiftyThousandOneRowsFailsWithoutPartialExport() throws Exception {
        List<ConfigDataRow> rows = rows(50_001);
        stubHappyPath(rows);
        this.appProperties.getJob().setDemoBatchDelayMs(0);

        runJob();

        verify(this.terminalWriter).complete(any(Job.class), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), any(), eq("EXPORT"));
        verify(this.excelWriter, never()).write(any(), any(), anyString());
        verify(this.taskFileRepository, never()).save(any());
    }

    @Test
    void invalidRowJsonFailsWithoutPartialExport() throws Exception {
        ConfigDataRow broken = row(0);
        broken.setDataJson("{not-json");
        stubHappyPath(List.of(broken));
        this.appProperties.getJob().setDemoBatchDelayMs(0);

        runJob();

        verify(this.terminalWriter).complete(any(Job.class), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), any(), eq("EXPORT"));
        verify(this.excelWriter, never()).write(any(), any(), anyString());
        verify(this.taskFileRepository, never()).save(any());
    }

    @Test
    void databaseFailureFailsWithoutPartialExport() throws Exception {
        stubHappyPath(rows(1));
        stubFailingQuery("db down");
        this.appProperties.getJob().setDemoBatchDelayMs(0);

        runJob();

        verify(this.terminalWriter).complete(any(Job.class), eq(Job.JobStatus.FAILED), anyInt(), anyInt(),
                anyInt(), anyInt(), any(), eq("EXPORT"));
        verify(this.excelWriter, never()).write(any(), any(), anyString());
        verify(this.taskFileRepository, never()).save(any());
    }

    @Test
    void runDeclaresRepeatableReadTransaction() throws Exception {
        Transactional tx = ExportJobRunner.class.getMethod("run", Job.class)
                .getAnnotation(Transactional.class);
        assertThat(tx).isNotNull();
        assertThat(tx.isolation()).isEqualTo(Isolation.REPEATABLE_READ);
    }

    private void runJob() {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            this.runner.run(job());
        }
    }

    private Job job() {
        Job job = new Job();
        job.setId(JOB_ID);
        job.setTaskId(TASK_ID);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.PENDING);
        return job;
    }

    private void stubHappyPath(List<ConfigDataRow> rows) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(DEF_CODE);
        definition.setName("D");
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        when(this.inputStore.read(1L, 101L, JOB_ID)).thenReturn(new ExportJobInput(TASK_ID,
                List.of(new ExportJobInput.Item(DEF_CODE, Map.of())), 1L, "fp"));
        when(this.dataRowRepository.countByDefCode(DEF_CODE)).thenReturn((long) rows.size());
        when(this.definitionService.findByCode(DEF_CODE)).thenReturn(definition);
        when(this.configDataService.parseCondition(anyString())).thenReturn(null);
        when(this.progressService.startItem(JOB_ID, DEF_CODE)).thenReturn(1L);
        StoredFile stored = new StoredFile("key.xlsx", Path.of("key.xlsx"));
        when(this.fileStorage.allocate(".xlsx")).thenReturn(stored);
        when(this.taskFileRepository.findByTaskIdAndDefCodeAndFileType(TASK_ID, DEF_CODE, "EXPORT"))
                .thenReturn(Optional.empty());
        EntityManager entityManager = stubBatchedQuery(rows);
        ReflectionTestUtils.setField(this.runner, "entityManager", entityManager);
    }

    private List<ConfigDataRow> rows(int count) {
        List<ConfigDataRow> rows = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            rows.add(row(i));
        }
        return rows;
    }

    private static ConfigDataRow row(int index) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode(DEF_CODE);
        row.setScopeType("GLOBAL");
        row.setRowKey("k-" + index);
        row.setDataJson("{\"idx\":" + index + "}");
        return row;
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<Map<String, Object>>> listCaptor() {
        return ArgumentCaptor.forClass((Class) List.class);
    }

    @SuppressWarnings("unchecked")
    private static EntityManager stubBatchedQuery(List<ConfigDataRow> rows) {
        EntityManager entityManager = mock(EntityManager.class);
        TypedQuery<ConfigDataRow> query = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConfigDataRow.class))).thenReturn(query);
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
        return entityManager;
    }

    @SuppressWarnings("unchecked")
    private void stubFailingQuery(String message) {
        EntityManager entityManager = mock(EntityManager.class);
        TypedQuery<ConfigDataRow> query = mock(TypedQuery.class);
        when(entityManager.createQuery(anyString(), eq(ConfigDataRow.class))).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.setFirstResult(anyInt())).thenReturn(query);
        when(query.setMaxResults(anyInt())).thenReturn(query);
        when(query.getResultList()).thenThrow(new IllegalStateException(message));
        ReflectionTestUtils.setField(this.runner, "entityManager", entityManager);
    }
}
