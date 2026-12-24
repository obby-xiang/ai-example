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
                .contains("操作请求使用当前披露的工具直接推进")
                .contains("不把创建、续接、导出、筛选、下载转成知识问答")
                .contains("调用 create_task 前，用户点名、描述或按名称筛选配置引用时先且仅调用一次 list_config_defs")
                .contains("校准后只使用目录权威编码，明确匹配多个配置时全部包含并去重，单个引用按目录语义尽量理解并校准，NEW 确实无法识别时才传 defCodes=[] 交选择卡，完全没有配置引用时不摸底")
                .doesNotContain("仅给出泛称或裸数据编码且未明确配置名称或层级时不用目录摸底。",
                        "原始编码与配置类词同现时",
                        "可能指向配置的业务名词属于疑似配置引用",
                        "仅在完全没有上述引用或层级限定",
                        "有明确或疑似配置引用时先且仅调用一次 list_config_defs",
                        "唯一确定后使用目录权威编码",
                        "单个引用采用最符合的一项")
                .contains("用户明确给出的筛选条件必须保留，EXPORT 中多配置公共计税单元取并集，不因配置未确定而省略")
                .contains("不猜测参数、编码、状态或结果")
                .contains("不展示自我辩论或冗长核验过程")
                .contains("配置编码、任务号、作业号等原始标识必须与所依据工具结果逐字一致，不得改写")
                .doesNotContain("必要的任务号、作业号和原始标识可以保留");
    }

    @Test
    void creationPromptKeepsZeroKnownInformationSemantics() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("已知信息足够时直接行动")
                .contains("操作请求使用当前披露的工具直接推进")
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

    @Test
    void systemPromptMakesFinalTargetSingleSummaryAuthority() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("宿主启动工具成功结果中的 target 是结构化最终事实，message 是同源人读回执")
                .contains("只依据 target 输出一段简洁总结")
                .contains("配置项逐字复制 target.configSummary，筛选逐字复制 target.conditionSummary，作业号复制 target.jobId，状态复制 target.status")
                .contains("配置编码和名称保持 target.configSummary 原始内容与顺序，不得缩写、补全、拼接、纠错或重新组合")
                .contains("只陈述 target 中的配置、条件、文件、作业号（jobId）、状态（status）及启动返回时或对账时状态语义")
                .contains("不要求重建任务、不重复确认、不补回未采用值、不追问无效初始值，不从 create_task 初值、挂起 arguments、旧摘要或思考过程补写")
                .contains("create_task 的 defCodes/conditions/conditionSummary、挂起 tool_call arguments 和旧摘要只是初始候选")
                .contains("宿主选择卡/筛选卡最终提交覆盖初值")
                .contains("后续问答同样优先 target/message 等最新工具结果，而非初始候选")
                .doesNotContain("finalFact", "重新创建任务", "第二次总结");
    }

    @Test
    void rulePackFinalTargetRulesCoverInitialCandidatesAndSingleSummary() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK));

        assertThat(rules).contains("宿主启动工具成功结果中的 target 是结构化最终事实，message 是同源人读回执")
                .contains("create_task 的初始配置候选、筛选候选与条件摘要、挂起 tool_call arguments 和旧摘要只是初始候选")
                .contains("宿主选择卡/筛选卡最终提交覆盖初值")
                .contains("启动后的总结只从 target 取值：配置项逐字复制 target.configSummary，筛选逐字复制 target.conditionSummary，作业号复制 target.jobId，状态复制 target.status")
                .contains("只使用 target 中的配置、条件、文件、作业号（jobId）、状态（status）及启动返回时状态/对账时状态语义")
                .contains("不得从 create_task 初值、挂起 arguments、旧摘要或思考过程补写或补回未采用值")
                .contains("配置编码和名称保持 target.configSummary 原始内容与顺序，不得缩写、补全、拼接、纠错或重新组合")
                .contains("不要求重建任务、不重复确认、不追问无效初始值")
                .contains("不自动查询进度或下载")
                .contains("只输出一段简洁总结")
                .contains("后续问答同样优先 target/message 等最新工具结果，而非初始候选")
                .doesNotContain("finalFact");
    }
}
