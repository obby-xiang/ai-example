package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.CreateTaskDraftStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RunContextRefresherImportCreateTest {

    private static final String RUN_ID = "run-refresh-import";

    private static final long TASK_ID = 42L;

    private final TaskService taskService = mock(TaskService.class);

    private final RunStore runStore = mock(RunStore.class);

    private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);

    private final ExportFilterConditionValidator validator = mock(ExportFilterConditionValidator.class);

    private final CreateTaskDraftStore createTaskDraftStore = mock(CreateTaskDraftStore.class);

    private final RunContextRefresher refresher = new RunContextRefresher(this.taskService);

    @BeforeEach
    void setUp() {
        when(this.runStore.snapshotOwner(RUN_ID)).thenReturn(new RunStore.SnapshotOwner(
                RunStore.SnapshotOwner.State.ATTRIBUTED, "session-1"));
        this.refresher.setExportFilterDependencies(this.runStore, this.draftStore, this.validator);
        this.refresher.setDraftStore(this.createTaskDraftStore);
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.IMPORT);
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.ACTIVE);
        when(this.taskService.findByIdRaw(TASK_ID)).thenReturn(Optional.of(task));
    }

    @Test
    void importCreateBindsTaskPageAndCandidatesWithoutExportDraft() {
        PendingToolCall settled = settledCreateTask(
                "{\"taskType\":\"IMPORT\",\"type\":\"IMPORT\",\"defCodes\":[\"A\"],\"openWizard\":true}");

        AiContext next = this.refresher.next(RUN_ID, AiContext.empty(), settled).orElseThrow();

        assertThat(next.getTaskId()).isEqualTo(TASK_ID);
        assertThat(next.getTaskType()).isEqualTo("IMPORT");
        assertThat(next.getStep()).isEqualTo("UPLOAD");
        assertThat(next.getPage()).isEqualTo("import");
        assertThat(next.getExtra()).containsEntry(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES, java.util.List.of("A"));
        assertThat(next.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        verify(this.draftStore, never()).read(anyString(), anyString());
        verify(this.validator, never()).buildDraftItems(anyList(), any());
        verify(this.createTaskDraftStore).save(RUN_ID, TASK_ID, java.util.List.of("A"));
    }

    @Test
    void importCreateWithoutDefCodesBindsImportPageAndLeavesSelectionUninitialized() {
        PendingToolCall omitted = settledCreateTask("{\"taskType\":\"IMPORT\",\"openWizard\":true}");
        PendingToolCall empty = settledCreateTask(
                "{\"taskType\":\"IMPORT\",\"defCodes\":[],\"openWizard\":true}");

        AiContext omittedNext = this.refresher.next(RUN_ID, AiContext.empty(), omitted).orElseThrow();
        AiContext emptyNext = this.refresher.next(RUN_ID, AiContext.empty(), empty).orElseThrow();
        for (AiContext next : java.util.List.of(omittedNext, emptyNext)) {
            assertThat(next.getTaskId()).isEqualTo(TASK_ID);
            assertThat(next.getTaskType()).isEqualTo("IMPORT");
            assertThat(next.getPage()).isEqualTo("import");
            assertThat(next.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
            TaskSlots slots = TaskSlots.fromExtra(next.getExtra());
            assertThat(slots.defCodes()).isEmpty();
            assertThat(slots.hasDefCodes()).isFalse();
            assertThat(slots.selectionInitialized()).isFalse();
        }
        assertThat(omittedNext.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_DEF_CODES);
        verify(this.draftStore, never()).write(anyString(), anyString(), anyList());
        verify(this.createTaskDraftStore, never()).save(anyString(), anyLong(), anyList());
    }

    @Test
    void importCreateOpenWizardFalseDoesNotSwitchPage() {
        PendingToolCall settled = settledCreateTask(
                "{\"taskType\":\"IMPORT\",\"defCodes\":[\"A\"],\"openWizard\":false}");
        AiContext current = AiContext.of("tasks", null, null, null, null, new java.util.LinkedHashMap<>());

        AiContext next = this.refresher.next(RUN_ID, current, settled).orElseThrow();

        assertThat(next.getTaskId()).isEqualTo(TASK_ID);
        assertThat(next.getTaskType()).isEqualTo("IMPORT");
        assertThat(next.getPage()).isEqualTo("tasks");
        assertThat(next.getExtra()).doesNotContainKey(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
    }

    private static PendingToolCall settledCreateTask(String arguments) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId("call-create-import");
        pending.setName(RunContextRefresher.TOOL_CREATE_TASK);
        pending.setArguments(arguments);
        pending.setCreatedTaskId(TASK_ID);
        pending.setStatus(PendingToolCall.EXECUTED);
        pending.setOutcome(ToolOutcome.OK.wire());
        return pending;
    }
}
