package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 导入准备卡：选择保存后在 UPLOAD 步骤挂起宿主 {@code start_precheck} 确认卡（KIND_CONFIRM）。
 *
 * <p>它不是模型工具：不进入工具注册表与模型披露，复用既有确认门、精确宿主身份核验、
 * 户提交走同一个 toolCallId 的既有 decision 通路。提交后由作业域原子创建并启动 PRECHECK。
 */
@Slf4j
@Component
public class ImportPrepareForm extends HostForm {

    public static final String TOOL_CALL_ID_PREFIX = "host-start-precheck-";

    private static final String IMPORT_PAGE = "import";

    private final TaskService taskService;

    private final JobService jobService;

    private final ToolPreflightService preflight;

    @Autowired
    public ImportPrepareForm(RunStore store, RunRegistry registry, ConfirmGate gate, MessageJsonCodec codec,
                             AiProperties properties, TaskService taskService, JobService jobService,
                             ToolPreflightService preflight) {
        super(store, registry, gate, codec, properties);
        this.taskService = taskService;
        this.jobService = jobService;
        this.preflight = preflight;
    }

    public enum ParkResult {
        NOT_DUE, PARKED, PARK_FAILED
    }

    public static String toolCallId(String runId, long taskId) {
        return TOOL_CALL_ID_PREFIX + (runId == null ? "" : runId + "-") + taskId;
    }

    /**
     * 非严格入口：UPLOAD 步骤且选择已持久化时，挂起宿主 {@code start_precheck} 确认卡。
     */
    public ParkResult parkIfDueAtUpload(String runId, AiContext context, List<Message> history) {
        return parkIfDue(runId, context, history, false, false, null);
    }

    /**
     * 选择刚提交保存后：任何不满足条件都抛出，避免续跑在没有准备卡时继续。
     */
    public ParkResult parkAfterSubmittedSelection(String runId, AiContext context, List<String> defCodes,
                                                  List<Message> history) {
        if (runId == null || context == null || history == null || !isParkEnabled() || context.getTaskId() == null
                || this.taskService == null || CollectionUtils.isEmpty(defCodes)) {
            return ParkResult.NOT_DUE;
        }
        Long taskId = context.getTaskId();
        Task current = this.taskService.findById(taskId);
        boolean alreadySaved = current != null && TaskSlotResolver.hasPersistedSelection(current)
                && isSameCodes(current, defCodes);
        Task selected;
        try {
            selected = alreadySaved ? current : this.taskService.selectDefs(taskId, defCodes);
        } catch (RuntimeException ex) {
            log.warn("import definition selection save failed; resume must not hand off runId={} taskId={}", runId, taskId, ex);
            throw ex;
        }
        if (selected == null) {
            throw new IllegalStateException("Import definition selection save returned no task runId=" + runId
                    + " taskId=" + taskId);
        }
        List<String> savedCodes = selected.getItems().stream().map(item -> item.getDefCode()).toList();
        context.setTaskType(selected.getType().name());
        context.setStep(selected.getCurrentStep());
        context.setTaskStatus(selected.getStatus().name());
        Map<String, Object> extra = ObjectUtils.getIfNull(context.getExtra(), LinkedHashMap::new);
        extra.remove(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES);
        extra.remove(RunContextRefresher.EXTRA_CREATE_TASK_TASK_ID);
        extra.remove(RunContextRefresher.EXTRA_CREATE_TASK_RUN_ID);
        extra.remove(RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE);
        extra.put(TaskSlots.EXTRA_KEY,
                new TaskSlots(selected.getType().name(), savedCodes, false, true).toMap());
        context.setExtra(extra);
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot != null) {
            snapshot.setContext(context.toMap());
            this.store.save(snapshot);
        }
        AiContext uploadContext = AiContext.of(context.getPage(), selected.getType().name(),
                selected.getCurrentStep(), selected.getId(), selected.getStatus().name(), context.getExtra());
        ParkResult result;
        try {
            result = parkIfDue(runId, uploadContext, history, true, true, selected);
        } catch (RuntimeException ex) {
            log.warn("import precheck confirmation was not parked after definition save runId={} taskId={}", runId,
                    taskId, ex);
            return ParkResult.PARK_FAILED;
        }
        if (result != ParkResult.PARKED) {
            log.warn("import precheck confirmation was not parked after definition save runId={} taskId={} result={}",
                    runId, taskId, result);
            return ParkResult.PARK_FAILED;
        }
        return ParkResult.PARKED;
    }

    private ParkResult parkIfDue(String runId, AiContext context, List<Message> history,
                                 boolean selectionCompleted, boolean strict, Task preloadedTask) {
        if (runId == null || context == null || history == null || !isParkEnabled()) {
            return ParkResult.NOT_DUE;
        }
        try {
            Long taskId = context.getTaskId();
            Task readyTask = readyUploadTask(runId, taskId, context, selectionCompleted, strict, preloadedTask);
            if (readyTask == null) {
                return ParkResult.NOT_DUE;
            }
            String toolCallId = toolCallId(runId, taskId);
            ParkResult persisted = persistedParkResult(runId, toolCallId);
            if (persisted != null) {
                return persisted;
            }
            List<PendingToolCall> pendings = this.store.pendings(runId);
            if (hasIssued(runId, toolCallId)
                    || MapUtils.isNotEmpty(ObjectUtils.getIfNull(this.store.ledgerFor(runId, toolCallId),
                    Map.<String, Object>of()))
                    || hasJobConflict(taskId, readyTask)) {
                return ParkResult.NOT_DUE;
            }
            if (strict && hasConflictingPrecheck(pendings, taskId, toolCallId)) {
                throw new IllegalStateException("Existing start_precheck entry cannot be reused runId=" + runId
                        + " taskId=" + taskId);
            }
            String arguments = arguments(taskId);
            ToolPreflightService.PreflightReport report = this.preflight.inspectStartPrecheckPreparation(
                    arguments, context);
            if (!report.pass()) {
                log.info("host start_precheck preflight failed; no confirmation parked runId={} taskId={} codes={}",
                        runId, taskId, report.failures().stream().map(ToolPreflightService.PreflightReport.Check::code)
                                .toList());
                if (strict) {
                    throw new IllegalStateException("Import precheck preflight failed runId=" + runId
                            + " taskId=" + taskId);
                }
                return ParkResult.NOT_DUE;
            }
            return park(runId, history, confirm(toolCallId, arguments, report));
        } catch (RuntimeException ex) {
            log.warn("host start_precheck confirmation was not parked runId={}", runId, ex);
            if (strict) {
                throw ex;
            }
            return ParkResult.NOT_DUE;
        }
    }

    /**
     * 是否已有持久化的挂起失败终态（{@code BLOCKED + failed + HOST_FORM_PARK_FAILED}）或条目状态不可核验。
     *
     * <p>续跑侧用于"挂起写失败后快照没有 inFlight、也不是新的 start_review 批次"的手动重试：
     * 即使本次不满足重新挂卡条件（任务已终态/无新批次），也必须按 {@code PARK_FAILED} 失败关闭，
     * 不得回落成交棒模型。
     */
    public boolean persistedParkFailed(String runId, AiContext context) {
        if (runId == null || context == null || context.getTaskId() == null || context.getTaskId() <= 0L
                || !isParkEnabled()) {
            return false;
        }
        return persistedParkResult(runId, toolCallId(runId, context.getTaskId())) == ParkResult.PARK_FAILED;
    }

    /**
     * 已持久化的宿主准备卡条目：本 {@code toolCallId} 已经收敛成
     * {@code BLOCKED + failed + HOST_FORM_PARK_FAILED} 时稳定返回 {@code PARK_FAILED}，
     * 让续跑在 {@code hasIssued} 短路之前就识别失败（不得回落成 {@code NOT_DUE} 再交棒模型）。
     *
     * @return {@code null} = 无该条目（按正常判据继续）；{@code NOT_DUE} = 已挂起/已发起的宿主条目；
     * {@code PARK_FAILED} = 已持久化的挂起失败或状态不可核验（失败关闭）
     */
    private ParkResult persistedParkResult(String runId, String toolCallId) {
        PendingToolCall pending;
        try {
            pending = this.store.pending(runId, toolCallId);
        } catch (RuntimeException ex) {
            log.warn("host start_precheck persisted pending read failed runId={} toolCallId={} (treating as failed closed)",
                    runId, toolCallId, ex);
            return ParkResult.PARK_FAILED;
        }
        if (pending == null) {
            return null;
        }
        if (isParkFailedPending(pending)) {
            return ParkResult.PARK_FAILED;
        }
        if (pending.isHostIssued()) {
            return ParkResult.NOT_DUE;
        }
        log.warn("host start_precheck persisted pending state unverifiable runId={} toolCallId={} (treating as failed closed)",
                runId, toolCallId);
        return ParkResult.PARK_FAILED;
    }

    static boolean isParkFailedPending(PendingToolCall pending) {
        return PendingToolCall.BLOCKED.equals(pending.getStatus())
                && pending.effectiveOutcome() == ToolOutcome.FAILED
                && "HOST_FORM_PARK_FAILED".equals(pending.getCode());
    }

    private Task readyUploadTask(String runId, Long taskId, AiContext context,
                                 boolean selectionCompleted, boolean strict, Task preloadedTask) {
        if (taskId == null || this.taskService == null || this.preflight == null) {
            if (strict) {
                throw new IllegalStateException("Import precheck dependencies are unavailable runId=" + runId);
            }
            return null;
        }
        if (!IMPORT_PAGE.equals(context.getPage()) || !TaskSteps.UPLOAD.equals(context.getStep())) {
            return null;
        }
        if (Boolean.TRUE.equals(ObjectUtils.getIfNull(context.getExtra(), Map.<String, Object>of())
                .get(RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE))) {
            return null;
        }
        Task task = preloadedTask == null ? this.taskService.findById(taskId) : preloadedTask;
        boolean ready = task != null && task.getType() == Task.TaskType.IMPORT
                && TaskSteps.UPLOAD.equals(task.getCurrentStep())
                && CollectionUtils.isNotEmpty(task.getItems())
                && TaskSlotResolver.isSelectionInitialized(task);
        if (!ready && strict) {
            throw new IllegalStateException("Task is not ready for precheck confirmation runId=" + runId
                    + " taskId=" + taskId);
        }
        return ready ? task : null;
    }

    private static boolean isSameCodes(Task task, List<String> submitted) {
        Set<String> current = new LinkedHashSet<>();
        task.getItems().forEach(item -> current.add(item.getDefCode()));
        return current.equals(new LinkedHashSet<>(submitted));
    }

    private static String arguments(long taskId) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(Map.of("taskId", taskId));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize import precheck arguments", ex);
        }
    }

    private ParkResult park(String runId, List<Message> history, PendingToolCall pending) {
        try {
            return shouldPark(runId, history, pending) ? ParkResult.PARKED : ParkResult.PARK_FAILED;
        } catch (RuntimeException ex) {
            log.warn("host start_precheck park threw; resume must not hand off runId={} toolCallId={}", runId,
                    pending.getToolCallId(), ex);
            return ParkResult.PARK_FAILED;
        }
    }

    /**
     * 精确核验宿主 {@code start_precheck} 确认卡身份（服务端存储条目为准）。
     */
    public static boolean isHostPrecheckPending(RunStore store, String runId, PendingToolCall pending) {
        return hostPrecheckEntry(store, runId, pending) != null;
    }

    public static boolean isHostPrecheckApproved(RunStore store, String runId, PendingToolCall pending) {
        PendingToolCall stored = hostPrecheckEntry(store, runId, pending);
        return stored != null && PendingToolCall.APPROVED.equals(stored.getStatus());
    }

    private static PendingToolCall hostPrecheckEntry(RunStore store, String runId, PendingToolCall pending) {
        if (store == null || StringUtils.isBlank(runId) || pending == null
                || !pending.isHostIssued()
                || !AiToolNames.START_PRECHECK.equals(pending.getName())
                || !PendingToolCall.KIND_CONFIRM.equals(pending.getKind())) {
            return null;
        }
        JsonNode arguments = parseJson(pending.getArguments());
        Long taskId = JsonValues.longValueExact(arguments == null ? null : arguments.get("taskId"));
        if (taskId == null) {
            return null;
        }
        String expected = toolCallId(runId, taskId);
        if (ObjectUtils.notEqual(expected, pending.getToolCallId())) {
            return null;
        }
        PendingToolCall stored = store.pending(runId, expected);
        if (stored == null || !stored.isHostIssued()
                || ObjectUtils.notEqual(expected, stored.getToolCallId())
                || !AiToolNames.START_PRECHECK.equals(stored.getName())
                || !PendingToolCall.KIND_CONFIRM.equals(stored.getKind())) {
            return null;
        }
        JsonNode storedArguments = parseJson(stored.getArguments());
        Long storedTaskId = JsonValues.longValueExact(storedArguments == null ? null
                : storedArguments.get("taskId"));
        return storedTaskId != null && storedTaskId.equals(taskId) ? stored : null;
    }

    private static boolean hasConflictingPrecheck(List<PendingToolCall> pendings, long taskId, String toolCallId) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(pendings, List.<PendingToolCall>of())) {
            if (pending == null || !AiToolNames.START_PRECHECK.equals(pending.getName())) {
                continue;
            }
            JsonNode arguments = parseJson(pending.getArguments());
            Long requestedTaskId = JsonValues.longValueExact(arguments == null ? null : arguments.get("taskId"));
            if (toolCallId.equals(pending.getToolCallId())
                    || (requestedTaskId != null && requestedTaskId.equals(taskId))) {
                if (pending.isExecuted() || pending.effectiveOutcome() == ToolOutcome.OK
                        || pending.effectiveOutcome() == ToolOutcome.REJECTED
                        || pending.effectiveOutcome() == ToolOutcome.FAILED) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    private boolean hasJobConflict(Long taskId, Task task) {
        if (this.jobService == null) {
            return true;
        }
        return this.jobService.finalizedConflict(task, Job.JobType.PRECHECK) != null
                || this.jobService.inFlightConflict(taskId, Job.JobType.PRECHECK) != null
                || this.jobService.runnerConflict(taskId) != null;
    }

    private static PendingToolCall confirm(String toolCallId, String arguments,
                                           ToolPreflightService.PreflightReport report) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(AiToolNames.START_PRECHECK);
        pending.setType("function");
        pending.setArguments(arguments);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setTranscriptReasoningVisible(false);
        pending.setPreflight(report.asMap());
        return pending;
    }
}
