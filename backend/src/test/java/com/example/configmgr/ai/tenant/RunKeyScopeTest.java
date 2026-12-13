package com.example.configmgr.ai.tenant;

import com.example.configmgr.ai.run.TestRunIds;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * run 级键的会话槽契约（B3c·R31）。
 *
 * <p>键形 {@code <prefix>{c:<escaped-conversationId>}:<runId>}：tag 只含会话槽，runId 自带
 * 会话且放在 tag 之后；反解必须同时校验 tag 与 runId 一致，旧身份 tag 与不匹配的键一律
 * 返回 {@code null}，不允许猜归属。
 */
class RunKeyScopeTest {

	private static final String UUID_TEXT = "123e4567-e89b-12d3-a456-426614174000";

	@Test
	void runTagIsConversationSlot() {
		assertThat(RunKeyScope.tag(TestRunIds.of("conv-a", "tag"))).isEqualTo("{c:conv-a}");
		assertThat(RunKeyScope.tag(TestRunIds.of("tenant.a", "tag"))).isEqualTo("{c:tenant.a}");
		assertThat(RunKeyScope.tag(TestRunIds.of("c%{x}", "tag")))
			.as("会话 id 必须按 SessionKeyCodec 规则转义")
			.isEqualTo("{c:c%25%7Bx%7D}");
		assertThatThrownBy(() -> RunKeyScope.tag(UUID_TEXT))
			.as("裸 UUID 不能推出会话槽")
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void runKeyPlacesRunIdAfterTag() {
		String runId = TestRunIds.of("conv-a", "key");

		assertThat(RunKeyScope.scoped("ai:run:", runId))
			.isEqualTo("ai:run:{c:conv-a}:" + runId);
		assertThat(RunKeyScope.scoped("ai:lease:run:", runId))
			.isEqualTo("ai:lease:run:{c:conv-a}:" + runId);
	}

	@Test
	void parseScopedKeyReturnsConversationAndRunId() {
		String runId = TestRunIds.of("tenant.a.b", "parse");

		RunKeyScope.RunRef ref = RunKeyScope.parseScopedKey("ai:lease:run:", "ai:lease:run:{c:tenant.a.b}:" + runId);

		assertThat(ref).isNotNull();
		assertThat(ref.conversationId()).isEqualTo("tenant.a.b");
		assertThat(ref.runId()).isEqualTo(runId);
	}

	@Test
	void parseRejectsIdentityTagShape() {
		String uuidRunId = UUID_TEXT;

		assertThat(RunKeyScope.parseScopedKey("ai:lease:run:", "ai:lease:run:{1:101:run:" + uuidRunId + "}"))
			.as("旧身份 tag 不再有可恢复的会话槽")
			.isNull();
		assertThat(RunKeyScope.parseScopedKey("ai:lease:run:", "ai:lease:run:{run:" + uuidRunId + "}")).isNull();
		assertThat(RunKeyScope.parseScopedKey("ai:lease:run:", "ai:lease:run:" + uuidRunId))
			.as("没有 tag 的键不得被猜成任何会话")
			.isNull();
		assertThat(RunKeyScope.parseScopedKey("ai:run:", "ai:lease:run:{c:conv-a}:" + uuidRunId)).isNull();
	}

	@Test
	void parseRejectsMismatchedTagAndRunId() {
		String runId = TestRunIds.of("conv-a", "mismatch");

		assertThat(RunKeyScope.parseScopedKey("ai:lease:run:", "ai:lease:run:{c:other}:" + runId))
			.as("tag 会话与 runId 自制会话不一致必须拒绝")
			.isNull();
		assertThat(RunKeyScope.parseScopedKey("ai:lease:run:", "ai:lease:run:{c:conv%7B-a}:" + runId)).isNull();
		assertThat(RunKeyScope.parseScopedKey("ai:lease:run:", "ai:lease:run:{c:conv-a}:" + UUID_TEXT))
			.as("tag 正确但 runId 非法同样拒绝")
			.isNull();
	}

}
