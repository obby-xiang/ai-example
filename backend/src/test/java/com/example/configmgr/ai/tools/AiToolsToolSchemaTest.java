package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tool.AiToolNames;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AiToolsToolSchemaTest {

    @Test
    void legacySetConditionsToolIsNotRegistered() {
        List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
                .toolObjects(new AiTools(null, null, null))
                .build()
                .getToolCallbacks());
        List<String> names = new ArrayList<>();
        for (ToolCallback callback : callbacks) {
            names.add(callback.getToolDefinition().name());
        }

        assertThat(names).doesNotContain("set_condition", "set_conditions");
    }

    @Test
    void checkJobStatusSchemaExposesOnlyJobIdAndKeepsToolContextHidden() throws Exception {
        ToolCallback checkJobStatus = java.util.Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(new AiTools(null, null, null)).build().getToolCallbacks())
                .filter(callback -> AiToolNames.CHECK_JOB_STATUS.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        JsonNode document = AiJsonUtils.OBJECT_MAPPER.readTree(checkJobStatus.getToolDefinition().inputSchema());
        List<String> propertyNames = new ArrayList<>();
        document.path("properties").fieldNames().forEachRemaining(propertyNames::add);
        assertThat(propertyNames).containsExactly("jobId");
        assertThat(checkJobStatus.getToolDefinition().description())
                .contains("状态", "进度", "错误数", "不得把任务 ID 当 jobId");
    }

    @Test
    void createTaskDescriptionsDeclareRecognizedConditionSummaryAndKeepSchemaShape() throws Exception {
        ToolCallback createTask = java.util.Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(new AiTools(null, null, null)).build().getToolCallbacks())
                .filter(callback -> AiToolNames.CREATE_TASK.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        assertThat(createTask.getToolDefinition().description())
                .contains("结果只返回真实任务事实、下一步和有效条件摘要，不返回被丢弃的原始条件。");

        Method createTaskMethod = AiTools.class.getMethod("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, ToolContext.class);
        ToolParam conditions = createTaskMethod.getParameters()[2].getAnnotation(ToolParam.class);
        assertThat(conditions.description())
                .contains("结果中的 conditionSummary 直接描述实际识别的有效条件")
                .contains("部分有效时追加未采用提示，全部无效时明确说明未识别到有效条件");

        JsonNode document = AiJsonUtils.OBJECT_MAPPER.readTree(createTask.getToolDefinition().inputSchema());
        JsonNode properties = document.path("properties");
        List<String> propertyNames = new ArrayList<>();
        properties.fieldNames().forEachRemaining(propertyNames::add);
        assertThat(propertyNames).containsExactlyInAnyOrder("title", "defCodes", "conditions", "clearDefinitions",
                "continuationOfTaskId", "openWizard", "taskType");
        assertThat(properties.path("conditions").path("type").asText()).isEqualTo("object");
        assertThat(properties.path("defCodes").path("type").asText()).isEqualTo("array");
        assertThat(document.at("/properties/conditions/properties/fields").isObject()).isTrue();
        assertThat(document.toString()).doesNotContain("\"levels\"", "\"level\"");
        assertThat(java.util.Arrays.stream(AiTools.CreateTaskFieldQueryCondition.class.getRecordComponents())
                .map(component -> component.getName())).containsExactly("fields");
        assertThat(java.util.Arrays.stream(AiTools.FieldCondition.class.getRecordComponents())
                .map(component -> component.getName())).containsExactly("defCode", "fieldCode", "operator", "value");
    }

}
