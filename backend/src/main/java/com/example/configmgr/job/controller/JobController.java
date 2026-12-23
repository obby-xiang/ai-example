package com.example.configmgr.job.controller;

import com.example.configmgr.ai.gate.LaunchResult;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaResponse;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.export.filter.TaxUnitOption;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.RequiredArgsConstructor;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class JobController {

    private final JobService jobService;
    private final ConfigStagingRowRepository stagingRowRepository;
    private final ExportLaunchService exportLaunchService;
    private final ExportFilterSchemaService exportFilterSchemaService;
    private final ExportFilterOptionService exportFilterOptionService;
    private final TaskItemRepository taskItemRepository;

    private static final int MAX_DIFF_PAGE_SIZE = 200;

    public record CreateJobRequest(@JsonProperty("jobType") String jobType,
                                   @JsonProperty("input") ExportJobInput input) {
    }

    public record DiffItem(@JsonProperty("defCode") String defCode,
                           @JsonProperty("rowCount") long rowCount) {
    }

    public record DiffSummary(@JsonProperty("items") List<DiffItem> items) {
    }

    @PostMapping("/tasks/{taskId}/jobs")
    public ResponseEntity<ApiResponse<Job>> createJob(@PathVariable Long taskId,
                                                      @RequestBody CreateJobRequest body) {
        if (body == null || body.jobType() == null) {
            throw new IllegalArgumentException("A job type is required");
        }
        Job.JobType jobType = Job.JobType.valueOf(body.jobType());
        if (jobType == Job.JobType.IMPORT) {
            throw new ConflictException(ErrorCodes.JOB_TYPE_RETIRED,
                    "Standalone IMPORT jobs are retired; precheck consumes staging silently");
        }
        if (jobType == Job.JobType.EXPORT) {
            if (body.input() == null) {
                throw new IllegalArgumentException("A complete export input is required");
            }
            if (ObjectUtils.notEqual(taskId, body.input().taskId())) {
                throw new IllegalArgumentException("Export input task does not match the request path");
            }
            LaunchResult launched = this.exportLaunchService.launch(body.input());
            return ResponseEntity.status(201).body(ApiResponse.ok(launched.job()));
        }
        Job job = jobService.createAndStart(taskId, jobType);
        return ResponseEntity.status(201).body(ApiResponse.ok(job));
    }

    @GetMapping("/tasks/{taskId}/export-filter-schema")
    public ApiResponse<ExportFilterSchemaResponse> exportFilterSchema(@PathVariable Long taskId) {
        List<ExportFilterSchemaResponse.Schema> schema = new ArrayList<>();
        List<ExportJobInput.Item> currentValues = new ArrayList<>();
        for (TaskItem item : this.taskItemRepository.findByTaskIdOrderBySortOrder(taskId)) {
            List<ExportFilterDefinition> fields = this.exportFilterSchemaService.schemaFor(item.getDefCode());
            if (CollectionUtils.isNotEmpty(fields)) {
                schema.add(new ExportFilterSchemaResponse.Schema(item.getDefCode(),
                        this.exportFilterSchemaService.displayNameFor(item.getDefCode()),
                        this.exportFilterSchemaService.levelFor(item.getDefCode()), fields));
            }
            currentValues.add(new ExportJobInput.Item(item.getDefCode(), Map.of()));
        }
        String fingerprint = ToolPreflightService.exportFingerprint(taskId, currentValues);
        return ApiResponse.ok(new ExportFilterSchemaResponse(schema, currentValues, 0L, fingerprint));
    }

    @GetMapping("/export-filter-options/tax-units")
    public ApiResponse<List<TaxUnitOption>> taxUnits() {
        return ApiResponse.ok(this.exportFilterOptionService.taxUnits());
    }

    @GetMapping("/export-filter-options")
    public ApiResponse<List<Map<String, String>>> exportFilterOptions(@RequestParam String provider) {
        return ApiResponse.ok(this.exportFilterOptionService.options(provider));
    }

    @GetMapping("/tasks/{taskId}/jobs")
    public ApiResponse<List<Job>> listJobs(@PathVariable Long taskId) {
        return ApiResponse.ok(jobService.findByTaskId(taskId));
    }

    @GetMapping("/jobs/{jobId}")
    public ApiResponse<Job> getJob(@PathVariable Long jobId) {
        return ApiResponse.ok(jobService.findById(jobId));
    }

    /**
     * 取消作业。已终态（COMPLETED/FAILED/CANCELLED）→ 409 JOB_ALREADY_FINAL（ADR-8 W1 边界），
     * 响应体带 {@code code} 供前端按码分支。
     */
    @DeleteMapping("/jobs/{jobId}")
    public ApiResponse<Map<String, Object>> cancelJob(@PathVariable Long jobId) {
        jobService.cancel(jobId, "api");
        return ApiResponse.ok(Map.of("jobId", jobId));
    }

    @GetMapping("/jobs/{jobId}/issues")
    public ApiResponse<Page<ValidationIssue>> getIssues(@PathVariable Long jobId,
                                                        @RequestParam(defaultValue = "0") int page,
                                                        @RequestParam(defaultValue = "50") int size) {
        return ApiResponse.ok(jobService.findIssues(jobId, page, size));
    }

    @GetMapping("/jobs/{jobId}/diff")
    public ApiResponse<DiffSummary> getDiff(@PathVariable Long jobId) {
        Job job = jobService.findById(jobId);
        List<DiffItem> items = new ArrayList<>();
        for (TaskItem item : taskItemRepository.findByTaskIdOrderBySortOrder(job.getTaskId())) {
            long rowCount = stagingRowRepository.countByTaskIdAndDefCode(job.getTaskId(), item.getDefCode());
            items.add(new DiffItem(item.getDefCode(), rowCount));
        }
        return ApiResponse.ok(new DiffSummary(items));
    }

    @GetMapping("/jobs/{jobId}/diff/rows")
    public ApiResponse<Page<ConfigStagingRow>> getDiffRows(@PathVariable Long jobId,
                                                           @RequestParam String defCode,
                                                           @RequestParam(defaultValue = "0") int page,
                                                           @RequestParam(defaultValue = "50") int size) {
        if (StringUtils.isBlank(defCode)) {
            throw new CodedIllegalArgumentException(ErrorCodes.INVALID_PARAM, "defCode is required");
        }
        if (page < 0 || size < 1 || size > MAX_DIFF_PAGE_SIZE) {
            throw new CodedIllegalArgumentException(ErrorCodes.INVALID_PARAM,
                    "page must be >= 0 and size must be between 1 and " + MAX_DIFF_PAGE_SIZE);
        }
        Job job = jobService.findById(jobId);
        return ApiResponse.ok(stagingRowRepository.findByTaskIdAndDefCodeOrderByIdAsc(
                job.getTaskId(), defCode, PageRequest.of(page, size)));
    }
}
