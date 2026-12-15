package com.example.configmgr.task.service;

import com.example.configmgr.task.entity.Task;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 任务步骤的唯一注册定义，前后端步骤名与推进顺序共用。
 */
public final class TaskSteps {

    public static final String SELECT_DEFS = "SELECT_DEFS";

    public static final String EXPORT = "EXPORT";

    public static final String UPLOAD = "UPLOAD";

    public static final String PRECHECK = "PRECHECK";

    public static final String IMPORT = "IMPORT";

    public static final String PUBLISH = "PUBLISH";

    public static final String DONE = "DONE";

    private static final Map<Task.TaskType, List<String>> SEQUENCES = sequences();

    private TaskSteps() {
    }

    private static Map<Task.TaskType, List<String>> sequences() {
        Map<Task.TaskType, List<String>> map = new LinkedHashMap<>();
        map.put(Task.TaskType.EXPORT, List.of(SELECT_DEFS, EXPORT));
        map.put(Task.TaskType.IMPORT, List.of(UPLOAD, PRECHECK, IMPORT, PUBLISH));
        return Map.copyOf(map);
    }

    public static List<String> sequence(Task.TaskType type) {
        return type == null ? List.of() : SEQUENCES.getOrDefault(type, List.of());
    }

    public static String first(Task.TaskType type) {
        List<String> steps = sequence(type);
        return CollectionUtils.isEmpty(steps) ? SELECT_DEFS : steps.getFirst();
    }

    public static String normalize(String step) {
        return StringUtils.upperCase(StringUtils.trimToEmpty(step), Locale.ROOT);
    }

    public static boolean isKnownFor(Task.TaskType type, String step) {
        String normalized = normalize(step);
        if (StringUtils.isEmpty(normalized)) {
            return false;
        }
        return Strings.CS.equals(DONE, normalized) || sequence(type).contains(normalized);
    }

    public static int indexOf(Task.TaskType type, String step) {
        return sequence(type).indexOf(normalize(step));
    }

    public static boolean isBefore(Task.TaskType type, String step, String reference) {
        int current = indexOf(type, step);
        int target = indexOf(type, reference);
        return current >= 0 && target >= 0 && current < target;
    }

    public static boolean isAtOrAfter(Task.TaskType type, String step, String reference) {
        int current = indexOf(type, step);
        int target = indexOf(type, reference);
        return current >= 0 && target >= 0 && current >= target;
    }

    public static boolean isExportExecutionStep(String step) {
        return Strings.CS.equals(EXPORT, normalize(step));
    }

}
