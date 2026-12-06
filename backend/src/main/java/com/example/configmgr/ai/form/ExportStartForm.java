package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.RunContextRefresher;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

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

    public ParkResult parkIfDueAtExportResult(String runId, AiContext context, List<Message> history) {
        return parkIfDueAtExportResult(runId, context, history, false);
    }

    private ParkResult parkIfDueAtExportResult(String runId, AiContext context, List<Message> history,
                                               boolean definitionSelectionCompleted) {
        if (runId == null || context == null || history == null || !isParkEnabled()) {
            return ParkResult.NOT_DUE;
        }
        try {
            Long taskId = context.getTaskId();
            if (taskId == null || this.taskService == null || this.preflight == null) {
                return ParkResult.NOT_DUE;
            }
            if (RunContextRefresher.hasExportFilterDraftWriteFailure(context)) {
                log.warn("export filter draft write failed; no empty launch confirmation parked runId={} taskId={}", runId, taskId);
                return ParkResult.NOT_DUE;
            }
            Task task = this.taskService.findById(taskId);
            if (!isExportReady(task, definitionSelectionCompleted)) {
                return ParkResult.NOT_DUE;
            }
            List<PendingToolCall> pendings = this.store.pendings(runId);
            if (!definitionSelectionCompleted && !hasContinuationIntent(pendings, taskId)) {
                return ParkResult.NOT_DUE;
            }
            String toolCallId = toolCallId(runId, taskId);
            if (hasStartExport(pendings, taskId, toolCallId) || hasIssued(runId, toolCallId)
                    || !ObjectUtils.defaultIfNull(this.store.ledgerFor(runId, toolCallId), Map.<String, Object>of()).isEmpty()
                    || hasJobConflict(taskId)) {
                return ParkResult.NOT_DUE;
            }
            String arguments = this.preflight.prepareExport(this.store.get(runId).getSessionId(), runId,
                    "{\"taskId\":\"" + taskId + "\"}", context);
            ToolPreflightService.ExportStepPolicy policy = definitionSelectionCompleted
                    ? ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION
                    : ToolPreflightService.ExportStepPolicy.EXPORT_ONLY;
            ToolPreflightService.PreflightReport report = this.preflight.inspect(AiToolNames.START_EXPORT, arguments,
                    context, policy);
            if (!report.pass()) {
                log.info("host start_export preflight failed; no confirmation parked runId={} taskId={} codes={}", runId, taskId,
                        report.failures().stream().map(ToolPreflightService.PreflightReport.Check::code).toList());
                return ParkResult.NOT_DUE;
            }
            return park(runId, history, confirm(toolCallId, arguments, report));
        } catch (RunContextRefresher.ExportFilterDraftWriteException ex) {
            RunSnapshot snapshot = this.store.get(runId);
            if (snapshot != null) {
                snapshot.setContext(ex.context().toMap());
                this.store.save(snapshot);
            }
            log.warn("export filter draft write failed; blocked context saved and no launch confirmation parked runId={}", runId, ex);
            return ParkResult.NOT_DUE;
        } catch (RuntimeException ex) {
            log.warn("host start_export confirmation was not parked (continue on existing path) runId={}", runId, ex);
            return ParkResult.NOT_DUE;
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

    public ParkResult parkAfterDefinitionSelection(String runId, AiContext context, List<Message> history) {
        if (runId == null || context == null || history == null || !isParkEnabled() || context.getTaskId() == null
                || this.taskService == null) {
            return ParkResult.NOT_DUE;
        }
        List<String> defCodes = TaskSlots.fromExtra(context.getExtra()).defCodes();
        if (defCodes.isEmpty()) {
            return ParkResult.NOT_DUE;
        }
        Long taskId = context.getTaskId();
        Task selected = this.taskService.selectDefs(taskId, defCodes);
        if (selected == null) {
            throw new IllegalStateException("Task selection returned no task after definition selection");
        }
        // 作业尚未创建：任务保持 SELECT_DEFS，由 JobService 在真实启动后再写 EXPORT。
        AiContext selectContext = AiContext.of(context.getPage(), selected.getType().name(),
                selected.getCurrentStep(), selected.getId(), selected.getStatus().name(), context.getExtra());
        return parkIfDueAtExportResult(runId, selectContext, history, true);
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
        if (store == null || StringUtils.isBlank(runId) || pending == null
                || !AiToolNames.START_EXPORT.equals(pending.getName())
                || !PendingToolCall.KIND_CONFIRM.equals(pending.getKind())) {
            return false;
        }
        JsonNode arguments = parseJson(pending.getArguments());
        Long taskId = JsonValues.longValueExact(arguments == null ? null : arguments.get("taskId"));
        if (taskId == null) {
            return false;
        }
        String expected = toolCallId(runId, taskId);
        if (!expected.equals(pending.getToolCallId())) {
            return false;
        }
        PendingToolCall stored = store.pending(runId, expected);
        if (stored == null
                || !expected.equals(stored.getToolCallId())
                || !AiToolNames.START_EXPORT.equals(stored.getName())
                || !PendingToolCall.KIND_CONFIRM.equals(stored.getKind())) {
            return false;
        }
        JsonNode storedArguments = parseJson(stored.getArguments());
        Long storedTaskId = JsonValues.longValueExact(
                storedArguments == null ? null : storedArguments.get("taskId"));
        return storedTaskId != null && storedTaskId.equals(taskId);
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
                && RunContextRefresher.openWizard(created.getArguments());
    }

    private static boolean hasStartExport(List<PendingToolCall> pendings, Long taskId, String toolCallId) {
        for (PendingToolCall pending : ObjectUtils.defaultIfNull(pendings, List.<PendingToolCall>of())) {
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

    private boolean hasJobConflict(Long taskId) {
        return this.jobService == null || this.jobService.finalizedConflict(taskId, Job.JobType.EXPORT) != null
                || this.jobService.inFlightConflict(taskId, Job.JobType.EXPORT) != null;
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
        pending.setIrreversible(false);
        pending.setPreflight(report.asMap());
        return pending;
    }
}
