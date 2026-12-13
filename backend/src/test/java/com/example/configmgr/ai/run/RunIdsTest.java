package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * runId 自描述形态的单点契约：{@code <conversationId>.<canonical-lowercase-uuid>}。
 *
 * <p>cid 内允许出现 {@code .}，所以只按<b>最后一个</b> {@code .} 切分；UUID 必须是
 * 标准 36 位小写 canonical 形态，裸 UUID、大写、无连字符缩写和尾随内容一律非法。
 */
class RunIdsTest {

	private static final String CANONICAL_UUID = "123e4567-e89b-12d3-a456-426614174000";

	@Test
	void newRunIdCarriesConversationId() {
		String runId = RunIds.newRunId("conv-alpha");

		assertThat(runId).startsWith("conv-alpha.");
		assertThat(RunIds.conversationIdOf(runId)).isEqualTo("conv-alpha");
		assertThat(RunIds.isValid(runId)).isTrue();
		assertThat(RunIds.newRunId("tenant.a.b")).startsWith("tenant.a.b.");
	}

	@Test
	void conversationIdOfRejectsBareAndMalformed() {
		assertThatThrownBy(() -> RunIds.conversationIdOf(CANONICAL_UUID))
			.as("裸 UUID 没有会话前缀")
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RunIds.conversationIdOf("." + CANONICAL_UUID))
			.as("空会话 id 不合法")
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RunIds.conversationIdOf("conv-alpha."))
			.as("缺失 UUID 不合法")
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RunIds.conversationIdOf("conv-alpha." + CANONICAL_UUID + "-suffix"))
			.as("UUID 后不得有尾随内容")
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RunIds.conversationIdOf(null))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RunIds.conversationIdOf(" "))
			.isInstanceOf(IllegalArgumentException.class);

		assertThat(RunIds.isValid(CANONICAL_UUID)).isFalse();
		assertThat(RunIds.isValid(null)).isFalse();
		assertThat(RunIds.isValid(" ")).isFalse();
	}

	@Test
	void conversationIdOfRejectsNonCanonicalUuid() {
		String uppercase = CANONICAL_UUID.toUpperCase(Locale.ROOT);
		assertThatThrownBy(() -> RunIds.conversationIdOf("conv-alpha." + uppercase))
			.as("大写 UUID 不是 canonical lowercase")
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RunIds.conversationIdOf("conv-alpha." + CANONICAL_UUID.replace("-", "")))
			.as("无连字符缩写不是 canonical 形态")
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> RunIds.conversationIdOf("conv-alpha.1-1-1-1-1"))
			.as("短分组不是 canonical 形态")
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(RunIds.isValid("conv-alpha." + uppercase)).isFalse();
	}

	@Test
	void conversationIdOfUsesLastSeparator() {
		String conversationId = "tenant.a.b";
		String runId = conversationId + "." + CANONICAL_UUID;

		assertThat(RunIds.conversationIdOf(runId)).isEqualTo(conversationId);
		assertThat(RunIds.isValid(runId)).isTrue();
	}

}
