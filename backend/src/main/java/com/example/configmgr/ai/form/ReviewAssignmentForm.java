package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.GraphemeText;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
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
 */
public final class ReviewAssignmentForm {

    public static final String FIELD_KEY = "reviewerId";

    public static final String FIELD_LABEL = "审核人";

    public static final String TITLE = "提交复核";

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
     * 确认写回的规范化工具参数：只包含十进制字符串 {@code reviewerId}。
     */
    public static String canonicalArguments(Long reviewerId) {
        Map<String, Object> arguments = new LinkedHashMap<>();
        arguments.put(FIELD_KEY, String.valueOf(reviewerId));
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(arguments);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize review assignment arguments", ex);
        }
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
