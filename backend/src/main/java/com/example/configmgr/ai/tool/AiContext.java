package com.example.configmgr.ai.tool;

import com.example.configmgr.common.jackson.JsonValues;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单轮对话的工作区上下文（页面/任务/步骤/额外信息）。
 *
 * <p>
 * 两个用途：① 工具渐进披露的标签来源（{@link ToolRegistry#forContext}）；
 * ② 注入系统消息的工作区快照（{@link ContextBuilder#buildContextMessage}）。
 * 由请求体携带，跨轮不落库（会话态见后续棒次的 session 包）。
 */
@Getter
@Setter
@ToString(onlyExplicitlyIncluded = true)
public class AiContext {

    @JsonProperty("page")
    private String page = "";

    @JsonProperty("taskId")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    @ToString.Include
    private Long taskId;

    @JsonProperty("taskType")
    private String taskType;

    /**
     * 任务状态（{@code ACTIVE}/{@code COMPLETED}/{@code CANCELLED}/{@code FAILED}）。
     *
     * <p>这是业务状态事实，不在披露面单独特判 {@code start_export}；能否启动作业由预检与域层
     * 真实作业事实决定，本字段不构成授权。
     */
    @JsonProperty("taskStatus")
    private String taskStatus;

    @JsonProperty("step")
    private String step;

    @JsonProperty("extra")
    private Map<String, Object> extra = new LinkedHashMap<>();

    public static AiContext of(String page, String taskType, String step, Long taskId, Map<String, Object> extra) {
        return of(page, taskType, step, taskId, null, extra);
    }

    public static AiContext of(String page, String taskType, String step, Long taskId, String taskStatus,
                               Map<String, Object> extra) {
        AiContext context = new AiContext();
        context.setPage(StringUtils.defaultString(page));
        context.setTaskType(taskType);
        context.setStep(step);
        context.setTaskId(taskId);
        context.setTaskStatus(taskStatus);
        context.getExtra().putAll(MapUtils.emptyIfNull(extra));
        return context;
    }

    public static AiContext empty() {
        return new AiContext();
    }

    /**
     * 上下文主键，形如 {@code task:EXPORT/EXPORT} / {@code page:tasks} / {@code *}。
     */
    public String getContextKey() {
        if (taskType != null && step != null) {
            return "task:" + taskType + "/" + step;
        }
        if (StringUtils.isNotBlank(page)) {
            return "page:" + page;
        }
        return "*";
    }

    /**
     * 扁平化成可存进 Redis 快照的 Map（{@code ai:run:<runId>} 的 {@code context} 段）。
     * 续跑时据此重建同一份上下文 —— 披露的候选工具子集必须与挂起前一致，
     * 否则续跑会拿着"另一套工具"继续跑循环。
     */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("page", page);
        out.put("taskId", taskId == null ? null : String.valueOf(taskId));
        out.put("taskType", taskType);
        out.put("taskStatus", taskStatus);
        out.put("step", step);
        out.put("extra", MapUtils.isEmpty(extra) ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(extra)));
        return out;
    }

    /**
     * {@link #toMap()} 的逆操作；容忍缺字段与 null，字段类型不合法时明确失败。
     */
    @SuppressWarnings("unchecked")
    public static AiContext fromMap(Map<String, Object> map) {
        if (map == null) {
            return empty();
        }
        String page = textValue(map, "page");
        String taskType = textValue(map, "taskType");
        String step = textValue(map, "step");
        String taskStatus = textValue(map, "taskStatus");
        Long taskId = taskIdValue(map.get("taskId"));
        Object rawExtra = map.get("extra");
        if (rawExtra != null && !(rawExtra instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("AiContext.extra must be a map");
        }
        return of(page, taskType, step, taskId, taskStatus, (Map<String, Object>) rawExtra);
    }

    private static String textValue(Map<String, Object> map, String field) {
        Object value = map.get(field);
        if (value != null && !(value instanceof String)) {
            throw new IllegalArgumentException("AiContext." + field + " must be a string");
        }
        return (String) value;
    }

    private static Long taskIdValue(Object rawTaskId) {
        if (rawTaskId == null) {
            return null;
        }
        Long value = JsonValues.longValueExact(rawTaskId);
        if (value == null) {
            throw new IllegalArgumentException("AiContext.taskId must be a decimal string or exact integer");
        }
        return value;
    }

}
