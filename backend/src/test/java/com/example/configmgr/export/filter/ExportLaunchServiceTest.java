package com.example.configmgr.export.filter;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.job.service.AsyncJobExecutor;
import com.example.configmgr.job.service.JobCancellationRegistry;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.job.service.JobTerminalWriter;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.concurrent.atomic.AtomicBoolean;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExportLaunchServiceTest {

    @Test
    void freezesAndStartsExactlyOneJobWithCurrentValues() {
        LaunchFixture fixture = new LaunchFixture();
        fixture.select("CURRENCY", "DOC_TYPE");
        fixture.schema("CURRENCY", new ExportFilterDefinition(
                "code", "编码", ExportFilterControl.EXACT_TEXT, null, false));
        fixture.schema("DOC_TYPE");
        ExportJobInput submitted = new ExportJobInput(42L, List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("code", "CNY")),
                new ExportJobInput.Item("DOC_TYPE", Map.of())), 9L, "stale-fingerprint");

        Job launched;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            launched = fixture.launchService.launch(submitted);
            assertThatThrownBy(() -> fixture.launchService.launch(submitted))
                    .isInstanceOf(ConflictException.class)
                    .hasMessageContaining("JOB_ALREADY_RUNNING");
        }

        assertThat(launched.getId()).isEqualTo(501L);
        verify(fixture.jobRepository, times(1)).save(any(Job.class));
        verify(fixture.asyncJobExecutor, times(1)).execute(launched);
        ExportJobInput frozen = fixture.inputStore.read(1L, 101L, 501L);
        assertThat(frozen.taskId()).isEqualTo(42L);
        assertThat(frozen.revision()).isEqualTo(9L);
        assertThat(frozen.fingerprint()).startsWith("sha256:").isNotEqualTo("stale-fingerprint");
        assertThat(frozen.items()).hasSize(2);
        assertThat(frozen.items().getFirst().conditions()).isEqualTo(Map.of("fields", List.of(
                Map.of("fieldCode", "code", "operator", "EQ", "value", "CNY"))));
        assertThat(frozen.items().getLast().conditions()).isEmpty();
    }

    @Test
    void locksTaskRowBeforeReadingTaskSelection() {
        LaunchFixture fixture = new LaunchFixture();
        AtomicBoolean locked = new AtomicBoolean(false);
        TaskItem selected = new TaskItem();
        selected.setTaskId(42L);
        selected.setDefCode("CURRENCY");
        when(fixture.taskService.lockForUpdate(42L)).thenAnswer(invocation -> {
            locked.set(true);
            return null;
        });
        when(fixture.taskItemRepository.findByTaskIdOrderBySortOrder(42L)).thenAnswer(invocation -> {
            assertThat(locked).as("task row lock must be held before reading selection").isTrue();
            return List.of(selected);
        });
        fixture.schema("CURRENCY");
        ExportJobInput submitted = new ExportJobInput(42L,
                List.of(new ExportJobInput.Item("CURRENCY", Map.of())), 1L, "old");

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            fixture.launchService.launch(submitted);
        }
    }

    @Test
    void emptyMultiSelectMeansTheFieldIsNotUsed() {
        LaunchFixture fixture = new LaunchFixture();
        fixture.select("TAX_RATE");
        fixture.schema("TAX_RATE", new ExportFilterDefinition(
                "taxType", "税种类型", ExportFilterControl.MULTI_SELECT, "static:TAX_RATE.taxType", false));
        ExportJobInput submitted = new ExportJobInput(42L, List.of(
                new ExportJobInput.Item("TAX_RATE", Map.of("taxType", List.of()))), 1L, "old");

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            fixture.launchService.launch(submitted);
        }

        ExportJobInput frozen = fixture.inputStore.read(1L, 101L, 501L);
        assertThat(frozen.items().getFirst().conditions()).isEmpty();
    }

    @Test
    void rejectsInvalidConfigurationFieldAndOptionWithoutCreatingAJob() {
        LaunchFixture invalidConfiguration = new LaunchFixture();
        invalidConfiguration.select("CURRENCY");
        invalidConfiguration.schema("CURRENCY");
        LaunchFixture invalidField = new LaunchFixture();
        invalidField.select("CURRENCY");
        invalidField.schema("CURRENCY", new ExportFilterDefinition(
                "code", "编码", ExportFilterControl.EXACT_TEXT, null, false));
        LaunchFixture invalidOption = new LaunchFixture();
        invalidOption.select("TAX_RATE");
        invalidOption.schema("TAX_RATE", new ExportFilterDefinition(
                "taxType", "税种类型", ExportFilterControl.MULTI_SELECT, "static:TAX_RATE.taxType", false));
        when(invalidOption.optionService.options("static:TAX_RATE.taxType"))
                .thenReturn(List.of(Map.of("value", "VAT", "label", "增值税")));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> invalidConfiguration.launchService.launch(input("DOC_TYPE", Map.of())))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("selection");
            assertThatThrownBy(() -> invalidField.launchService.launch(input("CURRENCY", Map.of("unknown", "x"))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Unknown export filter field");
            assertThatThrownBy(() -> invalidOption.launchService.launch(
                    input("TAX_RATE", Map.of("taxType", List.of("INVALID")))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Export filter option is not allowed");
        }

        verify(invalidConfiguration.jobRepository, times(0)).save(any(Job.class));
        verify(invalidField.jobRepository, times(0)).save(any(Job.class));
        verify(invalidOption.jobRepository, times(0)).save(any(Job.class));
    }

    @Test
    void normalizesFuzzyTextAndSingleSelectWithCurrentOptions() {
        LaunchFixture fixture = new LaunchFixture();
        fixture.select("CURRENCY", "DOC_TYPE");
        fixture.schema("CURRENCY", new ExportFilterDefinition(
                "name", "名称", ExportFilterControl.FUZZY_TEXT, null, false));
        fixture.schema("DOC_TYPE", new ExportFilterDefinition(
                "category", "单据分类", ExportFilterControl.SINGLE_SELECT, "static:DOC_TYPE.category", false));
        when(fixture.optionService.options("static:DOC_TYPE.category"))
                .thenReturn(List.of(Map.of("value", "PURCHASE", "label", "采购")));
        ExportJobInput submitted = new ExportJobInput(42L, List.of(
                new ExportJobInput.Item("CURRENCY", Map.of("name", "人民币")),
                new ExportJobInput.Item("DOC_TYPE", Map.of("category", "PURCHASE"))), 2L, "old");

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            fixture.launchService.launch(submitted);
        }

        ExportJobInput frozen = fixture.inputStore.read(1L, 101L, 501L);
        assertThat(frozen.items().getFirst().conditions()).isEqualTo(Map.of("fields", List.of(
                Map.of("fieldCode", "name", "operator", "CONTAINS", "value", "人民币"))));
        assertThat(frozen.items().getLast().conditions()).isEqualTo(Map.of("fields", List.of(
                Map.of("fieldCode", "category", "operator", "EQ", "value", "PURCHASE"))));
    }

    @Test
    void rejectsInvalidScalarAndMissingRequiredValues() {
        LaunchFixture invalidScalar = new LaunchFixture();
        invalidScalar.select("CURRENCY");
        invalidScalar.schema("CURRENCY", new ExportFilterDefinition(
                "code", "编码", ExportFilterControl.EXACT_TEXT, null, false));
        LaunchFixture missingRequired = new LaunchFixture();
        missingRequired.select("CURRENCY");
        missingRequired.schema("CURRENCY", new ExportFilterDefinition(
                "name", "名称", ExportFilterControl.FUZZY_TEXT, null, true));

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            assertThatThrownBy(() -> invalidScalar.launchService.launch(input("CURRENCY", Map.of("code", 123))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must be a string");
            assertThatThrownBy(() -> missingRequired.launchService.launch(input("CURRENCY", Map.of("name", " "))))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Required export filter is empty");
        }

        verify(invalidScalar.jobRepository, times(0)).save(any(Job.class));
        verify(missingRequired.jobRepository, times(0)).save(any(Job.class));
    }

    private static ExportJobInput input(String defCode, Map<String, Object> conditions) {
        return new ExportJobInput(42L, List.of(new ExportJobInput.Item(defCode, conditions)), 1L, "old");
    }

    private static final class LaunchFixture {
        private final JobRepository jobRepository = mock(JobRepository.class);
        private final TaskItemRepository taskItemRepository = mock(TaskItemRepository.class);
        private final TaskService taskService = mock(TaskService.class);
        private final JobHeartbeatRegistry heartbeatRegistry = mock(JobHeartbeatRegistry.class);
        private final AsyncJobExecutor asyncJobExecutor = mock(AsyncJobExecutor.class);
        private final ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        private final ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        private final ExportFilterRedisFake redis = new ExportFilterRedisFake();
        private final ExportJobInputStore inputStore = new ExportJobInputStore(
                this.redis.redis, new AppProperties());
        private final JobService jobService;
        private final ExportLaunchService launchService;
        private Job created;

        private LaunchFixture() {
            Task task = new Task();
            task.setId(42L);
            task.setType(Task.TaskType.EXPORT);
            task.setStatus(Task.TaskStatus.ACTIVE);
            when(this.taskService.findByIdRaw(42L)).thenReturn(Optional.of(task));
            when(this.jobRepository.save(any(Job.class))).thenAnswer(invocation -> {
                Job job = invocation.getArgument(0);
                job.setId(501L);
                this.created = job;
                return job;
            });
            when(this.jobRepository.findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(
                    anyLong(), any(), anyList())).thenAnswer(invocation -> {
                List<Job.JobStatus> statuses = invocation.getArgument(2);
                if (this.created != null && statuses.contains(this.created.getStatus())) {
                    return Optional.of(this.created);
                }
                return Optional.empty();
            });
            when(this.jobRepository.findByTaskId(42L)).thenAnswer(invocation ->
                    this.created == null ? List.of() : List.of(this.created));
            when(this.heartbeatRegistry.isRunnerBegun(501L)).thenReturn(true);
            this.jobService = new JobService(this.jobRepository, mock(ValidationIssueRepository.class),
                    mock(JobCancellationRegistry.class), this.heartbeatRegistry,
                    mock(JobTerminalWriter.class), this.asyncJobExecutor, this.taskService, this.taskItemRepository,
                    mock(com.example.configmgr.data.repo.ConfigStagingRowRepository.class),
                    mock(JobItemRepository.class), mock(TaskFileRepository.class), mock(FileStorageService.class),
                    mock(PlatformTransactionManager.class));
            this.launchService = new ExportLaunchService(
                    new ExportFilterConditionValidator(this.schemaService, this.optionService), this.inputStore,
                    this.taskItemRepository, this.jobService, this.taskService);
        }

        private void select(String... defCodes) {
            List<TaskItem> items = java.util.Arrays.stream(defCodes).map(defCode -> {
                TaskItem item = new TaskItem();
                item.setTaskId(42L);
                item.setDefCode(defCode);
                return item;
            }).toList();
            when(this.taskItemRepository.findByTaskIdOrderBySortOrder(42L)).thenReturn(items);
        }

        private void schema(String defCode, ExportFilterDefinition... definitions) {
            when(this.schemaService.schemaFor(defCode)).thenReturn(List.of(definitions));
        }
    }
}
