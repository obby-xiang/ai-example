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
    void createTaskDescriptionsDeclareRecognizedConditionSummaryAndKeepSchemaShape() throws Exception {
        ToolCallback createTask = java.util.Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(new AiTools(null, null, null)).build().getToolCallbacks())
                .filter(callback -> AiToolNames.CREATE_TASK.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        assertThat(createTask.getToolDefinition().description())
                .contains("返回实际有效条件，部分不合法可能不采用；以创建结果摘要为准。");

        Method createTaskMethod = AiTools.class.getMethod("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, ToolContext.class);
        ToolParam conditions = createTaskMethod.getParameters()[2].getAnnotation(ToolParam.class);
        assertThat(conditions.description())
                .contains("未识别的配置引用交给创建后的选择卡")
                .contains("返回实际有效条件，部分不合法可能不采用；以创建结果摘要为准。");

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
