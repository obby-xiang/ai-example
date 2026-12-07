package com.example.configmgr.ai.web;

import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.ApiResponse;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiToolsControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void nullScopePatternsReturnsEmptyArray() {
        ToolRegistry registry = mock(ToolRegistry.class);
        ToolCallback callback = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(callback.getToolDefinition()).thenReturn(definition);
        when(definition.name()).thenReturn("tool-a");

        ToolMeta meta = new ToolMeta();
        meta.setName("tool-a");
        meta.setScopePatterns(null);
        when(registry.forContext(any())).thenReturn(List.of(callback));
        when(registry.getMeta("tool-a")).thenReturn(meta);
        when(registry.riskOf("tool-a")).thenReturn(ToolMeta.RiskLevel.READ);
        when(registry.channelOf("tool-a")).thenReturn(ToolMeta.Channel.BACKEND);
        when(registry.registeredCount()).thenReturn(1);
        when(registry.snapshotVersion()).thenReturn("test");

        ApiResponse<Map<String, Object>> response = new AiToolsController(registry).tools(null, null, null, null);
        List<Map<String, Object>> tools = (List<Map<String, Object>>) response.getData().get("tools");

        assertThat(tools).hasSize(1);
        assertThat(tools.getFirst().get("scopePatterns")).isEqualTo(List.of());
    }
}
