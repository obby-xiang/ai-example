package com.example.configmgr.export.filter;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.NonNull;

import java.util.List;

public record ExportFilterSchemaResponse(@JsonProperty("schema") @NonNull List<Schema> schema,
                                         @JsonProperty("currentValues") @NonNull List<ExportJobInput.Item> currentValues,
                                         @JsonProperty("revision") @JsonFormat(shape = JsonFormat.Shape.STRING) long revision,
                                         @JsonProperty("fingerprint") @NonNull String fingerprint) {

    public ExportFilterSchemaResponse {
        schema = List.copyOf(schema);
        currentValues = List.copyOf(currentValues);
    }

    public record Schema(@JsonProperty("defCode") @NonNull String defCode,
                         @JsonProperty("defName") @NonNull String defName,
                         @JsonProperty("level") String level,
                         @JsonProperty("fields") @NonNull List<ExportFilterDefinition> fields) {

        public Schema {
            fields = List.copyOf(fields);
        }
    }
}
