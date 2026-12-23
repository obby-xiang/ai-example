package com.example.configmgr.ai.gate;

import com.example.configmgr.export.filter.ExportJobInput;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.lang.NonNull;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 严格读取冻结导出输入的 {@code conditions={fields:[...]}}；任何畸形都抛
 * {@link IllegalArgumentException}，由启动/最终事实调用链按边界失败关闭；最终统一
 * UNKNOWN 由 Task 2 finalFact 负责（当前超时精确对账路径直接转 UNKNOWN）。
 */
public final class FrozenExportConditionReader {

    private static final Set<String> OPERATORS = Set.of("EQ", "IN", "CONTAINS");

    private static final Set<String> FIELD_KEYS = Set.of("fieldCode", "operator", "value");

    private FrozenExportConditionReader() {
    }

    public static List<Item> read(ExportJobInput input) {
        if (input == null) {
            throw new IllegalArgumentException("Frozen export input is missing");
        }
        List<Item> items = new ArrayList<>();
        Set<String> defCodes = new HashSet<>();
        for (ExportJobInput.Item item : input.items()) {
            if (item == null) {
                throw new IllegalArgumentException("Frozen export item is missing");
            }
            String defCode = item.defCode();
            if (StringUtils.isBlank(defCode)) {
                throw new IllegalArgumentException("Frozen export item defCode must not be blank");
            }
            if (!defCodes.add(defCode)) {
                throw new IllegalArgumentException("Frozen export item defCode is duplicated: " + defCode);
            }
            items.add(new Item(defCode, readFields(item.conditions())));
        }
        return List.copyOf(items);
    }

    private static List<Field> readFields(Map<String, Object> conditions) {
        if (conditions == null) {
            throw new IllegalArgumentException("Frozen export conditions are missing");
        }
        if (MapUtils.isEmpty(conditions)) {
            return List.of();
        }
        if (MapUtils.size(conditions) != 1 || !conditions.containsKey("fields")) {
            throw new IllegalArgumentException("Frozen export conditions must only contain fields");
        }
        Object raw = conditions.get("fields");
        if (!(raw instanceof List<?> entries)) {
            throw new IllegalArgumentException("Frozen export fields must be an array");
        }
        List<Field> fields = new ArrayList<>(CollectionUtils.size(entries));
        for (Object entry : entries) {
            fields.add(readField(entry));
        }
        return List.copyOf(fields);
    }

    private static Field readField(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Frozen export field must be an object");
        }
        if (ObjectUtils.notEqual(map.keySet(), FIELD_KEYS)) {
            throw new IllegalArgumentException("Frozen export field must contain exactly fieldCode/operator/value");
        }
        if (!(map.get("fieldCode") instanceof String fieldCode) || StringUtils.isBlank(fieldCode)) {
            throw new IllegalArgumentException("Frozen export fieldCode must not be blank");
        }
        if (!(map.get("operator") instanceof String operator) || !OPERATORS.contains(operator)) {
            throw new IllegalArgumentException("Frozen export operator is invalid");
        }
        return new Field(fieldCode, operator, readValue(operator, map.get("value")));
    }

    private static Object readValue(String operator, Object value) {
        if (Strings.CS.equals("IN", operator)) {
            if (!(value instanceof List<?> values) || CollectionUtils.isEmpty(values)) {
                throw new IllegalArgumentException("Frozen export IN value must be a non-empty string array");
            }
            List<String> texts = new ArrayList<>(CollectionUtils.size(values));
            for (Object element : values) {
                if (!(element instanceof String text) || StringUtils.isBlank(text)) {
                    throw new IllegalArgumentException("Frozen export IN elements must be non-blank strings");
                }
                texts.add(text);
            }
            return List.copyOf(texts);
        }
        if (!(value instanceof String text) || StringUtils.isBlank(text)) {
            throw new IllegalArgumentException("Frozen export scalar value must be a non-blank string");
        }
        return text;
    }

    public record Field(@NonNull String fieldCode, @NonNull String operator, @NonNull Object value) {
    }

    public record Item(@NonNull String defCode, @NonNull List<Field> fields) {

        public Item {
            fields = List.copyOf(fields);
        }
    }
}
