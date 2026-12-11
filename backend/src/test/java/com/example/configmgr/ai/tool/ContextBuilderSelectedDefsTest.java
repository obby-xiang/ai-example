package com.example.configmgr.ai.tool;

import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * issue #3 裁决③ 用例：系统提示词里「已选配置项」的取数来源。
 *
 * <p>
 * 手动勾选/减选<b>不落库</b>（落库会把后端 {@code currentStep} 强制回退到选择步，见遗留 L-1），
 * 因此任务条目代表"上一次落库的集合"，而页面 {@code extra.selectedDefs} 才代表"用户当下选的"。
 * 两者对立时（减选场景）模型会答错 —— 本用例锁三条：
 * <ol>
 * <li>页面已同步（含<b>空集合</b>）⇒ 以页面真值为准；</li>
 * <li>页面<b>从未同步</b> ⇒ 退回任务条目（不把"不知道"当成"空选择"）；</li>
 * <li>两边都没有 ⇒ 该行仍不出现（与改动前一致）。</li>
 * </ol>
 *
 * <p>
 * 每个用例自建 mock 与数据，互不依赖（不共享字段级可变夹具）。
 */
class ContextBuilderSelectedDefsTest {

    private static final long TASK_ID = 7L;

    private final TaskService taskService = mock(TaskService.class);

    private final ContextBuilder builder = new ContextBuilder(this.taskService);

    private void givenTaskItems(String... defCodes) {
        Task task = new Task();
        task.setId(TASK_ID);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("用例任务");
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        List<TaskItem> items = new ArrayList<>();
        for (int i = 0; i < defCodes.length; i++) {
            TaskItem item = new TaskItem();
            item.setTaskId(TASK_ID);
            item.setDefCode(defCodes[i]);
            item.setSortOrder(i);
            items.add(item);
        }
        task.setItems(items);
        when(this.taskService.findById(TASK_ID)).thenReturn(task);
    }

    private static Map<String, Object> extra(String pageId, List<String> selectedDefs) {
        return extra(pageId, selectedDefs, null);
    }

    private static Map<String, Object> extra(String pageId, List<String> selectedDefs, Boolean selectionSynced) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", pageId);
        extra.put("selectedDefs", selectedDefs);
        if (selectionSynced != null) {
            extra.put("selectionSynced", selectionSynced);
        }
        return extra;
    }

    @Test
    void pageSelectionWinsOverStaleTaskItems() {
        givenTaskItems("CURRENCY", "DOC_TYPE");

        String message = this.builder.buildContextMessage(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra("export", List.of("CURRENCY"))));

        assertThat(message).contains("已选配置项: CURRENCY（来源：页面实时勾选）");
        assertThat(message).doesNotContain("DOC_TYPE");
    }

    @Test
    void emptyPageSelectionIsAuthoritativeOverNonEmptyTaskItems() {
        // 减选到空：页面已同步空集合并确认"详情已应用"（selectionSynced=true），这是有效信息，
        // 不能被"任务条目里还有两个"盖掉
        givenTaskItems("CURRENCY", "DOC_TYPE");

        String message = this.builder.buildContextMessage(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra("export", List.of(), true)));

        assertThat(message).contains("已选配置项: （空）（来源：页面实时勾选）");
        assertThat(message).doesNotContain("来源：任务条目");
        assertThat(message).doesNotContain("CURRENCY");
    }

    /**
     * 返修：<b>未水合 ≠ 用户清空</b>。任务详情还在路上（{@code selectionSynced=false}）时，
     * 页面上的空勾选只是"还不知道"，必须退回任务条目 —— 否则挂起/进页窗口会把已落库的勾选误抹成空。
     * 旧客户端不带该标记（{@code absent}）同理，保守按未同步处理。
     */
    @Test
    void emptyPageSelectionWithoutSyncedDetailFallsBackToTaskItems() {
        givenTaskItems("CURRENCY", "DOC_TYPE");

        String notHydrated = this.builder.buildContextMessage(AiContext.of("export", "EXPORT", "SELECT_DEFS",
                TASK_ID, extra("export", List.of(), false)));
        assertThat(notHydrated).as("未水合 ⇒ 退回任务条目").contains("已选配置项: CURRENCY, DOC_TYPE（来源：任务条目）");
        assertThat(notHydrated).doesNotContain("（空）（来源：页面实时勾选）");

        String legacy = this.builder.buildContextMessage(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra("export", List.of())));
        assertThat(legacy).as("无标记（旧客户端）⇒ 同样退回任务条目").contains("已选配置项: CURRENCY, DOC_TYPE（来源：任务条目）");
    }

    @Test
    void taskItemsAreTheFallbackWhenPageNeverSynced() {
        // 任务中心（pageId=tasks）不拥有选中集 ⇒ 页面态不成立，退回任务条目
        givenTaskItems("CURRENCY", "DOC_TYPE");

        String message = this.builder.buildContextMessage(
                AiContext.of("tasks", null, null, TASK_ID, extra("tasks", List.of())));

        assertThat(message).contains("已选配置项: CURRENCY, DOC_TYPE（来源：任务条目）");
    }

    @Test
    void taskItemsAreTheFallbackWhenClientNeverReportsSelectedDefs() {
        // 客户端在向导页上却根本没带 selectedDefs 键：判为"从未同步"，不得当成空选择
        givenTaskItems("CURRENCY");

        String message = this.builder.buildContextMessage(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of("pageId", "export")));

        assertThat(message).contains("已选配置项: CURRENCY（来源：任务条目）");
    }

    @Test
    void selectionOnNonWizardPageIsNotTreatedAsAuthoritative() {
        // 数据浏览页沿用了上一个任务的 taskId：这里的 selectedDefs 对该任务无意义 ⇒ 退回任务条目
        givenTaskItems("CURRENCY");

        String message = this.builder.buildContextMessage(
                AiContext.of("data", null, null, TASK_ID, extra("data", List.of("DOC_TYPE"))));

        assertThat(message).contains("已选配置项: CURRENCY（来源：任务条目）");
        assertThat(message).doesNotContain("CURRENCY, DOC_TYPE");
    }

    @Test
    void noSelectedDefsLineWhenNeitherPageNorTaskHasSelection() {
        // 页面从未同步（任务中心）且任务也没有条目 ⇒ 该行仍不出现（与改动前一致）
        givenTaskItems();

        String message = this.builder.buildContextMessage(
                AiContext.of("tasks", null, null, TASK_ID, extra("tasks", List.of())));

        assertThat(message).contains("任务: #7 [EXPORT]").doesNotContain("已选配置项");
    }

    @Test
    void emptyPageSelectionStillRendersWhenTaskHasNoItems() {
        // 页面同步了空集合就是有效信息 —— 即使任务条目也是空的，也要如实说"页面当前没勾"
        givenTaskItems();

        String message = this.builder.buildContextMessage(
                AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, extra("export", List.of(), true)));

        assertThat(message).contains("已选配置项: （空）（来源：页面实时勾选）");
    }

    @Test
    void selectionPageIdsContainOnlyExportPage() {
        // 人工导入页仍可能上报 selectedDefs，但 AI 导入对话能力已删除，且只有 export 具备
        // taskDetailReady 探针、固定选择卡仅允许 export ⇒ 页面真值只采信 export（多/少都算契约漂移）。
        assertThat(ContextBuilder.SELECTION_PAGE_IDS).containsExactly("export");
    }
}
