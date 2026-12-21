package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.AiToolNames;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SystemPromptNewTaskCreationTest {

    @Test
    void creationPromptKeepsActionPriorityWithoutReadOnlyPrerequisites() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("行动与输出：已知信息直接行动，沿单一必要路径推进")
                .contains("无信息增益不调用工具")
                .contains("配置引用不能唯一匹配时不猜测，传 defCodes=[] 交现有选择卡")
                .contains("只输出必要工具调用和简短结果，不写冗长分析")
                .contains("任务边界：创建、续接、导出、筛选和下载是操作请求")
                .contains("只有用户或现有可信上下文已经明确某值是配置定义编码时，才把它作为准确编码直接复用")
                .contains("不得仅凭数字位数或字符串形态认定")
                .contains("名称、简称或别名按待校准配置引用使用 list_config_defs")
                .contains("完全未指定配置且未指定层级时直接创建并传 defCodes=[]，不做目录或 KB 摸底")
                .contains("NEW EXPORT 必须显式传 conditions，无筛选传 {}。")
                .contains("IMPORT 不使用 conditions/clearDefinitions；defCodes 仅传已知配置编码或 []，后续沿用现有导入导航与向导规则。")
                .contains("定义层级通过 list_config_defs 的现有元数据选择，不虚构 levels/level，也不写入 conditions.fields。")
                .doesNotContain("用户点到明确配置名称或简称时，必须先调用 list_config_defs")
                .doesNotContain("不得用知识库或 get_config_def 作为创建前置");
    }

    @Test
    void creationPromptKeepsZeroKnownInformationSemantics() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("已知信息直接行动")
                .contains("只有用户或现有可信上下文已经明确某值是配置定义编码时")
                .contains("完全未指定配置且未指定层级时直接创建并传 defCodes=[]")
                .contains("不做目录或 KB 摸底");
    }

    @Test
    void detailedCreateSlotRulesLeaveSystemPromptAndRulePack() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK));

        for (String prompt : java.util.List.of(ResilientChatService.SYSTEM_PROMPT, rules)) {
            assertThat(prompt).contains("直接")
                    .doesNotContain("defCodes 与 conditions 独立判断")
                    .doesNotContain("单配置且条件已知")
                    .doesNotContain("多配置且条件已知")
                    .doesNotContain("用户提及的配置编码、名称或别名能唯一映射")
                    .doesNotContain("紧凑修饰也可构成条件")
                    .doesNotContain("只有用户明确把本次意图限定为创建后停止");
        }
    }
}
