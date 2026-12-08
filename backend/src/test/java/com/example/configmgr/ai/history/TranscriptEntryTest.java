package com.example.configmgr.ai.history;

import com.example.configmgr.ai.run.PendingToolCall;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link TranscriptEntry#withOutcome} 的终态合并：null 错误字段保留旧值，非 null 覆盖。
 */
class TranscriptEntryTest {

	@Test
	void withOutcomeKeepsOldErrorFieldsWhenNewOnesAreNull() {
		TranscriptEntry withError = TranscriptEntries
			.tool("run-a", 100L, 1_000L, "c-1", "list_tasks", PendingToolCall.KIND_BACKEND,
					PendingToolCall.EXECUTED, "结果")
			.withOutcome(null, null, null, "E_1", "旧错误");

		assertThat(withError.errorCode()).isEqualTo("E_1");
		assertThat(withError.errorMessage()).isEqualTo("旧错误");

		TranscriptEntry kept = withError.withOutcome("cancelled", "card-1", true, null, null);

		assertThat(kept.errorCode()).as("null 不得抹掉旧 errorCode").isEqualTo("E_1");
		assertThat(kept.errorMessage()).as("null 不得抹掉旧 errorMessage").isEqualTo("旧错误");
		assertThat(kept.outcome()).isEqualTo("cancelled");

		TranscriptEntry replaced = kept.withOutcome("failed", "card-2", false, "E_2", "新错误");

		assertThat(replaced.errorCode()).isEqualTo("E_2");
		assertThat(replaced.errorMessage()).isEqualTo("新错误");
	}

}
