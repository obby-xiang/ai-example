package com.example.configmgr.ai.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 记忆窗口配置的启动期校验。
 */
class AiPropertiesMemoryGuardTest {

	private static AiProperties props() {
		return new AiProperties();
	}

	/** 默认配置必须能过闸（防"加了校验把默认值判死"）。 */
	@Test
	void defaultsPass() {
		AiProperties properties = props();
		assertThatCode(properties::verifyMemory).doesNotThrowAnyException();
	}

	/** 默认窗口条数为 40。 */
	@Test
	void defaultsAreFortyMessages() {
		AiProperties properties = props();

		assertThat(properties.getMemory().getMaxMessages()).isEqualTo(40);
	}

	/** 上限必须 ≥ 1（0 会让官方窗口什么都不留）。 */
	@Test
	void nonPositiveMaxMessagesIsRejected() {
		AiProperties properties = props();
		properties.getMemory().setMaxMessages(0);

		assertThatThrownBy(properties::verifyMemory).isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("max-messages");
	}

}
