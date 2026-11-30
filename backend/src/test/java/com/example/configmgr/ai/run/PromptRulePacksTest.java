package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolDefinitionOverride;
import com.example.configmgr.ai.tool.YamlToolDefinitionSource;
import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PromptRulePacksTest {

    @Test
    void createTaskRulesKeepOnlyActionPriorityAndKnownInformation() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.CONFIRM_STEP));

        assertThat(rules).contains("用户明确新建时直接 create_task")
                .contains("不先用列表摸底")
                .contains("已知")
                .contains("defCodes 必传；未提及时传 []，提及时传编码或名称")
                .contains("字段未知时保留条件并传 fieldCode=null，由宿主在创建前解析或收集")
                .doesNotContain("set_conditions")
                .doesNotContain("QUERY_COND");
    }

    @Test
    void formRulesDoNotDiscloseLegacyConditionPurpose() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.GENERATIVE_FORM, AiToolNames.CONFIRM_STEP));

        assertThat(rules).contains("导出筛选值在启动确认卡中核对和修改")
                .doesNotContain("SET_CONDITIONS")
                .doesNotContain("conditionMode")
                .doesNotContain("QUERY_COND");
    }

    @Test
    void toolDescriptionsAndYamlUseFixedFilterLaunchWorkflowAndVersion() throws NoSuchMethodException {
        YamlToolDefinitionSource yamlSource = new YamlToolDefinitionSource();
        List<ToolDefinitionOverride> overrides = List.of(yamlSource.load().find(AiToolNames.CREATE_TASK),
                yamlSource.load().find(AiToolNames.CONFIRM_STEP));
        List<Tool> annotations = List.of(
                AiTools.class.getMethod("createTask", String.class, String.class, String[].class,
                        AiTools.FieldQueryCondition.class, Boolean.class, Boolean.class,
                        org.springframework.ai.chat.model.ToolContext.class).getAnnotation(Tool.class),
                AiTools.class.getMethod("confirmStep", String.class).getAnnotation(Tool.class));

        for (ToolDefinitionOverride override : overrides) {
            assertThat(override.description()).doesNotContain("set_conditions", "QUERY_COND", "SET_CONDITIONS");
        }
        for (Tool annotation : annotations) {
            assertThat(annotation.description()).doesNotContain("set_conditions", "QUERY_COND", "SET_CONDITIONS");
        }
        assertThat(yamlSource.version()).isEqualTo("2026-11-30.1");
    }

}
