package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 上传交接与已退役界面原语都不在 AI 注册面。
 *
 * <p>{@code ui_request_upload} 已退出 {@code @Tool} / {@code AiToolNames.ALL} / YAML，
 * 前端保留的交接卡链路是未来重新登记同族工具时的扩展点；当前模型不可见、不可调用。
 *
 * <p>六个通用界面原语（快照 / 点击 / 填值 / 选择 / 滚动 / 高亮）此前已退役。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ui-scope-region;DB_CLOSE_DELAY=-1"
})
class ToolRegistryUiScopeTest {

    private static final String UI_REQUEST_UPLOAD = "ui_request_upload";

    private static final List<String> RETIRED_UI_PRIMITIVES = List.of("ui_snapshot", "ui_click", "ui_fill",
            "ui_select", "ui_scroll", "ui_highlight");

    @Autowired
    private ToolRegistry toolRegistry;

    @Test
    void uploadHandoffIsNotRegisteredOrDisclosed() {
        assertThat(AiToolNames.ALL).doesNotContain(UI_REQUEST_UPLOAD);
        assertThat(toolRegistry.getCallback(UI_REQUEST_UPLOAD)).isNull();
        assertThat(toolRegistry.getMeta(UI_REQUEST_UPLOAD)).isNull();

        for (AiContext context : List.of(
                AiContext.empty(),
                AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", 0)),
                AiContext.of("import", "IMPORT", "UPLOAD", 1L, Map.of("uiRegionCount", 2)))) {
            assertThat(namesFor(context)).as("上下文 %s 不得披露上传交接", context.getContextKey())
                    .doesNotContain(UI_REQUEST_UPLOAD);
        }
    }

    @Test
    void retiredUiPrimitivesAreNotRegistered() {
        AiContext withRegions = AiContext.of("import", "IMPORT", "UPLOAD", 1L, Map.of("uiRegionCount", 2));

        for (String retired : RETIRED_UI_PRIMITIVES) {
            assertThat(AiToolNames.ALL).as("%s 不得再登记在 AiToolNames.ALL", retired).doesNotContain(retired);
            assertThat(toolRegistry.getCallback(retired)).as("%s 不得再有注册回调", retired).isNull();
            assertThat(toolRegistry.getMeta(retired)).as("%s 不得再有元数据", retired).isNull();
            assertThat(namesFor(withRegions)).as("%s 不得出现在任何披露集", retired).doesNotContain(retired);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void uiRegionCountRequiresFinitePositiveNumber() {
        Map<String, Object> nullValue = new LinkedHashMap<>();
        nullValue.put("uiRegionCount", null);
        List<AiContext> disabled = List.of(
                AiContext.empty(),
                AiContext.of("definitions", null, null, null, nullValue),
                AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", "2")),
                AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", 0)),
                AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", -1)),
                AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", Double.NaN)),
                AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", Double.POSITIVE_INFINITY)));
        for (AiContext context : disabled) {
            assertThat(uiOn(context)).as("no UI regions: %s", context.getExtra()).isFalse();
        }
        assertThat(uiOn(AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", 1)))).isTrue();
        assertThat(uiOn(AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", 2.5)))).isTrue();

        String probeName = "probe.ui-tool";
        ToolCallback callback = mock(ToolCallback.class);
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn(probeName);
        when(callback.getToolDefinition()).thenReturn(definition);
        ToolMeta meta = new ToolMeta();
        meta.setName(probeName);
        meta.setScopePatterns(new String[]{"ui:on"});
        Map<String, ToolCallback> callbacks =
                (Map<String, ToolCallback>) ReflectionTestUtils.getField(toolRegistry, "callbackMap");
        Map<String, ToolMeta> metas =
                (Map<String, ToolMeta>) ReflectionTestUtils.getField(toolRegistry, "metaMap");
        callbacks.put(probeName, callback);
        metas.put(probeName, meta);
        try {
            AiContext withUi = AiContext.of("definitions", null, null, null, Map.of("uiRegionCount", 1));
            AiContext withoutUi = AiContext.empty();
            assertThat(namesFor(withUi)).contains(probeName);
            assertThat(namesFor(withoutUi)).doesNotContain(probeName);
            assertThat(toolRegistry.forContext(withUi)).contains(callback);
            assertThat(toolRegistry.forContext(withoutUi)).doesNotContain(callback);
            assertThat(toolRegistry.isContextMatched(probeName, withUi)).isTrue();
            assertThat(toolRegistry.isContextMatched(probeName, withoutUi)).isFalse();
        } finally {
            callbacks.remove(probeName);
            metas.remove(probeName);
        }
    }

    private static boolean uiOn(AiContext context) {
        return Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(ToolRegistry.class, "hasUiRegions", context));
    }

    private List<String> namesFor(AiContext context) {
        return toolRegistry.forContext(context).stream()
                .map(ToolCallback::getToolDefinition)
                .map(definition -> definition.name())
                .toList();
    }
}
