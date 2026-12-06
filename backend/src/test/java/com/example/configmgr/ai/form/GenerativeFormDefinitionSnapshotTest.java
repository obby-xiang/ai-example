package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 选择提交的展示快照契约：{@code definitionDisplaySnapshot} 必填，承载全量展示行与选择状态。
 *
 * <p>业务校验仍只认 {@code defCodes}；快照仅用于展示与回放。每行恰好
 * code/name/level/description/selected 五个字段，编码唯一且属于表单选项，
 * <b>必须覆盖当次 options 的全量行</b>，{@code selected=true} 的集合必须与 {@code defCodes} 精确一致。
 */
class GenerativeFormDefinitionSnapshotTest {

	private static final String SELECTION_FORM = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\","
			+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
			+ "\"type\":\"multi_select\",\"required\":true,\"options\":["
			+ "{\"value\":\"A\",\"label\":\"甲\"},{\"value\":\"B\",\"label\":\"乙\"}]}]}}";

	private static final String ROW_A_SELECTED = "{\"code\":\"A\",\"name\":\"甲\",\"level\":\"GLOBAL\","
			+ "\"description\":\"甲说明\",\"selected\":true}";
	private static final String ROW_A_UNSELECTED = "{\"code\":\"A\",\"name\":\"甲\",\"level\":\"GLOBAL\","
			+ "\"description\":\"甲说明\",\"selected\":false}";
	private static final String ROW_B_SELECTED = "{\"code\":\"B\",\"name\":\"乙\",\"level\":\"TAX_UNIT\","
			+ "\"description\":\"乙说明\",\"selected\":true}";
	private static final String ROW_B_UNSELECTED = "{\"code\":\"B\",\"name\":\"乙\",\"level\":\"TAX_UNIT\","
			+ "\"description\":\"乙说明\",\"selected\":false}";

	private static final String FULL_ROWS_BOTH_SELECTED = "[" + ROW_A_SELECTED + "," + ROW_B_SELECTED + "]";
	private static final String FULL_ROWS_ONLY_A = "[" + ROW_A_SELECTED + "," + ROW_B_UNSELECTED + "]";

	@Test
	void acceptsFullRowsWithUnselectedItems() {
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":" + FULL_ROWS_ONLY_A + "}"))
			.isEmpty();
	}

	@Test
	void acceptsFullRowsWhenAllSelected() {
		assertThat(inspect("{\"defCodes\":[\"A\",\"B\"],\"definitionDisplaySnapshot\":"
				+ FULL_ROWS_BOTH_SELECTED + "}")).isEmpty();
	}

	@Test
	void rejectsMissingSnapshot() {
		assertThat(inspect("{\"defCodes\":[\"A\"]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
	}

	@Test
	void rejectsSelectedCodesMismatch() {
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":["
				+ ROW_A_UNSELECTED + "," + ROW_B_SELECTED + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
	}

	@Test
	void rejectsDuplicateSnapshotCodes() {
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":["
				+ ROW_A_SELECTED + "," + ROW_A_UNSELECTED + "," + ROW_B_UNSELECTED + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
	}

	@Test
	void rejectsSnapshotContainingOnlySelectedRows() {
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":[" + ROW_A_SELECTED + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":[" + ROW_A_SELECTED + "]}"))
			.extracting(FormIssue::message)
			.anyMatch(message -> message.contains("全量行"));
	}

	@Test
	void acceptsAllUnselectedRowsWhenNothingIsSelected() {
		List<FormIssue> issues = inspect("{\"defCodes\":[],\"definitionDisplaySnapshot\":["
				+ ROW_A_UNSELECTED + "," + ROW_B_UNSELECTED + "]}");

		assertThat(issues).extracting(FormIssue::code)
			.contains(FormIssueCodes.VALUE_TOO_FEW_ITEMS)
			.doesNotContain(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
	}

	@Test
	void rejectsMalformedSnapshotRows() {
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":[{\"code\":\"A\"},"
				+ ROW_B_UNSELECTED + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
		String extraField = "{\"code\":\"B\",\"name\":\"乙\",\"level\":\"TAX_UNIT\",\"description\":\"\","
				+ "\"selected\":false,\"icon\":\"star\"}";
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":["
				+ ROW_A_SELECTED + "," + extraField + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
	}

	@Test
	void rejectsSnapshotCodeOutsideTheFormOptions() {
		String foreign = "{\"code\":\"C\",\"name\":\"丙\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true}";
		assertThat(inspect("{\"defCodes\":[\"C\"],\"definitionDisplaySnapshot\":["
				+ ROW_A_UNSELECTED + "," + ROW_B_UNSELECTED + "," + foreign + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.VALUE_OUT_OF_OPTIONS, FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
	}

	@Test
	void rejectsSnapshotBeyondTheRowLimit() {
		StringBuilder options = new StringBuilder();
		StringBuilder rows = new StringBuilder();
		for (int index = 0; index < GenerativeFormRules.MAX_SNAPSHOT_ROWS + 1; index++) {
			options.append(index > 0 ? "," : "").append("{\"value\":\"D").append(index).append("\"}");
			rows.append(index > 0 ? "," : "").append("{\"code\":\"D").append(index)
					.append("\",\"name\":\"定义\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false}");
		}
		String arguments = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\","
				+ "\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,\"options\":[" + options + "]}]}}";
		List<FormIssue> issues = new GenerativeFormGuard(() -> List.of()).inspectResult(arguments,
				"{\"defCodes\":[\"D0\"],\"definitionDisplaySnapshot\":[" + rows + "]}").issues();

		assertThat(issues).extracting(FormIssue::code).contains(FormIssueCodes.RESULT_DISPLAY_SNAPSHOT_INVALID);
		assertThat(issues).extracting(FormIssue::message).anyMatch(message -> message.contains("行数过多"));
	}

	@Test
	void validatesDefCodesBusinessRules() {
		assertThat(inspect("{\"defCodes\":[\"C\"],\"definitionDisplaySnapshot\":["
				+ ROW_A_UNSELECTED + "," + ROW_B_UNSELECTED + ","
				+ "{\"code\":\"C\",\"name\":\"丙\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true}]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.VALUE_OUT_OF_OPTIONS);
		assertThat(inspect("{\"defCodes\":[\"A\",\"A\"],\"definitionDisplaySnapshot\":["
				+ ROW_A_SELECTED + "," + ROW_B_UNSELECTED + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.VALUE_DUPLICATE);
		assertThat(inspect("{\"defCodes\":[],\"definitionDisplaySnapshot\":["
				+ ROW_A_UNSELECTED + "," + ROW_B_UNSELECTED + "]}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.VALUE_TOO_FEW_ITEMS);
	}

	@Test
	void rejectsUnknownResultFields() {
		assertThat(inspect("{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":" + FULL_ROWS_ONLY_A
				+ ",\"keyword\":\"x\"}"))
			.extracting(FormIssue::code)
			.contains(FormIssueCodes.RESULT_UNKNOWN_FIELD);
	}

	@Test
	void fullWidthSnapshotAtTheRowCapIsAcceptedWithinTheCharacterBudget() {
		StringBuilder options = new StringBuilder();
		StringBuilder rows = new StringBuilder();
		for (int index = 0; index < GenerativeFormRules.MAX_SNAPSHOT_ROWS; index++) {
			String code = String.format("%04d", index) + "C".repeat(60);
			options.append(index > 0 ? "," : "").append("{\"value\":\"").append(code).append("\"}");
			rows.append(index > 0 ? "," : "").append("{\"code\":\"").append(code)
					.append("\",\"name\":\"").append("N".repeat(128))
					.append("\",\"level\":\"").append("L".repeat(16))
					.append("\",\"description\":\"").append("D".repeat(512))
					.append("\",\"selected\":").append(index == 0).append("}");
		}
		String args = formWithOptions(options.toString());
		String result = "{\"defCodes\":[\"" + String.format("%04d", 0) + "C".repeat(60)
				+ "\"],\"definitionDisplaySnapshot\":[" + rows + "]}";
		List<FormIssue> issues = new GenerativeFormGuard(() -> List.of()).inspectResult(args, result).issues();

		assertThat(issues).as("1000 行 × 最大字段宽度仍是合法快照").isEmpty();
		assertThat(("[" + rows + "]").length())
			.as("行数与字段宽度封顶后，快照字符数仍在独立安全限额内")
			.isLessThanOrEqualTo(GenerativeFormRules.MAX_SNAPSHOT_CHARS);
		assertThat(args.length()).as("该目录的表单 schema 仍在 1MiB 上限内")
			.isLessThanOrEqualTo(GenerativeFormRules.MAX_FORM_CHARS);
	}

	@Test
	void guaranteedCatalogWorstCaseFitsTheFormBudget() throws Exception {
		StringBuilder options = new StringBuilder();
		StringBuilder rows = new StringBuilder();
		for (int index = 0; index < 49; index++) {
			String code = String.format("%02d", index) + "C".repeat(62);
			String label = String.format("%02d", index) + "名".repeat(98);
			options.append(index > 0 ? "," : "").append("{\"value\":\"").append(code)
					.append("\",\"label\":\"").append(label).append("\"}");
			rows.append(index > 0 ? "," : "").append("{\"code\":\"").append(code)
					.append("\",\"name\":\"").append("N".repeat(128))
					.append("\",\"level\":\"").append("L".repeat(16))
					.append("\",\"description\":\"").append("D".repeat(512))
					.append("\",\"selected\":").append(index == 0).append("}");
		}
		String args = formWithOptions(options.toString());
		String result = "{\"defCodes\":[\"" + String.format("%02d", 0) + "C".repeat(62)
				+ "\"],\"definitionDisplaySnapshot\":[" + rows + "]}";

		assertThat(GenerativeFormRules.argumentReasons(AiJsonUtils.OBJECT_MAPPER.readTree(args)))
			.as("生产保证目录 <50：最坏字段宽度仍能生成合法表单").isEmpty();
		assertThat(new GenerativeFormGuard(() -> List.of()).inspectResult(args, result).issues()).isEmpty();
		assertThat(args.length()).isLessThanOrEqualTo(GenerativeFormRules.MAX_FORM_CHARS);
		assertThat(("[" + rows + "]").length()).isLessThanOrEqualTo(GenerativeFormRules.MAX_SNAPSHOT_CHARS);
	}

	@Test
	void rejectsSnapshotFieldsBeyondTheirColumnWidths() throws Exception {
		String longCode = "A".repeat(65);
		String codeArgs = formWithOptions("{\"value\":\"" + longCode + "\"},{\"value\":\"B\"}");
		assertThat(new GenerativeFormGuard(() -> List.of()).inspectResult(codeArgs, "{\"defCodes\":[\"" + longCode
				+ "\"],\"definitionDisplaySnapshot\":[{\"code\":\"" + longCode + "\",\"name\":\"甲\","
				+ "\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true},"
				+ "{\"code\":\"B\",\"name\":\"乙\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false}]}")
			.issues())
			.extracting(FormIssue::message)
			.anyMatch(message -> message.contains(".code 过长"));

		assertFieldRejected("name", "N".repeat(129));
		assertFieldRejected("level", "L".repeat(17));
		assertFieldRejected("description", "D".repeat(513));
	}

	private static void assertFieldRejected(String field, String value) {
		String rowA = "{\"code\":\"A\",\"name\":\"" + ("name".equals(field) ? value : "甲")
				+ "\",\"level\":\"" + ("level".equals(field) ? value : "GLOBAL")
				+ "\",\"description\":\"" + ("description".equals(field) ? value : "")
				+ "\",\"selected\":true}";
		String result = "{\"defCodes\":[\"A\"],\"definitionDisplaySnapshot\":[" + rowA + ","
				+ ROW_B_UNSELECTED + "]}";
		assertThat(new GenerativeFormGuard(() -> List.of()).inspectResult(SELECTION_FORM, result).issues())
			.extracting(FormIssue::message)
			.as("%s 超宽必须被拒", field)
			.anyMatch(message -> message.contains("." + field + " 过长"));
	}

	private static String formWithOptions(String optionsJson) {
		return "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\","
				+ "\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,\"options\":["
				+ optionsJson + "]}]}}";
	}

	private static List<FormIssue> inspect(String resultJson) {
		return new GenerativeFormGuard(() -> List.of()).inspectResult(SELECTION_FORM, resultJson).issues();
	}
}
