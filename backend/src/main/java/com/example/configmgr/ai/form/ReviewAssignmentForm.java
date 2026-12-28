package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.common.GraphemeText;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 复核动作的候选与权威结果纯函数。
 *
 * <p>复核人候选唯一来自 {@link com.example.configmgr.task.service.ReviewService#listReviewers()}，
 * 剔除当前提交人、重复项与非法 ID；成功结果只从真实 {@link Task} 复核字段构造，不从本地草稿伪造。
 * 模型工具不接受任何业务参数：复核人只在宿主表单提交载荷 {@code reviewSubmission} 中选择，
 * 批准后由服务端写入 pending 预检 {@code submission} 并在执行时经 ToolContext 传给动作工具。
 */
@Slf4j
public final class ReviewAssignmentForm {

    public static final String FIELD_KEY = "reviewerId";

    public static final String FIELD_LABEL = "审核人";

    public static final String TITLE = "提交复核";

    public static final String PREFLIGHT_SUBMISSION_KEY = "submission";

    public static final String TOOL_CONTEXT_REVIEWER_ID = "reviewSubmissionReviewerId";

    /**
     * 工具参数完整文档读取器：从模型协议只读入口派生，要求整段输入只有一份 JSON 文档，
     * 拒绝空对象后的第二对象或尾随文本，不修改共享 mapper。
     */
    private static final ObjectReader ARGUMENTS_READER = ProtocolJson.READER
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private ReviewAssignmentForm() {
    }

    /**
     * 解析十进制正整数复核人 ID 文本；缺失、空白、非数字、溢出或非正数返回 {@code null}。
     */
    public static Long parseReviewerId(String raw) {
        if (StringUtils.isEmpty(raw) || !NumberUtils.isDigits(raw)) {
            return null;
        }
        long value = NumberUtils.toLong(raw, -1L);
        return value <= 0L ? null : value;
    }

    /**
     * 复核人候选选项：排除当前用户、非法 ID 与重复项，保持配置顺序并生成可用展示标签。
     */
    public static List<Map<String, Object>> reviewerOptions(List<Reviewer> reviewers, long currentUserId) {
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
     * 模型调用 {@code start_review} 不得携带任何业务参数：仅空串、空白或单独空 JSON 对象视为无参数，
     * 其余（含 {@code reviewerId}、未知字段、非对象、坏 JSON、尾随第二对象或文本）一律失败关闭。
     */
    public static boolean hasBusinessArguments(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return false;
        }
        try {
            JsonNode node = ARGUMENTS_READER.readTree(argumentsJson);
            return node == null || !node.isObject() || !node.isEmpty();
        } catch (Exception ex) {
            log.warn("Failed to parse start_review arguments; failing closed argsLength={}",
                    StringUtils.length(argumentsJson), ex);
            return true;
        }
    }

    /**
     * 宿主表单提交批准后写入 pending 预检的白名单复核人载荷。
     */
    public static Map<String, Object> submissionMap(Long reviewerId) {
        Map<String, Object> submission = new LinkedHashMap<>();
        submission.put(FIELD_KEY, String.valueOf(reviewerId));
        return submission;
    }

    /**
     * 从已批准 pending 预检的 {@code submission} 读取宿主表单选择的复核人；缺失/非法返回 {@code null}。
     */
    public static Long submittedReviewerId(Map<String, Object> preflight) {
        if (preflight == null) {
            return null;
        }
        Object rawSubmission = preflight.get(PREFLIGHT_SUBMISSION_KEY);
        if (!(rawSubmission instanceof Map<?, ?> submission)) {
            return null;
        }
        Object rawReviewerId = submission.get(FIELD_KEY);
        return rawReviewerId instanceof String text ? parseReviewerId(text) : null;
    }

    /**
     * 把已分配任务事实写成权威工具结果 JSON。
     */
    public static String successResultJson(Task task) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", task.getId() == null ? null : String.valueOf(task.getId()));
        result.put(FIELD_KEY, task.getReviewerId() == null ? null : String.valueOf(task.getReviewerId()));
        result.put("reviewerName", StringUtils.defaultString(task.getReviewerName()));
        result.put("reviewStatus", task.getReviewStatus() == null ? null : task.getReviewStatus().name());
        result.put("currentStep", StringUtils.defaultString(task.getCurrentStep()));
        result.put("reviewPrecheckJobId", task.getReviewPrecheckJobId() == null ? null
                : String.valueOf(task.getReviewPrecheckJobId()));
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(result);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize review assignment result", ex);
        }
    }
}
