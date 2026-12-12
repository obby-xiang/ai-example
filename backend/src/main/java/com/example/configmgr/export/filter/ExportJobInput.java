package com.example.configmgr.export.filter;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.springframework.lang.NonNull;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record ExportJobInput(@JsonProperty("taskId") @JsonFormat(shape = JsonFormat.Shape.STRING) long taskId,
                             @JsonProperty("items") @NonNull List<Item> items,
                             @JsonProperty("revision") @JsonFormat(shape = JsonFormat.Shape.STRING) long revision,
                             @JsonProperty("fingerprint") @NonNull String fingerprint) {

    public ExportJobInput {
        Objects.requireNonNull(items, "items");
        Objects.requireNonNull(fingerprint, "fingerprint");
        items = List.copyOf(items);
    }

    public record Item(@JsonProperty("defCode") @NonNull String defCode,
                       @JsonProperty("conditions") @NonNull Map<String, Object> conditions) {

        public Item {
            Objects.requireNonNull(defCode, "defCode");
            Objects.requireNonNull(conditions, "conditions");
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : conditions.entrySet()) {
                copy.put(entry.getKey(), immutableValue(entry.getValue()));
            }
            conditions = Collections.unmodifiableMap(copy);
        }

        private static Object immutableValue(Object value) {
            if (value == null) {
                return null;
            }
            if (value instanceof Map<?, ?> map) {
                Map<Object, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    copy.put(entry.getKey(), immutableValue(entry.getValue()));
                }
                return Collections.unmodifiableMap(copy);
            }
            if (value instanceof List<?> list) {
                return immutableList(list);
            }
            if (value.getClass().isArray()) {
                int length = ArrayUtils.getLength(value);
                List<Object> copy = new ArrayList<>(length);
                for (int index = 0; index < length; index++) {
                    copy.add(immutableValue(Array.get(value, index)));
                }
                return Collections.unmodifiableList(copy);
            }
            return value;
        }

        private static List<Object> immutableList(List<?> source) {
            List<Object> copy = new ArrayList<>(CollectionUtils.size(source));
            for (Object value : source) {
                copy.add(immutableValue(value));
            }
            return Collections.unmodifiableList(copy);
        }

    }

}
