package com.example.configmgr.ai.slot;

import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskSlotResolverTest {

    private static final long TASK_ID = 42L;

    private final TaskService taskService = mock(TaskService.class);

    private final TaskSlotResolver resolver = new TaskSlotResolver();

    private final TaskSlotResolver withTasks = new TaskSlotResolver(this.taskService);

    @Test
    void corruptSettingsJsonFailsClosedAsUnavailable() {
        Task task = taskWithItems();
        task.setSettingsJson("{\"selectionInitialized\":");
        when(this.taskService.findById(any())).thenReturn(task);

        TaskSlots slots = this.withTasks.resolve(AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));

        assertThat(slots.isUnavailable()).isTrue();
        assertThat(slots.taskType()).isEqualTo("EXPORT");
        assertThat(slots.defCodes()).isEmpty();
        assertThat(slots.selectionInitialized()).isFalse();
        AiContext enriched = this.withTasks.enrich(AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));
        assertThat(TaskSlots.fromExtra(enriched.getExtra()).toMap()).containsEntry("unavailable", true);
    }

    @Test
    void blankAndLegalMarkerSettingsKeepExistingSemantics() {
        Task blank = taskWithItems();
        blank.setSettingsJson("   ");
        when(this.taskService.findById(any())).thenReturn(blank);
        TaskSlots blankSlots = this.withTasks.resolve(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));
        assertThat(blankSlots.isUnavailable()).isFalse();
        assertThat(blankSlots.defCodes()).isEmpty();
        assertThat(blankSlots.selectionInitialized()).isFalse();

        Task missingMarker = taskWithItems();
        missingMarker.setSettingsJson("{\"other\":true}");
        when(this.taskService.findById(any())).thenReturn(missingMarker);
        TaskSlots missingSlots = this.withTasks.resolve(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));
        assertThat(missingSlots.isUnavailable()).isFalse();
        assertThat(missingSlots.defCodes()).isEmpty();
        assertThat(missingSlots.selectionInitialized()).isFalse();

        Task falseMarker = taskWithItems("CURRENCY");
        falseMarker.setSettingsJson("{\"selectionInitialized\":false}");
        when(this.taskService.findById(any())).thenReturn(falseMarker);
        TaskSlots falseSlots = this.withTasks.resolve(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));
        assertThat(falseSlots.isUnavailable()).isFalse();
        assertThat(falseSlots.defCodes()).containsExactly("CURRENCY");
        assertThat(falseSlots.selectionInitialized()).isTrue();

        Task trueMarker = taskWithItems();
        trueMarker.setSettingsJson("{\"selectionInitialized\":true}");
        when(this.taskService.findById(any())).thenReturn(trueMarker);
        TaskSlots trueSlots = this.withTasks.resolve(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));
        assertThat(trueSlots.isUnavailable()).isFalse();
        assertThat(trueSlots.defCodes()).isEmpty();
        assertThat(trueSlots.selectionInitialized()).isTrue();
    }

    @Test
    void normalItemsWithoutSettingsRemainAvailable() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems("CURRENCY"));

        TaskSlots slots = this.withTasks.resolve(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));

        assertThat(slots.isUnavailable()).isFalse();
        assertThat(slots.defCodes()).containsExactly("CURRENCY");
        assertThat(slots.selectionInitialized()).isTrue();
    }

    @Test
    void createTaskCandidatesStandInForTheNewTask() {
        TaskSlots slots = this.resolver.resolve(createTaskContext(TASK_ID, "CURRENCY", "ROLE_DICT"));

        assertThat(slots.defCodes()).containsExactly("CURRENCY", "ROLE_DICT");
        assertThat(slots.taskType()).isEqualTo("EXPORT");
    }

    @Test
    void taskReadFailureIsThrownAtReadBoundaryInsteadOfBecomingUnavailableSlots() {
        when(this.taskService.findById(any())).thenThrow(new IllegalStateException("read failed"));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of());

        assertThatThrownBy(() -> this.withTasks.enrich(context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read failed");
        assertThatThrownBy(() -> this.withTasks.resolve(context))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read failed");
    }

    @Test
    void taskReadFailureIsNotConvertedToMissingTaskOrCreateTaskCandidates() {
        when(this.taskService.findById(any())).thenThrow(new IllegalStateException("read failed"));

        assertThatThrownBy(() -> this.withTasks.enrich(createTaskContext(TASK_ID, "CURRENCY")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read failed");
        assertThatThrownBy(() -> this.withTasks.resolve(createTaskContext(TASK_ID, "CURRENCY")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("read failed");
    }

    @Test
    void explicitTaskLookupIsUsedWithoutQueryingTaskService() {
        Task task = taskWithItems("CURRENCY");
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of());

        TaskSlots slots = this.withTasks.resolveWithTask(context, TaskSlotResolver.TaskLookup.found(TASK_ID, task));
        AiContext enriched = this.withTasks.enrichWithTask(context, TaskSlotResolver.TaskLookup.found(TASK_ID, task));

        assertThat(slots.defCodes()).containsExactly("CURRENCY");
        assertThat(TaskSlots.fromExtra(enriched.getExtra()).defCodes()).containsExactly("CURRENCY");
        verify(this.taskService, never()).findById(any());
    }

    @Test
    void notFoundLookupUsesCreateTaskCandidatesWithoutQueryingAgain() {
        TaskSlots slots = this.withTasks.resolveWithTask(createTaskContext(TASK_ID, "CURRENCY"),
                TaskSlotResolver.TaskLookup.notFound(TASK_ID));

        assertThat(slots.defCodes()).containsExactly("CURRENCY");
        assertThat(slots.toMap()).doesNotContainKey("unavailable");
        verify(this.taskService, never()).findById(any());
    }

    @Test
    void readTaskDistinguishesNotRequiredFoundAndNotFound() {
        AiContext noTask = AiContext.of("tasks", null, null, null, Map.of());
        assertThat(this.withTasks.readTask(noTask).isNotRequired()).isTrue();
        verify(this.taskService, never()).findById(any());

        Task task = taskWithItems("CURRENCY");
        when(this.taskService.findById(TASK_ID)).thenReturn(task);
        TaskSlotResolver.TaskLookup found = this.withTasks.readTask(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));
        assertThat(found.isFound()).isTrue();
        assertThat(found.task()).isSameAs(task);

        when(this.taskService.findById(TASK_ID)).thenThrow(ResourceNotFoundException.of("Task", TASK_ID));
        TaskSlotResolver.TaskLookup missing = this.withTasks.readTask(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));
        assertThat(missing.isNotFound()).isTrue();
        assertThat(missing.task()).isNull();
    }

    @Test
    void missingTaskStillUsesCreateTaskCandidates() {
        when(this.taskService.findById(any())).thenThrow(ResourceNotFoundException.of("Task", TASK_ID));

        TaskSlots slots = this.withTasks.resolve(createTaskContext(TASK_ID, "CURRENCY"));

        assertThat(slots.defCodes()).containsExactly("CURRENCY");
        assertThat(slots.toMap()).doesNotContainKey("unavailable");
    }

    @Test
    void candidatesBoundToAnotherTaskAreIgnored() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of("CURRENCY"));
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, 7L);
        AiContext otherTask = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

        assertThat(this.resolver.resolve(otherTask).defCodes()).isEmpty();
    }

    @Test
    void pageSelectionNoLongerSuppliesAuthorityForUnpersistedSelection() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems());
        AiContext page = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of("ROLE_DICT"), "selectionSynced", true));

        TaskSlots slots = this.withTasks.resolve(page);

        assertThat(slots.defCodes()).isEmpty();
        assertThat(slots.selectionInitialized()).isFalse();
    }

    @Test
    void persistedDraftWinsOverPageSelection() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems("CURRENCY"));
        AiContext page = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of("ROLE_DICT"), "selectionSynced", true));

        TaskSlots slots = this.withTasks.resolve(page);

        assertThat(slots.defCodes()).containsExactly("CURRENCY");
        assertThat(slots.selectionInitialized()).isTrue();
    }

    @Test
    void continuationSelectionUpdatePrefersMergedCandidateOverPersistedItems() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems("ORDER"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of("ORDER", "ROLE"));
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, TASK_ID);
        extra.put("createTaskSelectionUpdate", true);
        extra.put("pageId", "export");
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

        TaskSlots slots = this.withTasks.resolve(context);

        assertThat(slots.defCodes()).containsExactly("ORDER", "ROLE");
        assertThat(slots.selectionInitialized()).isFalse();
    }

    @Test
    void continuationEmptyFinalSetYieldsExplicitEmptySelection() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems("ORDER"));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of());
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, TASK_ID);
        extra.put(TaskSlotResolver.CREATE_TASK_SELECTION_UPDATE_KEY, true);
        extra.put("pageId", "export");
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

        TaskSlots slots = this.withTasks.resolve(context);

        assertThat(slots.defCodes()).isEmpty();
        assertThat(slots.selectionInitialized()).isTrue();
    }

    @Test
    void explicitEmptyPersistedSelectionWinsOverPageAndCandidates() {
        when(this.taskService.findById(any())).thenReturn(taskWithSelectionInitialized());
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of("ROLE_DICT"));
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, TASK_ID);
        extra.put("pageId", "export");
        extra.put("selectedDefs", List.of("CURRENCY"));
        extra.put("selectionSynced", true);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

        TaskSlots slots = this.withTasks.resolve(context);

        assertThat(slots.defCodes()).isEmpty();
        assertThat(slots.selectionInitialized()).isTrue();
    }

    @Test
    void explicitEmptyPersistedSelectionSurvivesEnrich() {
        when(this.taskService.findById(any())).thenReturn(taskWithSelectionInitialized());

        AiContext enriched = this.withTasks.enrich(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()));

        assertThat(enriched.getExtra()).containsKey(TaskSlots.EXTRA_KEY);
        assertThat(TaskSlots.fromExtra(enriched.getExtra()).selectionInitialized()).isTrue();
    }

    @Test
    void createTaskCandidatesApplyBeforeFirstPersistence() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems());

        TaskSlots slots = this.withTasks.resolve(createTaskContext(TASK_ID, "CURRENCY"));

        assertThat(slots.defCodes()).containsExactly("CURRENCY");
        assertThat(slots.selectionInitialized()).isFalse();
    }

    @Test
    void emptyCreateTaskCandidatesStayUninitialized() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems());

        TaskSlots slots = this.withTasks.resolve(createTaskContext(TASK_ID));

        assertThat(slots.defCodes()).isEmpty();
        assertThat(slots.selectionInitialized()).isFalse();
    }

    @Test
    void taskItemsFillWhenPageHasNotSynced() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems("CURRENCY"));

        AiContext notHydrated = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of(), "selectionSynced", false));
        assertThat(this.withTasks.resolve(notHydrated).defCodes()).containsExactly("CURRENCY");

        AiContext legacyClient = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of()));
        assertThat(this.withTasks.resolve(legacyClient).defCodes()).containsExactly("CURRENCY");

        AiContext unsynced = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of("pageId", "export"));
        assertThat(this.withTasks.resolve(unsynced).defCodes()).containsExactly("CURRENCY");
    }

    @Test
    void emptyPageSelectionCannotClearPersistedTaskItems() {
        when(this.taskService.findById(any())).thenReturn(taskWithItems("CURRENCY"));
        AiContext workspace = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of(), "selectionSynced", true));

        TaskSlots slots = this.withTasks.resolve(workspace);

        assertThat(slots.defCodes()).containsExactly("CURRENCY");
    }

    @Test
    void enrichWritesWhitelistedExtraAndSurvivesSnapshotRoundTrip() {
        AiContext enriched = this.resolver.enrich(createTaskContext(TASK_ID, "CURRENCY"));

        TaskSlots fromExtra = TaskSlots.fromExtra(enriched.getExtra());
        assertThat(fromExtra.defCodes()).containsExactly("CURRENCY");
        assertThat(TaskSlots.fromExtra(AiContext.fromMap(enriched.toMap()).getExtra()).defCodes())
                .containsExactly("CURRENCY");
    }

    @Test
    void nonStringPageIdUsesTheSameValueOfRuleAsContextBuilder() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", new StringBuilder("export"));
        extra.put("selectedDefs", List.of());
        extra.put("selectionSynced", true);
        AiContext workspace = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

        TaskSlots slots = this.withTasks.resolve(workspace);

        assertThat(slots.defCodes()).isEmpty();
    }

    @Test
    void nullContextResolvesAndEnrichesAsEmpty() {
        TaskSlots slots = this.resolver.resolve(null);
        assertThat(slots.isEmpty()).isTrue();

        AiContext enriched = this.resolver.enrich(null);
        assertThat(enriched.getExtra()).isEmpty();
    }

    @Test
    void enrichHandlesNullExtra() {
        AiContext source = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, null);
        source.setExtra(null);

        AiContext enriched = this.resolver.enrich(source);

        assertThat(enriched.getExtra()).isNotNull();
        assertThat(TaskSlots.fromExtra(enriched.getExtra()).defCodes()).isEmpty();
    }

    private static AiContext createTaskContext(long taskId, String... defCodes) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of(defCodes));
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, taskId);
        return AiContext.of("export", "EXPORT", "SELECT_DEFS", taskId, extra);
    }

    private static Task taskWithItems(String... defCodes) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        for (String defCode : defCodes) {
            TaskItem item = new TaskItem();
            item.setTaskId(TASK_ID);
            item.setDefCode(defCode);
            task.getItems().add(item);
        }
        return task;
    }

    private static Task taskWithSelectionInitialized() {
        Task task = taskWithItems();
        task.setSettingsJson("{\"selectionInitialized\":true}");
        return task;
    }

}
