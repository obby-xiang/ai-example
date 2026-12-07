package com.example.configmgr.export.filter;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.lang.NonNull;

import java.util.Objects;

public record ExportFilterDefinition(@JsonProperty("key") @NonNull String key,
                                     @JsonProperty("label") @NonNull String label,
                                     @JsonProperty("control") @NonNull ExportFilterControl control,
                                     @JsonProperty("optionProvider") String optionProvider,
                                     @JsonProperty("required") boolean required) {

    public ExportFilterDefinition {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(label, "label");
        Objects.requireNonNull(control, "control");
    }
}
