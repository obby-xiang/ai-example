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
    void terminalExportCreationBlocksOldStartExportButKeepsCreateTask() {
        ToolRegistry registry = registry(AiToolNames.CREATE_TASK, AiToolNames.START_EXPORT);
        AiContext terminal = AiContext.of("tasks", "EXPORT", null, 898L, "COMPLETED",
                Map.of("createTaskIntent", Map.of("creationRequested", true, "taskType", "EXPORT")));

        assertThat(disclosedNames(registry, terminal)).containsExactly(AiToolNames.CREATE_TASK);
        assertThat(registry.isContextMatched(AiToolNames.START_EXPORT, terminal)).isFalse();
        assertThat(registry.isContextMatched(AiToolNames.CREATE_TASK, terminal)).isTrue();
    }

    @Test
    void activeCreatedTaskRestoresStartExport() {
        ToolRegistry registry = registry(AiToolNames.CREATE_TASK, AiToolNames.START_EXPORT);
        AiContext active = AiContext.of("tasks", "EXPORT", null, 899L, "ACTIVE",
                Map.of("createTaskIntent", Map.of("creationRequested", true, "taskType", "EXPORT")));

        assertThat(disclosedNames(registry, active)).containsExactly(AiToolNames.CREATE_TASK, AiToolNames.START_EXPORT);
        assertThat(registry.isContextMatched(AiToolNames.START_EXPORT, active)).isTrue();
    }

    @Test
    void terminalImportCreationBlocksOldPrecheckImportAndPublish() {
        ToolRegistry registry = registry(AiToolNames.CREATE_TASK, AiToolNames.START_PRECHECK,
                AiToolNames.START_IMPORT, AiToolNames.START_PUBLISH);
        AiContext terminal = AiContext.of("tasks", "IMPORT", null, 898L, "CANCELLED",
                Map.of("createTaskIntent", Map.of("creationRequested", true, "taskType", "IMPORT")));

        assertThat(disclosedNames(registry, terminal)).containsExactly(AiToolNames.CREATE_TASK);
        assertThat(registry.isContextMatched(AiToolNames.START_PRECHECK, terminal)).isFalse();
        assertThat(registry.isContextMatched(AiToolNames.START_IMPORT, terminal)).isFalse();
        assertThat(registry.isContextMatched(AiToolNames.START_PUBLISH, terminal)).isFalse();
    }

    @Test
    void taskCenterWithoutTaskIdKeepsOriginalActionDisclosure() {
        ToolRegistry registry = registry(AiToolNames.CREATE_TASK, AiToolNames.START_EXPORT);
        AiContext taskCenter = AiContext.of("tasks", null, null, null,
                Map.of("createTaskIntent", Map.of("creationRequested", true, "taskType", "EXPORT")));

        assertThat(disclosedNames(registry, taskCenter)).containsExactly(AiToolNames.CREATE_TASK, AiToolNames.START_EXPORT);
        assertThat(registry.isContextMatched(AiToolNames.START_EXPORT, taskCenter)).isTrue();
    }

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

    private static ToolRegistry registry() {
        return registry(AiToolNames.LIST_CONFIG_DEFS, AiToolNames.GET_CONFIG_DEF, AiToolNames.CREATE_TASK);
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
