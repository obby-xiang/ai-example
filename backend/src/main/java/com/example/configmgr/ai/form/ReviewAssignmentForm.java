package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.GraphemeText;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.ReviewService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Optional;

/**
 * 宿主提交复核单选卡：预检成功后模型调用 {@code start_review}，由首轮 {@code SpToolCallingManager}
 * 或续跑 {@code ResumeService} 在批间交棒点读取最新 PRECHECK 与复核状态，满足条件才挂起
 * {@code generative_form(purpose=ASSIGN_REVIEWER)}。
 *
 * <p>表单只有 {@code reviewerId/single_select/required=true} 一个字段；候选人唯一来自
 * {@link ReviewService#listReviewers()} 并剔除当前提交人。提交由 {@link ConfirmGate} 的宿主提交 hook
 * 调用 {@link ReviewService#assignReviewer(Long, Long)}，取消不分配。
 */
@Slf4j
@Component
public class ReviewAssignmentForm extends HostForm {

    public static final String TOOL_CALL_ID_PREFIX = "host-review-assign-form-";

    public static final String FIELD_KEY = GenerativeFormRules.REVIEWER_ID_KEY;

    public static final String TITLE = "提交复核";

    public static final String FIELD_LABEL = "审核人";

    private final ReviewService reviewService;

    @Autowired
    public ReviewAssignmentForm(RunStore store, RunRegistry registry, ConfirmGate gate, MessageJsonCodec codec,
                                AiProperties properties, ReviewService reviewService) {
        super(store, registry, gate, codec, properties);
        this.reviewService = reviewService;
    }

    public static String toolCallId(String runId, long taskId) {
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("Host review assignment form toolCallId requires a non-blank runId");
        }
        return TOOL_CALL_ID_PREFIX + runId + "-" + taskId;
    }

    /**
     * 复核表挂起结果：区分正常无需挂起（NOT_DUE）、已挂起（PARKED）与真实保存失败（PARK_FAILED）。
     */
    public enum ParkResult {
        NOT_DUE, PARKED, PARK_FAILED
    }

    /**
     * 满足条件则挂起复核人单选卡；返回三态结果：普通不满足为 NOT_DUE，成功为 PARKED；
     * 已有持久化失败终态（{@code BLOCKED / FAILED / HOST_FORM_PARK_FAILED}）或已生成参数后
     * {@code shouldPark} 返回 false（本次挂起保存失败）均为 PARK_FAILED，不再反查 pending 推断 NOT_DUE。
     */
    public ParkResult parkIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch,
                                List<Message> history) {
        return parkIfDue(runId, context, settledBatch, history, null, null);
    }

    /**
     * 显式携带当前模型正文/元数据的挂起入口（首轮批间交棒点使用，避免挂起时丢失本段正文）。
     */
    public ParkResult parkIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch,
                                List<Message> history, String assistantContent,
                                Map<String, Object> assistantMetadata) {
        if (runId == null || context == null || history == null || !isParkEnabled()) {
            return ParkResult.NOT_DUE;
        }
        Long taskId = context.getTaskId();
        if (taskId != null && taskId > 0L) {
            ParkResult persisted = persistedReviewParkResult(runId, toolCallId(runId, taskId));
            if (persisted == ParkResult.PARK_FAILED) {
                return persisted;
            }
            if (persisted != null && hasSuccessfulStartReview(settledBatch)) {
                return persisted;
            }
        }
        try {
            Optional<String> arguments = argumentsIfDue(runId, context, settledBatch);
            if (arguments.isEmpty()) {
                return ParkResult.NOT_DUE;
            }
            String id = toolCallId(runId, taskId);
            return shouldPark(runId, history, frontendForm(id, arguments.get()), assistantContent,
                    assistantMetadata) ? ParkResult.PARKED : ParkResult.PARK_FAILED;
        } catch (ConflictException | CodedIllegalArgumentException ex) {
            log.warn("host review assignment form not parked for business reason runId={}", runId, ex);
            return ParkResult.NOT_DUE;
        }
    }

    private ParkResult persistedReviewParkResult(String runId, String toolCallId) {
        PendingToolCall pending;
        try {
            pending = this.store.pending(runId, toolCallId);
        } catch (RuntimeException ex) {
            log.warn("host review assignment form persisted pending read failed runId={} toolCallId={} (treating as failed closed)",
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
        log.warn("host review assignment form persisted pending state unverifiable runId={} toolCallId={} (treating as failed closed)",
                runId, toolCallId);
        return ParkResult.PARK_FAILED;
    }

    private static boolean isParkFailedPending(PendingToolCall pending) {
        return PendingToolCall.BLOCKED.equals(pending.getStatus())
                && pending.effectiveOutcome() == ToolOutcome.FAILED
                && "HOST_FORM_PARK_FAILED".equals(pending.getCode());
    }

    Optional<String> argumentsIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch) {
        if (StringUtils.isBlank(runId) || context == null) {
            return Optional.empty();
        }
        Long taskId = context.getTaskId();
        if (taskId == null || taskId <= 0L) {
            return Optional.empty();
        }
        if (!hasSuccessfulStartReview(settledBatch)) {
            return Optional.empty();
        }
        if (this.reviewService == null) {
            return Optional.empty();
        }
        if (this.reviewService.assignablePrecheckForReview(taskId) == null) {
            return Optional.empty();
        }
        return buildArguments(taskId);
    }

    private Optional<String> buildArguments(Long taskId) {
        Long currentUserId;
        try {
            currentUserId = RequestContextUtils.require().userId();
        } catch (IllegalStateException ex) {
            log.warn("review assignment form requires current identity; not parked taskId={}", taskId, ex);
            return Optional.empty();
        }
        List<Reviewer> reviewers = ObjectUtils.getIfNull(this.reviewService.listReviewers(), List.<Reviewer>of());
        List<Map<String, Object>> options = reviewerOptions(reviewers, currentUserId);
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("key", FIELD_KEY);
        field.put("label", FIELD_LABEL);
        field.put("type", GenerativeFormRules.SINGLE_SELECT);
        field.put("required", true);
        field.put("options", options);
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("purpose", GenerativeFormRules.PURPOSE_ASSIGN_REVIEWER);
        form.put("title", TITLE);
        form.put("fields", List.of(field));
        return formArguments(form);
    }

    private static List<Map<String, Object>> reviewerOptions(List<Reviewer> reviewers, long currentUserId) {
        Set<String> seen = new LinkedHashSet<>();
        List<Map<String, Object>> options = new ArrayList<>();
        for (Reviewer reviewer : CollectionUtils.emptyIfNull(reviewers)) {
            if (reviewer == null) {
                continue;
            }
            String id = StringUtils.trim(reviewer.getId());
            if (StringUtils.isBlank(id) || !NumberUtils.isDigits(id) || NumberUtils.toLong(id, 0L) <= 0L) {
                continue;
            }
            if (id.equals(Long.toString(currentUserId)) || !seen.add(id)) {
                continue;
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("value", id);
            option.put("label", reviewerLabel(reviewer, id));
            options.add(option);
        }
        return List.copyOf(options);
    }

    private static String reviewerLabel(Reviewer reviewer, String fallback) {
        if (StringUtils.isBlank(reviewer.getName())) {
            return fallback;
        }
        String trimmed = StringUtils.trim(reviewer.getName());
        int end = GraphemeText.precedingBoundary(trimmed, GenerativeFormRules.MAX_OPTION_TEXT_CHARS);
        return StringUtils.left(trimmed, end);
    }

    /**
     * 批次中是否存在成功结算的 {@code start_review}（resolved 且 outcome=OK）；首轮与续跑共用同一判据。
     */
    public static boolean hasSuccessfulStartReview(List<PendingToolCall> settledBatch) {
        for (PendingToolCall pending : CollectionUtils.emptyIfNull(settledBatch)) {
            if (pending != null && AiToolNames.START_REVIEW.equals(pending.getName())
                    && pending.isResolved() && pending.effectiveOutcome() == ToolOutcome.OK) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断参数原文的 form 是否声明为宿主复核人单选用途。
     */
    public static boolean isAssignReviewerArguments(String argumentsJson) {
        JsonNode form = formOf(argumentsJson);
        return FormPurposes.isReviewAssignment(form);
    }

    /**
     * 回灌结果中的 reviewerId 文本；缺失或非文本返回 null。
     */
    public static String reviewerIdOf(String resultJson) {
        JsonNode values = parse(resultJson);
        if (values == null || !values.isObject()) {
            return null;
        }
        JsonNode reviewerId = values.get(FIELD_KEY);
        return reviewerId != null && reviewerId.isTextual() ? reviewerId.asText() : null;
    }

    /**
     * 核验回灌条目确为当前 run/任务绑定的宿主复核表单条目（含身份核验）。
     */
    public static boolean isHostAssignReviewerEntry(RunStore store, String runId, PendingToolCall pending) {
        if (pending == null || !pending.isHostIssued()
                || !AiToolNames.GENERATIVE_FORM.equals(pending.getName())
                || !PendingToolCall.KIND_FRONTEND.equals(pending.getKind())) {
            return false;
        }
        return verifiedHostTaskId(store, runId, pending.getToolCallId(), pending.getArguments()) != null;
    }

    /**
     * 核验宿主复核表单回灌归属：hostIssued、run、确定性 toolCallId、purpose、当前任务与当前身份，
     * 任一不匹配返回 null，否则返回绑定的当前任务号。
     */
    public static Long verifiedHostTaskId(RunStore store, String runId, String toolCallId, String argumentsJson) {
        if (store == null || StringUtils.isBlank(runId) || StringUtils.isBlank(toolCallId)
                || StringUtils.isBlank(argumentsJson) || !isAssignReviewerArguments(argumentsJson)) {
            return null;
        }
        RunSnapshot snapshot = readSnapshot(store, runId);
        Long taskId = snapshot == null ? null : taskIdOf(snapshot);
        if (taskId == null || !isIdentityMatched(snapshot)) {
            return null;
        }
        String expected = toolCallId(runId, taskId);
        if (!expected.equals(toolCallId)) {
            return null;
        }
        PendingToolCall stored = readPending(store, runId, expected);
        if (stored == null || !stored.isHostIssued()
                || !AiToolNames.GENERATIVE_FORM.equals(stored.getName())
                || !PendingToolCall.KIND_FRONTEND.equals(stored.getKind())
                || !expected.equals(stored.getToolCallId())
                || !isAssignReviewerArguments(stored.getArguments())
                || !Objects.equals(stored.getArguments(), argumentsJson)) {
            return null;
        }
        return taskId;
    }

    /**
     * 把已分配任务事实写成提交结果 JSON：reviewerId/reviewerName/currentStep/reviewStatus。
     */
    public static String successResultJson(Task task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reviewerId", task.getReviewerId() == null ? null : String.valueOf(task.getReviewerId()));
        result.put("reviewerName", StringUtils.defaultString(task.getReviewerName()));
        result.put("currentStep", StringUtils.defaultString(task.getCurrentStep()));
        result.put("reviewStatus", task.getReviewStatus() == null ? null : task.getReviewStatus().name());
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(result);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize review assignment result", ex);
        }
    }

    private static RunSnapshot readSnapshot(RunStore store, String runId) {
        try {
            return store.get(runId);
        } catch (RuntimeException ex) {
            log.warn("could not read run snapshot for review assignment form runId={}", runId, ex);
            return null;
        }
    }

    private static PendingToolCall readPending(RunStore store, String runId, String toolCallId) {
        try {
            return store.pendingLenient(runId, toolCallId);
        } catch (RuntimeException ex) {
            log.warn("could not read pending entry for review assignment form runId={} toolCallId={}",
                    runId, toolCallId, ex);
            return null;
        }
    }

    private static Long taskIdOf(RunSnapshot snapshot) {
        Long taskId = AiContext.fromMap(snapshot.getContext()).getTaskId();
        return taskId != null && taskId > 0L ? taskId : null;
    }

    private static boolean isIdentityMatched(RunSnapshot snapshot) {
        TenantUser current = RequestContextUtils.currentOrNull();
        if (current == null || snapshot.getTenantId() == null || snapshot.getUserId() == null) {
            return false;
        }
        return current.tenantId() == snapshot.getTenantId() && current.userId() == snapshot.getUserId();
    }

    private static JsonNode formOf(String argumentsJson) {
        JsonNode arguments = parse(argumentsJson);
        return arguments != null && arguments.isObject() ? arguments.get("form") : null;
    }

    private static JsonNode parse(String json) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            return AiJsonUtils.OBJECT_MAPPER.readTree(json);
        } catch (Exception ex) {
            log.warn("host review assignment form JSON could not be parsed; treating as absent", ex);
            return null;
        }
    }
}
