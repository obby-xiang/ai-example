package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KbPromptAlignmentContractTest {

    private static final String EXPECTED_RULES = """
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

    private static final String KB_SEARCH_DESCRIPTION =
            "检索制度、流程、规范、口径、操作步骤、系统使用说明和 FAQ；不用于配置引用校准、任务参数、动作授权或进度。"
                    + "返回 doc_id/title/section/snippet/updated_at/match，不返回检索分数。";

    private static final String KB_READ_DOC_DESCRIPTION =
            "读取已命中文档的目录、章节和正文，不用于配置目录或任务状态。"
                    + "仅当 section 省略且 offset=0 时返回目录及首屏正文；maxChars 是页字符预算，行预算可能使实际页更短。"
                    + "返回 truncated/next_offset，续读只使用上一页 next_offset；docId/section 不存在时返回候选。";

    private static final String KB_LOOKUP_TERM_DESCRIPTION =
            "仅查询业务术语的预制含义、定义或别名，不用于配置目录、字段、层级、任务参数或进度。"
                    + "命中时返回答案与 source_doc/title/section/updated_at；未命中返回 found=false，近似术语不是命中，不自行补写解释。";

    @Test
    void kbPromptSectionRendersFinalAvailableRulesAndKeepsLegacyUnavailableBranch() throws Exception {
        assertThat(KbPromptSection.RULES).isEqualTo(EXPECTED_RULES);
        assertThat(KbPromptSection.RULES).contains("\n纯知识问答中，术语含义、定义或别名先 kb_lookup_term");
        assertThat(new KbPromptSection(KbTestSupport.samplesService()).render())
                .isEqualTo("## 业务知识库\n" + EXPECTED_RULES);

        assertThat(new KbPromptSection(KbTestSupport.notReadyService()).render())
                .isEqualTo("## 业务知识库\n"
                        + "（知识库当前不可用：索引尚未就绪。"
                        + "不要用通用知识冒充官方口径 —— 涉及制度/流程/口径/术语/系统使用说明/操作指南/FAQ 的问题，"
                        + "应说明知识库暂不可用，并建议用户联系对应业务负责人。）\n"
                        + UNAVAILABLE_RULES);
    }

    @Test
    void kbPromptSectionIsEmptyWhenDisabled() throws Exception {
        Path dir = KbTestSupport.samples();
        var properties = KbTestSupport.props(dir, KbTestSupport.tempDir("kb-off-idx-"));
        properties.getKb().setEnabled(false);
        KbService service = new KbService(properties, new LocalDirKbSource(dir));

        assertThat(new KbPromptSection(service).render()).isEmpty();
    }

    @Test
    void kbToolDescriptionsAndParamsUseFinalCopy() throws Exception {
        Method search = KbTools.class.getMethod("kbSearch", String.class, Integer.class);
        Method readDoc = KbTools.class.getMethod("kbReadDoc", String.class, String.class, Integer.class, Integer.class);
        Method lookup = KbTools.class.getMethod("kbLookupTerm", String.class);

        assertThat(lookup.getAnnotation(Tool.class).description()).isEqualTo(KB_LOOKUP_TERM_DESCRIPTION);
        assertThat(search.getAnnotation(Tool.class).description()).isEqualTo(KB_SEARCH_DESCRIPTION);
        assertThat(readDoc.getAnnotation(Tool.class).description()).isEqualTo(KB_READ_DOC_DESCRIPTION);

        assertThat(toolParams(search)).containsExactly(
                "业务检索词，优先使用用户原词。",
                "返回条数，省略或非正值使用默认 5；正值最多取 10，超过 10 按 10 处理。");
        assertThat(toolParams(readDoc)).containsExactly(
                "kb_search 实际返回的文档 ID。",
                "检索命中或目录中的完整章节路径；省略表示从文档首屏开始。",
                "字符偏移，省略为 0；翻页必须传上一页 next_offset。",
                "单页字符预算，省略或非正值使用默认 4000，正值最多 8000；完整字素和行预算可能影响实际正文长度。");
        assertThat(toolParams(lookup))
                .containsExactly("要精确查询的业务术语，可使用正式名称、简称或口头叫法。");
    }

    private static List<String> toolParams(Method method) {
        return List.of(method.getParameters()).stream()
                .map(parameter -> parameter.getAnnotation(ToolParam.class).description())
                .toList();
    }
}
