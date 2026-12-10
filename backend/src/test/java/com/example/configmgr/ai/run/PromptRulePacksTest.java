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
                .contains("NEW（未传 continuationOfTaskId）必须显式传 defCodes")
                .contains("用户点名或引用的配置必须在数组中包含其编码或名称且不得为空")
                .contains("只有用户完全未指定配置时才传 []")
                .contains("续接未明确修改配置时必须整个省略 defCodes")
                .contains("不得传 null，也不得以 [] 表示不修改")
                .contains("只有用户明确清空全部配置时才传 []")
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
                        AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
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
        assertThat(yamlSource.version()).isEqualTo("2026-12-07.6");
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

    @Test
    void factFirstRulesCoverJobsFilesAttributionAndScopeNavigation() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.GET_WORKSPACE_STATE,
                AiToolNames.CHECK_JOB_STATUS, AiToolNames.DOWNLOAD_EXPORT_FILES,
                AiToolNames.NAVIGATE_TO, AiToolNames.GENERATIVE_FORM));

        assertThat(rules).contains("先调用 get_workspace_state")
                .contains("不得仅凭历史、旧快照或任务状态推断")
                .contains("FAILED/COMPLETED 只表示任务或作业状态")
                .contains("不等于文件数量、可下载性或下载授权")
                .contains("FAILED 任务已生成的部分导出文件仍可能可下载")
                .contains("用户批准启动的作业属于用户决定，不得描述为“执行偏差”")
                .contains("继续这个任务、让我选择、重新选择配置，均视为明确选择请求")
                .contains("scope 拒绝时先说明当前页不支持，不得自行 navigate_to 换页");
    }

    @Test
    void navigateToAllowsPureSettingsAndImportPageTargets() throws NoSuchMethodException {
        YamlToolDefinitionSource yamlSource = new YamlToolDefinitionSource();
        ToolDefinitionOverride override = yamlSource.load().find(AiToolNames.NAVIGATE_TO);
        Tool annotation = AiTools.class.getMethod("navigateTo", String.class, Long.class)
                .getAnnotation(Tool.class);

        assertThat(override.description()).contains("settings_ai")
                .doesNotContain("settings_ai_feedback")
                .contains("import")
                .contains("纯页面")
                .contains("不绑定任务");
        assertThat(annotation.description()).contains("settings_ai")
                .doesNotContain("settings_ai_feedback")
                .contains("import")
                .contains("纯页面")
                .contains("不绑定任务");
        assertThat(yamlSource.version()).isEqualTo("2026-12-07.6");
    }
}
