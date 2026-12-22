package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.AiToolNames;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SystemPromptNewTaskCreationTest {

    @Test
    void creationPromptKeepsActionPriorityWithoutReadOnlyPrerequisites() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("已知信息足够时直接行动")
                .contains("操作请求直接行动，使用当前披露的工具")
                .contains("不把创建、续接、导出、筛选、下载转成知识问答")
                .contains("不猜测参数、编码、状态或结果")
                .contains("不展示自我辩论或冗长核验过程")
                .contains("必要的任务号、作业号和原始标识可以保留")
                .doesNotContain("用户点到明确配置名称或简称时，必须先调用 list_config_defs")
                .doesNotContain("不得用知识库或 get_config_def 作为创建前置");
    }

    @Test
    void creationPromptKeepsZeroKnownInformationSemantics() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("已知信息足够时直接行动")
                .contains("操作请求直接行动，使用当前披露的工具")
                .contains("不猜测参数、编码、状态或结果")
                .contains("没有所需事实时，使用现有选择卡或说明可核实的下一步");
    }

    @Test
    void detailedCreateSlotRulesLeaveSystemPromptAndRulePack() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK));

        assertThat(prompt).contains("直接行动");
        for (String text : java.util.List.of(prompt, rules)) {
            assertThat(text).doesNotContain("defCodes 与 conditions 独立判断")
                    .doesNotContain("单配置且条件已知")
                    .doesNotContain("多配置且条件已知")
                    .doesNotContain("用户提及的配置编码、名称或别名能唯一映射")
                    .doesNotContain("紧凑修饰也可构成条件")
                    .doesNotContain("只有用户明确把本次意图限定为创建后停止");
        }
    }
}
