package com.example.configmgr.ai.form;

import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GenerativeFormTaskTypeTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    private final GenerativeFormGuard guard = new GenerativeFormGuard();

    @Test
    void taskTypeFormIsRejectedWithCreateTaskGuidanceWhenTypeIsKnown() {
        FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                taskTypeForm(), context("EXPORT"));

        assertThat(verdict.accepted()).isFalse();
        assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
        assertThat(verdict.render()).contains("EXPORT").contains("create_task").contains("type=EXPORT")
                .contains("未向前端下发表单");
    }

    @Test
    void taskTypeFormIsAllowedWhenTypeIsStillUnknown() {
        FrontendToolGuard.Verdict unknown = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
                taskTypeForm(), context(null));

        assertThat(unknown.accepted()).isTrue();
    }

    @Test
    void taskTypeFormMustBeOneEnumWithExactlyExportAndImport() {
        assertThat(GenerativeFormRules.argumentIssues(json(taskTypeForm()))).isEmpty();

        assertThat(GenerativeFormRules.argumentIssues(json(
                "{\"form\":{\"purpose\":\"TASK_TYPE\",\"scenario\":\"CLARIFY\",\"fields\":["
                        + "{\"key\":\"taskType\",\"label\":\"任务类型\",\"type\":\"enum\",\"options\":"
                        + "[{\"value\":\"EXPORT\",\"label\":\"导出\"},{\"value\":\"IMPORT\",\"label\":\"导入\"}]},"
                        + "{\"key\":\"title\",\"label\":\"标题\",\"type\":\"text\"}]}}")))
                .isNotEmpty();

        assertThat(GenerativeFormRules.argumentIssues(json(
                "{\"form\":{\"purpose\":\"TASK_TYPE\",\"scenario\":\"CLARIFY\",\"fields\":["
                        + "{\"key\":\"taskType\",\"label\":\"任务类型\",\"type\":\"text\"}]}}")))
                .isNotEmpty();

        assertThat(GenerativeFormRules.argumentIssues(json(
                "{\"form\":{\"purpose\":\"TASK_TYPE\",\"scenario\":\"CLARIFY\",\"fields\":["
                        + "{\"key\":\"taskType\",\"label\":\"任务类型\",\"type\":\"enum\",\"options\":"
                        + "[{\"value\":\"EXPORT\",\"label\":\"导出\"}]}]}}")))
                .isNotEmpty();
    }

    private JsonNode json(String text) {
        try {
            return this.mapper.readTree(text);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String taskTypeForm() {
        return "{\"form\":{\"purpose\":\"TASK_TYPE\",\"scenario\":\"CLARIFY\",\"title\":\"任务类型\",\"fields\":["
                + "{\"key\":\"taskType\",\"label\":\"任务类型\",\"type\":\"enum\",\"required\":true,\"options\":"
                + "[{\"value\":\"EXPORT\",\"label\":\"导出\"},{\"value\":\"IMPORT\",\"label\":\"导入\"}]}]}}";
    }

    private static AiContext context(String taskType) {
        Map<String, Object> slots = new LinkedHashMap<>();
        if (taskType != null) {
            slots.put("taskType", taskType);
        }
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, slots);
        return AiContext.of("tasks", null, null, null, extra);
    }

}
