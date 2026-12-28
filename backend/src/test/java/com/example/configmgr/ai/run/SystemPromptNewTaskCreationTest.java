package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.lang.reflect.Method;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class SystemPromptNewTaskCreationTest {

    @Test
    void creationPromptKeepsActionPriorityWithoutReadOnlyPrerequisites() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains("已知信息足够时直接行动")
                .contains("操作请求使用当前披露的工具直接推进")
                .contains("不把创建、续接、导出、筛选、下载转成知识问答")
                .contains("不调用任何 kb_*，也不以 get_config_def 或重复目录读取作前置")
                .contains("用户明确给出的筛选条件必须保留，不因配置未确定而省略")
                .contains("调用工具前不写行动预告")
                .contains("不使用“宿主”等内部称谓")
                .doesNotContain("list_config_defs",
                        "defCodes=[]",
                        "校准后只使用目录权威编码",
                        "完全没有配置引用时不摸底",
                        "EXPORT 中多配置公共计税单元取并集",
                        "仅给出泛称或裸数据编码且未明确配置名称或层级时不用目录摸底。",
                        "原始编码与配置类词同现时",
                        "可能指向配置的业务名词属于疑似配置引用",
                        "仅在完全没有上述引用或层级限定",
                        "有明确或疑似配置引用时先且仅调用一次 list_config_defs",
                        "唯一确定后使用目录权威编码",
                        "单个引用采用最符合的一项")
                .contains("不猜测参数、编码、状态或结果")
                .contains("不展示自我辩论或冗长核验过程")
                .contains("配置编码、任务号、作业号等原始标识必须与所依据工具结果逐字一致，不得改写")
                .doesNotContain("必要的任务号、作业号和原始标识可以保留");
    }

    @Test
    void createTaskDescriptionCarriesSingleRoutingDecisionTable() throws Exception {
        String description = createTaskMethod().getAnnotation(Tool.class).description();

        assertThat(description).contains(
                        "配置引用决策（只决定是否调用 list_config_defs 校准）：",
                        "无具体配置引用（含仅“配置”泛称）：直接调用本工具创建；不调用 list_config_defs，也不调用任何其他只读工具摸底；不因配置或可选条件未确定而追问。",
                        "准确配置编码（与目录编码逐字一致，或仅 Unicode NFKC 与大小写/全角/连字符差异）：直接调用本工具创建，但 defCodes 必须写入目录权威大写编码（如输入为小写或全角，先按 Unicode NFKC 并转为大写后写入，例如 merp_htax_ss_140 写为 MERP_HTAX_SS_140）；不强制先调用 list_config_defs。含中文名称、数字前缀与名称拼接或无法确认属于目录编码的字符串不属于准确配置编码，按名称或未知引用先调用一次 list_config_defs 核对；目录中不存在该名称时省略 defCodes 交选择卡；无论配置名称是否匹配目录，用户同时明确给出的数据编码或筛选值仍必须写入 conditions，不是只有目录未匹配时才写，不得因名称已匹配目录而省略，也不得并入 defCodes，不得把整段拼接文本当作编码直建。",
                        "一个或多个名称、简称、别名或模糊描述：只做一次定向目录校准——先且仅调用一次 list_config_defs；校准后只使用目录权威编码；用户点名的多个配置全部包含并写入 defCodes，按用户点名顺序保序去重（不得留空或省略），由层级或名称前缀等集合条件选出的多个配置按目录返回顺序复制；单个引用按目录语义尽量理解并校准；NEW 确实无法识别时省略 defCodes 交创建后的选择卡。")
                .doesNotContain("准确配置编码可直接调用本工具；其他明确或疑似配置引用必须先且仅调用一次 list_config_defs",
                        "其他明确或疑似配置引用必须先且仅调用一次 list_config_defs",
                        "完全没有配置引用时可省略且不摸底",
                        "完全未指定具体配置时也可省略、传 null 或 []，不先用目录摸底");
    }

    @Test
    void createTaskParametersKeepBusinessSemanticsWithoutRepeatingRouting() throws Exception {
        Method method = createTaskMethod();
        String defCodes = method.getParameters()[1].getAnnotation(ToolParam.class).description();
        String conditions = method.getParameters()[2].getAnnotation(ToolParam.class).description();

        assertThat(defCodes).contains(
                        "配置定义编码数组，每个配置一个元素，去重保序，只放目录权威编码。",
                        "匹配出的点名配置必须全部包含且不得无故遗漏",
                        "NEW 确实无法识别时省略、传 null 或 [] 交选择卡",
                        "明确清空使用 clearDefinitions=true")
                .doesNotContain("list_config_defs", "不先用目录摸底", "其他配置引用先且仅调用一次");

        assertThat(conditions).contains(
                        "明确清空全部条件才传 {}",
                        "配置名称已匹配目录时，用户同时明确给出的数据编码或筛选值仍必须写入 conditions，不是只有目录未匹配时才写",
                        "多个配置与公共条件按现有规则处理",
                        "conditions 只接受既定对象 schema 与 fields 数组结构（{\"fields\":[...]}）",
                        "字段值按既定规则使用原始字符串数组（仅既有允许的 EQ 单值等等价标量可由宿主归一，不改变合法输入范围）",
                        "禁止额外嵌套包装、字符串化 JSON 或凭空改形，不得省略 fields",
                        "用户给出的原始数据编码列表与配置名称同时出现，或用户只说“导出若干编码的配置”时，数据编码列表是公共计税单元条件，不得把编码当作配置名称的前缀或异常字符",
                        "NEW 确实无法识别配置时 defCodes 省略、传 null 或 [] 交选择卡",
                        "公共计税单元在单配置和多配置下都不写 defCode，只作用于 TAX_UNIT",
                        "多配置分别给出不同值时也合并为一个公共条件，value 取并集去重保序，非法值由预检过滤并保留审计",
                        "其他多配置专属字段必须带目标 defCode，同配置同字段不得重复",
                        "不得因配置层级、配置项未确定或值有效性待判定而省略",
                        "值的有效性由工具预检和筛选卡处理，不预删")
                .doesNotContain("list_config_defs",
                        "配置名称仍须按配置引用校准",
                        "NEW 完全没有配置引用时 defCodes 省略");
    }

    private static Method createTaskMethod() throws NoSuchMethodException {
        return AiTools.class.getMethod("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, ToolContext.class);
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
