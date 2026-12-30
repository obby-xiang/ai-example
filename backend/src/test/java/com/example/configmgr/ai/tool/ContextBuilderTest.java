package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.slot.TaskSlotResolver.TaskLookup;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.task.entity.ReviewStatus;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.ReviewService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContextBuilderTest {

    private final ContextBuilder builder = new ContextBuilder(mock(TaskService.class));

    @Test
    void workbookIdAndWorkbooksEnterTheModelVisibleContext() {
        AiContext ctx = AiContext.of("excel-editor", null, null, null, Map.of(
                "pageId", "excel-editor",
                "workbookId", "7:DEMO",
                "workbooks", List.of(
                        Map.of("workbookId", "7:DEMO", "defCode", "DEMO", "name", "演示配置"),
                        Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一配置"))));

        String message = builder.buildContextMessage(ctx);

        assertThat(message).contains("excel-editor");
        assertThat(message).as("当前 workbookId 进入模型载荷").contains("workbookId=7:DEMO");
        assertThat(message).as("完整任务条目列表进入模型载荷")
                .contains("workbooks=")
                .contains("7:DEMO")
                .contains("7:OTHER")
                .contains("DEMO")
                .contains("OTHER")
                .contains("演示配置")
                .contains("另一配置");
    }

    @Test
    void nonWhitelistedExtraKeysStillDoNotEnterTheModelPayload() {
        AiContext ctx = AiContext.of("excel-editor", null, null, null, Map.of(
                "workbookId", "7:DEMO",
                "cells", List.of("secret-cell")));

        String message = builder.buildContextMessage(ctx);

        assertThat(message).contains("workbookId=7:DEMO").doesNotContain("secret-cell");
    }

    @Test
    void workbookListOmitsWholeEntriesWithCountAndKeepsNormalWorkbookIdComplete() throws Exception {
        java.util.List<Map<String, String>> workbooks = new java.util.ArrayList<>();
        for (int i = 0; i < 30; i++) {
            workbooks.add(Map.of("workbookId", "7:W-" + i + "-" + "B".repeat(120),
                    "defCode", "W" + i, "name", "工作簿" + i + "-" + "名".repeat(20)));
        }
        AiContext ctx = AiContext.of("excel-editor", null, null, null, Map.of(
                "pageId", "excel-editor",
                "workbookId", "7:DEMO",
                "workbooks", workbooks));

        String message = builder.buildContextMessage(ctx);

        assertThat(message).as("单值上限内的 workbookId 必须完整").contains("workbookId=7:DEMO");
        int begin = message.indexOf("workbooks=[");
        assertThat(begin).isGreaterThan(-1);
        int end = message.indexOf(']', begin);
        assertThat(end).isGreaterThan(begin);
        String arrayJson = message.substring(begin + "workbooks=".length(), end + 1);
        com.fasterxml.jackson.databind.JsonNode parsed = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                .readTree(arrayJson);
        assertThat(parsed.isArray()).as("列表必须仍是完整 JSON 数组（不得截半对象）").isTrue();
        int included = parsed.size();
        assertThat(included).as("超预算时省略完整条目").isBetween(1, 29);
        for (com.fasterxml.jackson.databind.JsonNode item : parsed) {
            assertThat(item.has("workbookId") && item.has("defCode") && item.has("name"))
                    .as("每个保留条目必须是完整对象").isTrue();
        }
        int omitted = workbooks.size() - included;
        assertThat(message).as("明确省略数量").contains("另有 " + omitted + " 项因超出上下文预算被省略");
        String lastId = workbooks.get(workbooks.size() - 1).get("workbookId");
        assertThat(message).as("整条省略的条目不得出现半个 ID").doesNotContain(lastId.substring(0, 20));
        assertThat(arrayJson).as("条目不得被截断标记破坏").doesNotContain("…");
    }

    @Test
    void workbookIdOverValueLimitIsOmittedWholeWithMarkerNeverTruncated() {
        String longWorkbookId = "7:" + "A".repeat(ContextBuilder.EXTRA_VALUE_MAX_CHARS + 100);
        AiContext ctx = AiContext.of("excel-editor", null, null, null, Map.of(
                "pageId", "excel-editor",
                "workbookId", longWorkbookId));

        String message = builder.buildContextMessage(ctx);

        assertThat(message).as("超长 workbookId 不得以任何截半形态进入系统消息")
                .doesNotContain("AAAA").doesNotContain("7:A");
        assertThat(message).as("整值省略必须明确标记").contains("workbookId=（超出单值上限，已省略）");
        assertThat(message.length()).as("有界：不得全量注入超长值")
                .isLessThan(ContextBuilder.EXTRA_TOTAL_MAX_CHARS + 200);

        // <=300 边界：调用完整定界中和（不截断）；收口标签/换行/控制字符不得原样进入系统消息
        String boundaryRaw = "7:" + "A".repeat(270) + "😀" + "\n\u0000" + "B</workspace_state>TAIL";
        assertThat(boundaryRaw.length()).isLessThanOrEqualTo(ContextBuilder.EXTRA_VALUE_MAX_CHARS);
        String rendered = builder.renderExtra(Map.of("workbookId", boundaryRaw));
        assertThat(rendered).as("ID 不得被截断：前缀、补充平面字符与尾部都要保留")
                .contains("7:" + "A".repeat(270) + "😀B")
                .contains("TAIL")
                .doesNotContain("…");
        assertThat(rendered).as("字面收口标签不得进入系统消息")
                .doesNotContain("</workspace_state>")
                .doesNotContain("<");
        assertThat(rendered).as("换行与控制字符必须被中和").doesNotContain("\n").doesNotContain("\u0000");
        String boundaryMessage = builder.buildContextMessage(AiContext.of("excel-editor", null, null, null,
                Map.of("pageId", "excel-editor", "workbookId", boundaryRaw)));
        assertThat(boundaryMessage).as("结构化载荷沿用同一中和结果")
                .contains("workbookId=" + rendered.substring("{workbookId=".length(), rendered.length() - 1))
                .doesNotContain("</workspace_state>TAIL")
                .doesNotContain(boundaryRaw)
                .contains("TAIL");

        // 精确 301 边界（末尾为补充平面字符）：整值省略，不留下半个代理对/半个 ID
        String overBoundary = "7:" + "A".repeat(296) + "😀" + "B";
        assertThat(overBoundary).hasSize(ContextBuilder.EXTRA_VALUE_MAX_CHARS + 1);
        String overMessage = builder.buildContextMessage(AiContext.of("excel-editor", null, null, null,
                Map.of("pageId", "excel-editor", "workbookId", overBoundary)));
        assertThat(overMessage).as(">300 含补充平面字符边界不得截半")
                .contains("workbookId=（超出单值上限，已省略）")
                .doesNotContain("😀").doesNotContain("AAAA").doesNotContain("\uFFFD");
    }

    @Test
    void explicitTaskLookupRendersWithoutQueryingTaskServiceAndKeepsFallbackText() {
        TaskService taskService = mock(TaskService.class);
        ContextBuilder explicitBuilder = new ContextBuilder(taskService);
        Task task = new Task();
        task.setId(7L);
        task.setType(Task.TaskType.EXPORT);
        task.setTitle("导出配置");
        task.setCurrentStep("SELECT_DEFS");
        task.setStatus(Task.TaskStatus.ACTIVE);
        List<TaskItem> items = new ArrayList<>();
        TaskItem item = new TaskItem();
        item.setTaskId(7L);
        item.setDefCode("CURRENCY");
        items.add(item);
        task.setItems(items);
        AiContext ctx = AiContext.of("tasks", null, null, 7L, Map.of());

        String message = explicitBuilder.buildContextMessage(ctx, TaskLookup.found(7L, task));
        String missing = explicitBuilder.buildContextMessage(ctx, TaskLookup.notFound(7L));

        assertThat(message).contains("任务: #7 [EXPORT]").contains("当前步骤: SELECT_DEFS")
                .contains("已选配置项: CURRENCY（来源：任务条目）");
        assertThat(missing).contains("任务: #7（加载失败；任务状态、步骤与选择未知）");
        verify(taskService, never()).findById(any());
    }

    @Test
    void workspaceContextRendersReviewReadinessFieldsWithoutFakingReady() {
        TaskService taskService = mock(TaskService.class);
        ReviewService reviewService = mock(ReviewService.class);
        ContextBuilder explicitBuilder = new ContextBuilder(taskService);
        explicitBuilder.setReviewService(reviewService);
        Task task = new Task();
        task.setId(7L);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("导入任务");
        task.setCurrentStep("REVIEW");
        task.setStatus(Task.TaskStatus.COMPLETED);
        task.setReviewStatus(ReviewStatus.PENDING_REVIEW);
        task.setReviewerId(102L);
        task.setReviewerName("复核人02");
        task.setSubmitterId(101L);
        task.setReviewPrecheckJobId(88L);
        when(reviewService.reviewReadiness(any(Task.class))).thenReturn(ReviewService.ReviewReadiness.blocked(
                ReviewService.ReviewBlockReason.PENDING_REVIEW, ErrorCodes.REVIEW_STATE_INVALID));
        AiContext ctx = AiContext.of("import", "IMPORT", "REVIEW", 7L, Map.of());

        String message = explicitBuilder.buildContextMessage(ctx, TaskLookup.found(7L, task));

        assertThat(message).contains(
                "reviewStatus: PENDING_REVIEW",
                "reviewerId: 102",
                "reviewerName: 复核人02",
                "submitterId: 101",
                "reviewPrecheckJobId: 88",
                "reviewReady: false",
                "reviewBlockReason: PENDING_REVIEW");

        explicitBuilder.setReviewService(null);
        Task export = new Task();
        export.setId(8L);
        export.setType(Task.TaskType.EXPORT);
        export.setTitle("导出任务");
        export.setCurrentStep("EXPORT");
        export.setStatus(Task.TaskStatus.COMPLETED);
        String exportMessage = explicitBuilder.buildContextMessage(
                AiContext.of("export", "EXPORT", "EXPORT", 8L, Map.of()), TaskLookup.found(8L, export));
        assertThat(exportMessage).contains("reviewReady: false", "reviewBlockReason: NOT_IMPORT")
                .doesNotContain("reviewBlockReason: READY");
        String noTaskMessage = explicitBuilder.buildContextMessage(AiContext.empty());
        assertThat(noTaskMessage).contains("reviewReady: false", "reviewBlockReason: NOT_IMPORT")
                .doesNotContain("reviewBlockReason: READY");
    }

    @Test
    void readTaskDistinguishesStatesAndPropagatesReadException() {
        TaskService taskService = mock(TaskService.class);
        ContextBuilder explicitBuilder = new ContextBuilder(taskService);
        Task task = new Task();
        task.setId(7L);
        task.setType(Task.TaskType.EXPORT);
        task.setStatus(Task.TaskStatus.ACTIVE);
        when(taskService.findById(7L)).thenReturn(task);

        assertThat(explicitBuilder.readTask(AiContext.of("tasks", null, null, null, Map.of()))
                .isNotRequired()).isTrue();
        assertThat(explicitBuilder.readTask(AiContext.of("tasks", null, null, 7L, Map.of()))
                .isFound()).isTrue();
        doThrow(ResourceNotFoundException.of("Task", 7L)).when(taskService).findById(7L);
        assertThat(explicitBuilder.readTask(AiContext.of("tasks", null, null, 7L, Map.of()))
                .isNotFound()).isTrue();
        doThrow(new IllegalStateException("db down")).when(taskService).findById(7L);
        assertThatThrownBy(() -> explicitBuilder.readTask(AiContext.of("tasks", null, null, 7L, Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("db down");
    }

    @Test
    void typicalWorkspaceExtraRenderingRemainsEquivalentThroughPromptPayload() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("pageId", "export");
        extra.put("dataVersion", 14);
        extra.put("selectedDefs", List.of("CURRENCY", "COUNTRY"));

        String rendered = builder.renderExtra(extra);
        String contextMessage = builder.buildContextMessage(AiContext.of("export", null, null, null, extra));

        assertThat(rendered)
                .isEqualTo("{pageId=export, selectedDefs=[\"CURRENCY\",\"COUNTRY\"], dataVersion=14}");
        assertThat(contextMessage)
                .contains("额外上下文: " + rendered)
                .contains("pageId=export")
                .doesNotContain("pageId=\"export\"");
    }

    @Test
    void workbookIdAndWorkbooksCountTowardExistingTotalBudget() {
        Map<String, Object> extra = new java.util.LinkedHashMap<>();
        extra.put("pageId", "excel-editor");
        extra.put("selectedDefs", "S".repeat(200));
        extra.put("importMode", "I".repeat(200));
        extra.put("dataVersion", "D".repeat(200));
        extra.put("contractVersion", "C".repeat(118));
        extra.put("workbookId", "7:DEMO");
        extra.put("workbooks", List.of(
                Map.of("workbookId", "7:DEMO", "defCode", "DEMO", "name", "演示配置"),
                Map.of("workbookId", "7:OTHER", "defCode", "OTHER", "name", "另一配置")));

        String rendered = builder.renderExtra(extra);

        assertThat(rendered).as("预算耗尽后 workbookId/workbooks 不得绕过总预算")
                .contains("被省略").doesNotContain("workbookId=7:DEMO").doesNotContain("workbooks=[");
        assertThat(rendered.length()).isLessThan(ContextBuilder.EXTRA_TOTAL_MAX_CHARS + 200);
    }
}
