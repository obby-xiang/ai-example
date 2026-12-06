package com.example.configmgr.ai.form;

import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 槽位规则：配置项选择卡由宿主按任务步骤确定性下发，模型调用 {@code generative_form}
 * 一律被拒（不向前端下发第二张选择卡）；任务信息不可用时 fail-closed。
 */
class GenerativeFormGuardSlotsTest {

	private final GenerativeFormGuard guard = new GenerativeFormGuard();

	private static final String VALID_ARGS = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
			+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
			+ "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"},{\"value\":\"DOC_TYPE\",\"label\":\"单据类型\"}]}]}}";

	@Test
	void modelSelectionFormIsRejectedWhenDefCodesAreKnown() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				VALID_ARGS, context(List.of("CURRENCY")));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
		assertThat(verdict.render()).contains("CURRENCY").contains("宿主的配置选择卡").contains("未向前端下发表单");
	}

	@Test
	void modelSelectionFormIsRejectedEvenWhenDefCodesAreUnknown() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				VALID_ARGS, AiContext.empty());

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
		assertThat(verdict.render()).contains("宿主选择卡");
	}

	@Test
	void unavailableSlotsFailSelectionCollectionClosed() {
		Map<String, Object> slots = new LinkedHashMap<>();
		slots.put("taskType", "EXPORT");
		slots.put("unavailable", true);
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				VALID_ARGS, context(slots));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(ErrorCodes.AI_CONTEXT_UNAVAILABLE);
		assertThat(verdict.render()).contains("暂不可用");
	}

	@Test
	void invalidSchemaIsRejectedBeforeSlotRules() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[]}}", context(List.of("CURRENCY")));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
	}

	@Test
	void legacyGeneralClarifyFormIsRejectedByTheSchemaWhitelist() {
		String legacy = "{\"form\":{\"purpose\":\"GENERAL_CLARIFY\",\"fields\":["
				+ "{\"key\":\"note\",\"label\":\"说明\",\"type\":\"text\"}]}}";

		FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(GenerativeFormRules.TOOL_NAME,
				legacy, context(List.of("CURRENCY")));

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
	}

	@Test
	void emptyRequiredMultiSelectSelectionIsRejected() {
		FrontendToolGuard.Verdict verdict = this.guard.inspectResult(VALID_ARGS,
				"{\"defCodes\":[],\"definitionDisplaySnapshot\":["
						+ "{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false},"
						+ "{\"code\":\"DOC_TYPE\",\"name\":\"单据类型\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false}]}");

		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.code()).isEqualTo(GenerativeFormRules.RESULT_REJECTED);
		assertThat(verdict.render()).contains("至少选择 1 项");
	}

	private static AiContext context(List<String> defCodes) {
		TaskSlots slots = new TaskSlots(null, defCodes);
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, slots.toMap());
		return AiContext.of("tasks", null, null, 42L, extra);
	}

	private static AiContext context(Map<String, Object> slots) {
		Map<String, Object> extra = new LinkedHashMap<>();
		extra.put(TaskSlots.EXTRA_KEY, slots);
		return AiContext.of("tasks", null, null, 42L, extra);
	}

}
