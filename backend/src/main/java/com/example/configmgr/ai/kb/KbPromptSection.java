package com.example.configmgr.ai.kb;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 系统提示词的"业务知识库"后缀段：只保留按需检索规则与索引状态，不再逐轮展开全目录。
 * 目录与正文均通过 KB 工具按需获得；安全定界和未命中口径不变。
 */
@Component
@RequiredArgsConstructor
public class KbPromptSection {

    static final String RULES = """
            知识库只用于术语、制度、流程、规范、口径、系统使用说明和 FAQ，不作为配置目录、任务参数、动作授权或进度来源。导出、筛选、下载、创建或续接任务是操作请求，不调用任何 kb_* 工具，不把其中的词项转作术语查询；配置目录、字段、层级、defCodes、conditions、任务动作和进度不属于 KB 数据来源，操作请求不因配置引用不确定而改查 KB。
            纯知识问答中，术语含义、定义或别名先 kb_lookup_term，未命中再 kb_search；其他业务知识直接 kb_search，snippet 不足以回答时用 kb_read_doc 按 next_offset 阅读。已有上下文足够时不检索。
            只引用实际命中的内容，格式为 [doc_id §章节] 并附原始标题；近似标题不是命中。未命中可换正式名称或同义词再查一次，仍无结果则明确说明“知识库中未找到”，建议联系对应业务负责人，不编造解释。
            多篇内容冲突时以 updated_at 较新者为准并说明版本差异。依据有限时先读原文并说明限制；正文不展示检索分数或调试信息。
            """;

    private static final String UNAVAILABLE_RULES = """
            ### 知识库使用规则
            1. 知识库只用于解释术语、制度、流程、规范、口径；导出、筛选、下载、创建或续接任务是操作请求，不使用 KB 作为前置，也不把 KB 结果作为任务参数或进度来源。
            2. KB 启用时，业务术语的含义、定义或别名解释先 kb_lookup_term，未命中再 kb_search；制度、流程、规范、口径、系统使用说明和 FAQ 直接 kb_search，阅读已命中文档用 kb_read_doc。无需检索的问题不强制调用。
            3. 配置目录、字段、层级、defCodes、conditions、任务动作和进度不属于 KB 数据来源；操作请求不因配置引用不确定而改查 KB。
            4. snippet 不足时用 kb_read_doc 按 next_offset 连续翻页，不得仅凭片段推测。
            5. 引用格式为 [doc_id §章节]，只引用工具实际返回的命中内容；近似标题只用于换词重查，不是命中依据。
            6. 未命中时可改写一次；仍无结果就明确说明“知识库中未找到”并建议联系对应业务负责人，禁止编造。
            7. 多篇冲突时以 updated_at 较新者为准并说明版本差异；回答正文不展示工具名、检索分数、文件名或调试信息。
            8. 英文提问先用英文术语检索；回答语言遵循「回答语言（本轮）」段的统一优先级，引用仍锚定原始 doc_id §章节并附原始标题，不翻译或改写。
            """;

    private final KbService kbService;

    /**
     * 渲染精简后缀；未启用时不占系统消息，目录不再进入提示词。
     */
    public String render() {
        if (!this.kbService.isEnabled()) {
            return "";
        }
        if (this.kbService.catalog().isEmpty()) {
            return "## 业务知识库\n"
                    + "（知识库当前不可用：索引尚未就绪。"
                    + "不要用通用知识冒充官方口径 —— 涉及制度/流程/口径/术语/系统使用说明/操作指南/FAQ 的问题，"
                    + "应说明知识库暂不可用，并建议用户联系对应业务负责人。）\n"
                    + UNAVAILABLE_RULES;
        }
        return "## 业务知识库\n" + RULES;
    }
}
