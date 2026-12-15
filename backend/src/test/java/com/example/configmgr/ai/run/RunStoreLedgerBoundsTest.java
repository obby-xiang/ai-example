package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.common.AiStateUnavailableException;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 台账有界读取：预算内完整、恰好预算、超预算显式失败；回退路径不得返回部分结果或假空。
 */
class RunStoreLedgerBoundsTest {

	private static final String RUN_ID = "run-ledger-bounds";

	private static final int BUDGET = 4096;

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	private List<String> rawLedger() {
		return this.fake.list(this.store.ledgerKey(RUN_ID));
	}

	private static String record(int index) {
		return "{\"atMs\":\"" + index + "\",\"toolCallId\":\"c-" + index
				+ "\",\"name\":\"start_import\",\"outcome\":\"ok\",\"code\":null,\"resultText\":\"r\"}";
	}

	private void seed(int count) {
		for (int i = 0; i < count; i++) {
			rawLedger().add(record(i));
		}
	}

	@Test
	void ledgerReturnsCompleteListWithinBudgetAndAtExactBudgetButFailsOverBudget() {
		seed(BUDGET);

		List<Map<String, Object>> atBudget = this.store.ledger(RUN_ID);
		assertThat(atBudget).hasSize(BUDGET);
		assertThat(atBudget.get(0)).containsEntry("toolCallId", "c-0");
		assertThat(atBudget.get(BUDGET - 1)).containsEntry("toolCallId", "c-4095");

		rawLedger().add(record(BUDGET));

		assertThatThrownBy(() -> this.store.ledger(RUN_ID))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void ledgerForReturnsFoundRecordInBudgetAndFailsClosedWhenBudgetExhausted() {
		seed(BUDGET);
		assertThat(this.store.ledgerFor(RUN_ID, "c-4095")).containsEntry("resultText", "r");
		assertThat(this.store.ledgerFor(RUN_ID, "missing")).isEmpty();

		rawLedger().add(record(BUDGET));
		assertThat(this.store.ledgerFor(RUN_ID, "c-4095")).containsEntry("resultText", "r");
		assertThatThrownBy(() -> this.store.ledgerFor(RUN_ID, "missing"))
			.isInstanceOf(AiStateUnavailableException.class);
		assertThatThrownBy(() -> this.store.ledgerFor(RUN_ID, "c-4096"))
			.isInstanceOf(AiStateUnavailableException.class);
	}

	@Test
	void idemFallbackAndCountFallbackFailInsteadOfReturningPartialOrEmpty() {
		seed(BUDGET + 1);

		assertThatThrownBy(() -> this.store.idemFor(RUN_ID, "never-called"))
			.isInstanceOf(AiStateUnavailableException.class);
		assertThatThrownBy(() -> this.store.ledgerCounts(RUN_ID))
			.isInstanceOf(AiStateUnavailableException.class);
		assertThatThrownBy(() -> this.store.ledgerCountSince(RUN_ID, 0L))
			.isInstanceOf(AiStateUnavailableException.class);
	}

}
