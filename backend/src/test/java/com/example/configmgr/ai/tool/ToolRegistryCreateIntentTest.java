package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ToolRegistryCreateIntentTest {

    @Test
    void legacyCreationIntentDoesNotNarrowDisclosureOrExecution() {
        ToolRegistry registry = registry(AiToolNames.CREATE_TASK, AiToolNames.START_EXPORT,
                AiToolNames.LIST_CONFIG_DEFS, AiToolNames.NAVIGATE_TO, AiToolNames.UI_REQUEST_UPLOAD);
        AiContext terminal = AiContext.of("tasks", "EXPORT", null, 898L, "COMPLETED",
                Map.of("createTaskIntent", Map.of("creationRequested", true, "taskType", "EXPORT")));

        assertThat(disclosedNames(registry, terminal)).containsExactly(AiToolNames.CREATE_TASK,
                AiToolNames.START_EXPORT, AiToolNames.LIST_CONFIG_DEFS, AiToolNames.NAVIGATE_TO,
                AiToolNames.UI_REQUEST_UPLOAD);
        assertThat(registry.isContextMatched(AiToolNames.START_EXPORT, terminal)).isTrue();
        assertThat(registry.isContextMatched(AiToolNames.LIST_CONFIG_DEFS, terminal)).isTrue();
        assertThat(registry.isContextMatched(AiToolNames.NAVIGATE_TO, terminal)).isTrue();
        assertThat(registry.isContextMatched(AiToolNames.UI_REQUEST_UPLOAD, terminal)).isTrue();
    }

    private static List<String> disclosedNames(ToolRegistry registry, AiContext context) {
        return registry.forContext(context).stream().map(callback -> callback.getToolDefinition().name()).toList();
    }

    @SuppressWarnings("unchecked")
    private static ToolRegistry registry(String... names) {
        ToolRegistry registry = new ToolRegistry();
        Map<String, ToolMeta> metadata = (Map<String, ToolMeta>) ReflectionTestUtils.getField(registry, "metaMap");
        Map<String, ToolCallback> callbacks = (Map<String, ToolCallback>) ReflectionTestUtils.getField(registry, "callbackMap");
        for (String name : names) {
            ToolMeta meta = new ToolMeta();
            meta.setName(name);
            meta.setScopePatterns(new String[]{"*"});
            metadata.put(name, meta);
            ToolDefinition definition = mock(ToolDefinition.class);
            when(definition.name()).thenReturn(name);
            ToolCallback callback = mock(ToolCallback.class);
            when(callback.getToolDefinition()).thenReturn(definition);
            callbacks.put(name, callback);
        }
        return registry;
    }
}
