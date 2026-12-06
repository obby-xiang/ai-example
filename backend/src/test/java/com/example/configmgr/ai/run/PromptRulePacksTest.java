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
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK));

        assertThat(rules).contains("用户明确新建时直接 create_task")
                .contains("不先用列表摸底")
                .contains("已知")
                .contains("defCodes 必传；未提及时传 []，提及时传编码或名称")
                .contains("EXPORT 必须显式传 conditions")
                .contains("用户没有提出数据限定时传 conditions={}")
                .contains("不得把限定词拼入 defCodes")
                .contains("先按用户语义选择字段，再规范化值")
                .contains("有效性、类型、状态等描述不得放入编码或名称字段")
                .contains("字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析")
                .contains("未识别的配置引用由创建后的选择卡收集")
                .contains("多配置专属条件必须带目标 defCode")
                .contains("公共计税单元只在 conditions.fields 中使用 taxCalcCommunityCode")
                .contains("公共字段也接受 EQ+单个字符串并确定性归一为 IN 数组")
                .contains("完整英文名或完整中文别名")
                .doesNotContain("set_conditions")
                .doesNotContain("QUERY_COND");
    }

    @Test
    void formRulesDescribeTheSelectionOnlyContract() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.GENERATIVE_FORM));

        assertThat(rules).contains("form.purpose 固定 SELECT_DEFINITIONS")
                .contains("恰好一个 defCodes 字段")
                .contains("工具参数只允许 form 一个顶层键")
                .contains("defaultValue 为其非重复子集")
                .contains("先调用 get_workspace_state")
                .contains("REPLACE")
                .contains("ADD")
                .contains("REMOVE")
                .contains("不得开卡")
                .doesNotContain("scenario")
                .doesNotContain("GENERAL_CLARIFY");
    }

    @Test
    void formRulesDoNotDiscloseLegacyConditionPurpose() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.GENERATIVE_FORM));

        assertThat(rules).contains("导出筛选值在启动确认卡中核对和修改")
                .doesNotContain("SET_CONDITIONS")
                .doesNotContain("conditionMode")
                .doesNotContain("QUERY_COND");
    }

    @Test
    void toolDescriptionsAndYamlUseFixedFilterLaunchWorkflowAndVersion() throws NoSuchMethodException {
        YamlToolDefinitionSource yamlSource = new YamlToolDefinitionSource();
        List<ToolDefinitionOverride> overrides = List.of(yamlSource.load().find(AiToolNames.CREATE_TASK));
        List<Tool> annotations = List.of(
                AiTools.class.getMethod("createTask", String.class, String[].class,
                        AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Boolean.class,
                        org.springframework.ai.chat.model.ToolContext.class).getAnnotation(Tool.class));

        for (ToolDefinitionOverride override : overrides) {
            assertThat(override.description()).doesNotContain("set_conditions", "QUERY_COND", "SET_CONDITIONS");
        }
        assertThat(overrides.getFirst().description()).contains("多配置专属条件必须带属于所选 defCodes 的 defCode")
                .contains("公共计税单元只在 conditions.fields 中使用 taxCalcCommunityCode")
                .contains("也接受 EQ+单个字符串并由宿主归一为 IN 数组")
                .contains("完整英文名/完整中文别名")
                .doesNotContain("非空 conditions 只允许一个 defCode");
        for (Tool annotation : annotations) {
            assertThat(annotation.description()).doesNotContain("set_conditions", "QUERY_COND", "SET_CONDITIONS");
        }
        assertThat(yamlSource.version()).isEqualTo("2026-12-07.1");
    }

    @Test
    void systemPromptForbidsRestatingToolProcessInFinalReply() {
        assertThat(ResilientChatService.SYSTEM_PROMPT)
                .contains("工具收尾时不主动复述")
                .contains("用户明确询问进度或详情时")
                .contains("直接回答所问")
                .doesNotContain("用户明确询问时只给必要的任务号");
    }

    @Test
    void navigationSuccessRulesKeepQuietAndAllowOnlyOpenedTask() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.NAVIGATE_TO));

        assertThat(rules).contains("打开/恢复成功后即收尾")
                .contains("不描述页面、绑定、详情或恢复过程")
                .contains("最多一句“已打开任务 #N”")
                .doesNotContain("页面、任务绑定与详情就绪后即可收尾");
    }

}
