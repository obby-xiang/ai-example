package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class PromptRulePacksTest {

    private static final String TASK_RULES = """
            任务流程：
            - 用户再次明确要求完整导出终态任务时新建任务，不重复启动旧任务；已有成功 EXPORT 作业不得重复导出，其他合法启动不能只凭任务 status 拒绝。
            - 完整 EXPORT 按依赖顺序推进：create_task 成功后，下一批单独 navigate_to 打开对应向导，再由宿主完成固定配置选择、筛选核对和启动确认。创建或导航不得与同批后续动作并排；用户限定创建后停止时不自动导航。
            - IMPORT 使用现有导入向导、配置与文件准备、预检和确认流程，不进入 EXPORT 筛选，不自动复核或发布；预检 PENDING 与真实作业号只按工具实际结果陈述。
            - 新增、添加、修改、编辑、调整、变更配置走 IMPORT；查看、查询、拉取、导出、拿一份配置走 EXPORT；仅询问业务概念时不创建任务。
            - 用户明确给出的配置引用与筛选条件必须同时进入同一次 create_task，不得漏任一；字段值中的非枚举符号不得拆分，必须原样保留。
            """;

    private static final String REVIEW_RULES = """
            复核提交前提：
            - 仅当当前 IMPORT 任务 reviewReady=true（当前轮次有效 PRECHECK 为 COMPLETED 且错误数为 0、尚未分配复核、输入快照未漂移、无存活 runner）且用户明确要求提交复核/提交审核/进入复核时，才调用 start_review；reviewReady=false 时不得调用。
            - 调用前先读取 get_workspace_state 核对 reviewReady 与 reviewBlockReason（当前系统工作区快照或同一会话已有当前权威值时可直接使用）；按 reviewBlockReason 说明当前状态与下一步：PENDING_REVIEW/APPROVED 说明待复核/已通过，无需重复提交；PUBLISHED/CANCELLED 说明已发布/已取消，不重试；NO_PRECHECK/PRECHECK_PENDING/PRECHECK_RUNNING 先完成预检或等待预检完成；PRECHECK_FAILED/PRECHECK_ERRORS 重新完成有效预检；STALE_ROUND/INPUT_DRIFT 重新预检或核对输入；IN_FLIGHT 等待当前执行结束；NOT_IMPORT 说明当前任务不支持复核。
            """;

    private static final String DOWNLOAD_RULES = """
            下载导出前提：
            - 调用 download_export_files 前先读取 get_workspace_state 核对当前任务类型、导出文件清单与最近作业；仅当当前任务为 EXPORT、导出文件清单非空且包含全部请求 defCodes、最近作业不是 PENDING/RUNNING 时才调用。
            - 任一条件不满足时不得调用 download_export_files，直接说明当前状态、可用编码与下一步（无导出文件、作业尚未完成或可用编码）；用户明确指定其他 EXPORT 任务时，先调用 navigate_to 打开并刷新当前工作区。
            """;

    private static final String NAVIGATION_RULES =
            "完整流程在导航成功后的下一批按最新披露继续。越 scope 被拒绝时说明当前页面或步骤不支持，不自行借导航换页。";

    private static final String FACT_RULES =
            "事实归因：配置项、筛选条件及具体值、用户是否批准，只能复述当前工具结果或真实确认记录明确返回的事实；没有依据时说明未知并指向当前确认卡或结果卡，不推断或补写。用户批准是用户决定，不描述为执行偏差；需要归因时引用实际 decision。";

    private static final String FINAL_FACT_RULES = """
            最终事实：
            - 宿主启动工具成功结果中的 target 是结构化最终事实，message 是同源人读回执。
            - create_task 的初始配置候选、筛选候选与条件摘要、挂起 tool_call arguments 和旧摘要只是初始候选；宿主选择卡/筛选卡最终提交覆盖初值。
            - 启动后的总结只从 target 取值：配置项逐字复制 target.configSummary，筛选逐字复制 target.conditionSummary，作业号复制 target.jobId，状态复制 target.status；只使用 target 中的配置、条件、文件、作业号（jobId）、状态（status）及启动返回时状态/对账时状态语义；不得从 create_task 初值、挂起 arguments、旧摘要或思考过程补写或补回未采用值，不要求重建任务、不重复确认、不追问无效初始值，也不自动查询进度或下载；只输出一段简洁总结。
            - 配置编码和名称保持 target.configSummary 原始内容与顺序，不得缩写、补全、拼接、纠错或重新组合。
            - 后续问答同样优先 target/message 等最新工具结果，而非初始候选。
            """;

    private static final String SNAPSHOT_RULES =
            "任务已保存选择、步骤、最近作业、导出文件数量与编码以 get_workspace_state 为快照来源；页面实时未提交选择以当前同步的工作区为准。不得凭历史、旧快照或任务 status 推断，也不得把任务 ID 当 jobId。FAILED/COMPLETED 只表示相应任务或作业状态，不单独证明文件数量、可下载性或下载授权。回答当前任务/工作区状态、已保存配置项、已确认筛选条件、最近作业、导出文件等当前事实前，以及执行依赖这些事实的后续动作前，若当前系统工作区快照未直接给出该事实且尚无当前权威结果，必须先调用 get_workspace_state 读取当前快照；同一会话、同一任务且上下文未变化、已有当前权威结果时，标题询问、对同一事实的复述/改写或重复问句直接复用已有权威结果，不重复读取；当前用户明确给出的新配置引用、筛选值或修改要求永远优先于历史消息、旧快照、旧工具结果或旧空集，不得用旧空集或旧值省略、替换或吞掉本轮明确新值，也不得以此为由跳过本轮动作。刷新、切换/恢复任务、页面或任务上下文变化后，历史消息、先前工具结果与旧快照不能替代本次当前读取，即使上次结果相同，仍必须先读取当前快照。没有当前事实需求（如通用知识问答、纯概念解释）时不调用；同一轮已读取当前结果后不重复调用；下载等既有规则要求先获取当前可下载文件清单的场景仍按原规则执行。";

    private static final String LIST_CONFIG_DEFS_RULES = """
            配置目录：
            - list_config_defs 仅用于创建或续接任务前的配置名称、简称、别名、定义层级选择或模糊描述的一次定向目录校准，以及用户明确要求浏览配置目录或询问配置业务用途的场景；不得用于回答字段类型、必填、主键、引用、枚举值、字段结构或技术 schema。
            - 用户询问字段技术细节时不要调用 list_config_defs，不得编造字段信息；按业务知识库可用信息回答，未知时说明无法提供或引导用户在配置定义管理侧查看。
            """;

    @Test
    void createTaskRulesOwnOnlyCrossToolWorkflow() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK));

        assertThat(rules).contains(TASK_RULES, FACT_RULES, FINAL_FACT_RULES);
        assertThat(rules).doesNotContain(NAVIGATION_RULES)
                .doesNotContain("defCodes=").doesNotContain("conditions=")
                .doesNotContain("clearDefinitions").doesNotContain("openWizard")
                .doesNotContain("continuationOfTaskId").doesNotContain("fieldCode")
                .doesNotContain("levels/level").doesNotContain("list_config_defs")
                .doesNotContain("不自我辩论").doesNotContain("不写冗长分析");
    }

    @Test
    void createTaskAndNavigationDoNotEmitDuplicateNavigationAddendum() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.NAVIGATE_TO));

        assertThat(rules).contains(TASK_RULES, NAVIGATION_RULES, FACT_RULES);
        assertThat(rules.split("navigate_to", -1)).hasSize(2);
        assertThat(rules).doesNotContain("完整执行时继续单独调用 navigate_to")
                .doesNotContain("禁止与 create_task 并批");
    }

    @Test
    void formBlocksStayDeletedAndDownloadRulesGateOnWorkspaceFacts() {
        String formRules = PromptRulePacks.render(Set.of(AiToolNames.GENERATIVE_FORM));
        String exportRules = PromptRulePacks.render(Set.of(AiToolNames.DOWNLOAD_EXPORT_FILES));

        assertThat(formRules).isEqualTo(PromptRulePacks.SECTION_OPEN + FACT_RULES + "\n"
                + FINAL_FACT_RULES + PromptRulePacks.SECTION_CLOSE);
        assertThat(exportRules).isEqualTo(PromptRulePacks.SECTION_OPEN + DOWNLOAD_RULES + FACT_RULES + "\n"
                + FINAL_FACT_RULES + PromptRulePacks.SECTION_CLOSE);
        assertThat(formRules).doesNotContain("generative_form")
                .doesNotContain("SELECT_DEFINITIONS")
                .doesNotContain("defaultValue")
                .doesNotContain("REPLACE")
                .doesNotContain("download_export_files")
                .doesNotContain("FAILED 任务");
        assertThat(exportRules).contains(
                "下载导出前提：",
                "调用 download_export_files 前先读取 get_workspace_state 核对当前任务类型、导出文件清单与最近作业",
                "仅当当前任务为 EXPORT、导出文件清单非空且包含全部请求 defCodes、最近作业不是 PENDING/RUNNING 时才调用",
                "任一条件不满足时不得调用 download_export_files，直接说明当前状态、可用编码与下一步（无导出文件、作业尚未完成或可用编码）",
                "用户明确指定其他 EXPORT 任务时，先调用 navigate_to 打开并刷新当前工作区")
                .doesNotContain("预检会拒绝");
    }

    @Test
    void factRulesUseSnapshotSupplementOnlyForWorkspaceTool() {
        String workspaceRules = PromptRulePacks.render(Set.of(AiToolNames.GET_WORKSPACE_STATE));
        String removedToolRules = PromptRulePacks.render(Set.of("check_job_status", "list_tasks"));
        String baseRules = PromptRulePacks.render(Set.of(AiToolNames.NAVIGATE_TO));

        assertThat(workspaceRules)
                .isEqualTo(PromptRulePacks.SECTION_OPEN + FACT_RULES + "\n" + FINAL_FACT_RULES
                        + SNAPSHOT_RULES + "\n" + PromptRulePacks.SECTION_CLOSE)
                .doesNotContain("check_job_status", "list_tasks");
        assertThat(removedToolRules).isEqualTo(PromptRulePacks.SECTION_OPEN + FACT_RULES + "\n"
                + FINAL_FACT_RULES + PromptRulePacks.SECTION_CLOSE);
        assertThat(baseRules).contains(FINAL_FACT_RULES).doesNotContain(SNAPSHOT_RULES);
    }

    @Test
    void snapshotRulesRequireCurrentFactRereadWithoutForcingEveryTurn() {
        String workspaceRules = PromptRulePacks.render(Set.of(AiToolNames.GET_WORKSPACE_STATE));
        String baseRules = PromptRulePacks.render(Set.of());

        assertThat(workspaceRules).contains(
                "回答当前任务/工作区状态、已保存配置项、已确认筛选条件、最近作业、导出文件等当前事实前",
                "以及执行依赖这些事实的后续动作前",
                "若当前系统工作区快照未直接给出该事实且尚无当前权威结果，必须先调用 get_workspace_state 读取当前快照",
                "历史消息、先前工具结果与旧快照不能替代本次当前读取",
                "即使上次结果相同，仍必须先读取当前快照",
                "没有当前事实需求（如通用知识问答、纯概念解释）时不调用",
                "同一轮已读取当前结果后不重复调用")
                .doesNotContain("必须先调用 get_workspace_state 读取当前快照；历史消息");
        assertThat(baseRules).doesNotContain("必须先调用 get_workspace_state 读取当前快照");
    }

    @Test
    void snapshotRulesSeparateStableReuseAndOwnWorkspaceFacts() {
        String workspaceRules = PromptRulePacks.render(Set.of(AiToolNames.GET_WORKSPACE_STATE));

        assertThat(workspaceRules).contains(
                "同一会话、同一任务且上下文未变化、已有当前权威结果时",
                "标题询问、对同一事实的复述/改写或重复问句直接复用已有权威结果，不重复读取",
                "当前用户明确给出的新配置引用、筛选值或修改要求永远优先于历史消息、旧快照、旧工具结果或旧空集",
                "不得用旧空集或旧值省略、替换或吞掉本轮明确新值，也不得以此为由跳过本轮动作",
                "刷新、切换/恢复任务、页面或任务上下文变化后，历史消息、先前工具结果与旧快照不能替代本次当前读取，即使上次结果相同，仍必须先读取当前快照",
                "没有当前事实需求（如通用知识问答、纯概念解释）时不调用",
                "同一轮已读取当前结果后不重复调用",
                "下载等既有规则要求先获取当前可下载文件清单的场景仍按原规则执行")
                .doesNotContain("check_job_status", "list_tasks", "单个作业详情",
                        "用户已明确给出 jobId 或当前任务上下文已有真实 jobId 并只查询该单个作业状态/进度时",
                        "回答当前任务/工作区状态、已保存配置项、已确认筛选条件、最近作业、导出文件等当前事实前，以及执行依赖这些事实的后续动作前，必须先调用 get_workspace_state 读取当前快照");
    }

    @Test
    void removedToolsAddNoPromptRules() {
        String removedOnly = PromptRulePacks.render(Set.of("list_tasks", "check_job_status", "get_config_def"));
        String workspaceOnly = PromptRulePacks.render(Set.of(AiToolNames.GET_WORKSPACE_STATE));

        assertThat(removedOnly).isEqualTo(PromptRulePacks.SECTION_OPEN + FACT_RULES + "\n" + FINAL_FACT_RULES
                + PromptRulePacks.SECTION_CLOSE).doesNotContain("list_tasks", "check_job_status", "get_config_def");
        assertThat(PromptRulePacks.render(Set.of(AiToolNames.GET_WORKSPACE_STATE, "list_tasks", "check_job_status")))
                .isEqualTo(workspaceOnly);
    }

    @Test
    void listConfigDefsRulesRestrictDirectoryCalibrationAndRefuseTechnicalSchema() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.LIST_CONFIG_DEFS));

        assertThat(rules).contains(
                        "配置目录：",
                        "list_config_defs 仅用于创建或续接任务前的配置名称、简称、别名、定义层级选择或模糊描述的一次定向目录校准，以及用户明确要求浏览配置目录或询问配置业务用途的场景；不得用于回答字段类型、必填、主键、引用、枚举值、字段结构或技术 schema。",
                        "用户询问字段技术细节时不要调用 list_config_defs，不得编造字段信息；按业务知识库可用信息回答，未知时说明无法提供或引导用户在配置定义管理侧查看。")
                .isEqualTo(PromptRulePacks.SECTION_OPEN + LIST_CONFIG_DEFS_RULES + FACT_RULES + "\n"
                        + FINAL_FACT_RULES + PromptRulePacks.SECTION_CLOSE);
        assertThat(PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK)))
                .doesNotContain("配置目录：")
                .doesNotContain("不得用于回答字段类型");
    }

    @Test
    void finalTargetRulesAreAlwaysIncludedAndForbidOldCandidateBackfill() {
        String rules = PromptRulePacks.render(Set.of());

        assertThat(rules).contains(FINAL_FACT_RULES)
                .contains("宿主启动工具成功结果中的 target 是结构化最终事实，message 是同源人读回执")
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

    @Test
    void startReviewRulesAppearOnlyWhenToolIsDisclosedAndGateOnReviewReady() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.START_REVIEW));
        String combined = PromptRulePacks.render(Set.of(AiToolNames.START_REVIEW, AiToolNames.GET_WORKSPACE_STATE));

        assertThat(rules).isEqualTo(PromptRulePacks.SECTION_OPEN + REVIEW_RULES + FACT_RULES + "\n"
                + FINAL_FACT_RULES + PromptRulePacks.SECTION_CLOSE);
        assertThat(combined).isEqualTo(PromptRulePacks.SECTION_OPEN + REVIEW_RULES + FACT_RULES + "\n"
                + FINAL_FACT_RULES + SNAPSHOT_RULES + "\n" + PromptRulePacks.SECTION_CLOSE);
        assertThat(PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK)))
                .doesNotContain("复核提交前提", "reviewReady", "reviewBlockReason");
        assertThat(rules).contains(
                "仅当当前 IMPORT 任务 reviewReady=true",
                "reviewReady=false 时不得调用",
                "PENDING_REVIEW/APPROVED 说明待复核/已通过，无需重复提交",
                "PUBLISHED/CANCELLED 说明已发布/已取消，不重试",
                "NO_PRECHECK/PRECHECK_PENDING/PRECHECK_RUNNING 先完成预检或等待预检完成",
                "PRECHECK_FAILED/PRECHECK_ERRORS 重新完成有效预检",
                "STALE_ROUND/INPUT_DRIFT 重新预检或核对输入",
                "IN_FLIGHT 等待当前执行结束",
                "NOT_IMPORT 说明当前任务不支持复核");
    }

    @Test
    void downloadRulesAppearOnlyWhenToolIsDisclosedAndGateOnWorkspaceFacts() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.DOWNLOAD_EXPORT_FILES));
        String combined = PromptRulePacks.render(Set.of(AiToolNames.DOWNLOAD_EXPORT_FILES,
                AiToolNames.GET_WORKSPACE_STATE));

        assertThat(rules).contains(DOWNLOAD_RULES)
                .contains("下载导出前提：", "get_workspace_state", "PENDING/RUNNING", "任一条件不满足时不得调用");
        assertThat(combined).contains(DOWNLOAD_RULES).contains(SNAPSHOT_RULES);
        assertThat(PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK)))
                .doesNotContain("下载导出前提", "download_export_files");
        assertThat(PromptRulePacks.render(Set.of(AiToolNames.GET_WORKSPACE_STATE)))
                .doesNotContain("下载导出前提");
    }

    @Test
    void systemPromptLimitsDirectActionToSatisfiedToolPreconditions() {
        assertThat(ResilientChatService.SYSTEM_PROMPT).contains(
                "调用任何动作工具前必须先确认其前置条件已满足，前置条件未满足时不要调用，按当前权威状态说明原因与下一步");
    }

    @Test
    void navigationRulesKeepOnlyCrossBatchAndScopeBoundary() {
        String rules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.NAVIGATE_TO));

        assertThat(rules).contains(NAVIGATION_RULES);
        assertThat(rules).doesNotContain("打开/恢复成功后即收尾")
                .doesNotContain("不描述页面、绑定、详情或恢复过程")
                .doesNotContain("最多一句“已打开任务 #N”")
                .doesNotContain("navigate_to 只负责打开目标页面或向导");
    }

    @Test
    void toolDescriptionsUseFixedFilterLaunchWorkflowOnlyInParameters() throws NoSuchMethodException {
        Tool annotation = AiTools.class.getMethod("createTask", String.class, String[].class,
                        AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Long.class, Boolean.class,
                        String.class, org.springframework.ai.chat.model.ToolContext.class).getAnnotation(Tool.class);

        assertThat(annotation.description()).doesNotContain("set_conditions", "QUERY_COND", "SET_CONDITIONS",
                        "NEW EXPORT 必须显式传 defCodes 和 conditions", "taxCalcCommunityCode",
                        "conditions.fields", "openWizard", "fieldCode", "level/levels")
                .contains("创建 NEW 任务，或按用户明确要求续接当前导出任务。")
                .contains("不用于下载既有文件。")
                .contains("创建只产生任务，不启动作业；配置或筛选尚未确定时不要追问。");
    }

    @Test
    void systemPromptKeepsGenericActionRulesAndSelectionFallback() {
        assertThat(ResilientChatService.SYSTEM_PROMPT)
                .contains("行动原则：")
                .contains("事实与安全：")
                .contains("输出要求：")
                .contains("回答语言遵循“回答语言（本轮）”")
                .contains("已知信息足够时直接行动")
                .contains("操作请求使用当前披露的工具直接推进")
                .contains("调用工具前不写行动预告")
                .contains("不使用“宿主”等内部称谓")
                .doesNotContain("list_config_defs",
                        "get_config_def",
                        "单个配置定义详情工具",
                        "list_tasks",
                        "check_job_status",
                        "defCodes=[]",
                        "校准后只使用目录权威编码",
                        "完全没有配置引用时不摸底",
                        "EXPORT 中多配置公共计税单元取并集")
                .doesNotContain("NEW 无法唯一确定时传 defCodes=[] 交选择卡",
                        "无法唯一匹配配置时直接 defCodes=[] 交选择卡")
                .doesNotContain("工具收尾时不主动复述")
                .doesNotContain("已创建的任务不得重建或重复批准")
                .doesNotContain("taxCalcCommunityCode")
                .doesNotContain("NEW EXPORT 必须显式传");
    }

    @Test
    void navigateToDescriptionKeepsPurePageAndTypeCorrectionBoundaries() throws NoSuchMethodException {
        Tool annotation = AiTools.class.getMethod("navigateTo", String.class, Long.class)
                .getAnnotation(Tool.class);

        assertThat(annotation.description()).contains("settings_ai")
                .contains("tasks/export/import/definitions/data/settings_ai")
                .contains("纯页面导航")
                .contains("带 taskId 时以服务端任务类型决定实际向导")
                .doesNotContain("settings_ai_feedback")
                .doesNotContain("页面、任务绑定与详情就绪后即可收尾");
    }
}
