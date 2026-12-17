package com.example.configmgr.ai.web;

import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.ApiResponse;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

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

    @Test
    @SuppressWarnings("unchecked")
    void apiResponseDropsTitleAndPinsAnnotationsVersion() {
        ListTasksSample sample = new ListTasksSample();
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ListTasksSample.class, () -> sample);
            context.registerBean(ToolRegistry.class, () -> new ToolRegistry(sample));
            context.refresh();

            ToolRegistry registry = context.getBean(ToolRegistry.class);
            ApiResponse<Map<String, Object>> response =
                    new AiToolsController(registry).tools("tasks", null, null, null);
            Map<String, Object> body = response.getData();
            assertThat(body.get("definitionsVersion")).isEqualTo("annotations");

            List<Map<String, Object>> tools = (List<Map<String, Object>>) body.get("tools");
            Map<String, Object> listTasks = tools.stream()
                    .filter(item -> "list_tasks".equals(item.get("name")))
                    .findFirst()
                    .orElseThrow();
            assertThat(listTasks).doesNotContainKey("title");
            assertThat(listTasks.get("titleKey")).isEqualTo("tool.list_tasks.title");
            assertThat(listTasks.get("riskLevel")).isEqualTo("READ");
            assertThat(listTasks.get("channel")).isEqualTo("BACKEND");
        }
    }

    static class ListTasksSample {
        @Tool(name = "list_tasks", description = "按任务记录更新时间倒序列出最近的任务")
        public String listTasks() {
            return "ok";
        }
    }
}
