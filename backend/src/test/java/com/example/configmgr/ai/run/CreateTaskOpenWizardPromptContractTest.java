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
                .contains("默认 NEW，不以当前页任务或标题推断续接；标题缺省生成，无需追问。")
                .contains("直接调用本工具进入现有确认卡，批准后才创建，每轮最多一次；创建只产生任务，不启动作业。")
                .contains("配置或筛选尚未确定时不要追问，不要为此读取 KB 或 get_config_def。")
                .contains("NEW 省略 defCodes 时交创建后的宿主选择卡；NEW EXPORT 省略 conditions 或传 {} 表示无筛选，交后续筛选卡。")
                .contains("NEW IMPORT 不支持 conditions 或 clearDefinitions，出现任一参数即拒绝创建。")
                .contains("结果只返回真实任务事实、下一步和有效条件摘要，不返回被丢弃的原始条件。")
                .doesNotContain("创建经现有确认卡批准，每轮最多一次；创建只产生任务，不启动作业。")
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
                .contains("NEW 已知配置时传完整编码数组；省略、传 null 或 [] 表示暂未确定，交创建后的宿主选择卡，不要因此追问。")
                .contains("续接未修改时省略、传 null 或 []")
                .contains("明确清空使用 clearDefinitions=true")
                .doesNotContain("用户点名或引用的配置必须包含且不得为空");

        Parameter clearDefinitions = method.getParameters()[3];
        ToolParam clearParam = clearDefinitions.getAnnotation(ToolParam.class);
        assertThat(clearParam.required()).isFalse();
        assertThat(clearParam.description())
                .isEqualTo("仅续接且用户明确清空全部配置时传 true；此时 defCodes 必须省略、为 null 或 []。NEW EXPORT 省略或传 false；NEW IMPORT 不支持本参数，出现（包括 null、false）即拒绝创建。续接省略/false 且 defCodes 缺失、null 或 [] 表示不修改。");

        Parameter conditions = method.getParameters()[2];
        assertThat(conditions.getAnnotation(ToolParam.class).description())
                .contains("NEW EXPORT 省略或传 {} 表示无筛选，由后续筛选卡处理，不要因此追问。NEW IMPORT 不支持本参数，出现即拒绝创建。")
                .contains("续接未修改时整个省略，不传 null，也不以 {} 表示不修改")
                .contains("结果中的 conditionSummary 直接描述实际识别的有效条件")
                .doesNotContain("返回实际有效条件，部分不合法可能不采用");

        Parameter openWizard = method.getParameters()[5];
        ToolParam param = openWizard.getAnnotation(ToolParam.class);
        assertThat(param.required()).isFalse();
        assertThat(param.description())
                .isEqualTo("省略或 true 表示创建后打开对应向导；仅用户明确限定创建后停止时传 false。");
    }
}
