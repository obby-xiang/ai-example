package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.slot.TaskSlots;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ContextBuilderTaskSlotsTest {

    private final ContextBuilder builder = new ContextBuilder(null);

    @Test
    void taskSlotsAreRenderedAsDataInsideWorkspaceState() {
        TaskSlots slots = new TaskSlots("EXPORT", List.of("CURRENCY"));
        AiContext context = AiContext.of("tasks", null, null, null,
                Map.of(TaskSlots.EXTRA_KEY, slots.toMap()));

        String text = this.builder.buildContextMessage(context);

        assertThat(text).contains("任务槽位");
        assertThat(text).contains("已确定任务类型: EXPORT");
        assertThat(text).contains("已确定配置项: CURRENCY");
        assertThat(text.indexOf("任务槽位")).isLessThan(text.indexOf(ContextBuilder.WORKSPACE_STATE_CLOSE));
    }

    @Test
    void unavailableTaskSlotsAreDisclosedWithoutCollectingMissingSlots() {
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L,
                Map.of(TaskSlots.EXTRA_KEY, Map.of("taskType", "EXPORT", "unavailable", true)));

        String text = this.builder.buildContextMessage(context);

        assertThat(text).contains("任务槽位").contains("暂不可用");
        assertThat(text).doesNotContain("缺失（需要时");
    }

    @Test
    void emptyTaskSlotsDoNotAddNoise() {
        AiContext context = AiContext.of("tasks", null, null, null,
                Map.of(TaskSlots.EXTRA_KEY, TaskSlots.empty().toMap()));

        String text = this.builder.buildContextMessage(context);

        assertThat(text).doesNotContain("任务槽位");
    }

    @Test
    void importTaskRendersOnlyDefinitionSelection() {
        TaskSlots slots = new TaskSlots("IMPORT", List.of("CURRENCY"));
        AiContext context = AiContext.of("import", "IMPORT", "PRECHECK", null,
                Map.of(TaskSlots.EXTRA_KEY, slots.toMap()));

        String text = this.builder.buildContextMessage(context);

        assertThat(text).contains("已确定配置项: CURRENCY");
        assertThat(text).doesNotContain("筛选");
    }

    @Test
    void missingDefinitionsRemainTheOnlyMissingSlot() {
        TaskSlots slots = new TaskSlots("EXPORT", List.of());
        AiContext context = AiContext.of("export", "EXPORT", null, null,
                Map.of(TaskSlots.EXTRA_KEY, slots.toMap()));

        String text = this.builder.buildContextMessage(context);

        assertThat(text).contains("配置项编码集合为空（只表示此槽位没有非空编码；是否初始化、是否显式清空以页面选择状态或 get_workspace_state 为准）");
        assertThat(text).doesNotContain("筛选");
    }

}
