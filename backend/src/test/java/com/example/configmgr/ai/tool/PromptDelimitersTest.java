package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.kb.KbText;
import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 共用定界符实现的表征用例：三个数据段（工作区 / 工具结果 / 知识）用同一份标签识别与中和机制。
 *
 * <p>锁三件事：空白/大小写/Unicode 分隔符的识别口径、中和的幂等性、以及信封用的等长形态
 * 不改变字符数（截断契约依赖这一点）。
 */
class PromptDelimitersTest {

	private static final Pattern TOOL_RESULT = PromptDelimiters.closingTags("tool_result");

	@Test
	void contextBuilderNeutralizesTagEdgesWithoutChangingLength() {
		String nbsp = "</\u00A0workspace_state\u3000>";
		assertThat(ContextBuilder.neutralizeClosingDelimiters(nbsp))
			.isEqualTo("＜/\u00A0workspace_state\u3000＞")
			.hasSameSizeAs(nbsp)
			.doesNotContain(nbsp);

		String spaces = "</ workspace_state >";
		assertThat(ContextBuilder.neutralizeClosingDelimiters(spaces))
			.isEqualTo("＜/ workspace_state ＞")
			.hasSameSizeAs(spaces)
			.doesNotContain(spaces);

		String split = "< / workspace_state >";
		assertThat(ContextBuilder.neutralizeClosingDelimiters(split))
			.isEqualTo("＜ / workspace_state ＞")
			.hasSameSizeAs(split)
			.doesNotContain(split);

		String unicode = "</\u2007workspace_state>";
		assertThat(ContextBuilder.neutralizeClosingDelimiters(unicode))
			.isEqualTo("＜/\u2007workspace_state＞")
			.hasSameSizeAs(unicode)
			.doesNotContain(unicode);

		String upper = "</WORKSPACE_STATE>";
		assertThat(ContextBuilder.neutralizeClosingDelimiters(upper))
			.isEqualTo("＜/WORKSPACE_STATE＞")
			.hasSameSizeAs(upper)
			.doesNotContain(upper);
	}

	@Test
	void edgeNeutralizationPreservesLengthAndIsIdempotent() {
		String raw = "A</tool_result >B\u00A0</TOOL_RESULT>C";

		String once = PromptDelimiters.neutralizeTagEdges(raw, TOOL_RESULT);
		String twice = PromptDelimiters.neutralizeTagEdges(once, TOOL_RESULT);

		assertThat(once).hasSameSizeAs(raw).doesNotContain("</tool_result>").doesNotContain("</TOOL_RESULT>");
		assertThat(once).contains("A＜/tool_result ＞B").contains("＜/TOOL_RESULT＞C");
		assertThat(twice).isEqualTo(once);
	}

	@Test
	void knowledgeSanitizationKeepsBothDirectionsAndDoesNotShadowCatalogTags() {
		assertThat(KbText.sanitize("<knowledge>x</knowledge>")).isEqualTo("＜knowledge＞x＜knowledge＞");
		assertThat(KbText.sanitize("< / knowledge >")).isEqualTo("＜knowledge＞");
		assertThat(KbText.sanitize("<knowledge_catalog>y</knowledge_catalog>"))
			.isEqualTo("＜knowledge_catalog＞y＜knowledge_catalog＞");
		// 幂等：已是全角形态的正文不会被再次改写
		assertThat(KbText.sanitize("＜knowledge＞x＜knowledge＞")).isEqualTo("＜knowledge＞x＜knowledge＞");
	}

}
