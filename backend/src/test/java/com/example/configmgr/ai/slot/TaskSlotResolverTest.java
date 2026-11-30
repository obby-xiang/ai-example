package com.example.configmgr.ai.slot;

import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.history.SyntheticMessages;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TaskSlotResolverTest {

    private static final long TASK_ID = 42L;

    private final TaskService taskService = mock(TaskService.class);

    private final TaskSlotResolver resolver = new TaskSlotResolver();

    private final TaskSlotResolver withTasks = new TaskSlotResolver(this.taskService);

    @Test
    void freeTextNoLongerFillsSlots() {
        TaskSlots current = this.resolver.resolve(AiContext.empty(), "帮我导出 CURRENCY，条件 code = CNY", List.of());
        assertThat(current.defCodes()).isEmpty();
        assertThat(current.taskType()).isNull();

        TaskSlots history = this.resolver.resolve(AiContext.empty(), "继续",
                List.of("帮我导出 CURRENCY，筛选 code = CNY"));
        assertThat(history.defCodes()).isEmpty();
    }

    @Test
    void createTaskCandidatesStandInForTheNewTask() {
        TaskSlots slots = this.resolver.resolve(createTaskContext(TASK_ID, "CURRENCY", "ROLE_DICT"), null, List.of());

        assertThat(slots.defCodes()).containsExactly("CURRENCY", "ROLE_DICT");
        assertThat(slots.taskType()).isEqualTo("EXPORT");
    }

    @Test
    void taskReadFailureCannotBeTreatedAsMissingDefinitions() {
        when(this.taskService.findById(any())).thenThrow(new IllegalStateException("read failed"));
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of());

        AiContext enriched = this.withTasks.enrich(context, null, List.of());
        boolean accepted = new GenerativeFormGuard(new com.fasterxml.jackson.databind.ObjectMapper())
                .inspectArguments(GenerativeFormRules.TOOL_NAME,
                        "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"scenario\":\"CLARIFY\",\"fields\":["
                                + "{\"key\":\"defs\",\"label\":\"配置项\",\"type\":\"text\"}]}}", enriched)
                .accepted();

        assertThat(accepted).isFalse();
    }

    @Test
    void taskReadFailureDoesNotFallBackToCreateTaskCandidates() {
        when(this.taskService.findById(any())).thenThrow(new IllegalStateException("read failed"));

        AiContext enriched = this.withTasks.enrich(createTaskContext(TASK_ID, "CURRENCY"), null, List.of());
        TaskSlots slots = TaskSlots.fromExtra(enriched.getExtra());

        assertThat(slots.toMap()).containsEntry("unavailable", true);
        assertThat(slots.defCodes()).isEmpty();
    }

    @Test
    void missingTaskStillUsesCreateTaskCandidates() {
        when(this.taskService.findById(any())).thenThrow(ResourceNotFoundException.of("Task", TASK_ID));

        TaskSlots slots = this.withTasks.resolve(createTaskContext(TASK_ID, "CURRENCY"), null, List.of());

        assertThat(slots.defCodes()).containsExactly("CURRENCY");
        assertThat(slots.toMap()).doesNotContainKey("unavailable");
    }

    @Test
    void candidatesBoundToAnotherTaskAreIgnored() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of("CURRENCY"));
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, 7L);
        AiContext otherTask = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

        assertThat(this.resolver.resolve(otherTask, null, List.of()).defCodes()).isEmpty();
    }

    @Test
    void pageSelectionWinsOverCandidates() {
        Map<String, Object> candidates = new LinkedHashMap<>();
        candidates.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of("CURRENCY"));
        candidates.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, TASK_ID);
        Map<String, Object> selected = new LinkedHashMap<>(candidates);
        selected.putAll(Map.of("pageId", "export", "selectedDefs", List.of("ROLE_DICT"), "selectionSynced", true));
        AiContext workspace = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, selected);
        Map<String, Object> reselected = new LinkedHashMap<>(candidates);
        reselected.putAll(Map.of("pageId", "export", "selectedDefs", List.of("CURRENCY"), "selectionSynced", true));
        AiContext replaced = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, reselected);

        assertThat(this.resolver.resolve(workspace, null, List.of()).defCodes()).containsExactly("ROLE_DICT");
        assertThat(this.resolver.resolve(replaced, null, List.of()).defCodes()).containsExactly("CURRENCY");
    }

    @Test
    void taskItemsFillWhenPageHasNotSynced() {
        when(this.taskService.findById(any())).thenReturn(task("CURRENCY"));

        AiContext notHydrated = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of(), "selectionSynced", false));
        assertThat(this.withTasks.resolve(notHydrated, null, List.of()).defCodes()).containsExactly("CURRENCY");

        AiContext legacyClient = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of()));
        assertThat(this.withTasks.resolve(legacyClient, null, List.of()).defCodes()).containsExactly("CURRENCY");

        AiContext unsynced = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of("pageId", "export"));
        assertThat(this.withTasks.resolve(unsynced, null, List.of()).defCodes()).containsExactly("CURRENCY");
    }

    @Test
    void explicitEmptyPageSelectionIsAuthoritativeAndDoesNotResurrectTaskItems() {
        when(this.taskService.findById(any())).thenReturn(task("CURRENCY"));
        AiContext workspace = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID,
                Map.of("pageId", "export", "selectedDefs", List.of(), "selectionSynced", true));

        TaskSlots slots = this.withTasks.resolve(workspace, null, List.of());

        assertThat(slots.defCodes()).isEmpty();
    }

    @Test
    void enrichWritesWhitelistedExtraAndSurvivesSnapshotRoundTrip() {
        AiContext enriched = this.resolver.enrich(createTaskContext(TASK_ID, "CURRENCY"), null, List.of());

        TaskSlots fromExtra = TaskSlots.fromExtra(enriched.getExtra());
        assertThat(fromExtra.defCodes()).containsExactly("CURRENCY");
        assertThat(TaskSlots.fromExtra(AiContext.fromMap(enriched.toMap()).getExtra()).defCodes())
                .containsExactly("CURRENCY");
    }

    @Test
    void syntheticSummaryIsNotTreatedAsUserText() {
        Message summary = UserMessage.builder()
                .text("用户要求导出 CURRENCY，筛选 code = CNY")
                .metadata(Map.of(SyntheticMessages.COMPACTED_FROM, "turn-1"))
                .build();

        AiContext enriched = this.resolver.enrich(AiContext.empty(), "", List.of(summary));
        TaskSlots slots = TaskSlots.fromExtra(enriched.getExtra());

        assertThat(slots.defCodes()).isEmpty();
    }

    @Test
    void nonStringPageIdUsesTheSameValueOfRuleAsContextBuilder() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", new StringBuilder("export"));
        extra.put("selectedDefs", List.of());
        extra.put("selectionSynced", true);
        AiContext workspace = AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra);

        TaskSlots slots = this.withTasks.resolve(workspace, null, List.of());

        assertThat(slots.defCodes()).isEmpty();
    }

    private static AiContext createTaskContext(long taskId, String... defCodes) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY, List.of(defCodes));
        extra.put(TaskSlotResolver.CREATE_TASK_TASK_ID_KEY, taskId);
        return AiContext.of("export", "EXPORT", "SELECT_DEFS", taskId, extra);
    }

    private static Task task(String defCode) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        TaskItem item = new TaskItem();
        item.setTaskId(TASK_ID);
        item.setDefCode(defCode);
        task.getItems().add(item);
        return task;
    }

}
