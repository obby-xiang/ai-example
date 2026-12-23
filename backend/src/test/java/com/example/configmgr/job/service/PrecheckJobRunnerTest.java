package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.data.repo.ReferenceValueRepository;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.definition.service.DependencyResolver;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.excel.ExcelReader;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
    private ConfigDataRowRepository dataRowRepository;
    @Mock
    private ConfigStagingRowRepository stagingRowRepository;
    @Mock
    private ReferenceValueRepository referenceValueRepository;
    @Mock
    private PrecheckReferenceIndexService referenceIndexService;
    @Mock
    private com.example.configmgr.common.ManagedEntityReleaser entityReleaser;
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
    private PrecheckStagingConsumer stagingConsumer;
    @Mock
    private AppProperties.Job jobProperties;

    @InjectMocks
    private PrecheckJobRunner runner;

    @BeforeEach
    void setUp() {
        lenient().when(jobRepository.findCancelStateById(11L))
                .thenReturn(Optional.of(cancelState(Job.JobStatus.RUNNING)));
    }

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

        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
        verify(progressService, never()).markRunning(anyLong(), anyInt());
    }

    @Test
    void dependencySortFailureStillClearsOldStagingForImportTask() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A")))
                .thenThrow(new IllegalStateException("configuration definitions form a dependency cycle"));

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository).deleteByTaskId(22L);
        verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        verify(referenceIndexService).clearStaleJobIndexes();
        verify(referenceIndexService).clearJobIndexes(11L);
        var ordered = inOrder(referenceIndexService, stagingRowRepository);
        ordered.verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        ordered.verify(stagingRowRepository).deleteByTaskId(22L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    @Test
    void requireWritableFailureStillClearsOldStagingForImportTask() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        ConfigDefinition noKey = new ConfigDefinition();
        noKey.setCode("A");
        noKey.setFields(List.of());
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        when(definitionService.findByCode("A")).thenReturn(noKey);

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository).deleteByTaskId(22L);
        verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        verify(referenceIndexService).clearJobIndexes(11L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    @Test
    void emptyImportTaskClearsOldIndexesAndJobIndexesBeforeFailing() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of());

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository).deleteByTaskId(22L);
        verify(referenceIndexService).clearTaskIndexes(22L, 11L);
        verify(referenceIndexService).clearStaleJobIndexes();
        verify(referenceIndexService).clearJobIndexes(11L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    @Test
    void taskCleanupFailureFailsClosedBeforeDeletingStaging() {
        Job job = precheckJob();
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(referenceIndexService.clearTaskIndexes(22L, 11L))
                .thenThrow(new PrecheckReferenceIndexService.TaskCleanupBlockedException(22L, 6L));

        assertThatCode(() -> runner.run(job)).doesNotThrowAnyException();

        verify(stagingRowRepository, never()).deleteByTaskId(22L);
        verify(referenceIndexService, never()).clearStaleJobIndexes();
        verify(referenceIndexService).clearJobIndexes(11L);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(0), eq(0));
    }

    @Test
    void successfulValidationKeepsItemOpenUntilConsumerThenCompletesOnce() throws Exception {
        Job job = precheckJob();
        Task task = importTask();
        TaskItem item = taskItem("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        stubSuccessfulItem("A", 101L, "v");
        when(stagingConsumer.consume(eq(job), anyList(), eq(0), eq(1)))
                .thenReturn(new PrecheckStagingConsumer.ConsumeResult(
                        PrecheckStagingConsumer.Outcome.COMPLETED,
                        List.of(new PrecheckStagingConsumer.ItemProgress("A", 101L, 1, 1)), 1, null));
        when(progressService.isItemFinished(101L, "COMPLETED", 1, 1)).thenReturn(true);

        runner.run(job);

        InOrder order = inOrder(progressService, stagingConsumer);
        order.verify(progressService).startItem(11L, "A");
        order.verify(stagingConsumer).consume(eq(job), anyList(), eq(0), eq(1));
        order.verify(progressService).isItemFinished(101L, "COMPLETED", 1, 1);
        verify(progressService, never()).isItemFinished(eq(101L), eq("COMPLETED"), eq(0), anyInt());
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0), eq(1), eq(1));
    }

    @Test
    void consumerFailureConvergesOpenItemAndTerminalToFailed() throws Exception {
        Job job = precheckJob();
        Task task = importTask();
        TaskItem item = taskItem("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        stubSuccessfulItem("A", 101L, "v");
        when(stagingConsumer.consume(eq(job), anyList(), eq(0), eq(1)))
                .thenReturn(new PrecheckStagingConsumer.ConsumeResult(
                        PrecheckStagingConsumer.Outcome.FAILED,
                        List.of(new PrecheckStagingConsumer.ItemProgress("A", 101L, 1, 1)), 1, "A"));

        runner.run(job);

        verify(progressService).isItemFinished(101L, "FAILED", 1, 1);
        verify(issueRepository).save(any());
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(1), eq(1));
    }

    @Test
    void consumerCancellationConvergesOpenItemAndTerminalToCancelled() throws Exception {
        Job job = precheckJob();
        Task task = importTask();
        TaskItem item = taskItem("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        stubSuccessfulItem("A", 101L, "v");
        when(stagingConsumer.consume(eq(job), anyList(), eq(0), eq(1)))
                .thenReturn(new PrecheckStagingConsumer.ConsumeResult(
                        PrecheckStagingConsumer.Outcome.CANCELLED,
                        List.of(new PrecheckStagingConsumer.ItemProgress("A", 101L, 1, 1)), 1, null));

        runner.run(job);

        verify(progressService).isItemFinished(101L, "CANCELLED", 1, 1);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.CANCELLED), eq(0), eq(0), eq(1), eq(1));
    }

    @Test
    void validationFailureConvergesEarlierOpenItemToOneFailedTerminalWithoutConsumption() throws Exception {
        Job job = precheckJob();
        Task task = importTask();
        TaskItem first = taskItem("A");
        TaskItem second = taskItem("B");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(first, second));
        when(dependencyResolver.sort(List.of("A", "B"))).thenReturn(List.of("A", "B"));
        stubSuccessfulItem("A", 101L, "v");
        when(definitionService.findByCode("B")).thenReturn(definition("B"));
        when(progressService.startItem(11L, "B")).thenReturn(102L);
        when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, "B", "UPLOAD"))
                .thenReturn(Optional.empty());
        when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, "B", "EXPORT"))
                .thenReturn(Optional.empty());

        runner.run(job);

        verify(stagingConsumer, never()).consume(any(), anyList(), anyInt(), anyInt());
        verify(progressService).isItemFinished(101L, "FAILED", 1, 1);
        verify(progressService).isItemFinished(102L, "FAILED", 0, 0);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.FAILED), eq(1), eq(0), eq(1), eq(1));
    }

    @Test
    void exportTaskSuccessDoesNotCallConsumerAndKeepsValidationProgress() throws Exception {
        Job job = precheckJob();
        Task task = exportTask();
        TaskItem item = taskItem("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        stubSuccessfulItem("A", 101L, "v");

        runner.run(job);

        verify(stagingConsumer, never()).consume(any(), anyList(), anyInt(), anyInt());
        verify(progressService).isItemFinished(101L, "COMPLETED", 1, 1);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0), eq(1), eq(1));
    }

    @Test
    void importMixedStagedAndNonStagedOnlyConsumesStagedItemsAndKeepsAllProgress() throws Exception {
        Job job = precheckJob();
        Task task = importTask();
        TaskItem staged = taskItem("A");
        TaskItem fallback = taskItem("B");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(staged, fallback));
        when(dependencyResolver.sort(List.of("A", "B"))).thenReturn(List.of("A", "B"));
        stubSuccessfulItem("A", 101L, "v");
        stubNonStagedItem("B", 102L, "v");
        org.mockito.ArgumentCaptor<List<PrecheckStagingConsumer.PrecheckItemRef>> refs =
                org.mockito.ArgumentCaptor.forClass(List.class);
        when(stagingConsumer.consume(eq(job), refs.capture(), eq(1), eq(2))).thenReturn(
                new PrecheckStagingConsumer.ConsumeResult(PrecheckStagingConsumer.Outcome.COMPLETED,
                        List.of(new PrecheckStagingConsumer.ItemProgress("A", 101L, 1, 1)), 2, null));

        runner.run(job);

        assertThat(refs.getValue()).containsExactly(new PrecheckStagingConsumer.PrecheckItemRef("A", 101L));
        verify(progressService).isItemFinished(101L, "COMPLETED", 1, 1);
        verify(progressService).isItemFinished(102L, "COMPLETED", 1, 1);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0), eq(2), eq(2));
    }

    @Test
    void completedJobRepeatedRunSkipsAllSideEffectsAndKeepsFirstOutcome() throws Exception {
        Job job = precheckJob();
        Task task = importTask();
        TaskItem item = taskItem("A");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(item));
        when(dependencyResolver.sort(List.of("A"))).thenReturn(List.of("A"));
        stubSuccessfulItem("A", 101L, "v");
        when(jobRepository.findCancelStateById(11L))
                .thenReturn(Optional.of(cancelState(Job.JobStatus.PENDING)),
                        Optional.of(cancelState(Job.JobStatus.COMPLETED)));
        when(stagingConsumer.consume(eq(job), anyList(), eq(0), eq(1)))
                .thenReturn(new PrecheckStagingConsumer.ConsumeResult(
                        PrecheckStagingConsumer.Outcome.COMPLETED,
                        List.of(new PrecheckStagingConsumer.ItemProgress("A", 101L, 1, 1)), 1, null));

        runner.run(job);
        runner.run(job);

        verify(issueRepository, times(1)).deleteByJobId(11L);
        verify(stagingRowRepository, times(1)).deleteByTaskId(22L);
        verify(referenceIndexService, times(1)).clearTaskIndexes(22L, 11L);
        verify(referenceIndexService, times(1)).clearStaleJobIndexes();
        verify(referenceIndexService, times(1)).clearJobIndexes(11L);
        verify(progressService, times(1)).markRunning(11L, 1);
        verify(progressService, times(1)).startItem(11L, "A");
        verify(stagingRowRepository, times(1)).saveAll(anyList());
        verify(stagingConsumer, times(1)).consume(eq(job), anyList(), eq(0), eq(1));
        verify(progressService, times(1)).isItemFinished(101L, "COMPLETED", 1, 1);
        verify(terminalWriter, times(1)).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0), eq(1), eq(1));
    }

    @Test
    void terminalOrMissingJobSkipsBeforeAnySideEffect() {
        Job completed = jobWithId(11L);
        Job failed = jobWithId(12L);
        Job cancelled = jobWithId(13L);
        Job missing = jobWithId(14L);
        when(jobRepository.findCancelStateById(11L))
                .thenReturn(Optional.of(cancelState(Job.JobStatus.COMPLETED)));
        when(jobRepository.findCancelStateById(12L))
                .thenReturn(Optional.of(cancelState(Job.JobStatus.FAILED)));
        when(jobRepository.findCancelStateById(13L))
                .thenReturn(Optional.of(cancelState(Job.JobStatus.CANCELLED)));
        when(jobRepository.findCancelStateById(14L)).thenReturn(Optional.empty());

        runner.run(completed);
        runner.run(failed);
        runner.run(cancelled);
        runner.run(missing);

        verifyNoInteractions(issueRepository, stagingRowRepository, referenceIndexService, progressService,
                stagingConsumer, terminalWriter, taskService, taskItemRepository, taskFileRepository,
                cancellationRegistry, referenceValueRepository, excelReader, fileStorage, entityReleaser);
    }

    @Test
    void stagedItemWithTrailingEmptyItemUsesRealTotalForConsumeSnapshots() throws Exception {
        Job job = precheckJob();
        Task task = importTask();
        TaskItem staged = taskItem("A");
        TaskItem empty = taskItem("B");
        lenient().when(taskService.findByIdRaw(22L)).thenReturn(Optional.of(task));
        when(taskItemRepository.findByTaskIdOrderBySortOrder(22L)).thenReturn(List.of(staged, empty));
        when(dependencyResolver.sort(List.of("A", "B"))).thenReturn(List.of("A", "B"));
        stubItemFile("A", 101L);
        stubItemFile("B", 102L);
        lenient().when(appProperties.getJob()).thenReturn(jobProperties);
        lenient().when(jobProperties.getBatchSize()).thenReturn(10);
        lenient().when(jobProperties.getDemoBatchDelayMs()).thenReturn(0);
        lenient().when(cancellationRegistry.isCancelled(11L)).thenReturn(false);
        when(progressService.startItem(11L, "A")).thenReturn(101L);
        when(progressService.startItem(11L, "B")).thenReturn(102L);
        lenient().when(progressService.isItemUpdated(eq(101L), anyInt(), anyInt())).thenReturn(true);
        lenient().when(stagingRowRepository.findFirstByTaskIdAndDefCodeAndRowKeyOrderByIdAsc(
                eq(22L), eq("A"), anyString())).thenReturn(Optional.empty());
        lenient().when(stagingRowRepository.saveAll(anyList())).thenAnswer(invocation -> invocation.getArgument(0));
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "A")).thenReturn(10L);
        when(stagingRowRepository.countByTaskIdAndDefCode(22L, "B")).thenReturn(0L);
        List<ConfigStagingRow> stagedRows = new ArrayList<>();
        for (long id = 1; id <= 10; id++) {
            ConfigStagingRow row = new ConfigStagingRow();
            row.setId(id);
            row.setTaskId(22L);
            row.setDefCode("A");
            stagedRows.add(row);
        }
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 0L, PageRequest.of(0, 10))).thenReturn(stagedRows);
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "A", 10L, PageRequest.of(0, 10))).thenReturn(List.of());
        when(stagingRowRepository.findByTaskIdAndDefCodeAndIdGreaterThanOrderByIdAsc(
                22L, "B", 0L, PageRequest.of(0, 10))).thenReturn(List.of());
        lenient().doAnswer(invocation -> {
            ConfigDefinition def = invocation.getArgument(0);
            ExcelReader.RowConsumer consumer = invocation.getArgument(2);
            if ("A".equals(def.getCode())) {
                for (int index = 0; index < 10; index++) {
                    Map<String, Object> row = new HashMap<>();
                    row.put("k", "k" + index);
                    consumer.accept(index + 2, row);
                }
            }
            return null;
        }).when(excelReader).read(any(), any(), any());
        PrecheckStagingConsumer realConsumer = new PrecheckStagingConsumer(stagingRowRepository,
                appProperties, progressService, cancellationRegistry, entityReleaser);
        when(stagingConsumer.consume(eq(job), anyList(), anyInt(), anyInt()))
                .thenAnswer(invocation -> realConsumer.consume(job, invocation.getArgument(1),
                        invocation.getArgument(2), invocation.getArgument(3)));

        runner.run(job);

        InOrder order = inOrder(stagingConsumer, progressService);
        order.verify(stagingConsumer).consume(eq(job), anyList(), eq(0), eq(10));
        order.verify(progressService).snapshot(11L, 10, 10);
        verify(progressService, times(1)).snapshot(11L, 10, 10);
        verify(progressService).isItemFinished(101L, "COMPLETED", 10, 10);
        verify(progressService).isItemFinished(102L, "COMPLETED", 0, 0);
        verify(terminalWriter).complete(eq(job), eq(Job.JobStatus.COMPLETED), eq(0), eq(0), eq(10), eq(10));
    }

    private void stubItemFile(String defCode, Long itemId) throws Exception {
        when(definitionService.findByCode(defCode)).thenReturn(definition(defCode));
        TaskFile file = new TaskFile();
        file.setTaskId(22L);
        file.setDefCode(defCode);
        file.setFileType("UPLOAD");
        file.setStoragePath(defCode + ".xlsx");
        file.setVersion(1L);
        lenient().when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, defCode, "UPLOAD"))
                .thenReturn(Optional.of(file));
        lenient().when(fileStorage.resolve(defCode + ".xlsx")).thenReturn(Path.of(defCode + ".xlsx"));
        lenient().when(fileStorage.digest(defCode + ".xlsx"))
                .thenReturn(new FileStorageService.FileDigest("sha-" + defCode, 1L));
    }

    private static Task exportTask() {
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.EXPORT);
        return task;
    }

    private static Task importTask() {
        Task task = new Task();
        task.setId(22L);
        task.setType(Task.TaskType.IMPORT);
        return task;
    }

    private void stubNonStagedItem(String defCode, Long itemId, String keyValue) throws Exception {
        when(definitionService.findByCode(defCode)).thenReturn(definition(defCode));
        TaskFile file = new TaskFile();
        file.setTaskId(22L);
        file.setDefCode(defCode);
        file.setFileType("EXPORT");
        file.setStoragePath(defCode + ".xlsx");
        file.setVersion(1L);
        lenient().when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, defCode, "UPLOAD"))
                .thenReturn(Optional.empty());
        lenient().when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, defCode, "EXPORT"))
                .thenReturn(Optional.of(file));
        lenient().when(fileStorage.resolve(defCode + ".xlsx")).thenReturn(Path.of(defCode + ".xlsx"));
        lenient().when(fileStorage.digest(defCode + ".xlsx"))
                .thenReturn(new FileStorageService.FileDigest("sha-" + defCode, 1L));
        lenient().when(appProperties.getJob()).thenReturn(jobProperties);
        lenient().when(jobProperties.getBatchSize()).thenReturn(10);
        lenient().when(jobProperties.getDemoBatchDelayMs()).thenReturn(0);
        lenient().when(progressService.startItem(11L, defCode)).thenReturn(itemId);
        lenient().when(progressService.isItemUpdated(eq(itemId), anyInt(), anyInt())).thenReturn(true);
        lenient().when(cancellationRegistry.isCancelled(11L)).thenReturn(false);
        lenient().doAnswer(invocation -> {
            ExcelReader.RowConsumer consumer = invocation.getArgument(2);
            Map<String, Object> row = new HashMap<>();
            row.put("k", keyValue);
            consumer.accept(2, row);
            return null;
        }).when(excelReader).read(any(), any(), any());
    }

    private static TaskItem taskItem(String defCode) {
        TaskItem item = new TaskItem();
        item.setTaskId(22L);
        item.setDefCode(defCode);
        return item;
    }

    private static ConfigDefinition definition(String code) {
        ConfigDefinition def = new ConfigDefinition();
        def.setCode(code);
        def.setName(code);
        def.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        ConfigField key = new ConfigField();
        key.setCode("k");
        key.setLabel("k");
        key.setKey(true);
        key.setRequired(true);
        key.setFieldType(ConfigField.FieldType.STRING);
        def.setFields(List.of(key));
        return def;
    }

    private void stubSuccessfulItem(String defCode, Long itemId, String keyValue) throws Exception {
        when(definitionService.findByCode(defCode)).thenReturn(definition(defCode));
        TaskFile file = new TaskFile();
        file.setTaskId(22L);
        file.setDefCode(defCode);
        file.setFileType("UPLOAD");
        file.setStoragePath(defCode + ".xlsx");
        file.setVersion(1L);
        lenient().when(taskFileRepository.findByTaskIdAndDefCodeAndFileType(22L, defCode, "UPLOAD"))
                .thenReturn(Optional.of(file));
        lenient().when(fileStorage.resolve(defCode + ".xlsx")).thenReturn(Path.of(defCode + ".xlsx"));
        lenient().when(fileStorage.digest(defCode + ".xlsx"))
                .thenReturn(new FileStorageService.FileDigest("sha-" + defCode, 1L));
        lenient().when(appProperties.getJob()).thenReturn(jobProperties);
        lenient().when(jobProperties.getBatchSize()).thenReturn(10);
        lenient().when(jobProperties.getDemoBatchDelayMs()).thenReturn(0);
        lenient().when(stagingRowRepository.findFirstByTaskIdAndDefCodeAndRowKeyOrderByIdAsc(
                22L, defCode, keyValue)).thenReturn(Optional.empty());
        lenient().when(stagingRowRepository.saveAll(anyList())).thenAnswer(invocation -> invocation.getArgument(0));
        lenient().when(stagingRowRepository.countByTaskIdAndDefCode(22L, defCode)).thenReturn(1L);
        lenient().when(progressService.startItem(11L, defCode)).thenReturn(itemId);
        lenient().when(progressService.isItemUpdated(eq(itemId), anyInt(), anyInt())).thenReturn(true);
        lenient().when(cancellationRegistry.isCancelled(11L)).thenReturn(false);
        lenient().doAnswer(invocation -> {
            ExcelReader.RowConsumer consumer = invocation.getArgument(2);
            Map<String, Object> row = new HashMap<>();
            row.put("k", keyValue);
            consumer.accept(2, row);
            return null;
        }).when(excelReader).read(any(), any(), any());
    }

    private static Job precheckJob() {
        Job job = new Job();
        job.setId(11L);
        job.setTaskId(22L);
        job.setJobType(Job.JobType.PRECHECK);
        return job;
    }

    private static Job jobWithId(Long id) {
        Job job = precheckJob();
        job.setId(id);
        return job;
    }

    private static JobRepository.CancelState cancelState(Job.JobStatus status) {
        return new JobRepository.CancelState() {
            @Override
            public Job.JobStatus getStatus() {
                return status;
            }

            @Override
            public long getCancelVersion() {
                return 0L;
            }
        };
    }
}
