package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 普通字段预算按"移除快照后的完整普通 JSON 对象"序列化长度校验：8000 接受、8001 拒绝。
 *
 * <p>快照有独立预算，不得挤占普通字段；扩展后的 HTTP 预算也不得让普通字段越过 8KB。
 */
class GenerativeFormResultSizeRulesTest {

	private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

	private static final int EXTRA_CODES = 120;

	@Test
	void acceptsOrdinaryResultAtExactlyEightThousandChars() throws Exception {
		String result = resultWithOrdinaryLength(GenerativeFormRules.MAX_RESULT_CHARS);

		assertThat(ordinaryLength(result)).isEqualTo(GenerativeFormRules.MAX_RESULT_CHARS);
		assertThat(new GenerativeFormGuard(() -> List.of()).inspectResult(form(result), result).issues()).isEmpty();
	}

	@Test
	void rejectsOrdinaryResultOneCharacterOverEightThousand() throws Exception {
		String result = resultWithOrdinaryLength(GenerativeFormRules.MAX_RESULT_CHARS + 1);

		assertThat(ordinaryLength(result)).isEqualTo(GenerativeFormRules.MAX_RESULT_CHARS + 1);
		FrontendToolGuard.Verdict verdict = new GenerativeFormGuard(() -> List.of()).inspectResult(form(result), result);
		assertThat(verdict.accepted()).isFalse();
		assertThat(verdict.issues()).extracting(FormIssue::code).contains(FormIssueCodes.RESULT_TOO_LARGE);
		assertThat(verdict.issues()).extracting(FormIssue::message)
			.anyMatch(message -> message.contains("8001"));
	}

	private static String resultWithOrdinaryLength(int target) {
		List<String> codes = codesForOrdinaryLength(target);
		String defCodes = "\"defCodes\":[" + String.join(",",
				codes.stream().map(code -> "\"" + code + "\"").toList()) + "]";
		String rows = String.join(",", codes.stream().map(code -> "{\"code\":\"" + code
				+ "\",\"name\":\"" + code + "\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true}")
			.toList());
		return "{" + defCodes + ",\"definitionDisplaySnapshot\":[" + rows + "]}";
	}

	private static List<String> codesForOrdinaryLength(int target) {
		List<String> codes = new ArrayList<>();
		for (int index = 0; index < EXTRA_CODES - 1; index++) {
			codes.add(String.format("%03d", index) + "C".repeat(61));
		}
		int fixed = "{\"defCodes\":[]}".length() + 2 * EXTRA_CODES + (EXTRA_CODES - 1);
		int last = target - fixed - 64 * (EXTRA_CODES - 1);
		codes.add(String.format("%03d", EXTRA_CODES - 1) + "C".repeat(last - 3));
		return codes;
	}

	private static String form(String result) throws Exception {
		List<String> codes = new ArrayList<>();
		MAPPER.readTree(result).path("defCodes").forEach(node -> codes.add(node.asText()));
		String options = String.join(",", codes.stream().map(code -> "{\"value\":\"" + code + "\"}").toList());
		return "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\","
				+ "\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,\"options\":[" + options + "]}]}}";
	}

	private static int ordinaryLength(String result) throws Exception {
		var values = MAPPER.readTree(result);
		var ordinary = MAPPER.createObjectNode();
		ordinary.set("defCodes", values.get("defCodes"));
		return ordinary.toString().length();
	}
}
