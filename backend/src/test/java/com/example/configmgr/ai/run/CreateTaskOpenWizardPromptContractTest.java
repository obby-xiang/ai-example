package com.example.configmgr.ai.run;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolDefinitionOverride;
import com.example.configmgr.ai.tool.YamlToolDefinitionSource;
import com.example.configmgr.ai.tools.AiTools;

import static org.assertj.core.api.Assertions.assertThat;

class CreateTaskOpenWizardPromptContractTest {

    private static final String CREATION_IS_NOT_CREATE_ONLY = "“创建任务”只是流程入口，不等于“只创建”";
    private static final String DEFAULT_CONTINUATION =
            "未明确要求限制后续配置、打开或启动时，默认完整续接，openWizard 省略或传 true";
    private static final String EXPLICIT_CREATE_ONLY =
            "只有用户明确把本次意图限定为创建后停止（不继续配置、不打开向导、不启动后续流程）时，才传 openWizard=false";

    @Test
    void capabilityRulesLeaveDetailedOpenWizardBranchesToTheTool() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK));

        assertThat(rules).contains("用户明确新建时直接 create_task")
                .contains("NEW（未传 continuationOfTaskId）必须显式传 defCodes")
                .contains("用户点名或引用的配置必须在数组中包含其编码或名称且不得为空")
                .contains("只有用户完全未指定配置时才传 []")
                .contains("NEW EXPORT 必须显式传 conditions")
                .contains("续接未明确修改配置时 defCodes 可省略/null/[]")
                .contains("只有用户明确清空全部配置时才传 clearDefinitions=true")
                .contains("续接未明确修改条件时必须整个省略 conditions")
                .doesNotContain(CREATION_IS_NOT_CREATE_ONLY)
                .doesNotContain(DEFAULT_CONTINUATION)
                .doesNotContain(EXPLICIT_CREATE_ONLY)
                .doesNotContain("宿主不得自动导航、代选或发配置表单");
    }

    @Test
    void toolDefinitionsShareTheDefaultAndParameterOnlyDescribesItsShape() throws NoSuchMethodException {
        ToolDefinitionOverride override = new YamlToolDefinitionSource().load().find(AiToolNames.CREATE_TASK);
        Method method = AiTools.class.getMethod("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                ToolContext.class);
        Tool tool = method.getAnnotation(Tool.class);

        for (String description : List.of(override.description(), tool.description())) {
            assertThat(description).contains("默认新建")
                    .contains("只有用户明确要求继续当前导出任务时才传 continuationOfTaskId")
                    .contains("标题不是续接身份")
                    .contains(DEFAULT_CONTINUATION);
        }

        Parameter continuation = method.getParameters()[4];
        ToolParam continuationParam = continuation.getAnnotation(ToolParam.class);
        assertThat(continuationParam.required()).isFalse();
        assertThat(continuationParam.description()).contains("续接当前导出任务时")
                .contains("当前任务号")
                .contains("不传=新建");

        Parameter defCodes = method.getParameters()[1];
        assertThat(defCodes.getAnnotation(ToolParam.class).description())
                .contains("用户点名或引用的配置必须包含且不得为空")
                .contains("续接未明确修改配置时可省略/null/[]")
                .contains("clearDefinitions=true")
                .doesNotContain("不得传 null");

        Parameter clearDefinitions = method.getParameters()[3];
        ToolParam clearParam = clearDefinitions.getAnnotation(ToolParam.class);
        assertThat(clearParam.required()).isFalse();
        assertThat(clearParam.description()).contains("明确清空全部配置才传 true")
                .contains("defCodes 必须缺失/null/[]");

        Parameter conditions = method.getParameters()[2];
        assertThat(conditions.getAnnotation(ToolParam.class).description())
                .contains("续接未明确修改条件时整个省略")
                .doesNotContain("省略或 null");

        Parameter openWizard = method.getParameters()[5];
        ToolParam param = openWizard.getAnnotation(ToolParam.class);
        assertThat(param.required()).isFalse();
        assertThat(param.description()).contains("是否打开向导")
                .contains("省略或 true 表示打开")
                .contains("明确限定创建后停止时传 false");
        assertThat(new YamlToolDefinitionSource().version()).isEqualTo("2026-12-07.6");
    }
}
