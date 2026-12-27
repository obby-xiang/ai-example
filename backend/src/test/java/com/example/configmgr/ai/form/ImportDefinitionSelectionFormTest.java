package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CreateTaskDraftStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.lang.NonNull;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ImportDefinitionSelectionFormTest {

    private static final String RUN_ID = "run-import-form";

    private static final long TASK_ID = 31L;

    private final RunStore store = mock(RunStore.class);

    private final CreateTaskDraftStore draftStore = mock(CreateTaskDraftStore.class);

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void knownDefinitionsArePreselectedWhenCatalogIsComplete() throws Exception {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        JsonNode args = arguments(form, Map.of(TaskSlots.EXTRA_KEY,
                new TaskSlots("IMPORT", List.of("ROLE")).toMap()));

        assertThat(defaults(args)).containsExactly("ROLE");
        assertThat(args.path("purpose").asText()).isEqualTo("SELECT_DEFINITIONS");
        assertThat(args.path("title").asText()).isEqualTo("选择要导入的配置项");
        verifyNoInteractions(this.draftStore);
    }

    @Test
    void unspecifiedDefinitionsSelectWholeCatalog() throws Exception {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        JsonNode args = arguments(form, Map.of());

        assertThat(defaults(args)).containsExactly("ORDER", "ROLE");
        verify(this.draftStore).read(RUN_ID, TASK_ID);
    }

    @Test
    void draftCandidatesArePreselectedAcrossRuns() throws Exception {
        when(this.draftStore.read("run-other", TASK_ID))
                .thenReturn(new CreateTaskDraftStore.Draft(List.of("ROLE"), 3L));
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));

        JsonNode args = arguments(form, Map.of(), "run-other");

        assertThat(defaults(args)).containsExactly("ROLE");
        verify(this.draftStore).read("run-other", TASK_ID);
    }

    @Test
    void emptyOrUnknownOnlyDraftFailsClosedWithoutForm() {
        ImportDefinitionSelectionForm emptyForm = form(catalog("ORDER", "ROLE"));
        when(this.draftStore.read(RUN_ID, TASK_ID))
                .thenReturn(new CreateTaskDraftStore.Draft(List.of(), 1L));
        assertThat(emptyForm.argumentsIfDue(RUN_ID, context(Map.of()), List.of())).isEmpty();

        ImportDefinitionSelectionForm unknownForm = form(catalog("ORDER", "ROLE"));
        when(this.draftStore.read(RUN_ID, TASK_ID))
                .thenReturn(new CreateTaskDraftStore.Draft(List.of("NOT_EXIST"), 1L));
        assertThat(unknownForm.argumentsIfDue(RUN_ID, context(Map.of()), List.of())).isEmpty();
    }

    @Test
    void draftReadFailureDoesNotGenerateFormAndDoesNotPark() {
        IllegalStateException failure = new IllegalStateException("draft read failed");
        when(this.draftStore.read(RUN_ID, TASK_ID)).thenThrow(failure);
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));

        assertThatThrownBy(() -> form.argumentsIfDue(RUN_ID, context(Map.of()), List.of()))
                .isSameAs(failure);
        assertThat(form.hasParkedIfDue(RUN_ID, context(Map.of()), List.of(), List.of())).isFalse();
    }

    @Test
    void persistedExplicitEmptySelectionAndReselectDoNotReadDraft() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, new TaskSlots("IMPORT", List.of(), false, true).toMap());
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        assertThat(form.argumentsIfDue(RUN_ID, context(extra), List.of())).isEmpty();
        verifyNoInteractions(this.draftStore);

        Map<String, Object> reselectExtra = new LinkedHashMap<>();
        reselectExtra.put(TaskSlots.EXTRA_KEY, new TaskSlots("IMPORT", List.of(), false, true).toMap());
        reselectExtra.put(com.example.configmgr.ai.gate.RunContextRefresher.EXTRA_CREATE_TASK_SELECTION_UPDATE,
                true);
        assertThat(form.argumentsIfDue(RUN_ID, context(reselectExtra), List.of())).isEmpty();
        verifyNoInteractions(this.draftStore);
    }

    @Test
    void missingDraftStoreFailsClosed() {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"), null);

        assertThat(form.argumentsIfDue(RUN_ID, context(Map.of()), List.of())).isEmpty();
    }

    @Test
    void submittedDefinitionsSaveAndParkThroughExplicitListContract() {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        ImportPrepareForm prepareForm = mock(ImportPrepareForm.class);
        when(prepareForm.parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
                eq(List.of("ORDER", "ROLE")), anyList())).thenReturn(ImportPrepareForm.ParkResult.PARKED);
        form.setImportPrepareForm(prepareForm);

        boolean parked = form.hasParkedSelectDefinitionsIfDue(RUN_ID, context(Map.of()),
                List.of(submittedForm("{\"defCodes\":[\"ORDER\",\"ROLE\"]}")), List.of());

        assertThat(parked).isTrue();
        verify(prepareForm).parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
                eq(List.of("ORDER", "ROLE")), anyList());
    }

    @Test
    void submittedDefinitionsParkFailureRaisesTypedParkFailed() {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        ImportPrepareForm prepareForm = mock(ImportPrepareForm.class);
        when(prepareForm.parkAfterSubmittedSelection(eq(RUN_ID), any(AiContext.class),
                eq(List.of("ORDER", "ROLE")), anyList())).thenReturn(ImportPrepareForm.ParkResult.PARK_FAILED);
        form.setImportPrepareForm(prepareForm);

        assertThatThrownBy(() -> form.hasParkedSelectDefinitionsIfDue(RUN_ID, context(Map.of()),
                List.of(submittedForm("{\"defCodes\":[\"ORDER\",\"ROLE\"]}")), List.of()))
                .isInstanceOf(HostFormParkFailedException.class)
                .hasMessageContaining("Import precheck confirmation could not be parked after definition save");
    }

    @Test
    void emptyOrInvalidSubmittedDefinitionsDoNotPark() {
        ImportDefinitionSelectionForm form = form(catalog("ORDER", "ROLE"));
        ImportPrepareForm prepareForm = mock(ImportPrepareForm.class);
        form.setImportPrepareForm(prepareForm);

        assertThat(form.hasParkedSelectDefinitionsIfDue(RUN_ID, context(Map.of()),
                List.of(submittedForm("{\"defCodes\":[]}")), List.of())).isFalse();
        assertThat(form.hasParkedSelectDefinitionsIfDue(RUN_ID, context(Map.of()),
                List.of(submittedForm("{\"defCodes\":[\"ORDER\",null]}")), List.of())).isFalse();
        verifyNoInteractions(prepareForm);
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

    @Test
    void newAndChangedNonNullContractsAreAnnotated() throws Exception {
        Method submitted = ImportDefinitionSelectionForm.class.getDeclaredMethod(
                "submittedDefinitionCodes", List.class);
        assertThat(submitted.isAnnotationPresent(NonNull.class)).as("submittedDefinitionCodes return").isTrue();

        Method buildArguments = ImportDefinitionSelectionForm.class.getDeclaredMethod(
                "buildArguments", String.class, Long.class, List.class, boolean.class);
        assertThat(buildArguments.getParameters()[0].isAnnotationPresent(NonNull.class))
                .as("buildArguments runId").isTrue();
        assertThat(buildArguments.getParameters()[1].isAnnotationPresent(NonNull.class))
                .as("buildArguments taskId").isTrue();

        Method buildOptions = ImportDefinitionSelectionForm.class.getDeclaredMethod(
                "buildOptions", Long.class, List.class, Set.class);
        assertThat(buildOptions.isAnnotationPresent(NonNull.class)).as("buildOptions return").isTrue();
        for (int index = 0; index < 3; index++) {
            int parameterIndex = index;
            assertThat(buildOptions.getParameters()[index].isAnnotationPresent(NonNull.class))
                    .as("buildOptions parameter " + parameterIndex).isTrue();
        }
    }

    private ImportDefinitionSelectionForm form(DefinitionCatalog catalog) {
        return form(catalog, this.draftStore);
    }

    private ImportDefinitionSelectionForm form(DefinitionCatalog catalog, CreateTaskDraftStore draft) {
        when(this.store.pendings(RUN_ID)).thenReturn(List.of());
        AiProperties properties = new AiProperties();
        properties.getPark().setEnabled(true);
        ImportDefinitionSelectionForm form = new ImportDefinitionSelectionForm(this.store, mock(RunRegistry.class),
                mock(ConfirmGate.class), mock(MessageJsonCodec.class), properties, catalog);
        form.setDraftStore(draft);
        return form;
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
        return arguments(form, extra, RUN_ID);
    }

    private JsonNode arguments(ImportDefinitionSelectionForm form, Map<String, Object> extra, String runId)
            throws Exception {
        Optional<String> json = form.argumentsIfDue(runId, context(extra), List.of());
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

    private static PendingToolCall submittedForm(String resultText) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-submitted-form");
        pending.setName(GenerativeFormRules.TOOL_NAME);
        pending.setKind(PendingToolCall.KIND_FRONTEND);
        pending.setStatus(PendingToolCall.FRONTEND_RESULT);
        pending.setOutcome(ToolOutcome.OK.wire());
        pending.setArguments("{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\",\"fields\":[]}}");
        pending.setResultText(resultText);
        return pending;
    }
}
