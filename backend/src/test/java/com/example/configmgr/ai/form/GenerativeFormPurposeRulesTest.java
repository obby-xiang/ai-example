package com.example.configmgr.ai.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 表单用途（{@code purpose}）：收缩后<b>必填且只接受</b> {@code SELECT_DEFINITIONS}。
 *
 * <p>用途是宿主识别"这张表在补哪个缺口"的唯一结构化依据，绝不按标题或字段猜；缺失或其它值
 * （含已删除的复核人用途）一律走 schema 白名单拒绝（表单不下发）。
 */
class GenerativeFormPurposeRulesTest {

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private JsonNode args(String purpose) {
		String purposeField = purpose == null ? "" : "\"purpose\":\"" + purpose + "\",";
		String json = "{\"form\":{" + purposeField + "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
				+ "\"type\":\"multi_select\",\"required\":true,\"options\":[{\"value\":\"A\"}]}]}}";
		try {
			return this.mapper.readTree(json);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	@Test
	void selectDefinitionsIsAccepted() {
		assertThat(GenerativeFormRules.argumentIssues(args(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS)))
			.isEmpty();
		assertThat(GenerativeFormRules.purposeOf(args(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS).get("form")))
			.isEqualTo(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
	}

	@Test
	void missingPurposeIsRejected() {
		List<FormIssue> issues = GenerativeFormRules.argumentIssues(args(null));

		assertThat(issues).extracting(FormIssue::code).contains(FormIssueCodes.FORM_PURPOSE_INVALID);
		assertThat(GenerativeFormRules.purposeOf(args(null).get("form"))).isNull();
	}

	@Test
	void legacyAndRemovedReviewPurposesAreRejected() {
		for (String legacy : List.of("CLARIFY", "GENERAL_CLARIFY", "FILTER", "SELECT", "ASSIGN_REVIEWER")) {
			List<FormIssue> issues = GenerativeFormRules.argumentIssues(args(legacy));
			assertThat(issues).as("旧用途 %s 必须被拒", legacy)
				.filteredOn(issue -> FormIssueCodes.FORM_PURPOSE_INVALID.equals(issue.code()))
				.singleElement()
				.satisfies(issue -> assertThat(issue.message())
					.contains("purpose")
					.contains(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS));
		}
	}
}
