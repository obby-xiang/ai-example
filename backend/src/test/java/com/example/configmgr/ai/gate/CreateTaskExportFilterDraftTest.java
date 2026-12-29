package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.only;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CreateTaskExportFilterDraftTest {

    private static final String RUN_ID = "run-create-filter";

    private static final String SESSION_ID = "session-create-filter";

    private static final long TASK_ID = 42L;

    private final TaskService taskService = mock(TaskService.class);

    private final RunStore runStore = mock(RunStore.class);

    private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);

    private final ExportFilterSchemaService schemaService = mock(ExportFilterSchemaService.class);

    private final ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);

    private AnnotationConfigApplicationContext context;

    private RunContextRefresher refresher;

    @BeforeEach
    void setUp() {
        when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task()));
        when(this.runStore.snapshotOwner(RUN_ID)).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, SESSION_ID));
        this.context = new AnnotationConfigApplicationContext();
        this.context.getBeanFactory().registerSingleton("taskService", this.taskService);
        this.context.getBeanFactory().registerSingleton("runStore", this.runStore);
        this.context.getBeanFactory().registerSingleton("exportFilterDraftStore", this.draftStore);
        this.context.getBeanFactory().registerSingleton("exportFilterSchemaService", this.schemaService);
        this.context.getBeanFactory().registerSingleton("exportFilterConditionValidator",
                new ExportFilterConditionValidator(this.schemaService, this.optionService));
        when(this.optionService.options(anyString())).thenReturn(List.of(
                Map.of("value", "INVOICE"), Map.of("value", "VAT"), Map.of("value", "APAC")));
        when(this.schemaService.levelFor(any(), eq("FILTERS"))).thenReturn("GLOBAL");
        when(this.schemaService.levelFor(any(), eq("HTAX_A"))).thenReturn("TAX_UNIT");
        when(this.schemaService.levelFor(any(), eq("HTAX_B"))).thenReturn("TAX_UNIT");
        this.context.registerBean(RunContextRefresher.class);
        this.context.refresh();
        this.refresher = this.context.getBean(RunContextRefresher.class);
    }

    @AfterEach
    void tearDown() {
        this.context.close();
    }

    @Test
    void switchingTasksDeletesCurrentRunDraftWithoutTouchingConfirmations() {
        long nextTaskId = 43L;
        when(this.taskService.findByIdRaw(nextTaskId)).thenReturn(Optional.of(task(nextTaskId)));
        PendingToolCall createNext = settledCreateTask("""
                {"type":"EXPORT","defCodes":[],"conditions":{}}
                """);
        createNext.setCreatedTaskId(nextTaskId);
        AiContext current = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE",
                Map.of(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED, true));

        AiContext switched = this.refresher.next(RUN_ID, current, createNext).orElseThrow();

        verify(this.draftStore).delete(SESSION_ID, RUN_ID);
        verify(this.draftStore, never()).deleteConfirmed(anyString(), anyString());
        verify(this.draftStore, never()).deleteConfirmed(anyString(), anyString(), anyLong());
        assertThat(switched.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED);
    }

    @Test
    void switchingTasksClearsCreateTaskConditionsExtra() {
        long nextTaskId = 43L;
        when(this.taskService.findByIdRaw(nextTaskId)).thenReturn(Optional.of(task(nextTaskId)));
        PendingToolCall createNext = settledCreateTask("""
                {"type":"EXPORT","defCodes":[],"conditions":{}}
                """);
        createNext.setCreatedTaskId(nextTaskId);
        AiContext current = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE",
                Map.of(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
                        "{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}"));

        AiContext switched = this.refresher.next(RUN_ID, current, createNext).orElseThrow();

        assertThat(switched.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
    }

    @Test
    void createTaskMapsEveryFixedControlIntoTheCurrentRunDraft() {
        when(this.schemaService.schemaFor(any(), eq("FILTERS"))).thenReturn(List.of(
                definition("code", ExportFilterControl.EXACT_TEXT),
                definition("name", ExportFilterControl.FUZZY_TEXT),
                definition("category", ExportFilterControl.SINGLE_SELECT),
                definition("taxTypes", ExportFilterControl.MULTI_SELECT)));

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask("""
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"EQ","value":"CNY"},
                  {"fieldCode":"name","operator":"CONTAINS","value":"Renminbi"},
                  {"fieldCode":"category","operator":"EQ","value":["INVOICE"]},
                  {"fieldCode":"taxTypes","operator":"IN","value":["VAT"]}
                ]}}
                """));

        List<ExportJobInput.Item> items = writtenItems();
        assertThat(items).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("FILTERS");
            assertThat(item.conditions()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "code", "CNY", "name", "Renminbi", "category", "INVOICE", "taxTypes", List.of("VAT")));
        });
        verify(this.taskService, only()).findByIdRaw(TASK_ID);
    }

    @Test
    void createTaskSplitsMultiConfigurationConditionsIntoExistingDraftItems() {
        when(this.schemaService.schemaFor(any(), eq("HTAX_A"))).thenReturn(List.of(
                definition("codeA", ExportFilterControl.EXACT_TEXT)));
        when(this.schemaService.schemaFor(any(), eq("HTAX_B"))).thenReturn(List.of(
                definition("codeB", ExportFilterControl.EXACT_TEXT)));

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask("""
                {"type":"EXPORT","defCodes":["HTAX_A","HTAX_B"],"conditions":{"fields":[
                  {"defCode":"HTAX_A","fieldCode":"codeA","operator":"EQ","value":"A1"},
                  {"defCode":"HTAX_B","fieldCode":"codeB","operator":"EQ","value":"B1"}
                ]}}
                """));

        assertThat(writtenItems()).containsExactly(
                new ExportJobInput.Item("HTAX_A", Map.of("codeA", "A1")),
                new ExportJobInput.Item("HTAX_B", Map.of("codeB", "B1")));
    }

    @Test
    void createTaskDropsUndeclaredFieldsAndKeepsFixedSchemaPrefill() {
        when(this.schemaService.schemaFor(any(), eq("FILTERS"))).thenReturn(List.of(
                definition("code", ExportFilterControl.EXACT_TEXT)));
        String arguments = """
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{
                  "scopeKeys":["PUBLIC_SCOPE"],
                  "fields":[
                    {"fieldCode":"code","operator":"EQ","value":"CNY"},
                    {"fieldCode":"tenantId","operator":"EQ","value":"7"}
                  ]
                }}
                """;

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        assertThat(writtenItems()).singleElement().satisfies(item ->
                assertThat(item.conditions()).containsExactlyEntriesOf(Map.of("code", "CNY")));
    }

    @Test
    void createTaskKeepsParsedConditionsForLaterSelection() {
        String arguments = """
                {"type":"EXPORT","defCodes":[],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]}
                ]}}
                """;

        AiContext next = this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments)).orElseThrow();

        assertThat(next.getExtra()).containsKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
        assertThat(String.valueOf(next.getExtra().get(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS)))
                .contains("0021");
    }

    @Test
    void createTaskInitializesExplicitEmptyDraft() {
        String arguments = """
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{}}
                """;

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        assertThat(writtenItems()).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("FILTERS");
            assertThat(item.conditions()).isEmpty();
        });
    }

    @Test
    void createTaskWithoutConditionsDoesNotWriteExportDraft() {
        String arguments = """
                {"type":"IMPORT","defCodes":["FILTERS"]}
                """;

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void createTaskWithoutCandidateDefCodesDoesNotWriteEmptyDraftAndKeepsCreateConditions() {
        String arguments = """
                {"type":"EXPORT","defCodes":[],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"EQ","value":"CNY"}]}}
                """;

        AiContext next = this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments)).orElseThrow();

        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        assertThat(next.getExtra()).containsKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
    }

    @Test
    void emptyConditionFieldsInitializeAnEmptyDraftWithoutBlocking() {
        String arguments = """
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{"fields":[]}}
                """;

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        assertThat(writtenItems()).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("FILTERS");
            assertThat(item.conditions()).isEmpty();
        });
    }

    @Test
    void createTaskNullConditionsDoNotInitializeADraft() {
        this.refresher.next(RUN_ID, AiContext.empty(),
                settledCreateTask("{\"type\":\"EXPORT\",\"defCodes\":[\"FILTERS\"],\"conditions\":null}"));

        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void exportCreateWithOmittedOrNullConditionsAndEmptyDefCodesLeavesExportDraftUntouched() {
        for (String arguments : List.of(
                "{\"type\":\"EXPORT\"}",
                "{\"type\":\"EXPORT\",\"defCodes\":null}",
                "{\"type\":\"EXPORT\",\"defCodes\":[]}",
                "{\"type\":\"EXPORT\",\"conditions\":null}",
                "{\"type\":\"EXPORT\",\"defCodes\":null,\"conditions\":null}",
                "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":null}")) {
            this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));
        }

        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        verify(this.draftStore, never()).read(anyString(), anyString());
    }

    @Test
    void createTaskArrayConditionsInitializeAnEmptyDraftWithoutBlocking() {
        assertUnparseableConditionsInitializeEmptyDraft(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"FILTERS\"],\"conditions\":[]}");
    }

    @Test
    void createTaskTextualConditionsInitializeAnEmptyDraftWithoutBlocking() {
        assertUnparseableConditionsInitializeEmptyDraft(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"FILTERS\"],\"conditions\":\"\"}");
    }

    private void assertUnparseableConditionsInitializeEmptyDraft(String arguments) {
        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        assertThat(writtenItems()).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("FILTERS");
            assertThat(item.conditions()).isEmpty();
        });
    }

    @Test
    void createTaskIgnoresNonFieldsConditionPayloadWithoutBlocking() {
        String arguments = """
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{"filters":[]}}
                """;

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        assertThat(writtenItems()).singleElement().satisfies(item ->
                assertThat(item.conditions()).isEmpty());
    }

    @Test
    void createTaskSkipsBlankFieldsButKeepsOtherValues() {
        when(this.schemaService.schemaFor(any(), eq("FILTERS"))).thenReturn(List.of(
                definition("code", ExportFilterControl.EXACT_TEXT),
                definition("name", ExportFilterControl.FUZZY_TEXT),
                definition("taxTypes", ExportFilterControl.MULTI_SELECT),
                definition("regions", ExportFilterControl.MULTI_SELECT)));
        String arguments = """
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"EQ","value":"CNY"},
                  {"fieldCode":"name","operator":"CONTAINS","value":"  "},
                  {"fieldCode":"taxTypes","operator":"IN","value":[]},
                  {"fieldCode":"regions","operator":"IN","value":[" ","APAC"]}
                ]}}
                """;

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        assertThat(writtenItems()).singleElement().satisfies(item -> {
            assertThat(item.defCode()).isEqualTo("FILTERS");
            assertThat(item.conditions()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "code", "CNY", "regions", List.of("APAC")));
        });
    }

    @Test
    void createTaskSkipsAllBlankFieldsWithoutCallingOptions() {
        when(this.schemaService.schemaFor(any(), eq("FILTERS"))).thenReturn(List.of(
                definition("taxTypes", ExportFilterControl.MULTI_SELECT)));
        String arguments = """
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{"fields":[
                  {"fieldCode":"taxTypes","operator":"IN","value":[" "]}
                ]}}
                """;

        this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments));

        assertThat(writtenItems()).singleElement().satisfies(item ->
                assertThat(item.conditions()).isEmpty());
        verify(this.optionService, never()).options(anyString());
    }

    @Test
    void createTaskDraftWriteFailureIsMarkedForLaunchBlocking() throws Exception {
        when(this.schemaService.schemaFor(any(), eq("FILTERS"))).thenReturn(List.of(
                definition("code", ExportFilterControl.EXACT_TEXT)));
        IllegalStateException writeFailure = new IllegalStateException("draft write failed");
        when(this.draftStore.write(eq(SESSION_ID), eq(RUN_ID), anyList())).thenThrow(writeFailure);
        String arguments = """
                {"type":"EXPORT","defCodes":["FILTERS"],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"EQ","value":"CNY"}
                ]}}
                """;

        Throwable failure = org.assertj.core.api.Assertions.catchThrowable(
                () -> this.refresher.next(RUN_ID, AiContext.empty(), settledCreateTask(arguments)));

        assertThat(failure).isInstanceOf(IllegalStateException.class);
        assertThat(failure.getCause()).isSameAs(writeFailure);
        AiContext blocked = (AiContext) failure.getClass().getMethod("context").invoke(failure);
        assertThat(blocked.getExtra()).containsEntry(
                RunContextRefresher.EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED, Boolean.TRUE);
    }

    private ExportFilterDefinition definition(String key, ExportFilterControl control) {
        String options = control == ExportFilterControl.SINGLE_SELECT || control == ExportFilterControl.MULTI_SELECT
                ? "test-options" : null;
        return new ExportFilterDefinition(key, key, control, options, false);
    }

    private List<ExportJobInput.Item> writtenItems() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        verify(this.draftStore).write(eq(SESSION_ID), eq(RUN_ID), captor.capture());
        return captor.getValue();
    }

    private PendingToolCall settledCreateTask(String arguments) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-create-filter");
        pending.setName(RunContextRefresher.TOOL_CREATE_TASK);
        pending.setArguments(arguments);
        pending.setCreatedTaskId(TASK_ID);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        return pending;
    }

    private Task task() {
        return task(TASK_ID);
    }

    private Task task(long taskId) {
        Task task = new Task();
        task.setId(taskId);
        task.setType(Task.TaskType.EXPORT);
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        return task;
    }

}
