package com.example.configmgr.ai.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 表单用途（{@code purpose}）：收缩后<b>必填且只接受</b> {@code SELECT_DEFINITIONS}。
 *
 * <p>用途是宿主识别"这张表在补哪个缺口"的唯一结构化依据，绝不按标题或字段猜；
 * 缺失或其它值一律走 schema 白名单拒绝（表单不下发）。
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
	void legacyPurposesAreRejected() {
		for (String legacy : List.of("CLARIFY", "GENERAL_CLARIFY", "FILTER", "SELECT")) {
			List<FormIssue> issues = GenerativeFormRules.argumentIssues(args(legacy));
			assertThat(issues).as("旧用途 %s 必须被拒", legacy)
				.filteredOn(issue -> FormIssueCodes.FORM_PURPOSE_INVALID.equals(issue.code()))
				.singleElement()
				.satisfies(issue -> assertThat(issue.message())
					.contains("purpose")
					.contains(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS));
		}
	}

	@Test
	void modelIssuedAssignReviewerFormIsRejected() {
		JsonNode args = assignArgs(reviewerOptions("102", "复核人02"));

		List<FormIssue> modelIssues = GenerativeFormRules.argumentIssues(args);
		assertThat(modelIssues).extracting(FormIssue::code).contains(FormIssueCodes.FORM_PURPOSE_INVALID);
		assertThat(GenerativeFormRules.argumentIssues(args, true)).isEmpty();
	}

	@Test
	void assignReviewerHostSchemaRequiresSingleReviewerIdSingleSelectAndNoExtras() throws Exception {
		assertThat(GenerativeFormRules.argumentIssues(assignArgs(reviewerOptions()), true)).isEmpty();
		assertThat(GenerativeFormRules.argumentIssues(assignArgs("[]"), true)).isEmpty();

		JsonNode defaultValue = this.mapper.readTree("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\","
				+ "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
				+ "\"required\":true,\"defaultValue\":\"102\",\"options\":[{\"value\":\"102\"}]}]}}");
		assertThat(GenerativeFormRules.argumentIssues(defaultValue, true)).extracting(FormIssue::code)
				.contains(FormIssueCodes.FIELD_EXTRA_ATTRIBUTE);

		JsonNode wrongType = this.mapper.readTree("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\","
				+ "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"multi_select\","
				+ "\"required\":true,\"options\":[{\"value\":\"102\"}]}]}}");
		assertThat(GenerativeFormRules.argumentIssues(wrongType, true)).extracting(FormIssue::code)
				.contains(FormIssueCodes.FIELD_TYPE_UNSUPPORTED);

		JsonNode extraField = this.mapper.readTree("{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\","
				+ "\"fields\":[{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\","
				+ "\"required\":true,\"options\":[{\"value\":\"102\"}]},"
				+ "{\"key\":\"other\",\"label\":\"额外\",\"type\":\"text\",\"required\":false,\"options\":[]}]}}");
		assertThat(GenerativeFormRules.argumentIssues(extraField, true)).extracting(FormIssue::code)
				.contains(FormIssueCodes.FORM_FIELDS_TOO_MANY);
	}

	@Test
	void assignReviewerResultAcceptsOnlyCandidateSingleStringWithoutSnapshot() throws Exception {
		JsonNode form = assignArgs(reviewerOptions("102", "103")).get("form");
		assertThat(GenerativeFormRules.resultReasons(form, this.mapper.readTree("{\"reviewerId\":\"102\"}")))
				.isEmpty();
		assertThat(GenerativeFormRules.resultReasons(form, this.mapper.readTree("{\"reviewerId\":\"999\"}")))
				.anyMatch(reason -> reason.contains("reviewerId"));
		assertThat(GenerativeFormRules.resultReasons(form,
				this.mapper.readTree("{\"reviewerId\":\"102\",\"definitionDisplaySnapshot\":[]}")))
				.anyMatch(reason -> reason.contains("未知字段"));
		assertThat(GenerativeFormRules.resultReasons(form,
				this.mapper.readTree("{\"reviewerId\":[\"102\"]}")))
				.anyMatch(reason -> reason.contains("reviewerId"));
		JsonNode emptyForm = assignArgs("[]").get("form");
		assertThat(GenerativeFormRules.resultReasons(emptyForm, this.mapper.readTree("{\"reviewerId\":\"102\"}")))
				.anyMatch(reason -> reason.contains("不可用"));
	}

	private JsonNode assignArgs(String optionsJson) {
		String json = "{\"form\":{\"purpose\":\"ASSIGN_REVIEWER\",\"title\":\"提交复核\",\"fields\":["
				+ "{\"key\":\"reviewerId\",\"label\":\"审核人\",\"type\":\"single_select\",\"required\":true,"
				+ "\"options\":" + optionsJson + "}]}}";
		try {
			return this.mapper.readTree(json);
		} catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static String reviewerOptions(String... ids) {
		StringBuilder sb = new StringBuilder("[");
		for (int i = 0; i < ids.length; i++) {
			if (i > 0) {
				sb.append(',');
			}
			sb.append("{\"value\":\"").append(ids[i]).append("\",\"label\":\"复核人").append(ids[i]).append("\"}");
		}
		return sb.append(']').toString();
	}
}
