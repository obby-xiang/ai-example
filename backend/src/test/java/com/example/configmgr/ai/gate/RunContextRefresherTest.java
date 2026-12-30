package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunContextRefresherTest {

    private static final long TASK_ID = 5L;

    private static final String RUN_ID = "run-refresher-d3";

    private static final String DEF = "MERP_HTAX_SS_140";

    private final TaskService taskService = mock(TaskService.class);

    private final RunStore runStore = mock(RunStore.class);

    private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);

    private final ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);

    private final ExportFilterOptionService optionService = mock(ExportFilterOptionService.class);

    private final ExportFilterConditionValidator validator =
            new ExportFilterConditionValidator(this.schemas, this.optionService);

    private final RunContextRefresher refresher = new RunContextRefresher(this.taskService);

    @BeforeEach
    void setUp() {
        when(this.runStore.snapshotOwner(RUN_ID))
                .thenReturn(new RunStore.SnapshotOwner(RunStore.SnapshotOwner.State.ATTRIBUTED, "session-1"));
        when(this.optionService.taxUnits()).thenReturn(new TaxUnitCatalog().enabledUnits());
        this.refresher.setExportFilterDependencies(this.runStore, this.draftStore, this.validator);
        when(this.schemas.schemaFor(any(), eq(DEF))).thenReturn(List.of(common()));
        when(this.schemas.levelFor(any(), eq(DEF))).thenReturn("TAX_UNIT");
    }

    @Test
    void emptyFinalDefCodesWithoutClearKeepsCreateConditionsAndDoesNotWriteEmptyDraft() {
        stubTask();

        AiContext next = this.refresher.next(RUN_ID, context(), settled(
                "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":{\"fields\":["
                        + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}"))
                .orElseThrow();

        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        assertThat(next.getExtra()).containsKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
    }

    @Test
    void clearDefinitionsTrueStillWritesExplicitEmptyDraft() {
        stubTask();

        this.refresher.next(RUN_ID, context(), settled(
                "{\"type\":\"EXPORT\",\"clearDefinitions\":true,\"defCodes\":[],\"conditions\":{}}"))
                .orElseThrow();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        verify(this.draftStore).write(eq("session-1"), eq(RUN_ID), captor.capture());
        assertThat(captor.getValue()).isEmpty();
    }

    @Test
    void initialTaxUnitCondition0021IsPrefilledIntoDraft() {
        stubTask(DEF);

        List<ExportJobInput.Item> written = write("{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}");

        assertThat(written).containsExactly(new ExportJobInput.Item(DEF,
                Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021"))));
    }

    @Test
    void invalidInitial8848IsNotWrittenIntoDraft() {
        stubTask(DEF);

        List<ExportJobInput.Item> written = write("{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"8848\"]}]}");

        assertThat(written).containsExactly(new ExportJobInput.Item(DEF, Map.of()));
    }

    @Test
    void existingDraftItemWithExplicitEmptyConditionWinsOverCreatePrefill() {
        stubTask(DEF);
        when(this.draftStore.read("session-1", RUN_ID)).thenReturn(new ExportFilterDraftStore.Draft(
                List.of(new ExportJobInput.Item(DEF, Map.of())), 3L));

        List<ExportJobInput.Item> written = write("{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}");

        assertThat(written).containsExactly(new ExportJobInput.Item(DEF, Map.of()));
    }

    @Test
    void createTaskConditionSnapshotPreservesDecimalScaleAndJsonNull() {
        stubTask();

        AiContext next = this.refresher.next(RUN_ID, context(), settled(
                "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":{\"fields\":["
                        + "{\"fieldCode\":\"rate\",\"operator\":\"EQ\",\"value\":1.2300}],\"nil\":null}}"))
                .orElseThrow();

        assertThat(String.valueOf(next.getExtra().get(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS)))
                .contains("\"value\":1.2300")
                .contains("\"nil\":null");
    }

    private List<ExportJobInput.Item> write(String conditions) {
        this.refresher.next(RUN_ID, context(), settled("{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,"
                + "\"defCodes\":[\"" + DEF + "\"],\"conditions\":" + conditions + "}")).orElseThrow();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        verify(this.draftStore).write(eq("session-1"), eq(RUN_ID), captor.capture());
        return captor.getValue();
    }

    private void stubTask(String... defCodes) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("导出任务");
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        for (String defCode : defCodes) {
            TaskItem item = new TaskItem();
            item.setTaskId(TASK_ID);
            item.setDefCode(defCode);
            task.getItems().add(item);
        }
        when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
    }

    private static ExportFilterDefinition common() {
        return new ExportFilterDefinition(TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元",
                ExportFilterControl.MULTI_SELECT, null, false);
    }

    private static PendingToolCall settled(String arguments) {
        PendingToolCall settled = new PendingToolCall();
        settled.setToolCallId("call-create-d3");
        settled.setName(AiToolNames.CREATE_TASK);
        settled.setArguments(arguments);
        settled.setStatus(PendingToolCall.APPROVED);
        settled.setOutcome(ToolOutcome.OK.wire());
        settled.setCreatedTaskId(TASK_ID);
        return settled;
    }

    private static AiContext context() {
        return AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());
    }
}
