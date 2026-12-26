package com.example.configmgr.ai.run;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tools.AiTools;

import static org.assertj.core.api.Assertions.assertThat;

class CreateTaskOpenWizardPromptContractTest {

    private static final String CREATION_IS_NOT_CREATE_ONLY = "“创建任务”只是流程入口，不等于“只创建”";
    private static final String DEFAULT_CONTINUATION =
            "未明确要求限制后续配置、打开或启动时，默认完整续接，openWizard 省略或传 true";
    private static final String EXPLICIT_CREATE_ONLY =
            "只有用户明确把本次意图限定为创建后停止（不继续配置、不打开向导、不启动后续流程）时，才传 openWizard=false";

    @Test
    void capabilityRulesOwnTheCreateThenNavigateWorkflowWithoutParameters() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.NAVIGATE_TO));

        assertThat(rules).contains("任务流程：")
                .contains("完整 EXPORT 按依赖顺序推进：create_task 成功后，下一批单独 navigate_to 打开对应向导")
                .contains("创建或导航不得与同批后续动作并排")
                .doesNotContain(CREATION_IS_NOT_CREATE_ONLY)
                .doesNotContain(DEFAULT_CONTINUATION)
                .doesNotContain(EXPLICIT_CREATE_ONLY)
                .doesNotContain("defCodes").doesNotContain("conditions")
                .doesNotContain("clearDefinitions").doesNotContain("openWizard")
                .doesNotContain("完整执行时继续单独调用 navigate_to");
    }

    @Test
    void toolDescriptionAndParametersKeepFinalDefaultAndOpenWizardSemantics() throws NoSuchMethodException {
        Method method = AiTools.class.getMethod("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, ToolContext.class);
        Tool tool = method.getAnnotation(Tool.class);

        assertThat(tool.description())
                .contains("创建 NEW 任务，或按用户明确要求续接当前导出任务。")
                .contains("配置引用决策（只决定是否调用 list_config_defs 校准）：")
                .contains("无具体配置引用（含仅“配置”泛称）：直接调用本工具创建；不调用 list_config_defs，也不调用任何其他只读工具摸底；不因配置或可选条件未确定而追问。")
                .contains("准确配置编码（含 Unicode NFKC 与大小写变体）：直接调用本工具创建，编码写入 defCodes；工具按目录权威编码归一，不强制先调用 list_config_defs。")
                .contains("一个或多个名称、简称、别名或模糊描述：只做一次定向目录校准——先且仅调用一次 list_config_defs；校准后只使用目录权威编码；匹配多个配置时全部包含并去重；单个引用按目录语义尽量理解并校准；NEW 确实无法识别时省略 defCodes 交创建后的选择卡。")
                .contains("多个配置名称或引用同时出现时，按常见中英文及全角列表分隔符（含 +、＋、顿号、逗号、斜杠、竖线、分号、空白及“和/与/及”等）拆分，逐项识别并全部包含、保序去重；混合、连续或末尾分隔符不得漏项，也不得把分隔符并入编码。")
                .contains("EXPORT 中原始数据编码与配置名称同现时分别写入 conditions 和 defCodes，不得把限定词拼入 defCodes；EXPORT 中多配置公共计税单元合并为一个公共条件并取值并集。")
                .doesNotContain("准确配置编码可直接调用本工具；其他明确或疑似配置引用必须先且仅调用一次 list_config_defs，校准后只使用目录权威编码。")
                .doesNotContain("完全没有配置引用时可省略且不摸底。")
                .doesNotContain("唯一确定后使用目录权威编码",
                        "NEW 无法唯一确定时才省略 defCodes 交选择卡")
                .doesNotContain("用户明确给出配置名称、简称或别名时，必须先且仅调用一次 list_config_defs 校准权威编码与名称")
                .doesNotContain("可能指向配置的业务名词属于疑似配置引用")
                .doesNotContain("仅给出泛称或裸数据编码且未明确配置名称或层级时直接调用本工具，不用目录摸底。")
                .contains("未识别/不完整的配置与条件由创建后的选择卡、筛选卡兜底，不用文字追问或说明代替创建。")
                .contains("默认 NEW，不以当前页任务或标题推断续接；标题缺省生成，无需追问。")
                .contains("直接调用本工具进入现有确认卡，批准后才创建，每轮最多一次；创建只产生任务，不启动作业；配置或筛选尚未确定时不要追问。")
                .contains("NEW 省略 defCodes 时交创建后的宿主选择卡；NEW EXPORT 确实无筛选时省略 conditions 或传 {}，交后续筛选卡。")
                .contains("NEW IMPORT 不支持 conditions 或 clearDefinitions，出现任一参数即拒绝创建。")
                .contains("结果只返回真实任务事实、下一步和有效条件摘要，不返回被丢弃的原始条件。")
                .doesNotContain("创建经现有确认卡批准，每轮最多一次；创建只产生任务，不启动作业。")
                .doesNotContain("不要为此读取 KB 或 get_config_def")
                .doesNotContain("NEW EXPORT 必须显式传 defCodes 和 conditions")
                .doesNotContain(DEFAULT_CONTINUATION)
                .doesNotContain("openWizard 省略或传 true");

        Parameter continuation = method.getParameters()[4];
        ToolParam continuationParam = continuation.getAnnotation(ToolParam.class);
        assertThat(continuationParam.required()).isFalse();
        assertThat(continuationParam.description())
                .isEqualTo("仅用户明确续接当前导出任务时传当前绑定的任务号；省略表示 NEW。目标必须是同类型未完成 EXPORT。");

        Parameter defCodes = method.getParameters()[1];
        assertThat(defCodes.getAnnotation(ToolParam.class).description())
                .contains("配置定义编码数组，每个配置一个元素，去重保序，只放目录权威编码。")
                .contains("配置编码匹配按 Unicode NFKC 与大小写安全归一到目录权威编码")
                .contains("按常见中英文及全角列表分隔符（含 +、＋、顿号、逗号、斜杠、竖线、分号、空白及“和/与/及”等）拆分，逐项识别并全部包含、保序去重")
                .contains("经目录校准的引用，每个 defCodes 元素必须逐字复制本次目录结果中的 code，不得缩写、改前缀/后缀或凭记忆重建")
                .contains("匹配出的点名配置必须全部包含且不得无故遗漏")
                .contains("NEW 确实无法识别时省略、传 null 或 [] 交选择卡")
                .contains("数据编码和限定词不得写入本字段，公共计税单元条件写入 conditions")
                .contains("续接未修改时省略、传 null 或 [] 表示不修改")
                .contains("明确清空使用 clearDefinitions=true")
                .doesNotContain("list_config_defs",
                        "不先用目录摸底",
                        "其他配置引用先且仅调用一次",
                        "完全未指定具体配置时也可省略、传 null 或 []，不先用目录摸底",
                        "不合并多个配置",
                        "唯一匹配的点名配置必须包含且不得无故为空",
                        "NEW 无法唯一确定时");

        Parameter clearDefinitions = method.getParameters()[3];
        ToolParam clearParam = clearDefinitions.getAnnotation(ToolParam.class);
        assertThat(clearParam.required()).isFalse();
        assertThat(clearParam.description())
                .isEqualTo("仅续接且用户明确清空全部配置时传 true；此时 defCodes 必须省略、为 null 或 []。NEW EXPORT 省略或传 false；NEW IMPORT 不支持本参数，出现（包括 null、false）即拒绝创建。续接省略/false 且 defCodes 缺失、null 或 [] 表示不修改。");

        Parameter conditions = method.getParameters()[2];
        assertThat(conditions.getAnnotation(ToolParam.class).description())
                .contains("EXPORT 固定筛选条件对象。NEW EXPORT 确实无筛选时省略或传 {}，由后续筛选卡处理，不要因此追问；用户已给出公共条件时不得按无筛选省略。")
                .contains("NEW IMPORT 不支持本参数，出现即拒绝创建。")
                .contains("续接未修改时整个省略，不传 null，也不以 {} 表示不修改")
                .contains("明确清空全部条件才传 {}")
                .contains("非空条件只整体替换所点名 defCode 的条件")
                .contains("公共计税单元在单配置和多配置下都不写 defCode，只作用于 TAX_UNIT")
                .contains("多配置分别给出不同值时也合并为一个公共条件，value 取并集去重保序，非法值由预检过滤并保留审计")
                .contains("其他多配置专属字段必须带目标 defCode，同配置同字段不得重复")
                .contains("value 为逐项保留的原始输入字符串数组（编码或完整别名）")
                .contains("不得因配置层级、配置项未确定或值有效性待判定而省略")
                .contains("结果中的 conditionSummary 直接描述实际识别的有效条件")
                .doesNotContain("公共条件不写 defCode")
                .doesNotContain("返回实际有效条件，部分不合法可能不采用")
                .doesNotContain("先按用户意图确定条件归属",
                        "同一组值明确共享给所选 TAX_UNIT 配置时不写 defCode，且只作用于 TAX_UNIT",
                        "单配置公共计税单元条件不写 defCode，其他单配置条件可省略 defCode",
                        "多配置中逐配置指定值时，即使 fieldCode=taxCalcCommunityCode，也必须分别写对应 defCode");

        Parameter openWizard = method.getParameters()[5];
        ToolParam param = openWizard.getAnnotation(ToolParam.class);
        assertThat(param.required()).isFalse();
        assertThat(param.description())
                .isEqualTo("省略或 true 表示创建后打开对应向导；仅用户明确限定创建后停止时传 false。");
    }
}
