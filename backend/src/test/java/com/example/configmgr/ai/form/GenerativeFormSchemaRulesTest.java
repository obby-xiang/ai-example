package com.example.configmgr.ai.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 生成式表单收缩后的 schema 契约：<b>只接受配置项选择表单</b>。
 *
 * <p>唯一合法形状是 {@code purpose=SELECT_DEFINITIONS} + 恰好一个 {@code defCodes} 字段
 * （{@code multi_select}、{@code required=true}），选项是当次完整配置目录。反例覆盖通用表单遗留
 * 的用途值、自由字段、越权属性、错误类型与非法默认值。
 */
class GenerativeFormSchemaRulesTest {

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private static final String VALID_FORM = """
			{"purpose":"SELECT_DEFINITIONS","title":"选择配置项","fields":[
			  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
			   "options":[{"value":"CURRENCY","label":"币种"},{"value":"DOC_TYPE","label":"单据类型"}],
			   "defaultValue":["CURRENCY"]}
			]}""";

	@Test
	void acceptsTheDefinitionSelectionForm() throws Exception {
		assertThat(GenerativeFormRules.schemaReasons(form(VALID_FORM))).isEmpty();
		assertThat(GenerativeFormRules.argumentReasons(args(VALID_FORM))).isEmpty();
	}

	@Test
	void acceptsMinimalSelectionFormWithoutTitleLabelOrDefault() throws Exception {
		String minimal = """
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"CURRENCY"}]}
				]}""";
		assertThat(GenerativeFormRules.schemaReasons(form(minimal))).isEmpty();
	}

	@Test
	void acceptsCatalogBeyondTheFixedFilterOptionLimit() throws Exception {
		StringBuilder options = new StringBuilder();
		for (int index = 0; index < FormOptionSource.MAX_SOURCE_OPTIONS + 30; index++) {
			options.append(index > 0 ? "," : "").append("{\"value\":\"D").append(index)
					.append("\",\"label\":\"定义").append(index).append("\"}");
		}
		String form = "{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
				+ "\"type\":\"multi_select\",\"required\":true,\"options\":[" + options + "]}]}";
		assertThat(GenerativeFormRules.schemaReasons(form(form))).isEmpty();
	}

	@Test
	void rejectsMissingOrNonSelectionPurpose() throws Exception {
		String missing = """
				{"fields":[{"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				  "options":[{"value":"A"}]}]}""";
		assertThat(GenerativeFormRules.schemaIssues(form(missing)))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.FORM_PURPOSE_INVALID);
		assertThat(String.join("\n", GenerativeFormRules.schemaReasons(form(missing))))
			.contains(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);

		for (String legacy : List.of("CLARIFY", "GENERAL_CLARIFY", "FILTER", "WIZARD")) {
			String other = "{\"purpose\":\"" + legacy
					+ "\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\","
					+ "\"required\":true,\"options\":[{\"value\":\"A\"}]}]}";
			assertThat(GenerativeFormRules.schemaIssues(form(other)))
				.as("旧用途值 %s 必须被拒", legacy)
				.extracting(FormIssue::code)
				.contains(FormIssueCodes.FORM_PURPOSE_INVALID);
		}
	}

	@Test
	void rejectsExtraFormLevelAttributes() throws Exception {
		String form = """
				{"purpose":"SELECT_DEFINITIONS","scenario":"CLARIFY","layout":"two-column","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"}]}]}""";
		List<FormIssue> issues = GenerativeFormRules.schemaIssues(form(form));
		assertThat(issues).extracting(FormIssue::code).contains(FormIssueCodes.FORM_EXTRA_ATTRIBUTE);
		assertThat(String.join("\n", GenerativeFormRules.schemaReasons(form(form))))
			.contains("scenario").contains("layout");
	}

	@Test
	void rejectsFieldsThatAreMissingOrNotExactlyOne() throws Exception {
		assertThat(codes("{\"purpose\":\"SELECT_DEFINITIONS\"}"))
			.contains(FormIssueCodes.FORM_FIELDS_MISSING);
		assertThat(codes("{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":{}}"))
			.contains(FormIssueCodes.FORM_FIELDS_NOT_ARRAY);
		assertThat(codes("{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}"))
			.contains(FormIssueCodes.FORM_FIELDS_TOO_MANY);
		String two = """
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"}]},
				  {"key":"keyword","label":"关键字","type":"text"}]}""";
		assertThat(codes(two)).contains(FormIssueCodes.FORM_FIELDS_TOO_MANY);
	}

	@Test
	void rejectsFieldKeyOtherThanDefCodes() throws Exception {
		String form = """
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"definitions","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"}]}]}""";
		assertThat(codes(form)).contains(FormIssueCodes.FIELD_KEY_INVALID);
	}

	@Test
	void rejectsFieldTypeOtherThanMultiSelect() throws Exception {
		for (String type : List.of("text", "enum", "html", "boolean")) {
			String form = "{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
					+ "\"type\":\"" + type + "\",\"required\":true,\"options\":[{\"value\":\"A\"}]}]}";
			assertThat(codes(form)).as("类型 %s 必须被拒", type)
				.contains(FormIssueCodes.FIELD_TYPE_UNSUPPORTED);
		}
	}

	@Test
	void rejectsFieldThatIsNotRequired() throws Exception {
		String missing = """
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","options":[{"value":"A"}]}]}""";
		assertThat(codes(missing)).contains(FormIssueCodes.FIELD_REQUIRED_INVALID);
		String disabled = """
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":false,
				   "options":[{"value":"A"}]}]}""";
		assertThat(codes(disabled)).contains(FormIssueCodes.FIELD_REQUIRED_INVALID);
	}

	@Test
	void rejectsMissingOrEmptyOptions() throws Exception {
		assertThat(codes("""
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true}]}"""))
			.contains(FormIssueCodes.OPTIONS_MISSING);
		assertThat(codes("""
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,"options":[]}]}"""))
			.contains(FormIssueCodes.OPTIONS_EMPTY);
		assertThat(codes("""
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":["A","B"]}]}"""))
			.contains(FormIssueCodes.OPTION_NOT_OBJECT);
	}

	@Test
	void rejectsDuplicateOptionsAndExtraOptionAttributes() throws Exception {
		assertThat(codes("""
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"},{"value":"A"}]}]}"""))
			.contains(FormIssueCodes.OPTION_VALUE_DUPLICATE);
		String extra = """
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A","icon":"star"}]}]}""";
		assertThat(codes(extra)).contains(FormIssueCodes.OPTION_EXTRA_ATTRIBUTE);
		assertThat(String.join("\n", GenerativeFormRules.schemaReasons(form(extra)))).contains("icon");
	}

	@Test
	void rejectsDefaultValuesThatAreNotOptionMembers() throws Exception {
		assertThat(codes("""
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"}],"defaultValue":"A"}]}"""))
			.contains(FormIssueCodes.DEFAULT_TYPE_MISMATCH);
		assertThat(codes("""
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"}],"defaultValue":["A","A"]}]}"""))
			.contains(FormIssueCodes.DEFAULT_DUPLICATE);
		assertThat(codes("""
				{"purpose":"SELECT_DEFINITIONS","fields":[
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"}],"defaultValue":["Z"]}]}"""))
			.contains(FormIssueCodes.DEFAULT_OUT_OF_OPTIONS);
	}

	@Test
	void rejectsOverlongTitleOptionTextAndLabel() throws Exception {
		String longTitle = "题".repeat(GenerativeFormRules.MAX_TITLE_CHARS + 1);
		String longLabel = "标".repeat(GenerativeFormRules.MAX_LABEL_CHARS + 1);
		String longOption = "选".repeat(GenerativeFormRules.MAX_OPTION_TEXT_CHARS + 1);
		String form = "{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"" + longTitle
				+ "\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"" + longLabel
				+ "\",\"type\":\"multi_select\",\"required\":true,\"options\":[{\"value\":\"" + longOption
				+ "\"}]}]}";
		assertThat(codes(form)).contains(FormIssueCodes.FORM_TITLE_TOO_LONG,
				FormIssueCodes.FIELD_LABEL_TOO_LONG, FormIssueCodes.OPTION_VALUE_TOO_LONG);
	}

	@Test
	void rejectsOversizedForm() throws Exception {
		String filler = "长".repeat(GenerativeFormRules.MAX_FORM_CHARS);
		String form = "{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"" + filler + "\",\"fields\":[]}";
		assertThat(codes(form)).contains(FormIssueCodes.FORM_TOO_LARGE);
	}

	@Test
	void rejectsNonObjectFormAndExtraArgumentKeys() throws Exception {
		assertThat(GenerativeFormRules.argumentIssues(null)).extracting(FormIssue::code)
			.contains(FormIssueCodes.ARG_NOT_OBJECT);
		assertThat(GenerativeFormRules.argumentIssues(this.mapper.readTree("\"just-a-string\"")))
			.extracting(FormIssue::code).contains(FormIssueCodes.ARG_NOT_OBJECT);
		assertThat(GenerativeFormRules.argumentIssues(this.mapper.readTree("{\"extra\":1}")))
			.extracting(FormIssue::code).contains(FormIssueCodes.ARG_MISSING_FORM, FormIssueCodes.ARG_EXTRA_KEY);
		assertThat(GenerativeFormRules.argumentIssues(this.mapper.readTree("{\"form\":\"text\"}")))
			.extracting(FormIssue::code).contains(FormIssueCodes.FORM_NOT_OBJECT);
		assertThat(GenerativeFormRules.argumentIssues(
				this.mapper.readTree("{\"form\":" + VALID_FORM + ",\"extra\":1}")))
			.extracting(FormIssue::code).contains(FormIssueCodes.ARG_EXTRA_KEY);
	}

	@Test
	void reportsEveryProblemInOnePass() throws Exception {
		String messy = """
				{"purpose":"CLARIFY","title":123,"fields":[
				  {"key":"keyword","label":"","type":"text","required":false,"onClick":"x"},
				  {"key":"defCodes","label":"配置项","type":"multi_select","required":true,
				   "options":[{"value":"A"},{"value":"A"}]}]}""";
		List<FormIssue> issues = GenerativeFormRules.schemaIssues(form(messy));
		assertThat(issues).hasSizeGreaterThanOrEqualTo(6);
		assertThat(issues).extracting(FormIssue::code).contains(FormIssueCodes.FORM_PURPOSE_INVALID,
				FormIssueCodes.FORM_TITLE_INVALID, FormIssueCodes.FORM_FIELDS_TOO_MANY,
				FormIssueCodes.FIELD_EXTRA_ATTRIBUTE, FormIssueCodes.FIELD_TYPE_UNSUPPORTED,
				FormIssueCodes.OPTION_VALUE_DUPLICATE);
	}

	@Test
	void purposeOfOnlyReturnsTheExplicitText() throws Exception {
		assertThat(GenerativeFormRules.purposeOf(form(VALID_FORM)))
			.isEqualTo(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
		assertThat(GenerativeFormRules.purposeOf(form("{\"fields\":[]}"))).isNull();
		assertThat(GenerativeFormRules.purposeOf(this.mapper.readTree("\"text\""))).isNull();
	}

	private List<String> codes(String json) throws Exception {
		return GenerativeFormRules.schemaIssues(form(json)).stream().map(FormIssue::code).toList();
	}

	private JsonNode form(String json) throws Exception {
		return this.mapper.readTree(json);
	}

	/** 工具入参形态（{@code {"form":…}}）。 */
	private JsonNode args(String formJson) throws Exception {
		return this.mapper.readTree("{\"form\":" + formJson + "}");
	}

}
