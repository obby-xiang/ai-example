package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.kb.KbPromptSection;
import com.example.configmgr.ai.kb.KbService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PromptOnlyAlignmentContractTest {

    private static final String ACTION_PRINCIPLE =
            "行动与输出：已知信息直接行动，沿单一必要路径推进；不穷举工具、同义查询或候选路径，不自我辩论；无信息增益不调用工具。配置引用不能唯一匹配时不猜测，传 defCodes=[] 交现有选择卡。只输出必要工具调用和简短结果，不写冗长分析。";

    private static final String TASK_BOUNDARY =
            "任务边界：创建、续接、导出、筛选和下载是操作请求，沿用现有工具与确认流程，不转成知识问答。只有用户或现有可信上下文已经明确某值是配置定义编码时，才把它作为准确编码直接复用；不得仅凭数字位数或字符串形态认定。名称、简称或别名按待校准配置引用使用 list_config_defs；完全未指定配置且未指定层级时直接创建并传 defCodes=[]，不做目录或 KB 摸底。";

    private static final String SYSTEM_EXPORT_IMPORT_BOUNDARY =
            "NEW EXPORT 必须显式传 conditions，无筛选传 {}。只有裸公共计税单元编码与泛称配置的 NEW EXPORT，编码只放 conditions.fields.taxCalcCommunityCode，operator=IN、value=字符串数组，defCodes=[]。IMPORT 不使用 conditions/clearDefinitions；defCodes 仅传已知配置编码或 []，后续沿用现有导入导航与向导规则。";

    private static final String SYSTEM_LEVEL_KB_BOUNDARY =
            "定义层级通过 list_config_defs 的现有元数据选择，不虚构 levels/level，也不写入 conditions.fields。KB 仅在启用后用于知识解释，不提供任务参数、动作前置或进度来源。";

    private static final String TASK_RULE_CREATE =
            "创建任务：默认 NEW，不因当前页已有任务或标题相同而续接。配置定义编码仅来自用户或可信上下文的明确事实；名称、简称、别名使用 list_config_defs 校准，唯一匹配后传权威编码，不能唯一匹配则传 defCodes=[] 交选择卡。完全未指定配置且未指定层级时直接创建并传 []，不使用目录或 KB 摸底。现有确认卡和后续流程不变。";

    private static final String IMPORT_BOUNDARY =
            "IMPORT 不使用 conditions/clearDefinitions；defCodes 仅传已知配置编码或 []，后续沿用现有导入导航与向导规则。不得把 NEW EXPORT 的 conditions.fields 数据筛选文案套用于 IMPORT。";

    private static final String NEW_EXPORT_CONTRACT =
            "NEW EXPORT 必须显式传 defCodes 和 conditions；无筛选时 conditions={}。defCodes 只放配置定义编码，准确编码仅按用户或可信上下文的明确事实复用；待校准引用唯一匹配后使用权威编码，不能唯一匹配传 []。完全未指定配置且未指定层级也传 []。";

    private static final String BARE_DATA_CODE_CONTRACT =
            "只有裸公共计税单元编码与泛称配置时，编码不是配置引用，不为校准它调用目录或 KB；编码只放 conditions.fields.taxCalcCommunityCode，operator=IN、value=字符串数组，defCodes=[]。同时给出配置限定与数据限定时分别填写 defCodes 和 conditions.fields。";

    private static final String HIERARCHY_CONTRACT =
            "配置定义问答按只读目的使用 list_config_defs/get_config_def；创建前的名称、简称、别名只用 list_config_defs 校准。用户指定层级而未限定具体定义时，将目录结果中属于指定层级的全部定义编码逐项写入 defCodes；多个指定层级取并集并去重；同时存在具体定义引用时取各条件的交集。国家/国家地区=COUNTRY、计税单元层级=TAX_UNIT、全局=GLOBAL。层级不写入 conditions.fields，也不虚构 levels/level；计税单元层级与 taxCalcCommunityCode 数据条件分别处理。";

    private static final String CONDITION_SUPPLEMENT =
            "层级名不是 fieldCode，裸公共计税单元编码在 NEW EXPORT 中只进入 taxCalcCommunityCode。";

    private static final String DEDUPE_RULE =
            "目录查询只服务于用户已给出的配置引用或层级，不用于完全未指定配置的摸底；无信息增益时不重复目录或 KB 查询，不以文字追问代替创建。创建仍走现有确认卡，每轮最多一次；已创建的任务不得重建或重复批准。";

    private static final String LIST_CONFIG_DEFS_DESCRIPTION =
            "列出配置定义目录，用于配置定义问答、创建前名称/简称/别名校准，以及用户指定层级时的定义选择；不以 KB 或 get_config_def 代替。完全未指定配置且未指定层级时不用于摸底，裸数据编码与泛称配置不构成调用理由。\n\n"
                    + "具体名称、简称或别名等配置引用校准唯一匹配时，才把目录返回的权威编码用于 create_task；不能唯一匹配时传 defCodes=[] 交选择卡。仅指定层级时不适用唯一匹配要求，选择目录中该层级的全部定义编码；多个层级取并集并去重；同时存在具体定义引用时取交集。国家/国家地区=COUNTRY、计税单元层级=TAX_UNIT、全局=GLOBAL。本工具无层级过滤参数，不得虚构 levels/level。";

    private static final String GET_CONFIG_DEF_DESCRIPTION =
            "仅在用户明确询问已确知配置编码的字段详情时使用；不用于名称、简称、别名或层级解析，不代替 list_config_defs，也不作为任务动作前置。";

    private static final String CREATE_TASK_PARAM_BLOCK_1 =
            "NEW EXPORT 必须显式传 defCodes 和 conditions，无筛选传 {}。defCodes 仅使用用户或可信上下文明确的配置定义编码、list_config_defs 的具体引用唯一匹配结果或其层级选择结果。具体名称、简称或别名校准不能唯一匹配时传 defCodes=[] 交选择卡；仅指定层级时不适用唯一匹配要求，按 list_config_defs 的层级集合规则填写全部目标定义。完全未指定配置且未指定层级时传 defCodes=[]。本工具没有 levels/level。";

    private static final String CREATE_TASK_PARAM_BLOCK_2 =
            "NEW EXPORT 的公共计税单元数据编码放 conditions.fields.taxCalcCommunityCode，operator=IN、value=字符串数组，不作为 defCodes。IMPORT 不使用 conditions/clearDefinitions；defCodes 仅传已知配置编码或 []，后续沿用现有导入导航与向导规则。";

    private static final String CREATE_TASK_DEF_CODES_DESCRIPTION =
            "NEW 必传：配置定义编码的结构化数组；具体名称、简称或别名经 list_config_defs 校准，唯一匹配后使用权威编码，不能唯一匹配时传 defCodes=[] 交选择卡；仅指定层级时不适用唯一匹配要求，按目录层级集合规则填写全部目标定义；准确编码仅按用户或可信上下文的明确事实复用；完全未指定配置且未指定层级时同样传 []。一个配置一个元素，不合并多个配置。续接未明确修改配置时可省略/null/[]，均表示无修改；明确修改传最终完整集合；明确清空传 clearDefinitions=true。仅作宿主槽位候选，不在创建时隐式落库";

    private static final String CREATE_TASK_CONDITIONS_DESCRIPTION =
            "NEW EXPORT 必传条件对象，无筛选传 {}；IMPORT 不使用 conditions。续接未明确修改条件时整个省略 conditions，不得传 null，也不得以 {} 表示不修改；只有明确清空全部条件才传 {}；非清空修改传最终完整条件，只对明确点名的 defCode 整体替换其条件，未点名配置保留。先按用户语义选择字段，再规范化值；有效性、类型、状态不得放入编码或名称字段。多配置专属 entry 必须带 defCode；公共计税单元只使用 taxCalcCommunityCode，IN 传数组，EQ 单值会归一为 IN。字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析；未识别的配置引用交给创建后的选择卡。返回实际有效条件，部分不合法可能不采用；以创建结果摘要为准。";

    @Test
    void systemPromptUsesFinalActionTaskExportImportHierarchyAndKbBoundaries() {
        String prompt = ResilientChatService.SYSTEM_PROMPT;

        assertThat(prompt).contains(ACTION_PRINCIPLE, TASK_BOUNDARY, SYSTEM_EXPORT_IMPORT_BOUNDARY,
                SYSTEM_LEVEL_KB_BOUNDARY);
        assertThat(prompt).as("保留确认、启动后收尾和进度规则")
                .contains("需要确认的动作必须走各自确认卡")
                .contains("启动成功后立即简洁收尾")
                .contains("SUSPENDED 不得提前 DONE");
        assertThat(prompt).as("删除旧路由冲突/重复表述")
                .doesNotContain("用户点到明确配置名称或简称时，必须先调用 list_config_defs")
                .doesNotContain("不得用知识库或 get_config_def 作为创建前置")
                .doesNotContain("只有真实缺失或存在歧义时才做结构化补充")
                .doesNotContain("用户明确询问配置定义本身（有哪些定义、某定义有哪些字段）时");
    }

    @Test
    void promptRulePacksAlignsConflictImportExportHierarchyKbAndDedupe() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.NAVIGATE_TO));

        assertThat(rules).contains(TASK_RULE_CREATE, IMPORT_BOUNDARY, NEW_EXPORT_CONTRACT, BARE_DATA_CODE_CONTRACT,
                HIERARCHY_CONTRACT, CONDITION_SUPPLEMENT, DEDUPE_RULE);
        assertThat(rules).as("旧互斥句与本批校准句必须移除")
                .doesNotContain("只有用户明确询问定义本身时")
                .doesNotContain("本批允许创建前一次 list_config_defs 校准")
                .doesNotContain("不先用知识库摸底");
        assertThat(rules).as("保留续接、防重复与收尾契约")
                .contains("续接草稿更新后刷新选择卡、筛选卡，用户提交后继续，不直接启动导出。")
                .contains("已创建的任务不得重建或重复批准")
                .contains("SUSPENDED 不得提前 DONE");
        assertThat(rules).as("IMPORT 与 NEW EXPORT 条件边界不混用")
                .contains("不得把 NEW EXPORT 的 conditions.fields 数据筛选文案套用于 IMPORT。")
                .contains("NEW EXPORT 必须显式传 defCodes 和 conditions；无筛选时 conditions={}。");
        assertThat(rules).as("层级集合算法与别名映射完整")
                .contains("多个指定层级取并集并去重")
                .contains("同时存在具体定义引用时取各条件的交集")
                .contains("国家/国家地区=COUNTRY、计税单元层级=TAX_UNIT、全局=GLOBAL")
                .contains("不虚构 levels/level")
                .contains("计税单元层级与 taxCalcCommunityCode 数据条件分别处理");
        assertThat(rules).as("避免长思考原则集中在主提示，不复制到规则包")
                .doesNotContain("不自我辩论")
                .doesNotContain("不写冗长分析");
    }

    @Test
    void systemPromptTextKeepsExactlyTwoNewlinesBetweenSections() throws Exception {
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        ToolCallback createTaskCallback = toolCallback(AiToolNames.CREATE_TASK);
        ToolCallback navigateToCallback = toolCallback(AiToolNames.NAVIGATE_TO);
        when(toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of(createTaskCallback, navigateToCallback));
        TaskService taskService = mock(TaskService.class);
        ContextBuilder contextBuilder = new ContextBuilder(taskService);
        ResilientChatService service = new ResilientChatService(
                mock(AiProviderRegistry.class), mock(ChatMemory.class), new MessageJsonCodec(),
                mock(RunStore.class), mock(RunRegistry.class), toolRegistry, contextBuilder,
                mock(AiSessionService.class), new AiProperties(), mock(CancellationRegistry.class),
                mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));
        KbService kbService = mock(KbService.class);
        when(kbService.isEnabled()).thenReturn(true);
        when(kbService.catalog()).thenReturn(List.of());
        KbPromptSection kbSection = new KbPromptSection(kbService);
        ReflectionTestUtils.setField(service, "kbPromptSection", kbSection);

        String capabilityRules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.NAVIGATE_TO));
        String languageSection = ReplyLanguage.of(RequestContext.ZH).directive();
        String workspace = contextBuilder.buildContextMessage(AiContext.empty());
        String text;
        String withoutKb;
        try (RequestContextUtils.SafeCloseable ignored =
                RequestContextUtils.useContext(new TenantUser(1L, 101L), RequestContext.ZH)) {
            text = service.systemPromptText(AiContext.empty());
            KbService disabledKb = mock(KbService.class);
            when(disabledKb.isEnabled()).thenReturn(false);
            ReflectionTestUtils.setField(service, "kbPromptSection", new KbPromptSection(disabledKb));
            withoutKb = service.systemPromptText(AiContext.empty());
        }

        assertThat(text).isEqualTo(ResilientChatService.SYSTEM_PROMPT
                + "\n" + capabilityRules + "\n\n"
                + kbSection.render() + "\n"
                + languageSection + "\n"
                + workspace);
        assertThat(text).doesNotContain("\n\n\n");
        assertThat(withoutKb).isEqualTo(ResilientChatService.SYSTEM_PROMPT
                + "\n" + capabilityRules + "\n\n"
                + languageSection + "\n"
                + workspace);
        assertThat(withoutKb).doesNotContain("\n\n\n");
    }

    @Test
    void toolDescriptionsCarryFinalContractsAndPreserveSchemaShape() throws Exception {
        Tool listConfigDefs = AiTools.class.getMethod("listConfigDefs").getAnnotation(Tool.class);
        Tool getConfigDef = AiTools.class.getMethod("getConfigDef", String.class).getAnnotation(Tool.class);
        Method createTaskMethod = AiTools.class.getMethod("createTask", String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                String.class, ToolContext.class);
        Tool createTask = createTaskMethod.getAnnotation(Tool.class);

        assertThat(listConfigDefs.description()).isEqualTo(LIST_CONFIG_DEFS_DESCRIPTION);
        assertThat(getConfigDef.description()).isEqualTo(GET_CONFIG_DEF_DESCRIPTION);
        assertThat(createTask.description())
                .startsWith("用户要求导出、筛选、准备导出配置或创建导入任务（包括“导出X配置”“导出0021X配置”这类动作句）时：")
                .contains(CREATE_TASK_PARAM_BLOCK_1)
                .contains(CREATE_TASK_PARAM_BLOCK_2)
                .contains("公共计税单元编码按用户明确给出的非空字符串原值处理，可包含数字、英文字母、下划线等字符，不限定为四位数字字符串；示例编码仅用于说明，不构成通用格式规则，有效性由现有计税单元目录精确匹配决定。")
                .doesNotContain("公共计税单元编码是四位数字字符串（含前导零）")
                .contains("默认新建：")
                .contains("续接草稿更新后刷新选择卡、筛选卡，用户提交后继续，不直接启动导出。")
                .contains("标题不追问，缺省按任务类型生成。确认卡批准后才会创建；同一轮最多一次；创建不等于执行。")
                .contains("返回实际有效条件，部分不合法可能不采用；以创建结果摘要为准。")
                .doesNotContain("标题不追问，缺省按导出任务生成。")
                .doesNotContain("准确配置编码直接调用 create_task")
                .doesNotContain("固定创建 EXPORT 任务；NEW（未传 continuationOfTaskId）必须显式传 defCodes")
                .doesNotContain("用户点到明确配置名称或简称时，必须先调用 list_config_defs 校准权威编码与名称，再以编码 create_task");

        java.lang.reflect.Parameter[] createTaskParameters = createTaskMethod.getParameters();
        assertThat(toolParam(createTaskParameters[0]))
                .isEqualTo("任务标题，不传则按任务类型生成默认标题");
        assertThat(toolParam(createTaskParameters[1]))
                .as("defCodes 顶层参数描述：别名、空数组与层级集合边界")
                .isEqualTo(CREATE_TASK_DEF_CODES_DESCRIPTION)
                .doesNotContain("用户点名或引用的配置必须包含且不得为空")
                .doesNotContain("明确名称/简称须先经 list_config_defs 校准为权威编码")
                .doesNotContain("无法唯一校准时传 defCodes=[]");
        assertThat(toolParam(createTaskParameters[2]))
                .as("conditions 顶层参数描述：NEW EXPORT 与 IMPORT 边界并保留续接语义")
                .isEqualTo(CREATE_TASK_CONDITIONS_DESCRIPTION)
                .doesNotContain("NEW 必传条件对象");

        Method generativeForm = AiTools.class.getMethod("generativeForm", AiTools.FormSpec.class);
        assertThat(toolParam(generativeForm.getParameters()[0]))
                .isEqualTo("选择表单对象：purpose 固定 SELECT_DEFINITIONS，fields 恰好一个 defCodes（multi_select、required=true、options 为完整配置目录）");

        assertThat(recordComponents(AiTools.CreateTaskFieldQueryCondition.class))
                .containsExactly("fields");
        assertThat(recordComponents(AiTools.FieldCondition.class))
                .containsExactly("defCode", "fieldCode", "operator", "value");
        assertThat(toolParam(AiTools.CreateTaskFieldQueryCondition.class, "fields"))
                .isEqualTo("仅承载业务数据筛选，不承载定义层级。");
        assertThat(toolParam(AiTools.FieldCondition.class, "defCode"))
                .isEqualTo("仅表示条件所属配置定义编码，不从层级名或裸数据编码猜测。");
        assertThat(toolParam(AiTools.FieldCondition.class, "fieldCode"))
                .isEqualTo("公共计税单元沿用 taxCalcCommunityCode 与缺省解析；COUNTRY/TAX_UNIT/GLOBAL 不是字段编码。");
        assertThat(toolParam(AiTools.FieldCondition.class, "operator")).contains("操作符（闭集，见 ConditionOperators）");
        assertThat(toolParam(AiTools.FieldCondition.class, "value")).isEqualTo("条件值（文本/数字）；EMPTY/NOT_EMPTY 不传，IN 传字符串数组");
        assertThat(Arrays.stream(AiTools.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Tool.class))
                .map(method -> method.getAnnotation(Tool.class).description()))
                .as("避免长思考原则只集中在主提示，不重复进工具描述")
                .allSatisfy(description -> assertThat(description).doesNotContain("不自我辩论", "不写冗长分析"));
    }

    private static List<String> recordComponents(Class<?> type) {
        return Arrays.stream(type.getRecordComponents()).map(component -> component.getName()).toList();
    }

    private static String toolParam(Class<?> type, String fieldName) throws NoSuchFieldException {
        return type.getDeclaredField(fieldName).getAnnotation(ToolParam.class).description();
    }

    private static String toolParam(java.lang.reflect.Parameter parameter) {
        return parameter.getAnnotation(ToolParam.class).description();
    }

    private static ToolCallback toolCallback(String name) {
        ToolDefinition definition = mock(ToolDefinition.class);
        when(definition.name()).thenReturn(name);
        ToolCallback callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(definition);
        return callback;
    }
}
