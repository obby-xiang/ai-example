package com.example.configmgr.export.filter;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.lang.NonNull;

import java.util.List;
import java.util.Objects;

public record ExportFilterSchemaResponse(@JsonProperty("schema") @NonNull List<Schema> schema,
                                         @JsonProperty("currentValues") @NonNull List<ExportJobInput.Item> currentValues,
                                         @JsonProperty("revision") @JsonFormat(shape = JsonFormat.Shape.STRING) long revision,
                                         @JsonProperty("fingerprint") @NonNull String fingerprint) {

    public ExportFilterSchemaResponse {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(currentValues, "currentValues");
        Objects.requireNonNull(fingerprint, "fingerprint");
        schema = List.copyOf(schema);
        currentValues = List.copyOf(currentValues);
    }

    public record Schema(@JsonProperty("defCode") @NonNull String defCode,
                         @JsonProperty("defName") @NonNull String defName,
                         @JsonProperty("level") String level,
                         @JsonProperty("fields") @NonNull List<ExportFilterDefinition> fields) {

        public Schema {
            Objects.requireNonNull(defCode, "defCode");
            Objects.requireNonNull(defName, "defName");
            Objects.requireNonNull(fields, "fields");
            fields = List.copyOf(fields);
        }
    }
}
