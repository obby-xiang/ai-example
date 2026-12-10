package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 已知信息复用（2026-10-28）：工具描述与系统提示词同批收口 —— 已知配置定义/条件直接调用，
 * {@code generative_form} 只用于配置项选择，不用于无新增/删除/改选意图的已知配置复述或二次确认。
 *
 * <p><b>为什么注解与 YAML 都要断言</b>：YAML 是可选覆盖（注解是缺省），两边写反了模型看到的口径就
 * 不一样；本用例把两份描述锁在同一组关键句上，防漂移。
 *
 * <p><b>证红</b>：{@code generative_form} 的「不用于无新增/删除/改选意图的已知配置复述或二次确认」删掉 ⇒ 第 1 条红；版本不升 ⇒ 第 2 条红。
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

        ToolDefinitionOverride yaml = new YamlToolDefinitionSource().load().find("generative_form");
        assertNotNull(yaml);
        assertTrue(yaml.hasDescription(), "generative_form 必须保留 YAML 描述覆盖");
        assertTrue(yaml.description().contains("配置项选择"), yaml.description());
        assertTrue(yaml.description().contains("不用于无新增/删除/改选意图的已知配置复述或二次确认"), yaml.description());
        assertTrue(yaml.description().contains("取消后自动重问"), yaml.description());
        assertTrue(yaml.description().contains("不推进向导步骤"), "表单不推进步骤的口径保留：" + yaml.description());
    }

    @Test
    void generativeFormDeclaresPurposeAndSlotRelease() throws Exception {
        String annotation = annotationDescription("generativeForm", AiTools.FormSpec.class);
        assertTrue(annotation.contains("purpose"), annotation);
        assertTrue(annotation.contains("宿主选择卡"), annotation);
        assertTrue(annotation.contains("启动确认卡"), annotation);

        ToolDefinitionOverride yaml = new YamlToolDefinitionSource().load().find("generative_form");
        assertNotNull(yaml);
        assertTrue(yaml.hasDescription(), "generative_form 必须保留 YAML 描述覆盖");
        assertTrue(yaml.description().contains("purpose"), yaml.description());
        assertTrue(yaml.description().contains("宿主选择卡"), yaml.description());
        assertTrue(yaml.description().contains("启动确认卡"), yaml.description());
        assertTrue(yaml.description().contains("不推进向导步骤"), yaml.description());
    }

    @Test
    void createTaskDescriptionSelectsSemanticFieldBeforeNormalizingValues() throws Exception {
        String annotation = annotationDescription("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                org.springframework.ai.chat.model.ToolContext.class);
        ToolDefinitionOverride yaml = new YamlToolDefinitionSource().load().find("create_task");

        for (String description : List.of(annotation, yaml.description())) {
            assertTrue(description.contains("先按用户语义选择字段，再规范化值"), description);
            assertTrue(description.contains("有效性、类型、状态等描述不得放入编码或名称字段"), description);
            assertTrue(description.contains("字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析"), description);
            assertTrue(description.contains("未识别的配置引用交给创建后的选择卡"), description);
        }
    }

    @Test
    void toolsVersionBumpedForKnownInfoDescriptions() {
        YamlToolDefinitionSource shipped = new YamlToolDefinitionSource();
        assertEquals("2026-12-07.6", shipped.version(), "改描述必须发新 version（破 prompt 缓存）");
        assertTrue(!shipped.load().find("list_config_defs").description().contains("level 可收窄"));
    }
}
