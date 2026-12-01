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
    void explicitCreationBlocksPrerequisiteReadsInDisclosureAndExecutionButDirectoryQueriesRemain() {
        ToolRegistry registry = registry();
        AiContext explicitExport = AiContext.of("tasks", null, null, null,
                Map.of("createTaskIntent", Map.of("creationRequested", true, "taskType", "EXPORT")));

        assertThat(disclosedNames(registry, explicitExport)).containsExactly(AiToolNames.CREATE_TASK);
        assertThat(registry.isContextMatched(AiToolNames.LIST_CONFIG_DEFS, explicitExport)).isFalse();
        assertThat(registry.isContextMatched(AiToolNames.GET_CONFIG_DEF, explicitExport)).isFalse();
        assertThat(registry.isContextMatched(AiToolNames.CREATE_TASK, explicitExport)).isTrue();

        AiContext directoryQuery = AiContext.of("tasks", null, null, null,
                Map.of("createTaskIntent", Map.of("creationRequested", false)));
        assertThat(disclosedNames(registry, directoryQuery)).containsExactly(
                AiToolNames.LIST_CONFIG_DEFS, AiToolNames.GET_CONFIG_DEF, AiToolNames.CREATE_TASK);
        assertThat(registry.isContextMatched(AiToolNames.LIST_CONFIG_DEFS, directoryQuery)).isTrue();
    }

    private static List<String> disclosedNames(ToolRegistry registry, AiContext context) {
        return registry.forContext(context).stream().map(callback -> callback.getToolDefinition().name()).toList();
    }

    @SuppressWarnings("unchecked")
    private static ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        Map<String, ToolMeta> metadata = (Map<String, ToolMeta>) ReflectionTestUtils.getField(registry, "metaMap");
        Map<String, ToolCallback> callbacks = (Map<String, ToolCallback>) ReflectionTestUtils.getField(registry, "callbackMap");
        for (String name : List.of(AiToolNames.LIST_CONFIG_DEFS, AiToolNames.GET_CONFIG_DEF, AiToolNames.CREATE_TASK)) {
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
