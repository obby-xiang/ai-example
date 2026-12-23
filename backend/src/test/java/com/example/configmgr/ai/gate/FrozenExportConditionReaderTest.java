package com.example.configmgr.ai.gate;

import com.example.configmgr.export.filter.ExportJobInput;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FrozenExportConditionReaderTest {

    @Test
    void emptyConditionsAreValidZeroFields() {
        List<FrozenExportConditionReader.Item> items = FrozenExportConditionReader.read(input(
                new ExportJobInput.Item("CURRENCY", Map.of())));

        assertThat(items).containsExactly(new FrozenExportConditionReader.Item("CURRENCY", List.of()));
    }

    @Test
    void readsNormalizedFieldsInOrder() {
        Map<String, Object> conditions = Map.of("fields", List.of(
                new LinkedHashMap<>(Map.of("fieldCode", "code", "operator", "EQ", "value", "CNY")),
                Map.of("fieldCode", "taxCalcCommunityCode", "operator", "IN",
                        "value", List.of("0031", "0001"))));

        List<FrozenExportConditionReader.Item> items = FrozenExportConditionReader.read(input(
                new ExportJobInput.Item("MERP_HTAX_SS_140", conditions)));

        assertThat(items).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("MERP_HTAX_SS_140");
            assertThat(item.fields()).containsExactly(
                    new FrozenExportConditionReader.Field("code", "EQ", "CNY"),
                    new FrozenExportConditionReader.Field("taxCalcCommunityCode", "IN", List.of("0031", "0001")));
        });
    }

    @Test
    void rejectsMalformedConditions() {
        List<ExportJobInput.Item> malformed = List.of(
                new ExportJobInput.Item("A", Map.of("fields", "x")),
                new ExportJobInput.Item("A", Map.of("filters", List.of())),
                new ExportJobInput.Item("A", Map.of("fields", List.of("x"))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("operator", "EQ", "value", "x")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "value", "x")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "EQ")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "EQ", "value", "x", "defCode", "A")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", " ", "operator", "EQ", "value", "x")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "LIKE", "value", "x")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "EQ", "value", List.of("x"))))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "CONTAINS", "value", " ")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "IN", "value", "x")))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "IN", "value", List.of())))),
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "IN", "value", Arrays.asList("x", null))))),
                new ExportJobInput.Item(" ", Map.of()),
                new ExportJobInput.Item("A", Map.of("fields", List.of(),
                        "extra", "x")));

        for (int index = 0; index < malformed.size(); index++) {
            ExportJobInput.Item item = malformed.get(index);
            assertThatThrownBy(() -> FrozenExportConditionReader.read(input(item)))
                    .as("malformed case %s", index)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsDuplicateDefCodesAndNullInput() {
        assertThatThrownBy(() -> FrozenExportConditionReader.read(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FrozenExportConditionReader.read(input(
                new ExportJobInput.Item("A", Map.of()), new ExportJobInput.Item("A", Map.of()))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FrozenExportConditionReader.read(input(
                new ExportJobInput.Item("A", Map.of("fields", List.of(
                        Map.of("fieldCode", "code", "operator", "EQ", "value", "x")))),
                new ExportJobInput.Item("A", Map.of()))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ExportJobInput input(ExportJobInput.Item... items) {
        return new ExportJobInput(7L, List.of(items), 1L, "sha256:x");
    }
}
