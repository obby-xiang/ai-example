package com.example.configmgr.export.filter;

import org.apache.commons.collections4.CollectionUtils;
import org.springframework.lang.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class StaticExportFilterOptionProvider implements ExportFilterOptionProvider {

    private final List<Map<String, String>> options;

    public StaticExportFilterOptionProvider(@NonNull List<String> values) {
        List<Map<String, String>> declared = new ArrayList<>(CollectionUtils.size(values));
        for (String value : values) {
            Objects.requireNonNull(value, "value");
            declared.add(Map.of("value", value, "label", value));
        }
        this.options = List.copyOf(declared);
    }

    @Override
    public List<Map<String, String>> options() {
        return this.options;
    }

}
