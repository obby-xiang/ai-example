package com.example.configmgr.ai.kb;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 引用的可读性契约（E2E 用例全集第 53 件 · K-09 的后端一半）。
 *
 * <p>蓝本判据：引用为 {@code [doc_id §章节]} 形态、{@code doc_id} 为**可读 slug**、不渲染原始 JSON。
 * 为什么必须新增：{@code KbDisclosurePromptTest} 已锁"提示词里有 {@code [doc_id §章节]} 这个格式串"，
 * 但**没有任何用例锁 {@code doc_id} 本身长什么样** —— 一旦 id 退化成哈希/序号（或某篇样例被改成
 * 数字名），模型给出的引用就会变成 {@code [d41d8cd9 §…]} 这种读者无法回查的东西，而提示词断言依旧全绿。
 *
 * <p>kill：把某篇样例的 {@code id} 改成 32 位哈希或纯数字，本类变红。
 */
@org.junit.jupiter.api.extension.ExtendWith(com.example.configmgr.ai.tenant.TenantContextExtension.class)
class KbCitationIdConformanceTest {

    /** 可读 slug：小写字母开头，允许小写字母/数字/连字符（与仓内样例命名一致）。 */
    private static final Pattern READABLE_SLUG = Pattern.compile("^[a-z][a-z0-9]*(-[a-z0-9]+)*$");

    /**
     * 判据①：目录里每一篇的 {@code id} 都是可读 slug（不含哈希形态、不含下划线/大写、不为纯数字）。
     */
    @Test
    void everyCatalogDocIdIsAReadableSlug() throws Exception {
        KbService service = KbTestSupport.samplesService();

        List<KbDocMeta> catalog = service.catalog();

        assertThat(catalog).hasSizeGreaterThanOrEqualTo(10);
        for (KbDocMeta meta : catalog) {
            assertThat(meta.id()).as("doc_id 必须是可读 slug：%s", meta.id()).matches(READABLE_SLUG);
            assertThat(meta.id()).doesNotMatch("[0-9a-f]{32}.*");
            assertThat(meta.id()).isNotBlank();
            assertThat(meta.title()).as("引用里要带中文原标题：%s", meta.id()).isNotBlank();
        }
    }

    /**
     * 判据②：检索命中的 {@code docId} 与 {@code section} 都是**可直接写进引用的形态** ——
     * docId 落在目录里（可回查），section 非空且不含原始 JSON 标点（{@code {}[]}、引号）。
     */
    @Test
    void searchHitsCarryACatalogDocIdAndAPlainSectionPath() throws Exception {
        KbService service = KbTestSupport.samplesService();
        List<String> catalogIds = service.catalog().stream().map(KbDocMeta::id).toList();

        KbSearchResult result = service.search("区域费率", 5);

        assertThat(result.hits()).as("样例语料里必须有命中").isNotEmpty();
        for (KbSearchHit hit : result.hits()) {
            assertThat(catalogIds).as("命中 doc_id 必须能在目录里回查：%s", hit.docId()).contains(hit.docId());
            assertThat(hit.section()).isNotBlank();
            assertThat(hit.section()).doesNotContain("{").doesNotContain("[").doesNotContain("\"");
            // 渲染层契约：不给原始分数字段（K-01 已锁工具输出，这里锁模型可见的命中对象本身）
            assertThat(hit.match()).isIn(KbSearchHit.HIGH, KbSearchHit.MEDIUM, KbSearchHit.LOW);
        }
    }

    /**
     * 判据③：目录移出提示词后，提示词只保留通用引用格式，不再携带任何真实文档示例。
     *
     * <p>行为不丢：格式仍是 {@code [doc_id §章节]}，且规则要求只引用工具实际返回的命中内容，
     * 未命中不得编造。真实示例不再进提示词，避免把某一篇的章节路径固化成模型模仿对象。
     */
    @Test
    void promptKeepsGenericCitationFormatWithoutRealExample() throws Exception {
        KbService service = KbTestSupport.samplesService();
        String prompt = new KbPromptSection(service).render();

        assertThat(prompt).as("通用引用格式仍保留")
                .contains("[doc_id §章节]");
        assertThat(prompt).as("只引用工具实际返回的命中内容")
                .contains("只引用工具实际返回的命中内容")
                .contains("禁止编造");
        assertThat(prompt).as("提示词不再携带真实目录/示例")
                .doesNotContain("region-tariff")
                .doesNotContain("区域费率管理口径（样例）");
    }

    /**
     * 判据④：工具真实返回的 doc_id/章节必须仍能生成可解析引用（doc_id 可回查、章节可逐字读回）。
     */
    @Test
    void toolReturnedHitResolvesToAParseableCitation() throws Exception {
        KbService service = KbTestSupport.samplesService();
        KbSearchResult result = service.search("区域费率", 5);

        assertThat(result.hits()).as("样例语料里必须有命中").isNotEmpty();
        KbSearchHit hit = result.hits().stream()
                .filter(candidate -> candidate.section().contains(" > "))
                .findFirst()
                .orElseThrow(() -> new AssertionError("样例检索应包含可回查的章节路径命中"));
        KbReadResult read = service.readDoc(hit.docId(), hit.section(), null, 2000);

        assertThat(read.state()).as("命中的 doc_id/章节必须可读：%s §%s", hit.docId(), hit.section())
                .isEqualTo(KbReadResult.State.OK);
        assertThat(read.section()).as("解析到的章节路径必须与工具返回逐字相同")
                .isEqualTo(hit.section());
        assertThat(read.text()).isNotBlank();
    }

    /**
     * 判据⑤：未知 doc_id 与跨文档拼接的章节不得“近似通过” —— 引用只能来自真实命中。
     */
    @Test
    void unknownDocIdAndCrossDocumentSectionDoNotResolve() throws Exception {
        KbService service = KbTestSupport.samplesService();

        assertThat(service.readDoc("no-such-doc", null, null, 2000).state())
                .as("未知 doc_id").isEqualTo(KbReadResult.State.DOC_NOT_FOUND);
        assertThat(service.readDoc("region-tariff", "区域费率管理口径（样例） > 计算规则", null, 2000).state())
                .as("跨文档拼接的章节路径不得命中").isEqualTo(KbReadResult.State.SECTION_NOT_FOUND);
    }

    /**
     * 判据⑦（A3-Y2）：修复前那个"跨文档拼接"的示例不得回归。
     */
    @Test
    void promptNoLongerSuggestsANonExistentSectionCombination() throws Exception {
        String prompt = new KbPromptSection(KbTestSupport.samplesService()).render();

        assertThat(prompt).as("旧示例示范的\"计算规则\"章不在 region-tariff 里")
                .doesNotContain("计算规则 · 区域费率管理口径")
                .doesNotContain("§区域费率管理口径 >");
    }

    /**
     * 判据⑥（A3-Y1，用户裁决 4B）：KB 规则不再另立一套语言政策 ——
     * 不再出现与主提示相反的"回答按用户所用语言生成"，改为统一指向系统提示的语言要求。
     */
    @Test
    void promptLanguageRulesDeferToTheSystemLanguageRequirement() throws Exception {
        String prompt = new KbPromptSection(KbTestSupport.samplesService()).render();

        assertThat(prompt).as("反口径必须消失（它与主提示规则 1 直接相反）")
                .doesNotContain("回答按用户所用语言生成");
        assertThat(prompt).as("语言政策只声明一处：KB 规则指向系统提示的本轮语言段")
                .contains("回答语言遵循「回答语言（本轮）」段")
                .contains("统一优先级");
        assertThat(prompt).as("英文检索桥接 + 引用锚定原始标题")
                .contains("英文提问先用英文术语检索")
                .contains("引用仍锚定原始 doc_id §章节")
                .contains("附原始标题");
    }
}
