package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.AiToolNames;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SystemPromptNewTaskCreationTest {

    @Test
    void creationPromptKeepsActionPriorityWithoutReadOnlyPrerequisites() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK));

        assertThat(prompt).contains("用户要求导出、筛选或准备导出配置")
                .contains("准确配置编码直接调用 create_task")
                .contains("已知信息复用")
                .contains("直接用于对应工具")
                .contains("不得用知识库或 get_config_def 作为创建前置")
                .contains("list_config_defs")
                .contains("get_config_def")
                .contains("完全未指定配置直接 create_task 并传 defCodes=[]")
                .doesNotContain("即使需要确认配置编码也先创建任务，由宿主继续选择/补充");
        assertThat(rules).as("字段兜底与新建优先级已迁到能力包文本")
                .contains("字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析")
                .contains("默认就是新建");
    }

    @Test
    void creationPromptKeepsZeroKnownInformationSemantics() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("已知信息复用")
                .contains("直接用于对应工具")
                .contains("禁止重复收集")
                .contains("只有真实缺失或存在歧义时才做结构化补充");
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
