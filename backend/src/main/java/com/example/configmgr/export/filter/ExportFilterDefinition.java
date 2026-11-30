package com.example.configmgr.export.filter;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.NonNull;

public record ExportFilterDefinition(@JsonProperty("key") @NonNull String key,
                                     @JsonProperty("label") @NonNull String label,
                                     @JsonProperty("control") @NonNull ExportFilterControl control,
                                     @JsonProperty("optionProvider") String optionProvider,
                                     @JsonProperty("required") boolean required) {
}
