package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import ch.qos.logback.classic.Level;
import com.example.configmgr.common.TestLogCapture;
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
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunContextRefresherContinuationTest {

    private static final long TASK_ID = 5L;

    private static final String RUN_ID = "run-continuation-1";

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
        when(this.schemas.schemaFor(any(), eq("ORDER"))).thenReturn(List.of(
                new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("region", "区域", ExportFilterControl.EXACT_TEXT, null, false)));
        when(this.schemas.schemaFor(any(), eq("ROLE"))).thenReturn(List.of(
                new ExportFilterDefinition("roleCode", "角色", ExportFilterControl.EXACT_TEXT, null, false),
                new ExportFilterDefinition("status", "状态", ExportFilterControl.EXACT_TEXT, null, false)));
        when(this.schemas.levelFor(any(), eq("ORDER"))).thenReturn("GLOBAL");
        when(this.schemas.levelFor(any(), eq("ROLE"))).thenReturn("GLOBAL");
    }

    @Test
    void namedConfigConditionUpdateReplacesOnlyThatConfigAndKeepsOthers() {
        stubTask("ORDER", "ROLE");
        stubDraft(
                item("ORDER", Map.of("code", "CNY")),
                item("ROLE", Map.of("roleCode", "OLD", "status", "ACTIVE")));

        List<ExportJobInput.Item> written = write("[\"ORDER\",\"ROLE\"]",
                "{\"fields\":[{\"defCode\":\"ROLE\",\"fieldCode\":\"roleCode\",\"operator\":\"EQ\",\"value\":\"NEW\"}]}");

        assertThat(written).extracting(ExportJobInput.Item::defCode).containsExactly("ORDER", "ROLE");
        assertThat(written.get(0).conditions()).isEqualTo(Map.of("code", "CNY"));
        assertThat(written.get(1).conditions()).isEqualTo(Map.of("roleCode", "NEW"));
    }

    @Test
    void backgroundRefreshSkipsOnlyConfigWhoseLevelCannotBeReadAndKeepsOthers() {
        stubTask("ORDER", "ROLE");
        stubDraft(item("ROLE", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021"))));
        ExportFilterDefinition common = new ExportFilterDefinition(TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元",
                ExportFilterControl.MULTI_SELECT, null, false);
        when(this.schemas.schemaFor(any(), eq("ORDER"))).thenReturn(List.of(common));
        when(this.schemas.schemaFor(any(), eq("ROLE"))).thenReturn(List.of(common));
        when(this.schemas.levelFor(any(), eq("ORDER"))).thenReturn("TAX_UNIT");
        when(this.schemas.levelFor(any(), eq("ROLE"))).thenThrow(new IllegalStateException("catalog down"));

        List<ExportJobInput.Item> written;
        try (TestLogCapture capture = TestLogCapture.attachTo(ExportFilterConditionValidator.class)) {
            written = write("[\"ORDER\",\"ROLE\"]",
                    "{\"fields\":["
                            + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]},"
                            + "{\"defCode\":\"ROLE\",\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                            + "\"value\":[\"0031\"]}]}");
            assertThat(capture.messages(Level.WARN))
                    .anyMatch(message -> message.contains("skipping defCode=ROLE"));
        }
        assertThat(written).containsExactly(
                item("ORDER", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021"))),
                item("ROLE", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021"))));
    }

    @Test
    void backgroundRefreshSkipsOnlyConfigWhoseLevelIsNullAndKeepsOthers() {
        stubTask("ORDER", "ROLE");
        stubDraft(item("ROLE", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021"))));
        ExportFilterDefinition common = new ExportFilterDefinition(TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元",
                ExportFilterControl.MULTI_SELECT, null, false);
        when(this.schemas.schemaFor(any(), eq("ORDER"))).thenReturn(List.of(common));
        when(this.schemas.schemaFor(any(), eq("ROLE"))).thenReturn(List.of(common));
        when(this.schemas.levelFor(any(), eq("ORDER"))).thenReturn("TAX_UNIT");
        when(this.schemas.levelFor(any(), eq("ROLE"))).thenReturn(null);

        List<ExportJobInput.Item> written;
        try (TestLogCapture capture = TestLogCapture.attachTo(ExportFilterConditionValidator.class)) {
            written = write("[\"ORDER\",\"ROLE\"]",
                    "{\"fields\":["
                            + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]},"
                            + "{\"defCode\":\"ROLE\",\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                            + "\"value\":[\"0031\"]}]}");
            assertThat(capture.messages(Level.WARN))
                    .anyMatch(message -> message.contains("skipping defCode=ROLE"));
        }
        assertThat(written).containsExactly(
                item("ORDER", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021"))),
                item("ROLE", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021"))));
    }

    @Test
    void sameConfigConditionUpdateUsesCompleteReplacementAndDropsOmittedFields() {
        stubTask("ROLE");
        stubDraft(item("ROLE", Map.of("roleCode", "OLD", "status", "ACTIVE")));

        List<ExportJobInput.Item> written = write("[\"ROLE\"]",
                "{\"fields\":[{\"defCode\":\"ROLE\",\"fieldCode\":\"roleCode\",\"operator\":\"EQ\",\"value\":\"NEW\"}]}");

        assertThat(written).hasSize(1);
        assertThat(written.getFirst().conditions()).isEqualTo(Map.of("roleCode", "NEW"));
    }

    @Test
    void emptyConditionsClearAllFinalConfigs() {
        stubTask("ORDER", "ROLE");
        stubDraft(
                item("ORDER", Map.of("code", "CNY")),
                item("ROLE", Map.of("roleCode", "OLD")));

        List<ExportJobInput.Item> written = write("[\"ORDER\",\"ROLE\"]", "{}");

        assertThat(written).extracting(ExportJobInput.Item::conditions)
                .containsExactly(Map.of(), Map.of());
    }

    @Test
    void absentConditionsKeepTheLatestDraftUntouched() {
        stubTask("ORDER", "ROLE");

        this.refresher.next(RUN_ID, context(), settled("{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,"
                + "\"defCodes\":[\"ORDER\",\"ROLE\"],\"conditions\":null}")).orElseThrow();

        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
    }

    @Test
    void emptyDefCodesWithoutClearDoesNotSetSelectionPending() {
        stubTask("ORDER");
        stubDraft(item("ORDER", Map.of("code", "CNY")));

        AiContext next = next("[]", "{}");

        assertThat(next.getExtra()).doesNotContainKey(TaskSlotResolver.CREATE_TASK_SELECTION_UPDATE_KEY);
        assertThat(next.getExtra()).containsEntry(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES, List.of("ORDER"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        verify(this.draftStore).write(org.mockito.ArgumentMatchers.eq("session-1"),
                org.mockito.ArgumentMatchers.eq(RUN_ID), captor.capture());
        assertThat(captor.getValue()).extracting(ExportJobInput.Item::defCode).containsExactly("ORDER");
        assertThat(captor.getValue()).extracting(ExportJobInput.Item::conditions).containsExactly(Map.of());
    }

    @Test
    void clearDefinitionsTrueCreatesEmptyPendingCandidateAndClearsDraft() {
        stubTask("ORDER");
        stubDraft(item("ORDER", Map.of("code", "CNY")));

        AiContext next = nextWithClear("[]", "{}");

        TaskSlots slots = TaskSlots.fromExtra(next.getExtra());
        assertThat(slots.defCodes()).isEmpty();
        assertThat(slots.selectionInitialized()).isTrue();
        assertThat(next.getExtra()).containsEntry(TaskSlotResolver.CREATE_TASK_SELECTION_UPDATE_KEY, true);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        verify(this.draftStore).write(org.mockito.ArgumentMatchers.eq("session-1"),
                org.mockito.ArgumentMatchers.eq(RUN_ID), captor.capture());
        assertThat(captor.getValue()).isEmpty();
    }

    @Test
    void continuationDefCodesUseTheExactFinalSetInTheFilterDraft() {
        stubTask("ORDER", "ROLE");
        stubDraft(item("ORDER", Map.of("code", "CNY")));

        AiContext next = next("[\"ROLE\"]", "{}");

        assertThat(next.getExtra()).containsEntry(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES, List.of("ROLE"));
        assertThat(next.getExtra()).containsEntry(TaskSlotResolver.CREATE_TASK_SELECTION_UPDATE_KEY, true);
        assertThat(TaskSlots.fromExtra(next.getExtra()).defCodes()).containsExactly("ROLE");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        verify(this.draftStore).write(org.mockito.ArgumentMatchers.eq("session-1"),
                org.mockito.ArgumentMatchers.eq(RUN_ID), captor.capture());
        assertThat(captor.getValue()).extracting(ExportJobInput.Item::defCode).containsExactly("ROLE");
    }

    @Test
    void taskSwitchClearsScopedStateOnlyWhenTheAuthoritativeTaskIdChanges() {
        stubTask("ORDER");
        String settled = "{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ORDER\"],\"conditions\":{}}";

        this.refresher.next(RUN_ID, contextWithTaskId(null), settled(settled));
        verify(this.draftStore).delete("session-1", RUN_ID);

        clearInvocations(this.draftStore);
        this.refresher.next(RUN_ID, contextWithTaskId(TASK_ID), settled(settled));
        verify(this.draftStore, never()).delete(anyString(), anyString());

        clearInvocations(this.draftStore);
        this.refresher.next(RUN_ID, contextWithTaskId(6L), settled(settled));
        verify(this.draftStore).delete("session-1", RUN_ID);
    }

    private static AiContext contextWithTaskId(Long taskId) {
        return AiContext.of("export", "EXPORT", "SELECT_DEFS", taskId, "ACTIVE", Map.of());
    }

    private AiContext next(String defCodes, String conditions) {
        return this.refresher.next(RUN_ID, context(), settled("{\"type\":\"EXPORT\","
                + "\"continuationOfTaskId\":5,\"defCodes\":" + defCodes + ",\"conditions\":" + conditions + "}"))
                .orElseThrow();
    }

    private AiContext nextWithClear(String defCodes, String conditions) {
        return this.refresher.next(RUN_ID, context(), settled("{\"type\":\"EXPORT\","
                + "\"continuationOfTaskId\":5,\"clearDefinitions\":true,\"defCodes\":" + defCodes
                + ",\"conditions\":" + conditions + "}")).orElseThrow();
    }

    private List<ExportJobInput.Item> write(String defCodes, String conditions) {
        next(defCodes, conditions);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExportJobInput.Item>> captor = ArgumentCaptor.forClass(List.class);
        verify(this.draftStore).write(org.mockito.ArgumentMatchers.eq("session-1"),
                org.mockito.ArgumentMatchers.eq(RUN_ID), captor.capture());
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

    private void stubDraft(ExportJobInput.Item... items) {
        when(this.draftStore.read("session-1", RUN_ID))
                .thenReturn(new ExportFilterDraftStore.Draft(List.of(items), 3L));
    }

    private static PendingToolCall settled(String arguments) {
        PendingToolCall settled = new PendingToolCall();
        settled.setToolCallId("call-continuation-1");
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

    private static ExportJobInput.Item item(String defCode, Map<String, Object> conditions) {
        return new ExportJobInput.Item(defCode, conditions);
    }


}
