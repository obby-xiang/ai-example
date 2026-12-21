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
            "用于制度、流程、规范、口径、操作步骤、系统使用说明和 FAQ；不用于配置引用校准、任务参数生成或进度核对。"
                    + "每条返回 doc_id/title/section/snippet/updated_at/match（high/medium/low）；不返回检索分数。"
                    + "空结果状态为 no_match（含检索词与近似标题；近似标题只用于换词重查，不是命中，"
                    + "不得在答复中列举或引用）或 low_confidence（仅 1–2 条，全部标 low）；"
                    + "拿到片段后如需条款原文，用 kb_read_doc 读取，不要仅凭片段推测。";

    private static final String KB_READ_DOC_DESCRIPTION =
            "用于阅读 KB 检索已命中的文档；不作为配置目录或任务状态来源。"
                    + "省略 section 时先回目录 + 前 1200 字；max_chars 默认 4000、上限 8000，是字符预算而非严格正文长度上限"
                    + "（预算不足一个完整字素时返回一个完整字素，单页同时受行数预算约束，实际页可能短于 max_chars，"
                    + "next_offset 才是唯一翻页依据）；"
                    + "返回 truncated/next_offset —— 还有下一页就用 next_offset 继续读，不要跳读或凭片段推测。"
                    + "doc_id/section 不存在时返回候选，不会报错中断。";

    private static final String KB_LOOKUP_TERM_DESCRIPTION =
            "仅用于业务术语的含义、定义或别名解释；不用于配置目录、字段、层级、defCodes、conditions、任务动作或进度。"
                    + "命中返回答案与 source_doc/section/updated_at；未命中返回 found=false 与 next=use kb_search，"
                    + "不做模糊兜底 —— 不要把近似词当成命中，也不要自行补写解释。";

    @Test
    void kbPromptSectionRendersContinuousNumberedRulesVerbatim() throws Exception {
        assertThat(KbPromptSection.RULES).isEqualTo(EXPECTED_RULES);

        assertThat(new KbPromptSection(KbTestSupport.samplesService()).render())
                .isEqualTo("## 业务知识库\n" + EXPECTED_RULES);

        assertThat(new KbPromptSection(KbTestSupport.notReadyService()).render())
                .isEqualTo("## 业务知识库\n"
                        + "（知识库当前不可用：索引尚未就绪。"
                        + "不要用通用知识冒充官方口径 —— 涉及制度/流程/口径/术语/系统使用说明/操作指南/FAQ 的问题，"
                        + "应说明知识库暂不可用，并建议用户联系对应业务负责人。）\n"
                        + EXPECTED_RULES);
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
    void kbToolDescriptionsUseFinalRoutingBoundariesAndKeepToolParamDescriptions() throws Exception {
        Method search = KbTools.class.getMethod("kbSearch", String.class, Integer.class);
        Method readDoc = KbTools.class.getMethod("kbReadDoc", String.class, String.class, Integer.class, Integer.class);
        Method lookup = KbTools.class.getMethod("kbLookupTerm", String.class);

        assertThat(lookup.getAnnotation(Tool.class).description()).isEqualTo(KB_LOOKUP_TERM_DESCRIPTION);
        assertThat(search.getAnnotation(Tool.class).description()).isEqualTo(KB_SEARCH_DESCRIPTION);
        assertThat(readDoc.getAnnotation(Tool.class).description()).isEqualTo(KB_READ_DOC_DESCRIPTION);
        assertThat(List.of(search, readDoc, lookup)).allSatisfy(method ->
                assertThat(method.getAnnotation(Tool.class).description())
                        .doesNotContain("本工具只解释业务知识，不用于导出/筛选/下载/创建任务的动作前置或参数来源")
                        .doesNotContain("检索业务知识库（制度/流程/规范/口径/操作步骤/系统使用说明/FAQ 类问题直接用它；只查某个术语的含义/定义/别名时才先 kb_lookup_term，未命中再用它）。")
                        .doesNotContain("只用于查某个术语的含义、定义或别名（精确匹配正式术语/简称/口头叫法）。"));

        assertThat(toolParams(search)).containsExactly(
                "检索词（原词；必要时把同义词/口头叫法再查一次）",
                "返回条数 1..10，默认 5（超过上限按 10 截断）");
        assertThat(toolParams(readDoc)).containsExactly(
                "文档 id（来自 kb_search 的 doc_id 或知识目录）",
                "章节路径（来自 kb_search 的 section 或目录；省略 = 读整篇）",
                "字符偏移（省略 = 0；翻页时用上一页返回的 next_offset）",
                "字符预算（默认 4000，上限 8000；预算不足一个完整字素时返回一个完整字素，非严格正文长度上限）");
        assertThat(toolParams(lookup)).containsExactly("术语（正式叫法或口头叫法，例如“标准费率”“费率表”）");
    }

    private static List<String> toolParams(Method method) {
        return List.of(method.getParameters()).stream()
                .map(parameter -> parameter.getAnnotation(ToolParam.class).description())
                .toList();
    }
}
