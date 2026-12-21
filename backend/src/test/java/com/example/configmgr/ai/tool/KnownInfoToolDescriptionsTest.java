package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 已知信息复用（2026-10-28）：工具描述与系统提示词同批收口 —— 已知配置定义/条件直接调用，
 * {@code generative_form} 只用于配置项选择，不用于无新增/删除/改选意图的已知配置复述或二次确认。
 *
 * <p>工具描述唯一来源是 {@link AiTools} 的 {@code @Tool(description)}；本用例直接锁注解文本，
 * 防关键字句与旧口径回流。
 */
class KnownInfoToolDescriptionsTest {

    private static String annotationDescription(String method, Class<?>... parameterTypes) throws Exception {
        Method target = AiTools.class.getMethod(method, parameterTypes);
        Tool tool = target.getAnnotation(Tool.class);
        assertNotNull(tool, method + " 必须带 @Tool");
        return tool.description();
    }

    @Test
    void generativeFormDescriptionBansKnownInfoConfirmationAndAutoReask() throws Exception {
        String annotation = annotationDescription("generativeForm", AiTools.FormSpec.class);
        assertTrue(annotation.contains("配置项选择"), annotation);
        assertTrue(annotation.contains("不用于无新增/删除/改选意图的已知配置复述或二次确认"), annotation);
        assertTrue(annotation.contains("取消后自动重问"), annotation);
    }

    @Test
    void generativeFormDeclaresPurposeAndSlotRelease() throws Exception {
        String annotation = annotationDescription("generativeForm", AiTools.FormSpec.class);
        assertTrue(annotation.contains("purpose"), annotation);
        assertTrue(annotation.contains("宿主选择卡"), annotation);
        assertTrue(annotation.contains("启动确认卡"), annotation);
        assertTrue(annotation.contains("不推进向导步骤"), annotation);
    }

    @Test
    void createTaskDescriptionSelectsSemanticFieldBeforeNormalizingValues() throws Exception {
        String annotation = annotationDescription("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, org.springframework.ai.chat.model.ToolContext.class);

        assertTrue(annotation.contains("先按用户语义选择字段，再规范化值"), annotation);
        assertTrue(annotation.contains("有效性、类型、状态等描述不得放入编码或名称字段"), annotation);
        assertTrue(annotation.contains("字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析"), annotation);
        assertTrue(annotation.contains("未识别的配置引用交给创建后的选择卡"), annotation);
    }

    @Test
    void listConfigDefsDescriptionDropsLegacyLevelNarrowing() throws Exception {
        String annotation = annotationDescription("listConfigDefs");
        assertFalse(annotation.contains("level 可收窄"), annotation);
    }
}
