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
import java.util.Optional;
import java.util.Set;

/**
 * 宿主导出的筛选与启动确认表单：在真实启动前挂起确认卡，复用既有确认门与续跑链路。
 *
 * <p>筛选卡与启动卡只在 park 装配下生效；非严格入口不满足条件时静默跳过，严格入口在配置
 * 选择已保存后使用，任何不满足条件都抛出，避免续跑在没有启动卡时继续。
 */
@Slf4j
@Component
public class ExportStartForm extends HostForm {

    public static final String TOOL_CALL_ID_PREFIX = "host-start-export-";

    private final TaskService taskService;

    private final JobService jobService;

    private final ToolPreflightService preflight;

    @Autowired
    public ExportStartForm(RunStore store, RunRegistry registry, ConfirmGate gate, MessageJsonCodec codec,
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
     * 非严格入口：不满足挂起条件时静默返回 {@link ParkResult#NOT_DUE}。
     */
    public ParkResult parkIfDueAtExportResult(String runId, AiContext context, List<Message> history) {
        return parkIfDueAtExportResult(runId, context, history, false, false, null);
    }

    /**
     * 严格路径在配置选择已保存后使用：任何不满足条件都抛出，避免续跑在没有启动卡时继续。
     */
    private ParkResult parkIfDueAtExportResult(String runId, AiContext context, List<Message> history,
                                               boolean definitionSelectionCompleted, boolean strict,
                                               Task preloadedTask) {
        if (runId == null || context == null || history == null || !isParkEnabled()) {
            return ParkResult.NOT_DUE;
        }
        try {
            Long taskId = context.getTaskId();
            Task readyTask = readyLaunchTask(runId, taskId, context, definitionSelectionCompleted, strict,
                    preloadedTask);
            if (readyTask == null) {
                return ParkResult.NOT_DUE;
            }
            List<PendingToolCall> pendings = this.store.pendings(runId);
            if (!definitionSelectionCompleted && !hasContinuationIntent(pendings, taskId)) {
                return ParkResult.NOT_DUE;
            }
            String toolCallId = toolCallId(runId, taskId);
            Optional<ParkResult> existing = existingLaunchResult(runId, taskId, pendings, toolCallId, strict);
            if (existing.isPresent()) {
                return existing.get();
            }
            return prepareLaunch(runId, taskId, toolCallId, context, definitionSelectionCompleted, strict,
                    readyTask)
                    .map(pending -> park(runId, history, pending))
                    .orElse(ParkResult.NOT_DUE);
        } catch (RunContextRefresher.ExportFilterDraftWriteException ex) {
            return handleDraftWriteFailure(runId, ex, strict);
        } catch (RuntimeException ex) {
            log.warn("host start_export confirmation was not parked (continue on existing path) runId={}", runId, ex);
            if (strict) {
                throw ex;
            }
            return ParkResult.NOT_DUE;
        }
    }

    private Task readyLaunchTask(String runId, Long taskId, AiContext context,
                                 boolean definitionSelectionCompleted, boolean strict, Task preloadedTask) {
        if (taskId == null || this.taskService == null || this.preflight == null) {
            if (strict) {
                throw new IllegalStateException("Export launch dependencies are unavailable runId=" + runId);
            }
            return null;
        }
        if (RunContextRefresher.hasExportFilterDraftWriteFailure(context)) {
            log.warn("export filter draft write failed; no empty launch confirmation parked runId={} taskId={}", runId, taskId);
            if (strict) {
                throw new IllegalStateException("Export filter draft write failed runId=" + runId
                        + " taskId=" + taskId);
            }
            return null;
        }
        Task task = preloadedTask == null ? this.taskService.findById(taskId) : preloadedTask;
        if (!isExportReady(task, definitionSelectionCompleted)) {
            if (strict) {
                throw new IllegalStateException("Task is not ready for export launch confirmation runId=" + runId
                        + " taskId=" + taskId);
            }
            return null;
        }
        return task;
    }

    private Optional<ParkResult> existingLaunchResult(String runId, long taskId, List<PendingToolCall> pendings,
                                                      String toolCallId, boolean strict) {
        if (strict) {
            // 严格路径只复用“精确宿主身份 + 当前可接受的待决/批准”条目；其余旧卡一律失败，
            // 不得按同 id/同 taskId 猜测成幂等成功。
            if (reusableHostLaunch(pendings, runId, toolCallId) != null) {
                return Optional.of(ParkResult.PARKED);
            }
            if (hasConflictingStartExport(pendings, taskId, toolCallId)) {
                throw new IllegalStateException("Existing start_export entry cannot be reused as the host launch card runId="
                        + runId + " taskId=" + taskId);
            }
            return Optional.empty();
        }
        return hasStartExport(pendings, taskId, toolCallId) ? Optional.of(ParkResult.NOT_DUE) : Optional.empty();
    }

    private Optional<PendingToolCall> prepareLaunch(String runId, long taskId, String toolCallId, AiContext context,
                                                    boolean definitionSelectionCompleted, boolean strict,
                                                    Task readyTask) {
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null) {
            log.warn("export launch snapshot missing; no confirmation parked runId={} taskId={}", runId, taskId);
            if (strict) {
                throw new IllegalStateException("Run snapshot missing while preparing export launch runId=" + runId);
            }
            return Optional.empty();
        }
        if (hasIssued(runId, toolCallId)
                || MapUtils.isNotEmpty(ObjectUtils.getIfNull(this.store.ledgerFor(runId, toolCallId), Map.<String, Object>of()))
                || hasJobConflict(readyTask)) {
            return Optional.empty();
        }
        ToolPreflightService.SchemaSnapshotContext schemaContext = this.preflight.newSchemaSnapshotContext();
        String arguments = schemaContext == null
                ? this.preflight.prepareExport(snapshot.getSessionId(), runId,
                exportArguments(taskId), context, readyTask)
                : this.preflight.prepareExport(snapshot.getSessionId(), runId,
                exportArguments(taskId), context, schemaContext, readyTask);
        ToolPreflightService.ExportStepPolicy policy = definitionSelectionCompleted
                ? ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION
                : ToolPreflightService.ExportStepPolicy.EXPORT_ONLY;
        ToolPreflightService.PreflightReport report = schemaContext == null
                ? this.preflight.inspect(AiToolNames.START_EXPORT, arguments, context, policy, readyTask)
                : this.preflight.inspect(AiToolNames.START_EXPORT, arguments, context, policy, schemaContext,
                readyTask);
        if (!report.pass()) {
            log.info("host start_export preflight failed; no confirmation parked runId={} taskId={} codes={}", runId, taskId,
                    report.failures().stream().map(ToolPreflightService.PreflightReport.Check::code).toList());
            if (strict) {
                throw new IllegalStateException("Export launch preflight failed runId=" + runId
                        + " taskId=" + taskId);
            }
            return Optional.empty();
        }
        RunSnapshot persisted = this.store.get(runId);
        if (persisted != null) {
            persisted.setContext(context.toMap());
            this.store.save(persisted);
        }
        return Optional.of(confirm(toolCallId, arguments, report));
    }

    private ParkResult handleDraftWriteFailure(String runId, RunContextRefresher.ExportFilterDraftWriteException ex,
                                               boolean strict) {
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot != null) {
            snapshot.setContext(ex.context().toMap());
            this.store.save(snapshot);
        }
        log.warn("export filter draft write failed; blocked context saved and no launch confirmation parked runId={}", runId, ex);
        if (strict) {
            throw ex;
        }
        return ParkResult.NOT_DUE;
    }

    /**
     * 启动卡预检入参：taskId 按十进制字符串写入，与 {@link AiJsonUtils} 的 Long 序列化口径一致。
     */
    private static String exportArguments(long taskId) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(Map.of("taskId", taskId));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize export task arguments", ex);
        }
    }

    private ParkResult park(String runId, List<Message> history, PendingToolCall pending) {
        try {
            return shouldPark(runId, history, pending) ? ParkResult.PARKED : ParkResult.PARK_FAILED;
        } catch (RuntimeException ex) {
            log.warn("host start_export park threw; resume must not hand off runId={} toolCallId={}", runId,
                    pending.getToolCallId(), ex);
            return ParkResult.PARK_FAILED;
        }
    }

    /**
     * 用户提交的配置选择：直接写 {@link TaskService#selectDefs}，保存成功后才生成筛选启动卡。
     * 保存失败（含终态/非法编码）不生成筛选卡，保留用户可重新选择的路径。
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
            log.warn("definition selection save failed; resume must not hand off runId={} taskId={}", runId, taskId, ex);
            throw ex;
        }
        if (selected == null) {
            throw new IllegalStateException("Definition selection save returned no task runId=" + runId
                    + " taskId=" + taskId);
        }
        List<String> savedCodes = selected.getItems().stream().map(item -> item.getDefCode()).toList();
        context.setTaskType(selected.getType().name());
        context.setStep(selected.getCurrentStep());
        context.setTaskStatus(selected.getStatus().name());
        Map<String, Object> extra = ObjectUtils.getIfNull(context.getExtra(), LinkedHashMap::new);
        // 选择已持久化：续接候选与“预填覆盖”标记到此结束，后续以任务选择为权威；
        // 创建条件保留到 prepareExport 成功写入 draft 后再清理。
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
        // 作业尚未创建：任务保持 SELECT_DEFS，由 JobService 在真实启动后再写 EXPORT。
        AiContext selectContext = AiContext.of(context.getPage(), selected.getType().name(),
                selected.getCurrentStep(), selected.getId(), selected.getStatus().name(), context.getExtra());
        ParkResult result = parkIfDueAtExportResult(runId, selectContext, history, true, true, selected);
        if (result != ParkResult.PARKED) {
            throw new IllegalStateException("Export launch confirmation was not parked after definition save runId="
                    + runId + " taskId=" + taskId + " result=" + result);
        }
        Map<String, Object> parkedExtra = context.getExtra();
        if (parkedExtra != null) {
            parkedExtra.remove(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
        }
        return ParkResult.PARKED;
    }

    private static boolean isSameCodes(Task task, List<String> submitted) {
        Set<String> current = new LinkedHashSet<>();
        task.getItems().forEach(item -> current.add(item.getDefCode()));
        return current.equals(new LinkedHashSet<>(submitted));
    }

    /**
     * 宿主身份：只有服务端 RunStore 中精确匹配本次 run/task 的 {@code host-start-export-<run>-<task>}
     * 确认条目，才允许 SELECT_DEFS 步骤下的窄放行；前缀相近或仅任务号相同都不算。
     *
     * <p>权威条目必须用 {@link RunStore#pending(String, String)} 按精确 toolCallId 读取；读回后
     * 完整核验 stored 自身的 id/name/kind/arguments.taskId，并与此处传入的目标逐项一致。
     * 批准后执行复核仍走同一判据（不因 status=APPROVED 放宽）。
     */
    public static boolean isHostLaunchPending(RunStore store, String runId, PendingToolCall pending) {
        return hostLaunchEntry(store, runId, pending) != null;
    }

    /**
     * 宿主启动卡的批准执行身份：精确身份成立，且服务端存储条目本身是 {@code APPROVED}。
     *
     * <p>只认存储条目的状态：调用方传入的副本可能被伪造或已过期，不能作为执行授权依据。
     */
    public static boolean isHostLaunchApproved(RunStore store, String runId, PendingToolCall pending) {
        PendingToolCall stored = hostLaunchEntry(store, runId, pending);
        return stored != null && PendingToolCall.APPROVED.equals(stored.getStatus());
    }

    /**
     * 精确读取并核验宿主启动卡；返回服务端存储条目，身份不成立返回 {@code null}。
     */
    private static PendingToolCall hostLaunchEntry(RunStore store, String runId, PendingToolCall pending) {
        if (store == null || StringUtils.isBlank(runId) || pending == null
                || !pending.isHostIssued()
                || !AiToolNames.START_EXPORT.equals(pending.getName())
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
        if (stored == null
                || !stored.isHostIssued()
                || ObjectUtils.notEqual(expected, stored.getToolCallId())
                || !AiToolNames.START_EXPORT.equals(stored.getName())
                || !PendingToolCall.KIND_CONFIRM.equals(stored.getKind())) {
            return null;
        }
        JsonNode storedArguments = parseJson(stored.getArguments());
        Long storedTaskId = JsonValues.longValueExact(
                storedArguments == null ? null : storedArguments.get("taskId"));
        return storedTaskId != null && storedTaskId.equals(taskId) ? stored : null;
    }

    /**
     * 严格路径的可复用宿主启动卡：精确身份 + 未执行 + {@code PENDING}/{@code APPROVED}，
     * 且结局不是已成功/已拒绝/已失败。
     */
    private PendingToolCall reusableHostLaunch(List<PendingToolCall> pendings, String runId, String toolCallId) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(pendings, List.<PendingToolCall>of())) {
            if (pending == null || ObjectUtils.notEqual(toolCallId, pending.getToolCallId())) {
                continue;
            }
            PendingToolCall stored = hostLaunchEntry(this.store, runId, pending);
            if (stored != null && isAcceptableHostLaunchState(pending) && isAcceptableHostLaunchState(stored)) {
                return stored;
            }
        }
        return null;
    }

    private static boolean isAcceptableHostLaunchState(PendingToolCall pending) {
        if (pending.isExecuted()
                || !(PendingToolCall.PENDING.equals(pending.getStatus())
                || PendingToolCall.APPROVED.equals(pending.getStatus()))) {
            return false;
        }
        ToolOutcome outcome = pending.effectiveOutcome();
        return outcome != ToolOutcome.OK && outcome != ToolOutcome.REJECTED && outcome != ToolOutcome.FAILED;
    }

    /**
     * 严格路径下是否存在无法安全复用的旧 {@code start_export}：同 id（含缺 taskId / 错 taskId）
     * 或同任务但不同 id 都算冲突。
     */
    private static boolean hasConflictingStartExport(List<PendingToolCall> pendings, long taskId,
                                                     String toolCallId) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(pendings, List.<PendingToolCall>of())) {
            if (pending == null || !AiToolNames.START_EXPORT.equals(pending.getName())) {
                continue;
            }
            JsonNode arguments = parseJson(pending.getArguments());
            Long requestedTaskId = JsonValues.longValueExact(arguments == null ? null : arguments.get("taskId"));
            if (toolCallId.equals(pending.getToolCallId())
                    || (requestedTaskId != null && requestedTaskId.equals(taskId))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExportReady(Task task, boolean definitionSelectionCompleted) {
        if (task == null || task.getType() != Task.TaskType.EXPORT || CollectionUtils.isEmpty(task.getItems())) {
            return false;
        }
        if (TaskSteps.isExportExecutionStep(task.getCurrentStep())) {
            return true;
        }
        return definitionSelectionCompleted && TaskSteps.SELECT_DEFS.equals(task.getCurrentStep());
    }

    public static boolean hasContinuationIntent(List<PendingToolCall> pendings, Long taskId) {
        PendingToolCall created = DefinitionSelectionForm.settledCreateTask(pendings);
        return created != null && taskId != null && taskId.equals(created.getCreatedTaskId())
                && RunContextRefresher.isOpenWizard(created.getArguments());
    }

    private static boolean hasStartExport(List<PendingToolCall> pendings, Long taskId, String toolCallId) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(pendings, List.<PendingToolCall>of())) {
            if (pending == null || !AiToolNames.START_EXPORT.equals(pending.getName())) {
                continue;
            }
            JsonNode arguments = parseJson(pending.getArguments());
            Long requestedTaskId = JsonValues.longValueExact(arguments == null ? null : arguments.get("taskId"));
            if (toolCallId.equals(pending.getToolCallId()) || requestedTaskId == null || taskId.equals(requestedTaskId)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasJobConflict(Task task) {
        return this.jobService == null || this.jobService.finalizedConflict(task, Job.JobType.EXPORT) != null
                || this.jobService.inFlightConflict(task.getId(), Job.JobType.EXPORT) != null;
    }

    private static PendingToolCall confirm(String toolCallId, String arguments,
                                           ToolPreflightService.PreflightReport report) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(AiToolNames.START_EXPORT);
        pending.setType("function");
        pending.setArguments(arguments);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setTranscriptReasoningVisible(false);
        pending.setPreflight(report.asMap());
        return pending;
    }
}
