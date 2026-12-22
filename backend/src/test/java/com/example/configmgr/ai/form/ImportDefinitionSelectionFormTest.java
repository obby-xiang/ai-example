package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ImportDefinitionSelectionFormTest {

    private static final String RUN_ID = "run-import-form";

    private static final long TASK_ID = 31L;

    private final RunStore store = mock(RunStore.class);

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void knownDefinitionsArePreselectedWhenCatalogIsComplete() throws Exception {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        JsonNode args = arguments(form, Map.of(TaskSlots.EXTRA_KEY,
                new TaskSlots("IMPORT", List.of("ROLE")).toMap()));

        assertThat(defaults(args)).containsExactly("ROLE");
        assertThat(args.path("purpose").asText()).isEqualTo("SELECT_DEFINITIONS");
    }

    @Test
    void unspecifiedDefinitionsSelectWholeCatalog() throws Exception {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        JsonNode args = arguments(form, Map.of());

        assertThat(defaults(args)).containsExactly("ORDER", "ROLE");
    }

    @Test
    void omittedCreateTaskCandidatesLeaveSelectionUninitializedAndDefaultWholeCatalog() throws Exception {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(com.example.configmgr.ai.gate.RunContextRefresher.EXTRA_CREATE_TASK_TASK_ID,
                String.valueOf(TASK_ID));
        extra.put(com.example.configmgr.ai.gate.RunContextRefresher.EXTRA_CREATE_TASK_RUN_ID, RUN_ID);
        JsonNode args = arguments(form, extra);

        assertThat(args.path("purpose").asText()).isEqualTo("SELECT_DEFINITIONS");
        assertThat(defaults(args)).containsExactly("ORDER", "ROLE");
    }

    @Test
    void persistedSelectionIsRestored() throws Exception {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE", "EXTRA"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("IMPORT", List.of("ORDER", "EXTRA"), false, true).toMap());
        extra.put(com.example.configmgr.ai.gate.RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE, true);
        JsonNode args = arguments(form, extra);

        assertThat(defaults(args)).containsExactly("ORDER", "EXTRA");
    }

    @Test
    void initializedSelectionDoesNotReopenFormWithoutReselectFlag() {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        Optional<String> args = form.argumentsIfDue(RUN_ID, context(Map.of(TaskSlots.EXTRA_KEY,
                new TaskSlots("IMPORT", List.of("ORDER"), false, true).toMap())), List.of());

        assertThat(args).isEmpty();
    }

    @Test
    void explicitReselectReopensFormEvenWhenInitialized() throws Exception {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("IMPORT", List.of("ORDER"), false, true).toMap());
        extra.put(com.example.configmgr.ai.gate.RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE, true);
        JsonNode args = arguments(form, extra);

        assertThat(defaults(args)).containsExactly("ORDER");
    }

    @Test
    void emptyCatalogFailsClosed() {
        ImportDefinitionSelectionForm form = form(catalog());
        Optional<String> args = form.argumentsIfDue(RUN_ID, context(Map.of()), List.of());

        assertThat(args).isEmpty();
    }

    @Test
    void unknownCandidateCodeFailsClosed() {
        ImportDefinitionSelectionForm form = form(catalog("ORDER"));
        Optional<String> args = form.argumentsIfDue(RUN_ID, context(Map.of(TaskSlots.EXTRA_KEY,
                new TaskSlots("IMPORT", List.of("NOT_EXIST")).toMap())), List.of());

        assertThat(args).isEmpty();
    }

    @Test
    void optionLabelsTrimThenTruncateOnlyAtGraphemeBoundaries() throws Exception {
        String surrogate = "a".repeat(99) + "😀tail";
        String combining = "a".repeat(99) + "e\u0301tail";
        String zwj = "a".repeat(95) + "👨‍👩‍👧‍👦tail";
        String exactLimit = "b".repeat(98) + "😀tail";
        List<SlotDefinition> definitions = List.of(
                new SlotDefinition("SURROGATE", "  " + surrogate + "  ", List.of()),
                new SlotDefinition("COMBINING", combining, List.of()),
                new SlotDefinition("ZWJ", zwj, List.of()),
                new SlotDefinition("EXACT", exactLimit, List.of()));
        ImportDefinitionSelectionForm form = form(() -> definitions);

        JsonNode args = arguments(form, Map.of());

        List<String> labels = labels(args);
        assertThat(labels).containsExactly(
                "a".repeat(99),
                "a".repeat(99),
                "a".repeat(95),
                "b".repeat(98) + "😀");
        assertThat(labels).allSatisfy(label ->
                assertThat(label.length()).isLessThanOrEqualTo(GenerativeFormRules.MAX_OPTION_TEXT_CHARS));
    }

    private ImportDefinitionSelectionForm form(DefinitionCatalog catalog) {
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        return new ImportDefinitionSelectionForm(this.store, mock(RunRegistry.class), mock(ConfirmGate.class),
                mock(MessageJsonCodec.class), new AiProperties(), catalog);
    }

    private static DefinitionCatalog catalog(String... codes) {
        List<SlotDefinition> definitions = java.util.Arrays.stream(codes)
                .map(code -> new SlotDefinition(code, code + "-name", List.of())).toList();
        return () -> definitions;
    }

    private static AiContext context(Map<String, Object> extra) {
        return AiContext.of("import", "IMPORT", "UPLOAD", TASK_ID, "ACTIVE", new LinkedHashMap<>(extra));
    }

    private JsonNode arguments(ImportDefinitionSelectionForm form, Map<String, Object> extra) throws Exception {
        Optional<String> json = form.argumentsIfDue(RUN_ID, context(extra), List.of());
        assertThat(json).isPresent();
        JsonNode root = this.mapper.readTree(json.orElseThrow());
        return root.path("form");
    }

    private static List<String> defaults(JsonNode form) {
        List<String> values = new java.util.ArrayList<>();
        form.path("fields").get(0).path("defaultValue").forEach(node -> values.add(node.asText()));
        return values;
    }

    private static List<String> labels(JsonNode form) {
        List<String> values = new java.util.ArrayList<>();
        form.path("fields").get(0).path("options").forEach(node -> values.add(node.path("label").asText()));
        return values;
    }
}
