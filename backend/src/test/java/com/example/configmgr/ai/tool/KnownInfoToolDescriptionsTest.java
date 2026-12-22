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
        assertTrue(annotation.contains("不用于已知配置复述、二次确认、导出筛选或取消后的自动重问"), annotation);
        assertFalse(annotation.contains("不用于无新增/删除/改选意图的已知配置复述或二次确认"), annotation);
    }

    @Test
    void generativeFormDeclaresPurposeAndSlotRelease() throws Exception {
        String annotation = annotationDescription("generativeForm", AiTools.FormSpec.class);
        assertTrue(annotation.contains("固定配置项选择表单"), annotation);
        assertTrue(annotation.contains("宿主选择卡"), annotation);
        assertTrue(annotation.contains("selectedDefs"), annotation);
        assertTrue(annotation.contains("不推进向导"), annotation);
        assertFalse(annotation.contains("启动确认卡"), annotation);
    }

    @Test
    void createTaskDescriptionLeavesConditionDetailsToParameters() throws Exception {
        String annotation = annotationDescription("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, org.springframework.ai.chat.model.ToolContext.class);

        assertTrue(annotation.contains("创建 NEW 任务，或按用户明确要求续接当前导出任务。"), annotation);
        assertTrue(annotation.contains("创建只产生任务，不启动作业。"), annotation);
        assertTrue(annotation.contains("结果只返回真实任务事实、下一步和有效条件摘要，不返回被丢弃的原始条件。"), annotation);
        assertFalse(annotation.contains("先按用户语义选择字段，再规范化值"), annotation);
        assertFalse(annotation.contains("fieldCode"), annotation);
        assertFalse(annotation.contains("taxCalcCommunityCode"), annotation);
    }

    @Test
    void listConfigDefsDescriptionDropsLegacyLevelNarrowing() throws Exception {
        String annotation = annotationDescription("listConfigDefs");
        assertFalse(annotation.contains("level 可收窄"), annotation);
        assertTrue(annotation.contains("本工具无 level/levels 入参。"), annotation);
    }
}
