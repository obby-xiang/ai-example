package com.example.configmgr.ai.context;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ContextState} 的 Redis HASH 投影：空值字段的缺省/往返，以及脏值的宽松解析。
 */
class ContextStateTest {

	@Test
	void toFieldsDefaultsNullLevelAndCircuitAndRoundTrips() {
		ContextState bare = new ContextState(0, 0, 0, false, 0L, null, null, 0, 0, null, null, 0, 0, 0, 0, 0L,
				null, 0L);

		Map<String, String> fields = bare.toFields();

		assertThat(fields).containsEntry("level", "none").containsEntry("circuit", "closed");
		ContextState roundTrip = ContextState.fromFields(fields);
		assertThat(roundTrip.level()).isEqualTo("none").isEqualTo(bare.toFields().get("level"));
		assertThat(roundTrip.circuit()).isEqualTo("closed").isEqualTo(bare.toFields().get("circuit"));

		ContextState nonNull = ContextState.EMPTY
			.withCompaction(ContextTrigger.Level.L2, 3, 120, "l2_summary", 5L)
			.withFuse("open", 2, 9L);
		assertThat(nonNull.toFields()).containsEntry("level", "L2").containsEntry("circuit", "open");
	}

	@Test
	void fromFieldsEstKeepsBooleanParseSemanticsForNullAndDirtyValues() {
		for (String truthy : java.util.List.of("true", "TRUE", "tRuE")) {
			Map<String, String> raw = new LinkedHashMap<>();
			raw.put("est", truthy);
			assertThat(ContextState.fromFields(raw).est()).as("est=%s", truthy).isTrue();
		}
		for (String falsy : java.util.Arrays.asList(null, "false", "FALSE", "yes", "on", "y", "t", "1", "", " true ")) {
			Map<String, String> raw = new LinkedHashMap<>();
			raw.put("est", falsy);
			assertThat(ContextState.fromFields(raw).est()).as("est=%s 保持宽松解析 false", falsy).isFalse();
		}
		Map<String, String> missing = new LinkedHashMap<>();
		assertThat(ContextState.fromFields(missing).est()).isFalse();
	}

	@Test
	void fromFieldsCoversNullBlankInvalidOverflowAndTrimmedNumbers() {
		Map<String, String> raw = new LinkedHashMap<>();
		raw.put("used", null);
		raw.put("turnNo", "   ");
		raw.put("turns", "not-a-number");
		raw.put("lost", "2147483648");
		raw.put("systemTokens", " 42 ");
		raw.put("atMs", " 1700000000000 ");
		raw.put("openUntil", "9223372036854775808");
		raw.put("version", " 7 ");

		ContextState state = ContextState.fromFields(raw);

		assertThat(state.usedTokens()).as("null 值回落 fallback").isZero();
		assertThat(state.turnNo()).as("空白回落 fallback").isZero();
		assertThat(state.compactedTurns()).as("非法文本回落 fallback").isZero();
		assertThat(state.lostTokens()).as("int 超范围回落 fallback").isZero();
		assertThat(state.systemTokens()).as("int 前后空白内正常解析").isEqualTo(42);
		assertThat(state.atMs()).as("long 前后空白内正常解析").isEqualTo(1_700_000_000_000L);
		assertThat(state.openUntilMs()).as("long 超范围回落 fallback").isZero();
		assertThat(state.version()).as("version 走同一 long 解析").isEqualTo(7L);
	}

	@Test
	void longOrNullProviderIdKeepsBlankInvalidOverflowNonPositiveAndBoundarySemantics() {
		for (String blank : java.util.Arrays.asList(null, "", "   ", "\t", "\u2003")) {
			Map<String, String> raw = new LinkedHashMap<>();
			raw.put("providerId", blank);
			assertThat(ContextState.fromFields(raw).providerId()).as("blank=%s", blank).isNull();
		}
		for (String invalid : java.util.Arrays.asList("abc", "1.5", "0x10", "9223372036854775808",
				"-9223372036854775809", "0", "-1", "-7", "\u00A05", "7 8")) {
			Map<String, String> raw = new LinkedHashMap<>();
			raw.put("providerId", invalid);
			assertThat(ContextState.fromFields(raw).providerId()).as("invalid=%s", invalid).isNull();
		}
		for (String valid : java.util.Arrays.asList("1", " 7 ", "\t7\n", "+5", "１２",
				"9223372036854775807")) {
			Map<String, String> raw = new LinkedHashMap<>();
			raw.put("providerId", valid);
			Long expected = Long.parseLong(valid.trim());
			assertThat(ContextState.fromFields(raw).providerId()).as("valid=%s", valid).isEqualTo(expected);
		}
		Map<String, String> min = new LinkedHashMap<>();
		min.put("providerId", "-9223372036854775808");
		assertThat(ContextState.fromFields(min).providerId()).as("negative boundary stays null").isNull();
	}

}
