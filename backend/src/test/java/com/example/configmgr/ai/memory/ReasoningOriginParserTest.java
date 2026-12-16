package com.example.configmgr.ai.memory;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ReasoningOriginParserTest {

	private static final String MODEL = "model-a";

	private static Map<String, Object> metadata(Object providerId) {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put(ReasoningOrigin.KEY_PROVIDER_ID, providerId);
		metadata.put(ReasoningOrigin.KEY_MODEL_ID, MODEL);
		return metadata;
	}

	@Test
	void numberProviderIdIsRejectedEvenWhenTargetMatches() {
		Map<String, Object> metadata = metadata(7L);

		assertThat(ReasoningOrigin.isReplayAllowed(metadata, 7L, MODEL)).as("Number 不是当前持久化形态").isFalse();
		assertThat(ReasoningOrigin.isReplayAllowed(metadata, null, MODEL)).isFalse();
		assertThat(ReasoningOrigin.fromMetadata(metadata)).isNull();
	}

	@Test
	void invalidProviderStringCannotBecomeNullAndMatchNullTarget() {
		for (Object invalid : new Object[] {null, "", "  ", "abc", " 7", "7 ", "999999999999999999999999"}) {
			Map<String, Object> metadata = metadata(invalid);
			assertThat(ReasoningOrigin.isReplayAllowed(metadata, null, MODEL))
					.as("非法 provider 不得转为 null 后在 currentProviderId=null 放行: " + invalid).isFalse();
			assertThat(ReasoningOrigin.isReplayAllowed(metadata, 7L, MODEL))
					.as("非法 provider 不得回放: " + invalid).isFalse();
			assertThat(ReasoningOrigin.fromMetadata(metadata)).isNull();
		}
	}

	@Test
	void validDecimalStringAndLargeLongStillReplay() {
		long large = 9_007_199_254_740_993L;
		assertThat(ReasoningOrigin.isReplayAllowed(metadata("7"), 7L, MODEL)).isTrue();
		assertThat(ReasoningOrigin.isReplayAllowed(metadata(Long.toString(large)), large, MODEL)).isTrue();
		ReasoningOrigin origin = ReasoningOrigin.fromMetadata(metadata(Long.toString(large)));
		assertThat(origin.providerId()).isEqualTo(large);
		assertThat(origin.modelId()).isEqualTo(MODEL);
	}

	@Test
	void missingProviderKeyStillAllowsEnvSyntheticRowButMissingModelDoesNot() {
		Map<String, Object> envRow = new LinkedHashMap<>();
		envRow.put(ReasoningOrigin.KEY_MODEL_ID, MODEL);
		assertThat(ReasoningOrigin.isReplayAllowed(envRow, null, MODEL)).isTrue();
		assertThat(ReasoningOrigin.isReplayAllowed(envRow, 7L, MODEL)).isFalse();

		assertThat(ReasoningOrigin.isReplayAllowed(Map.of(ReasoningOrigin.KEY_PROVIDER_ID, "7"), null, MODEL)).isFalse();
		assertThat(ReasoningOrigin.isReplayAllowed(metadata("7"), 7L, null)).isFalse();

		Map<String, Object> nonStringModel = metadata("7");
		nonStringModel.put(ReasoningOrigin.KEY_MODEL_ID, 123);
		assertThat(ReasoningOrigin.isReplayAllowed(nonStringModel, 7L, MODEL)).isFalse();
		assertThat(ReasoningOrigin.fromMetadata(nonStringModel).modelId()).isNull();
	}

}
