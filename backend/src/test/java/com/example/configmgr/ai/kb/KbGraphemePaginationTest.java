package com.example.configmgr.ai.kb;

import com.example.configmgr.common.GraphemeText;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code KbService#readDoc/readPage} 的字素边界、软预算与 CRLF 行为。
 */
class KbGraphemePaginationTest {

    private static final String COMBINING = "e\u0301";

    private static final String FAMILY_ZWJ =
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66";

    private static final String SKIN_TONE = "\uD83D\uDC4B\uD83C\uDFFD";

    private static final String FLAG = "\uD83C\uDDE8\uD83C\uDDF3";

    private static final String KEYCAP = "1\uFE0F\u20E3";

    private static final String TAG =
            "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F";

    private static final List<Cluster> CLUSTERS = List.of(
            new Cluster("combining", COMBINING),
            new Cluster("family-zwj", FAMILY_ZWJ),
            new Cluster("skin-tone", SKIN_TONE),
            new Cluster("flag", FLAG),
            new Cluster("keycap", KEYCAP),
            new Cluster("tag", TAG));

    @Test
    void arbitraryOffsetInsideGraphemeAlignsForwardAndLegalOffsetDoesNotAdvance() throws Exception {
        Map<String, String> docs = new LinkedHashMap<>();
        for (int i = 0; i < CLUSTERS.size(); i++) {
            docs.put("kb-grapheme-align-" + i, "0" + CLUSTERS.get(i).value() + "ABCDE");
        }
        KbService service = KbTestSupport.service(
                KbTestSupport.corpus("grapheme-align", docs),
                KbTestSupport.tempDir("kb-grapheme-align-idx-"));

        for (int i = 0; i < CLUSTERS.size(); i++) {
            Cluster cluster = CLUSTERS.get(i);
            String docId = "kb-grapheme-align-" + i;
            int clusterEnd = 1 + cluster.value().length();

            KbReadResult aligned = service.readDoc(docId, null, 2, 4);
            assertThat(aligned.state()).isEqualTo(KbReadResult.State.OK);
            assertThat(aligned.text()).as("%s 的中间游标向前对齐", cluster.name()).isEqualTo("ABCD");
            assertThat(aligned.truncated()).isTrue();
            assertThat(aligned.nextOffset()).isEqualTo(clusterEnd + 4);

            KbReadResult legal = service.readDoc(docId, null, clusterEnd, 2);
            assertThat(legal.text()).as("%s 后合法 nextOffset 不额外前进", cluster.name()).isEqualTo("AB");
            assertThat(legal.nextOffset()).isEqualTo(clusterEnd + 2);
        }
    }

    @Test
    void pageEndRollsBackToCompleteGraphemeForEveryClusterKind() throws Exception {
        Map<String, String> docs = new LinkedHashMap<>();
        for (int i = 0; i < CLUSTERS.size(); i++) {
            docs.put("kb-grapheme-end-" + i, "a" + CLUSTERS.get(i).value() + "b");
        }
        KbService service = KbTestSupport.service(
                KbTestSupport.corpus("grapheme-end", docs),
                KbTestSupport.tempDir("kb-grapheme-end-idx-"));

        for (int i = 0; i < CLUSTERS.size(); i++) {
            Cluster cluster = CLUSTERS.get(i);
            String docId = "kb-grapheme-end-" + i;
            String text = "a" + cluster.value() + "b";
            int limit = cluster.value().length();

            KbReadResult first = service.readDoc(docId, null, 0, limit);
            assertThat(first.state()).isEqualTo(KbReadResult.State.OK);
            assertThat(first.text()).as("%s 页尾回退到完整字素边界", cluster.name()).isEqualTo("a");
            assertThat(first.truncated()).isTrue();
            assertThat(first.nextOffset()).isEqualTo(1);

            KbReadResult second = service.readDoc(docId, null, first.nextOffset(), text.length());
            assertThat(second.text()).isEqualTo(cluster.value() + "b");
            assertThat(second.truncated()).isFalse();
            assertThat(second.nextOffset()).isEqualTo(-1);
        }
    }

    @Test
    void singleGraphemeOverBudgetReturnsWholeGraphemeAndAdvances() throws Exception {
        Map<String, String> docs = new LinkedHashMap<>();
        for (int i = 0; i < CLUSTERS.size(); i++) {
            docs.put("kb-grapheme-soft-" + i, CLUSTERS.get(i).value() + "b");
        }
        KbService service = KbTestSupport.service(
                KbTestSupport.corpus("grapheme-soft", docs),
                KbTestSupport.tempDir("kb-grapheme-soft-idx-"));

        for (int i = 0; i < CLUSTERS.size(); i++) {
            Cluster cluster = CLUSTERS.get(i);
            String docId = "kb-grapheme-soft-" + i;
            KbReadResult first = service.readDoc(docId, null, 0, 2);
            assertThat(first.state()).isEqualTo(KbReadResult.State.OK);
            assertThat(first.text()).as("%s 单字素超过预算仍返回完整字素", cluster.name())
                    .isEqualTo(cluster.value());
            assertThat(first.truncated()).isTrue();
            assertThat(first.nextOffset()).isEqualTo(cluster.value().length());
            assertThat(first.nextOffset()).isGreaterThan(0);

            KbReadResult second = service.readDoc(docId, null, first.nextOffset(), 2);
            assertThat(second.text()).isEqualTo("b");
            assertThat(second.truncated()).isFalse();
            assertThat(second.nextOffset()).isEqualTo(-1);
        }
    }

    @Test
    void maxRowsAndGraphemeCombinationKeepsSectionBoundaryAndReassembles() throws Exception {
        String body = "a" + FAMILY_ZWJ + "b\nc" + FLAG + "d\n" + COMBINING + "f\n";
        String content = "# 字素\n## 章节\n" + body + "## 下一节\nSHOULD_NOT_READ";
        PathHolder holder = serviceWithDoc("kb-grapheme-rows", content);
        KbDoc doc = holder.service.document("kb-grapheme-rows");
        KbSection section = doc.sections().stream()
                .filter(candidate -> "章节".equals(candidate.title()))
                .findFirst()
                .orElseThrow();
        String expectedBody = section.body(doc.content());
        assertThat(expectedBody).isEqualTo(body);

        for (int maxRows : List.of(1, 2)) {
            StringBuilder assembled = new StringBuilder();
            int offset = 0;
            for (int pages = 0; pages < 30; pages++) {
                KbReadResult page = holder.service.readDoc("kb-grapheme-rows", "章节", offset, 6, maxRows);
                assertThat(page.state()).isEqualTo(KbReadResult.State.OK);
                assertThat(page.section()).contains("章节");
                assertThat(page.text()).isNotEmpty();
                int absoluteStart = section.bodyOffset() + offset;
                int absoluteEnd = absoluteStart + page.text().length();
                assertThat(GraphemeText.precedingBoundary(doc.content(), absoluteStart))
                        .as("maxRows=%d offset=%d 页起点必须在字素边界", maxRows, offset)
                        .isEqualTo(absoluteStart);
                assertThat(GraphemeText.precedingBoundary(doc.content(), absoluteEnd))
                        .as("maxRows=%d offset=%d 页尾必须在字素边界", maxRows, offset)
                        .isEqualTo(absoluteEnd);
                assertThat(absoluteEnd).isLessThanOrEqualTo(section.endOffset());
                assertThat(page.text()).isEqualTo(doc.content().substring(absoluteStart, absoluteEnd));
                assembled.append(page.text());
                if (!page.truncated()) {
                    assertThat(page.nextOffset()).isEqualTo(-1);
                    break;
                }
                assertThat(page.nextOffset()).isGreaterThan(offset);
                assertThat(page.nextOffset()).isLessThanOrEqualTo(expectedBody.length());
                offset = page.nextOffset();
            }
            assertThat(assembled.toString()).as("maxRows=%d section 内连续重组", maxRows)
                    .isEqualTo(expectedBody);
            assertThat(assembled.toString()).doesNotContain("SHOULD_NOT_READ").doesNotContain("下一节");
        }
    }

    @Test
    void crlfDirectReadPageDoesNotSplitPairAndReassembles() {
        String content = "a\r\nb\r\nc";
        KbDoc doc = doc(content);
        List<String> pages = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        int from = 0;
        for (int guard = 0; guard < 10; guard++) {
            KbReadResult page = readPage(doc, null, from, 2, 0);
            assertThat(page.text()).isNotEqualTo("\r").isNotEqualTo("\n");
            assertThat(page.text()).doesNotEndWith("\r").doesNotStartWith("\n");
            pages.add(page.text());
            offsets.add(from);
            if (!page.truncated()) {
                assertThat(page.nextOffset()).isEqualTo(-1);
                break;
            }
            assertThat(page.nextOffset()).isGreaterThan(from);
            from = page.nextOffset();
        }
        assertThat(offsets).containsExactly(0, 1, 3, 4, 6);
        assertThat(pages).containsExactly("a", "\r\n", "b", "\r\n", "c");
        assertThat(String.join("", pages)).isEqualTo(content);
    }

    @Test
    void crlfDirectReadPageWithMaxRowsRollsBackThenAdvancesWithinSection() {
        String content = "# T\r\n## S\r\n" + "a\r\nb";
        int bodyOffset = content.indexOf("a\r\nb");
        assertThat(bodyOffset).isGreaterThan(0);
        KbSection section = new KbSection(2, "S", "T > S", content.indexOf("## S"), bodyOffset,
                content.length());
        KbDoc doc = doc(content, section);

        List<String> pages = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        int from = 0;
        for (int guard = 0; guard < 10; guard++) {
            KbReadResult page = readPage(doc, section, from, 100, 1);
            pages.add(page.text());
            offsets.add(from);
            assertThat(page.text()).isNotEqualTo("\r").isNotEqualTo("\n");
            assertThat(page.text()).doesNotEndWith("\r").doesNotStartWith("\n");
            if (!page.truncated()) {
                assertThat(page.nextOffset()).isEqualTo(-1);
                break;
            }
            assertThat(page.nextOffset()).isGreaterThan(from);
            assertThat(page.nextOffset()).isLessThanOrEqualTo(section.endOffset() - section.bodyOffset());
            from = page.nextOffset();
        }
        assertThat(offsets).containsExactly(0, 1, 3);
        assertThat(pages).containsExactly("a", "\r\n", "b");
        assertThat(String.join("", pages)).isEqualTo("a\r\nb");
        assertThat(section.body(content)).isEqualTo("a\r\nb");
    }

    @Test
    void kbReadDocDescriptionDocumentsCharacterBudgetSoftGraphemeException() throws Exception {
        Method method = KbTools.class.getMethod("kbReadDoc", String.class, String.class, Integer.class, Integer.class);
        Tool tool = method.getAnnotation(Tool.class);
        assertThat(tool).isNotNull();
        assertThat(tool.description()).contains("字符预算").contains("预算不足一个完整字素时返回一个完整字素");

        ToolParam maxChars = method.getParameters()[3].getAnnotation(ToolParam.class);
        assertThat(maxChars).isNotNull();
        assertThat(maxChars.description()).contains("字符预算").contains("预算不足一个完整字素时返回一个完整字素");
    }

    private PathHolder serviceWithDoc(String docId, String content) throws Exception {
        java.nio.file.Path dir = KbTestSupport.corpus("grapheme-rows", KbTestSupport.mapOf(docId, content));
        return new PathHolder(KbTestSupport.service(dir, KbTestSupport.tempDir("kb-grapheme-rows-idx-")));
    }

    private static KbDoc doc(String content, KbSection... sections) {
        KbDocMeta meta = new KbDocMeta("crlf-doc", "CRLF 文档", "", List.of(), List.of(), "",
                "2026-12-17", null, List.of(), List.of());
        return new KbDoc(meta, content, List.of(sections), List.of());
    }

    private static KbReadResult readPage(KbDoc doc, KbSection section, int from, int limit, int maxRows) {
        return ReflectionTestUtils.invokeMethod(KbService.class, "readPage", doc, section, from, limit, maxRows);
    }

    private record Cluster(String name, String value) {
    }

    private record PathHolder(KbService service) {
    }
}
