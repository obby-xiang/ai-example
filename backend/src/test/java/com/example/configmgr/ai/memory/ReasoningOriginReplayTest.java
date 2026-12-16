package com.example.configmgr.ai.memory;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 推理元数据回放判定：provider 与 model 双匹配才放行，model 用值相等而非引用同一性。
 */
class ReasoningOriginReplayTest {

	@Test
	void replayAllowedRequiresBothProviderAndValueEqualModel() {
		String originModel = new String("deepseek-flash");
		Map<String, Object> metadata = Map.of(ReasoningOrigin.KEY_PROVIDER_ID, "7",
				ReasoningOrigin.KEY_MODEL_ID, originModel);

		assertThat(ReasoningOrigin.isReplayAllowed(metadata, 7L, new String("deepseek-flash")))
			.as("内容相同但引用不同的 model String 必须命中")
			.isTrue();
		assertThat(ReasoningOrigin.isReplayAllowed(metadata, 8L, "deepseek-flash"))
			.as("provider 不同不得回放")
			.isFalse();
		assertThat(ReasoningOrigin.isReplayAllowed(metadata, 7L, "deepseek-pro"))
			.as("model 不同不得回放")
			.isFalse();
		assertThat(ReasoningOrigin.isReplayAllowed(metadata, 7L, null))
			.as("当前 model 未知不得回放")
			.isFalse();
	}

	@Test
	void replayAllowedIsFalseWhenOriginModelIsMissing() {
		Map<String, Object> metadata = Map.of(ReasoningOrigin.KEY_PROVIDER_ID, "7");

		assertThat(ReasoningOrigin.fromMetadata(metadata).modelId()).isNull();
		assertThat(ReasoningOrigin.isReplayAllowed(metadata, 7L, "deepseek-flash")).isFalse();
		assertThat(ReasoningOrigin.isReplayAllowed(Map.of(), 7L, "deepseek-flash"))
			.as("来源未知不得回放")
			.isFalse();
	}

}
