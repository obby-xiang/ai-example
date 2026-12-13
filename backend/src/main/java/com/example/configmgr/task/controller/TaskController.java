package com.example.configmgr.task.controller;

import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSseService;
import lombok.RequiredArgsConstructor;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/tasks")
@RequiredArgsConstructor
public class TaskController {

    private final TaskService taskService;
    private final TaskSseService taskSseService;
    private final JobRepository jobRepository;
    private final TaskFileRepository taskFileRepository;

    /**
     * 历史任务列表：类型/状态/关键词筛选 + 分页，每条附带配置项数、文件数与最新作业进度。
     *
     * <p>关键词的 LIKE 通配符转义在 {@link TaskService#search}（Q16②）。
     */
    @GetMapping
    public ApiResponse<Page<TaskSummary>> list(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {
        Task.TaskType tt = StringUtils.isBlank(type) ? null : taskTypeOf(type);
        Task.TaskStatus st = StringUtils.isBlank(status) ? null : taskStatusOf(status);
        Page<Task> result = taskService.search(tt, st, keyword, PageRequest.of(page, size));
        return ApiResponse.ok(result.map(this::toSummary));
    }

    /**
     * 任务详情概览：任务 + 全部作业 + 文件。
     */
    @GetMapping("/{id}/overview")
    public ApiResponse<Map<String, Object>> overview(@PathVariable Long id) {
        Task task = taskService.findById(id);
        List<Job> jobs = jobRepository.findByTaskIdOrderByCreatedAtDescIdDesc(id);
        List<TaskFile> files = taskFileRepository.findByTaskId(id);
        return ApiResponse.ok(Map.of("task", task, "jobs", jobs, "files", files));
    }

    private TaskSummary toSummary(Task task) {
        List<Job> jobs = jobRepository.findByTaskIdOrderByCreatedAtDescIdDesc(task.getId());
        Job latest = CollectionUtils.isEmpty(jobs) ? null : jobs.getFirst();
        int fileCount = CollectionUtils.size(taskFileRepository.findByTaskId(task.getId()));
        return new TaskSummary(task,
                CollectionUtils.size(task.getItems()),
                fileCount, latest);
    }

    @PostMapping
    public ResponseEntity<ApiResponse<Task>> create(@RequestBody Map<String, String> body) {
        if (body == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.TASK_TYPE_INVALID,
                    "Task type must be EXPORT or IMPORT");
        }
        String rawType = body.get("type");
        if (StringUtils.isBlank(rawType)) {
            throw new CodedIllegalArgumentException(ErrorCodes.TASK_TYPE_INVALID,
                    "Task type must be EXPORT or IMPORT");
        }
        Task.TaskType type = taskTypeOf(rawType);
        String title;
        if (body.containsKey("title")) {
            title = body.get("title");
            if (StringUtils.isBlank(title)) {
                throw new CodedIllegalArgumentException(ErrorCodes.TASK_TITLE_EMPTY,
                        "Task title must not be blank");
            }
        } else {
            title = type == Task.TaskType.EXPORT ? "导出任务" : "导入任务";
        }
        Task task = taskService.create(type, title);
        return ResponseEntity.status(201).body(ApiResponse.ok(task));
    }

    private static Task.TaskType taskTypeOf(String raw) {
        String normalized = StringUtils.trimToNull(raw);
        if (normalized == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.TASK_TYPE_INVALID,
                    "Task type must be EXPORT or IMPORT");
        }
        try {
            return Task.TaskType.valueOf(StringUtils.upperCase(normalized, Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new CodedIllegalArgumentException(ErrorCodes.TASK_TYPE_INVALID,
                    "Task type must be EXPORT or IMPORT: " + raw, ex);
        }
    }

    private static Task.TaskStatus taskStatusOf(String raw) {
        String normalized = StringUtils.trimToNull(raw);
        if (normalized == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "Task status must not be blank");
        }
        try {
            return Task.TaskStatus.valueOf(StringUtils.upperCase(normalized, Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "Unknown task status: " + raw, ex);
        }
    }

    @GetMapping("/{id}")
    public ApiResponse<Task> get(@PathVariable Long id) {
        return ApiResponse.ok(taskService.findById(id));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<?> delete(@PathVariable Long id,
                                 @RequestParam(required = false) List<Long> expectedJobIds) {
        ParsedExpectedJobIds expected = parseExpectedJobIds(expectedJobIds);
        taskService.delete(id, expected.isSpecified() ? expected.jobIds() : null);
        return ApiResponse.ok();
    }

    /**
     * 解析期望作业集合：返回值显式区分“是否指定”，且内部集合永不为 null。
     * 未传参 = {@code isSpecified=false}；显式空值（如 {@code ?expectedJobIds=}）= {@code isSpecified=true} + 空集合。
     */
    private static ParsedExpectedJobIds parseExpectedJobIds(List<Long> rawJobIds) {
        if (rawJobIds == null) {
            return new ParsedExpectedJobIds(false, Set.of());
        }
        Set<Long> expectedJobIds = new LinkedHashSet<>();
        if (CollectionUtils.size(rawJobIds) == 1 && rawJobIds.getFirst() == null) {
            return new ParsedExpectedJobIds(true, expectedJobIds);
        }
        for (Long jobId : rawJobIds) {
            if (jobId == null || !expectedJobIds.add(jobId)) {
                throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                        "expectedJobIds must not contain null or duplicate job IDs");
            }
        }
        return new ParsedExpectedJobIds(true, expectedJobIds);
    }

    /**
     * 期望作业集合的解析结果；{@code isSpecified} 表示是否显式传参，集合组件始终非 null。
     */
    private record ParsedExpectedJobIds(boolean isSpecified, Set<Long> jobIds) {
    }

    @PostMapping("/{id}/select-defs")
    public ApiResponse<Task> selectDefs(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        if (body == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "defCodes must be a list of non-blank strings");
        }
        Object rawCodes = body.get("defCodes");
        List<String> codes = new ArrayList<>();
        if (rawCodes != null) {
            if (!(rawCodes instanceof List<?> rawList)) {
                throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                        "defCodes must be a list of non-blank strings");
            }
            for (Object item : rawList) {
                if (!(item instanceof String code) || StringUtils.isBlank(code)) {
                    throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                            "defCodes must be a list of non-blank strings");
                }
                codes.add(code);
            }
        }
        return ApiResponse.ok(taskService.selectDefs(id, codes));
    }

    @PutMapping("/{id}/step")
    public ApiResponse<Task> goToStep(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return ApiResponse.ok(taskService.goToStep(id, body.get("step")));
    }

    @PutMapping("/{id}/import-mode")
    public ApiResponse<Task> setImportMode(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return ApiResponse.ok(taskService.setImportMode(id, body.get("mode")));
    }

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter taskEvents(@PathVariable Long id) {
        taskService.findById(id);
        return taskSseService.subscribe(id);
    }

    @GetMapping("/{id}/files")
    public ApiResponse<List<TaskFile>> files(@PathVariable Long id) {
        return ApiResponse.ok(taskService.getFiles(id));
    }
}
