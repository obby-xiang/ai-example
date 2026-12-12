package com.example.configmgr.ai.form;

import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 槽位规则：只有任务已初始化选择、仍在导出选择步时，模型才可用 {@code generative_form}
 * 重开选择卡；选项必须与当次完整目录精确一致，未初始化/不可用/错误上下文一律拒绝。
 */
class GenerativeFormGuardSlotsTest {

	private static final DefinitionCatalog CATALOG = () -> List.of(
			new SlotDefinition("CURRENCY", "币种", List.of()),
			new SlotDefinition("DOC_TYPE", "单据类型", List.of()));

	private final GenerativeFormGuard guard = new GenerativeFormGuard(CATALOG);

	@Test
	void abbreviatedArgumentPreviewNeverSplitsAGrapheme() {
		String payload = "{\"a\":\"" + "x".repeat(193) + "😀" + "y".repeat(30);

		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME, payload);

		assertThat(verdict.accepted()).isFalse();
		String message = verdict.issues().get(0).message();
		assertThat(message).endsWith("…");
		assertThat(hasLoneSurrogate(message)).as("截断不得劈开代理对").isFalse();
	}

	private static boolean hasLoneSurrogate(String text) {
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (Character.isHighSurrogate(c)) {
				if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
					return true;
				}
				i++;
			} else if (Character.isLowSurrogate(c)) {
				return true;
			}
		}
		return false;
	}

	@Test
	void initializedExportSelectionStepAllowsExactCatalog() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"), initializedContext());

		assertThat(verdict.accepted()).isTrue();
		assertThat(verdict.issues()).isEmpty();
	}

	@Test
	void uninitializedSelectionStillRejectsModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"),
				context("export", "EXPORT", "SELECT_DEFS", new TaskSlots("EXPORT", List.of(), false, false)));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
		assertThat(verdict.render()).contains("宿主选择卡");
	}

	@Test
	void wrongPageRejectsModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"), context("tasks", "EXPORT", "SELECT_DEFS", initializedSlots()));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
	}

	@Test
	void wrongStepRejectsModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"), context("export", "EXPORT", "EXPORT", initializedSlots()));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
	}

	@Test
	void wrongTaskTypeRejectsModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"), context("export", "IMPORT", "SELECT_DEFS", initializedSlots()));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
	}

	@Test
	void unavailableSlotsRejectModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"),
				context("export", "EXPORT", "SELECT_DEFS", TaskSlots.unavailable("EXPORT")));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.AI_CONTEXT_UNAVAILABLE);
		assertThat(verdict.render()).contains("暂不可用");
	}

	@Test
	void optionsMissingCatalogItemRejected() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY"), initializedContext());

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
		assertThat(verdict.render()).contains("完整配置目录");
	}

	@Test
	void optionsWithExtraCatalogItemRejected() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE", "NOT_IN_CATALOG"), initializedContext());

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
		assertThat(verdict.render()).contains("完整配置目录");
	}

	@Test
	void invalidSchemaIsRejectedBeforeSlotRules() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}", initializedContext());

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
	}

	@Test
	void legacyGeneralClarifyFormIsRejectedByTheSchemaWhitelist() {
		String legacy = "{\"form\":{\"purpose\":\"GENERAL_CLARIFY\",\"fields\":["
				+ "{\"key\":\"note\",\"label\":\"说明\",\"type\":\"text\"}]}}";

		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				legacy, initializedContext());

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
	}

	@Test
	void emptyRequiredMultiSelectSelectionIsRejected() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectResult(args("CURRENCY", "DOC_TYPE"),
				"{\"defCodes\":[],\"definitionDisplaySnapshot\":["
						+ "{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false},"
						+ "{\"code\":\"DOC_TYPE\",\"name\":\"单据类型\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false}]}");

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.RESULT_REJECTED);
		assertThat(verdict.render()).contains("至少选择 1 项");
	}

	@Test
	void nullTaskIdRejectsModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"),
				context("export", "EXPORT", "SELECT_DEFS", null, initializedSlots()));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
	}

	@Test
	void zeroTaskIdRejectsModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"),
				context("export", "EXPORT", "SELECT_DEFS", 0L, initializedSlots()));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
	}

	@Test
	void negativeTaskIdRejectsModelForm() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"),
				context("export", "EXPORT", "SELECT_DEFS", -7L, initializedSlots()));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
	}

	@Test
	void catalogReadFailureIsFailClosed() {
		GenerativeFormGuard failingGuard = new GenerativeFormGuard(() -> {
			throw new IllegalStateException("catalog unavailable");
		});

		FrontendToolGuard.Verdict verdict = failingGuard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				args("CURRENCY", "DOC_TYPE"), initializedContext());

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.AI_CONTEXT_UNAVAILABLE);
	}

	private static AiContext initializedContext() {
		return context("export", "EXPORT", "SELECT_DEFS", initializedSlots());
	}

	private static TaskSlots initializedSlots() {
		return new TaskSlots("EXPORT", List.of("CURRENCY"), false, true);
	}

	private static AiContext context(String page, String taskType, String step, TaskSlots slots) {
		return context(page, taskType, step, 42L, slots);
	}

	private static AiContext context(String page, String taskType, String step, Long taskId, TaskSlots slots) {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, slots.toMap());
		return AiContext.of(page, taskType, step, taskId, "ACTIVE", extra);
	}

	private static String args(String... optionValues) {
		String options = java.util.Arrays.stream(optionValues)
				.map(value -> "{\"value\":\"" + value + "\",\"label\":\"" + value + "\"}")
				.collect(Collectors.joining(","));
		return "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
				+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\","
				+ "\"required\":true,\"options\":[" + options + "]}]}}";
	}

}
