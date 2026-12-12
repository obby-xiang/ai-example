package com.example.configmgr.ai.slot;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 任务类型与配置项选择槽位；导出筛选值只由当前 Redis 草案承载。
 */
public record TaskSlots(@JsonProperty("taskType") String taskType,
                        @JsonProperty("defCodes") List<String> defCodes,
                        @JsonProperty("unavailable") boolean isUnavailable,
                        @JsonProperty("selectionInitialized") boolean selectionInitialized) {

    public static final String EXTRA_KEY = "taskSlots";

    public TaskSlots {
        taskType = StringUtils.defaultIfBlank(taskType, null);
        defCodes = List.copyOf(ListUtils.emptyIfNull(defCodes));
    }

    public TaskSlots(String taskType, List<String> defCodes) {
        this(taskType, defCodes, false, false);
    }

    public TaskSlots(String taskType, List<String> defCodes, boolean isUnavailable) {
        this(taskType, defCodes, isUnavailable, false);
    }

    public static TaskSlots empty() {
        return new TaskSlots(null, List.of(), false, false);
    }

    public static TaskSlots unavailable(String taskType) {
        return new TaskSlots(taskType, List.of(), true, false);
    }

    public boolean isEmpty() {
        return taskType == null && CollectionUtils.isEmpty(defCodes) && !isUnavailable && !selectionInitialized;
    }

    public boolean hasDefCodes() {
        return !CollectionUtils.isEmpty(defCodes);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (taskType != null) {
            out.put("taskType", taskType);
        }
        if (!CollectionUtils.isEmpty(defCodes)) {
            out.put("defCodes", defCodes);
        }
        if (isUnavailable) {
            out.put("unavailable", true);
        }
        if (selectionInitialized) {
            out.put("selectionInitialized", true);
        }
        return out;
    }

    public static TaskSlots fromExtra(Map<String, Object> extra) {
        return extra == null ? empty() : fromValue(extra.get(EXTRA_KEY));
    }

    public static TaskSlots fromValue(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return empty();
        }
        String taskType = text(map.get("taskType"));
        List<String> defCodes = new ArrayList<>();
        if (map.get("defCodes") instanceof List<?> list) {
            for (Object element : list) {
                String code = text(element);
                if (code != null && !defCodes.contains(code)) {
                    defCodes.add(code);
                }
            }
        }
        boolean unavailable = map.get("unavailable") instanceof Boolean value && BooleanUtils.isTrue(value);
        boolean initialized = map.get("selectionInitialized") instanceof Boolean value && BooleanUtils.isTrue(value);
        return new TaskSlots(taskType, defCodes, unavailable, initialized);
    }

    private static String text(Object raw) {
        return StringUtils.trimToNull(Objects.toString(raw, null));
    }

}
