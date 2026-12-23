package com.example.configmgr.job.controller;

import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaResponse;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.export.filter.TaxUnitOption;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.JobItem;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.service.JobCancellationRegistry;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JobControllerTest {

    @Test
    void returnsCompleteTaxUnitCatalogFromDedicatedEndpointWithoutMaskingFailures() {
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        JobController controller = new JobController(mock(JobService.class), mock(ConfigStagingRowRepository.class),
                mock(ExportLaunchService.class), mock(ExportFilterSchemaService.class), optionService,
                mock(TaskItemRepository.class));
        List<TaxUnitOption> units = new TaxUnitCatalog().enabledUnits();
        when(optionService.taxUnits()).thenReturn(units);

        ApiResponse<List<TaxUnitOption>> response = controller.taxUnits();

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getData()).hasSize(500);
        assertThat(response.getData().getFirst().taxCalcCommunityCode()).isEqualTo("0001");
        assertThat(response.getData().getLast().taxCalcCommunityCode()).isEqualTo("0500");
        assertThat(controller.getClass().getDeclaredMethods()).anySatisfy(method -> {
            if (method.getName().equals("taxUnits")) {
                assertThat(method.getAnnotation(org.springframework.web.bind.annotation.GetMapping.class).value())
                        .containsExactly("/export-filter-options/tax-units");
            }
        });
        IllegalStateException failure = new IllegalStateException("catalog unreadable");
        when(optionService.taxUnits()).thenThrow(failure);
        assertThatThrownBy(controller::taxUnits).isSameAs(failure);
    }

    @Test
    void cancelJobResponseExposesOnlyJobId() {
        JobService jobService = mock(JobService.class);
        when(jobService.cancel(7L, "api"))
                .thenReturn(new JobCancellationRegistry.CancelResult(true, true, 7L, "ai:job:cancel:7"));
        JobController controller = new JobController(jobService, mock(ConfigStagingRowRepository.class),
                mock(ExportLaunchService.class), mock(ExportFilterSchemaService.class),
                mock(ExportFilterOptionService.class), mock(TaskItemRepository.class));

        ApiResponse<Map<String, Object>> response = controller.cancelJob(7L);

        assertThat(response.isSuccess()).isTrue();
        assertThat(response.getData()).containsOnlyKeys("jobId").containsEntry("jobId", 7L);
        verify(jobService).cancel(7L, "api");
    }

    @Test
    void exportSchemaOmitsEmptyGroupsButRetainsTheirItems() {
        JobService jobService = mock(JobService.class);
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        TaskItemRepository taskItems = mock(TaskItemRepository.class);
        JobController controller = new JobController(jobService, mock(ConfigStagingRowRepository.class),
                mock(ExportLaunchService.class), schemaService, mock(ExportFilterOptionService.class), taskItems);
        TaskItem selected = new TaskItem();
        selected.setTaskId(7L);
        selected.setDefCode("APPROVE_ROLE");
        when(taskItems.findByTaskIdOrderBySortOrder(7L)).thenReturn(List.of(selected));
        when(schemaService.schemaFor("APPROVE_ROLE")).thenReturn(List.of());

        ApiResponse<ExportFilterSchemaResponse> response = controller.exportFilterSchema(7L);

        assertThat(response.getData().schema()).isEmpty();
        assertThat(response.getData().currentValues()).singleElement().satisfies(item ->
                assertThat(item.defCode()).isEqualTo("APPROVE_ROLE"));
    }

    @Test
    void exportSchemaCarriesBusinessDefinitionName() throws Exception {
        DefinitionCatalog catalog = () -> List.of(new SlotDefinition("MERP_HTAX_SS_040", "税制配置", "TAX_UNIT",
                List.of(new SlotDefinition.SlotField("taxRegimeCode", "税制编码", true, List.of()))));
        ExportFilterSchemaService schemaService = new ExportFilterSchemaService(catalog);
        TaskItemRepository taskItems = mock(TaskItemRepository.class);
        JobController controller = new JobController(mock(JobService.class), mock(ConfigStagingRowRepository.class),
                mock(ExportLaunchService.class), schemaService, mock(ExportFilterOptionService.class), taskItems);
        TaskItem selected = new TaskItem();
        selected.setTaskId(7L);
        selected.setDefCode("MERP_HTAX_SS_040");
        when(taskItems.findByTaskIdOrderBySortOrder(7L)).thenReturn(List.of(selected));

        ApiResponse<ExportFilterSchemaResponse> response = controller.exportFilterSchema(7L);

        String json = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(response.getData());
        assertThat(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readTree(json).path("schema").get(0).path("defName").asText())
                .isEqualTo("税制配置");
        assertThat(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readTree(json).path("schema").get(0).path("level").asText())
                .isEqualTo("TAX_UNIT");
    }

    @Test
    void jobEntityJsonFieldNamesStayExplicit() throws Exception {
        Job job = new Job();
        job.setId(1L);
        job.setTaskId(2L);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.RUNNING);
        job.setProgress(3);
        job.setTotal(4);
        job.setErrorCount(5);
        job.setWarningCount(6);
        job.setResultJson("{}");
        job.setCreatedAt(java.time.LocalDateTime.now());
        job.setStartedAt(java.time.LocalDateTime.now());
        job.setFinishedAt(java.time.LocalDateTime.now());
        job.setCancelVersion(7L);
        JobItem item = new JobItem();
        item.setId(8L);
        item.setJobId(2L);
        item.setDefCode("DEMO");
        item.setStatus("RUNNING");
        item.setProcessed(9);
        item.setTotal(10);
        job.setItems(List.of(item));
        ValidationIssue issue = new ValidationIssue();
        issue.setId(11L);
        issue.setJobId(2L);
        issue.setDefCode("DEMO");
        issue.setRowKey("A");
        issue.setFieldCode("code");
        issue.setSeverity(ValidationIssue.Severity.ERROR);
        issue.setMessage("bad");
        issue.setRowIndex(3);

        var mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;
        var jobNode = mapper.readTree(mapper.writeValueAsString(job));
        for (String field : List.of("id", "taskId", "jobType", "status", "progress", "total", "errorCount",
                "warningCount", "resultJson", "items", "createdAt", "startedAt", "finishedAt", "cancelVersion")) {
            assertThat(jobNode.has(field)).as("Job JSON field %s", field).isTrue();
        }
        var itemNode = jobNode.path("items").get(0);
        for (String field : List.of("id", "jobId", "defCode", "status", "processed", "total")) {
            assertThat(itemNode.has(field)).as("JobItem JSON field %s", field).isTrue();
        }
        var issueNode = mapper.readTree(mapper.writeValueAsString(issue));
        for (String field : List.of("id", "jobId", "defCode", "rowKey", "fieldCode", "severity", "message", "rowIndex")) {
            assertThat(issueNode.has(field)).as("ValidationIssue JSON field %s", field).isTrue();
        }
    }

    @Test
    void exposesFixedFiltersAndLaunchesExportWithTheCompleteFrozenInput() {
        JobService jobService = mock(JobService.class);
        ConfigStagingRowRepository stagingRows = mock(ConfigStagingRowRepository.class);
        ExportLaunchService launchService = mock(ExportLaunchService.class);
        ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);
        ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);
        TaskItemRepository taskItems = mock(TaskItemRepository.class);
        JobController controller = new JobController(jobService, stagingRows, launchService, schemaService,
                optionService, taskItems);
        TaskItem selected = new TaskItem();
        selected.setTaskId(7L);
        selected.setDefCode("TAX_RATE");
        ExportFilterDefinition field = new ExportFilterDefinition(
                "taxType", "税种类型", ExportFilterControl.MULTI_SELECT, "static:TAX_RATE.taxType", false);
        when(taskItems.findByTaskIdOrderBySortOrder(7L)).thenReturn(List.of(selected));
        when(schemaService.schemaFor("TAX_RATE")).thenReturn(List.of(field));
        when(schemaService.displayNameFor("TAX_RATE")).thenReturn("税率配置");
        when(optionService.options("static:TAX_RATE.taxType"))
                .thenReturn(List.of(Map.of("value", "VAT", "label", "增值税")));

        ApiResponse<ExportFilterSchemaResponse> schema = controller.exportFilterSchema(7L);
        ApiResponse<List<Map<String, String>>> options = controller.exportFilterOptions("static:TAX_RATE.taxType");

        List<ExportJobInput.Item> initialItems = List.of(new ExportJobInput.Item("TAX_RATE", Map.of()));
        assertThat(schema.getData().schema()).hasSize(1);
        assertThat(schema.getData().schema().getFirst().defCode()).isEqualTo("TAX_RATE");
        assertThat(schema.getData().schema().getFirst().fields()).containsExactly(field);
        assertThat(schema.getData().currentValues()).isEqualTo(initialItems);
        assertThat(schema.getData().revision()).isZero();
        assertThat(schema.getData().fingerprint())
                .isEqualTo(ToolPreflightService.exportFingerprint(7L, initialItems));
        assertThat(options.getData()).containsExactly(Map.of("value", "VAT", "label", "增值税"));

        ExportJobInput input = new ExportJobInput(7L, List.of(
                new ExportJobInput.Item("TAX_RATE", Map.of("taxType", List.of("VAT")))), 0L,
                schema.getData().fingerprint());
        Job launched = new Job();
        launched.setId(19L);
        launched.setTaskId(7L);
        launched.setJobType(Job.JobType.EXPORT);
        when(launchService.launch(input)).thenReturn(
                new com.example.configmgr.ai.gate.LaunchResult(launched, input, false));

        ResponseEntity<ApiResponse<Job>> response = controller.createJob(7L,
                new JobController.CreateJobRequest("EXPORT", input));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getData()).isSameAs(launched);
        verify(launchService).launch(input);
        assertThatThrownBy(() -> controller.createJob(7L, new JobController.CreateJobRequest("EXPORT", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("complete export input");
        verify(jobService, never()).createAndStart(anyLong(), any());
    }

    @Test
    void importJobTypeIsRetiredBeforeAnyJobIsCreated() {
        JobService jobService = mock(JobService.class);
        ExportLaunchService launchService = mock(ExportLaunchService.class);
        JobController controller = new JobController(jobService, mock(ConfigStagingRowRepository.class),
                launchService, mock(ExportFilterSchemaService.class), mock(ExportFilterOptionService.class),
                mock(TaskItemRepository.class));

        assertThatThrownBy(() -> controller.createJob(7L,
                new JobController.CreateJobRequest("IMPORT", null)))
                .isInstanceOf(ConflictException.class)
                .satisfies(error -> assertThat(((ConflictException) error).getCode()).isEqualTo("JOB_TYPE_RETIRED"));
        verify(jobService, never()).createAndStart(anyLong(), any());
        verify(launchService, never()).launch(any());
    }

    @Test
    void jobDiffReturnsItemSummaryWithoutLoadingWholeStagingList() {
        JobService jobService = mock(JobService.class);
        ConfigStagingRowRepository stagingRows = mock(ConfigStagingRowRepository.class);
        TaskItemRepository taskItems = mock(TaskItemRepository.class);
        JobController controller = new JobController(jobService, stagingRows, mock(ExportLaunchService.class),
                mock(ExportFilterSchemaService.class), mock(ExportFilterOptionService.class), taskItems);
        Job job = new Job();
        job.setId(3L);
        job.setTaskId(9L);
        when(jobService.findById(3L)).thenReturn(job);
        TaskItem first = taskItem("SYS_PARAM");
        TaskItem second = taskItem("ORDER");
        when(taskItems.findByTaskIdOrderBySortOrder(9L)).thenReturn(List.of(first, second));
        when(stagingRows.countByTaskIdAndDefCode(9L, "SYS_PARAM")).thenReturn(2L);
        when(stagingRows.countByTaskIdAndDefCode(9L, "ORDER")).thenReturn(0L);

        ApiResponse<JobController.DiffSummary> response = controller.getDiff(3L);

        assertThat(response.getData().items()).extracting(JobController.DiffItem::defCode)
                .containsExactly("SYS_PARAM", "ORDER");
        assertThat(response.getData().items()).extracting(JobController.DiffItem::rowCount)
                .containsExactly(2L, 0L);
        verify(stagingRows, never()).findByTaskIdAndDefCodeOrderByIdAsc(anyLong(), anyString(), any());
        verify(stagingRows, never()).findByTaskId(anyLong());
    }

    @Test
    void jobDiffRowsUsesStableIdPageAndValidatesRequiredDefCodeAndBoundedSize() {
        JobService jobService = mock(JobService.class);
        ConfigStagingRowRepository stagingRows = mock(ConfigStagingRowRepository.class);
        JobController controller = new JobController(jobService, stagingRows, mock(ExportLaunchService.class),
                mock(ExportFilterSchemaService.class), mock(ExportFilterOptionService.class),
                mock(TaskItemRepository.class));
        Job job = new Job();
        job.setId(3L);
        job.setTaskId(9L);
        when(jobService.findById(3L)).thenReturn(job);
        ConfigStagingRow first = stagingRow(1L);
        ConfigStagingRow second = stagingRow(2L);
        Page<ConfigStagingRow> page = new PageImpl<>(List.of(first, second), PageRequest.of(0, 50), 2);
        when(stagingRows.findByTaskIdAndDefCodeOrderByIdAsc(9L, "SYS_PARAM", PageRequest.of(0, 50)))
                .thenReturn(page);

        ApiResponse<Page<ConfigStagingRow>> response = controller.getDiffRows(3L, "SYS_PARAM", 0, 50);

        assertThat(response.getData().getContent()).containsExactly(first, second);
        verify(stagingRows).findByTaskIdAndDefCodeOrderByIdAsc(9L, "SYS_PARAM", PageRequest.of(0, 50));
        assertThatThrownBy(() -> controller.getDiffRows(3L, "  ", 0, 50))
                .isInstanceOf(com.example.configmgr.common.CodedIllegalArgumentException.class);
        assertThatThrownBy(() -> controller.getDiffRows(3L, "SYS_PARAM", 0, 0))
                .isInstanceOf(com.example.configmgr.common.CodedIllegalArgumentException.class);
    }

    private TaskItem taskItem(String defCode) {
        TaskItem item = new TaskItem();
        item.setTaskId(9L);
        item.setDefCode(defCode);
        return item;
    }

    private ConfigStagingRow stagingRow(long id) {
        ConfigStagingRow row = new ConfigStagingRow();
        row.setId(id);
        row.setTaskId(9L);
        row.setDefCode("SYS_PARAM");
        row.setRowKey("ROW_" + id);
        row.setDataJson("{}");
        return row;
    }
}
