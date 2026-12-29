package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResumeDraftSnapshotFailureTest {

    private static final long TASK_ID = 5L;
    private static final String RUN_ID = "run-resume-snapshot-failure";

    @Test
    void resumeDraftRebuildPropagatesSnapshotReadFailureThroughDraftWriteBoundary() {
        IllegalStateException catalogDown = new IllegalStateException("catalog down");
        TaskService taskService = mock(TaskService.class);
        RunStore runStore = mock(RunStore.class);
        ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
        ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
        ExportFilterOptionService options = mock(ExportFilterOptionService.class);
        when(runStore.snapshotOwner(RUN_ID))
                .thenReturn(new RunStore.SnapshotOwner(RunStore.SnapshotOwner.State.ATTRIBUTED, "session-1"));
        when(options.taxUnits()).thenReturn(new TaxUnitCatalog().enabledUnits());
        when(schemas.snapshot()).thenThrow(catalogDown);
        RunContextRefresher refresher = new RunContextRefresher(taskService);
        refresher.setExportFilterDependencies(runStore, draftStore,
                new ExportFilterConditionValidator(schemas, options));
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("导出任务");
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        TaskItem item = new TaskItem();
        item.setTaskId(TASK_ID);
        item.setDefCode("CURRENCY");
        task.getItems().add(item);
        when(taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
        PendingToolCall settled = new PendingToolCall();
        settled.setToolCallId("call-create-resume");
        settled.setName(AiToolNames.CREATE_TASK);
        settled.setArguments("{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"0021\"]}]}}");
        settled.setStatus(PendingToolCall.APPROVED);
        settled.setOutcome(ToolOutcome.OK.wire());
        settled.setCreatedTaskId(TASK_ID);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of());

        assertThatThrownBy(() -> refresher.next(RUN_ID, context, settled))
                .isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
                .satisfies(ex -> assertThat(ex.getCause()).isSameAs(catalogDown));
        verify(draftStore, never()).write(anyString(), anyString(), anyList());
        verify(schemas, never()).schemaFor(anyString());
        verify(schemas, never()).displayNameFor(anyString());
        verify(schemas, never()).levelFor(anyString());
    }
}
