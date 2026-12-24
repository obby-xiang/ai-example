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
        appendFactRules(disclosedTools, sb);
        return SECTION_OPEN + sb + SECTION_CLOSE;
    }

    private static void appendTaskRules(Set<String> tools, StringBuilder sb) {
        if (!tools.contains(AiToolNames.CREATE_TASK)) {
            return;
        }
        sb.append("""
                任务流程：
                - 用户再次明确要求完整导出终态任务时新建任务，不重复启动旧任务；已有成功 EXPORT 作业不得重复导出，其他合法启动不能只凭任务 status 拒绝。
                - 完整 EXPORT 按依赖顺序推进：create_task 成功后，下一批单独 navigate_to 打开对应向导，再由宿主完成固定配置选择、筛选核对和启动确认。创建或导航不得与同批后续动作并排；用户限定创建后停止时不自动导航。
                - IMPORT 使用现有导入向导、配置与文件准备、预检和确认流程，不进入 EXPORT 筛选，不自动复核或发布；预检 PENDING 与真实作业号只按工具实际结果陈述。
                """);
    }

    private static void appendNavigationRules(Set<String> tools, StringBuilder sb) {
        if (tools.contains(AiToolNames.NAVIGATE_TO)) {
            sb.append("""
                    完整流程在导航成功后的下一批按最新披露继续。越 scope 被拒绝时说明当前页面或步骤不支持，不自行借导航换页。
                    """);
        }
    }

    private static void appendFactRules(Set<String> tools, StringBuilder sb) {
        sb.append("""
                事实归因：配置项、筛选条件及具体值、用户是否批准，只能复述当前工具结果或真实确认记录明确返回的事实；没有依据时说明未知并指向当前确认卡或结果卡，不推断或补写。用户批准是用户决定，不描述为执行偏差；需要归因时引用实际 decision。
                """);
        appendFinalFactRules(sb);
        if (tools.contains(AiToolNames.GET_WORKSPACE_STATE) || tools.contains(AiToolNames.CHECK_JOB_STATUS)) {
            sb.append("""
                    任务已保存选择、步骤、最近作业、导出文件数量与编码以 get_workspace_state 为快照来源；页面实时未提交选择以当前同步的工作区为准，单个作业详情以 check_job_status 的真实 jobId 为来源。不得凭历史、旧快照或任务 status 推断，也不得把任务 ID 当 jobId。FAILED/COMPLETED 只表示相应任务或作业状态，不单独证明文件数量、可下载性或下载授权。
                    """);
        }
    }

    private static void appendFinalFactRules(StringBuilder sb) {
        sb.append("""
                最终事实：
                - 宿主启动工具成功结果中的 target 是结构化最终事实，message 是同源人读回执。
                - create_task 的初始配置候选、筛选候选与条件摘要、挂起 tool_call arguments 和旧摘要只是初始候选；宿主选择卡/筛选卡最终提交覆盖初值。
                - 启动后的总结只从 target 取值：配置项逐字复制 target.configSummary，筛选逐字复制 target.conditionSummary，作业号复制 target.jobId，状态复制 target.status；只使用 target 中的配置、条件、文件、作业号（jobId）、状态（status）及启动返回时状态/对账时状态语义；不得从 create_task 初值、挂起 arguments、旧摘要或思考过程补写或补回未采用值，不要求重建任务、不重复确认、不追问无效初始值，也不自动查询进度或下载；只输出一段简洁总结。
                - 配置编码和名称保持 target.configSummary 原始内容与顺序，不得缩写、补全、拼接、纠错或重新组合。
                - 后续问答同样优先 target/message 等最新工具结果，而非初始候选。
                """);
    }
}
