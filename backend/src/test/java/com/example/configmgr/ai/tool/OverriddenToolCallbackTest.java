package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 只替换 definition 的装饰器必须把两个 {@code call} 重载都原样委托，尤其是带 ToolContext 的两参重载。
 */
class OverriddenToolCallbackTest {

    @Test
    void decoratorForwardsBothCallOverloadsIncludingToolContext() {
        RecordingCallback delegate = new RecordingCallback();
        ToolDefinition definition = ToolDefinition.builder()
                .name("sample_tool").description("覆盖后的描述").inputSchema("{\"type\":\"object\"}")
                .build();
        OverriddenToolCallback callback = new OverriddenToolCallback(delegate, definition);

        assertEquals("覆盖后的描述", callback.getToolDefinition().description());
        assertEquals("plain", callback.call("{\"code\":\"A\"}"));
        ToolContext context = new ToolContext(java.util.Map.of("runId", "run-9"));
        assertEquals("with-context", callback.call("{\"code\":\"B\"}", context));
        assertEquals("run-9", delegate.seenRunId, "两参重载必须原样委托（否则 ToolContext 静默丢失）");
        assertEquals(2, delegate.calls);
    }

    static class RecordingCallback implements ToolCallback {
        int calls;
        String seenRunId;

        @Override
        public ToolDefinition getToolDefinition() {
            return ToolDefinition.builder().name("sample_tool").description("原始描述")
                    .inputSchema("{\"type\":\"object\"}").build();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return ToolMetadata.builder().build();
        }

        @Override
        public String call(String toolInput) {
            calls++;
            return "plain";
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            calls++;
            Object runId = toolContext == null ? null : toolContext.getContext().get("runId");
            seenRunId = runId == null ? null : String.valueOf(runId);
            return "with-context";
        }
    }
}
