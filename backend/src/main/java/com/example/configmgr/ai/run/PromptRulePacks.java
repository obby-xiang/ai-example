package com.example.configmgr.ai.run;

import java.util.Set;

import com.example.configmgr.ai.tool.AiToolNames;

final class PromptRulePacks {

    static final String SECTION_OPEN = "<capability_rules>";

    static final String SECTION_CLOSE = "</capability_rules>";

    private PromptRulePacks() {
    }

    static String render(Set<String> disclosedTools) {
        StringBuilder sb = new StringBuilder();
        appendTaskRules(disclosedTools, sb);
        appendNavigationRules(disclosedTools, sb);
        appendFormRules(disclosedTools, sb);
        appendExportRules(disclosedTools, sb);
        appendFactRules(disclosedTools, sb);
        return SECTION_OPEN + sb + SECTION_CLOSE;
    }

    private static void appendTaskRules(Set<String> tools, StringBuilder sb) {
        if (!tools.contains(AiToolNames.CREATE_TASK)) {
            return;
        }
        sb.append("""
                创建任务：默认 NEW，不因当前页已有任务或标题相同而续接。配置定义编码仅来自用户或可信上下文的明确事实；名称、简称、别名使用 list_config_defs 校准，唯一匹配后传权威编码，不能唯一匹配则传 defCodes=[] 交选择卡。完全未指定配置且未指定层级时直接创建并传 []，不使用目录或 KB 摸底。现有确认卡和后续流程不变。
                只有用户明确要求继续当前导出任务时才传 continuationOfTaskId=当前任务号；不得自行把创建改写成续接。
                续接只允许当前上下文绑定的同类型未完成 EXPORT 任务；任务不存在、已完成、类型不符或非当前任务时如实说明并停止。
                续接未明确修改配置时 defCodes 可省略/null/[]，均表示无修改；只有用户明确清空全部配置时才传 clearDefinitions=true；明确修改传最终完整集合。
                续接未明确修改条件时必须整个省略 conditions，不得传 null，也不得以 {} 表示不修改；只有用户明确清空全部条件时才传 {}。
                续接明确修改时仍传最终完整集合/完整条件；非空 conditions 只对明确点名的 defCode 整体替换其完整条件，未点名配置保留，省略字段视为删除。
                续接草稿更新后刷新选择卡、筛选卡，用户提交后继续，不直接启动导出。
                任务类型可选 taskType=EXPORT|IMPORT，缺省 EXPORT；EXPORT 规则与结果不变；创建导入任务传 taskType=IMPORT，创建后按完整接续单独调用 navigate_to(page="import", taskId=任务号) 打开导入向导，不进入导出筛选；导入预检与后续导入由导入向导和准备卡提交，AI 只收 PENDING 与作业号并立即收尾，不轮询、不自动推进复核或发布。
                IMPORT 不使用 conditions/clearDefinitions；defCodes 仅传已知配置编码或 []，后续沿用现有导入导航与向导规则。不得把 NEW EXPORT 的 conditions.fields 数据筛选文案套用于 IMPORT。
                NEW EXPORT 必须显式传 defCodes 和 conditions；无筛选时 conditions={}。defCodes 只放配置定义编码，准确编码仅按用户或可信上下文的明确事实复用；待校准引用唯一匹配后使用权威编码，不能唯一匹配传 []。完全未指定配置且未指定层级也传 []。

                只有裸公共计税单元编码与泛称配置时，编码不是配置引用，不为校准它调用目录或 KB；编码只放 conditions.fields.taxCalcCommunityCode，operator=IN、value=字符串数组，defCodes=[]。同时给出配置限定与数据限定时分别填写 defCodes 和 conditions.fields。
                先按用户语义选择字段，再规范化值；有效性、类型、状态等描述不得放入编码或名称字段。
                字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析；配置简称、多配置、未识别的配置引用照样创建，由创建后的选择卡兜底；配置定义问答按只读目的使用 list_config_defs/get_config_def；创建前的名称、简称、别名只用 list_config_defs 校准。用户指定层级而未限定具体定义时，将目录结果中属于指定层级的全部定义编码逐项写入 defCodes；多个指定层级取并集并去重；同时存在具体定义引用时取各条件的交集。国家/国家地区=COUNTRY、计税单元层级=TAX_UNIT、全局=GLOBAL。层级不写入 conditions.fields，也不虚构 levels/level；计税单元层级与 taxCalcCommunityCode 数据条件分别处理。
                单配置 entry 保持 fieldCode/operator/value；多配置专属条件必须带目标 defCode，同配置同字段不得重复。
                公共计税单元只在 conditions.fields 中使用 taxCalcCommunityCode，标准写法 operator=IN、value=字符串数组，可省略 defCode 表示共享到所有支持的已选配置。
                公共字段也接受 EQ+单个字符串并确定性归一为 IN 数组；只自动解析明确编码、完整英文名或完整中文别名；无法确定或引用不完整时省略该条件并继续创建，由筛选卡兜底，不放入 defCodes 或配置专属字段，也不阻断创建。
                层级名不是 fieldCode，裸公共计税单元编码在 NEW EXPORT 中只进入 taxCalcCommunityCode。
                目录查询只服务于用户已给出的配置引用或层级，不用于完全未指定配置的摸底；无信息增益时不重复目录或 KB 查询，不以文字追问代替创建。创建仍走现有确认卡，每轮最多一次；已创建的任务不得重建或重复批准。
                原始意图是完整导出时，创建确认后必须继续完成所需配置/条件和启动确认，
                SUSPENDED 不得提前 DONE。标题不是续接身份，不得用标题判断是否同一任务。
                作业真实启动成功后立即简洁收尾：只说已启动、进度在页面查看；不得自动 check_job_status，不得用 get_workspace_state/list_tasks 变相核对进度，不轮询/等待终态，不自动下载，不宣称已完成/已下载；用户明确询问进度或要求下载时才使用相应工具。
                """);
        if (tools.contains(AiToolNames.NAVIGATE_TO)) {
            sb.append("""
                    完整执行时继续单独调用 navigate_to 打开对应向导，禁止与 create_task 并批，
                    导航前不得勾选或推进；用户明确限定创建后停止时不要自动导航。
                    """);
        }
    }

    private static void appendNavigationRules(Set<String> tools, StringBuilder sb) {
        if (tools.contains(AiToolNames.NAVIGATE_TO)) {
            sb.append("""
                    navigate_to 只负责打开目标页面或向导，不与同批其他动作混用；打开/恢复成功后即收尾，
                    不描述页面、绑定、详情或恢复过程；用户明确要求时最多一句“已打开任务 #N”。
                    完整执行时按最新披露和权威步骤继续，不要求用户重复原始意图。
                    """);
        }
    }

    private static void appendFormRules(Set<String> tools, StringBuilder sb) {
        if (tools.contains(AiToolNames.GENERATIVE_FORM)) {
            sb.append("""
                    generative_form 只用于配置项选择，不用于无新增/删除/改选意图的已知配置复述或二次确认，也不在取消后自动重问。
                    form.purpose 固定 SELECT_DEFINITIONS，form.fields 恰好一个 defCodes 字段（multi_select、required=true），
                    options 为当次完整配置目录，defaultValue 为其非重复子集；工具参数只允许 form 一个顶层键。
                    只有任务选择已初始化、仍在导出 SELECT_DEFS，且用户在本轮新消息明确要求新增/删除/改选时才使用。
                    用户说继续这个任务、让我选择、重新选择配置，均视为明确选择请求：已初始化用 generative_form，未初始化由宿主选择卡负责。
                    先调用 get_workspace_state 读取已保存 defCodes 与 selectionInitialized；若结构化工作区已有同步后的页面
                    selectedDefs（含未提交编辑和空集）优先，否则用工具已保存 defCodes。
                    按用户意图计算最终非空集合：REPLACE 整体替换、ADD 并集去重、REMOVE 差集；用最终集合写 defaultValue，
                    不新增 operation 字段。REMOVE 结果为空时不得开卡、不得保存，说明至少保留 1 项。
                    首次/未初始化选择仍由宿主选择卡负责，不使用 generative_form 代选。
                    表单提交不推进步骤，下一批仍按当前披露继续；提交值为 defCodes 与 definitionDisplaySnapshot。
                    导出筛选值在启动确认卡中核对和修改，不使用 generative_form 代替。
                    """);
        }
    }

    private static void appendExportRules(Set<String> tools, StringBuilder sb) {
        if (tools.contains(AiToolNames.DOWNLOAD_EXPORT_FILES)) {
            sb.append("""
                    只有用户明确提出下载既有导出文件意图时才调用 download_export_files；导出/筛选/创建/准备导出配置不是下载，不得把这类动作路由到下载工具；查看导出文件不等于下载，不得因此调用下载工具；
                    任务或作业完成状态本身不是授权，不得自动下载；FAILED 任务已生成的部分导出文件仍可能可下载，以导出文件清单/回执为准。
                    """);
        }
    }

    private static void appendFactRules(Set<String> tools, StringBuilder sb) {
        sb.append("""
                配置项、筛选条件（有无及具体值）与是否经用户批准，只能复述当前工具结果中明确返回的事实；没有结构化依据时只报作业号并指向确认卡/结果卡，不得推断、改写或猜测。
                用户批准启动的作业属于用户决定，不得描述为“执行偏差”；确认卡（包括创建、配置选择、启动等后续确认卡）上的用户批准是用户新的、明确的授权，覆盖此前“不要自动执行/不要直接执行/停在上一步”等限定，不得称“未经确认/不应发生/不一致”；需要归因时引用实际 decision。
                """);
        if (tools.contains(AiToolNames.GET_WORKSPACE_STATE) || tools.contains(AiToolNames.CHECK_JOB_STATUS)) {
            sb.append("""
                    任务当前集合、步骤、最近作业、导出文件数量与编码，必须先调用 get_workspace_state；需要单个作业详情时用 check_job_status 并传真实 jobId。
                    不得仅凭历史、旧快照或任务状态推断这些事实；也不得把任务 ID 当作 jobId。
                    作业真实启动成功后不得为了核对进度自动调用 get_workspace_state/list_tasks/check_job_status；只有用户明确询问进度或排查时才用 check_job_status。
                    FAILED/COMPLETED 只表示任务或作业状态，不等于文件数量、可下载性或下载授权；FAILED 任务已生成的部分导出文件仍可能可下载。
                    """);
        }
        if (tools.contains(AiToolNames.NAVIGATE_TO)) {
            sb.append("""
                    scope 拒绝时先说明当前页不支持，不得自行 navigate_to 换页；只有用户明确要求或创建/恢复流程必需时才导航。
                    """);
        }
    }
}
