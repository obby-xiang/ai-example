package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KbPromptAlignmentContractTest {

    private static final String TASK_EXCLUSION =
            "知识库只用于解释术语、制度、流程、规范、口径；导出、筛选、下载、创建或续接任务是操作请求，不使用 KB 作为前置，也不把 KB 结果作为任务参数或进度来源。";

    private static final String KB_TRIGGER =
            "KB 启用时，业务术语的含义、定义或别名解释先 kb_lookup_term，未命中再 kb_search；制度、流程、规范、口径、系统使用说明和 FAQ 直接 kb_search，阅读已命中文档用 kb_read_doc。无需检索的问题不强制调用。";

    private static final String KB_DATA_EXCLUSION =
            "配置目录、字段、层级、defCodes、conditions、任务动作和进度不属于 KB 数据来源；操作请求不因配置引用不确定而改查 KB。";

    @Test
    void kbPromptSectionReplacesRoutingAndKeepsNonRoutingRulesVerbatim() throws Exception {
        String text = new KbPromptSection(KbTestSupport.samplesService()).render();

        assertThat(text).contains("### 知识库使用规则", TASK_EXCLUSION, KB_TRIGGER, KB_DATA_EXCLUSION);
        assertThat(text).as("保留既有翻页/引用/未命中/版本冲突/英文规则原文")
                .contains("3. snippet 不足时用 kb_read_doc 按 next_offset 连续翻页，不得仅凭片段推测。")
                .contains("4. 引用格式为 [doc_id §章节]，只引用工具实际返回的命中内容；近似标题只用于换词重查，不是命中依据。")
                .contains("5. 未命中时可改写一次；仍无结果就明确说明“知识库中未找到”并建议联系对应业务负责人，禁止编造。")
                .contains("6. 多篇冲突时以 updated_at 较新者为准并说明版本差异；回答正文不展示工具名、检索分数、文件名或调试信息。")
                .contains("7. 英文提问先用英文术语检索；回答语言遵循「回答语言（本轮）」段的统一优先级，引用仍锚定原始 doc_id §章节并附原始标题，不翻译或改写。");
        assertThat(text).as("旧术语/制度路由句由新段替换")
                .doesNotContain("1. 只查某个术语的含义")
                .doesNotContain("2. 制度、流程、规范、口径、操作步骤、系统使用说明、FAQ 类问题不得先调用 kb_lookup_term");
    }

    @Test
    void kbToolDescriptionsUseFinalRoutingBoundariesAndKeepToolParamDescriptions() throws Exception {
        Method search = KbTools.class.getMethod("kbSearch", String.class, Integer.class);
        Method readDoc = KbTools.class.getMethod("kbReadDoc", String.class, String.class, Integer.class, Integer.class);
        Method lookup = KbTools.class.getMethod("kbLookupTerm", String.class);

        assertThat(lookup.getAnnotation(Tool.class).description())
                .contains("仅用于业务术语的含义、定义或别名解释；不用于配置目录、字段、层级、defCodes、conditions、任务动作或进度。")
                .contains("命中返回答案与 source_doc/section/updated_at；未命中返回 found=false 与 next=use kb_search");
        assertThat(search.getAnnotation(Tool.class).description())
                .contains("用于制度、流程、规范、口径、操作步骤、系统使用说明和 FAQ；不用于配置引用校准、任务参数生成或进度核对。")
                .contains("不是命中")
                .contains("不得在答复中列举或引用");
        assertThat(readDoc.getAnnotation(Tool.class).description())
                .contains("用于阅读 KB 检索已命中的文档；不作为配置目录或任务状态来源。")
                .contains("next_offset")
                .contains("doc_id/section 不存在时返回候选");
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
