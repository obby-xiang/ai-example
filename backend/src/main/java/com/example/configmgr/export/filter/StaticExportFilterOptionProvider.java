package com.example.configmgr.export.filter;

import lombok.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class StaticExportFilterOptionProvider implements ExportFilterOptionProvider {

    private final List<Map<String, String>> options;

    public StaticExportFilterOptionProvider(@NonNull List<String> values) {
        List<Map<String, String>> declared = new ArrayList<>(values.size());
        for (String value : values) {
            declared.add(Map.of("value", value, "label", value));
        }
        this.options = List.copyOf(declared);
    }

    @Override
    public List<Map<String, String>> options() {
        return this.options;
    }

}
