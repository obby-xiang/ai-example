package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.ToolResultLimiter;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ResumeDescribeLedgerTest {

	private static final String RUN_ID = "run-describe-ledger";

	@Test
	void describeOmitsFullLedgerAndUsesStoreLedgerCounts() {
		boolean[] fullLedgerRead = {false};
		InMemoryRunStore store = new InMemoryRunStore() {
			@Override
			public List<Map<String, Object>> ledger(String runId) {
				fullLedgerRead[0] = true;
				return super.ledger(runId);
			}

			@Override
			public Map<String, Integer> ledgerCounts(String runId) {
				return Map.of("start_import", 2);
			}
		};
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunSnapshot snapshot = store.seedRun(RUN_ID, "s-describe-ledger");
			snapshot.setStatus(RunSnapshot.SUSPENDED);
			store.save(snapshot);
			AiProperties properties = new AiProperties();
			ResumeService service = new ResumeService(store, null, new MessageJsonCodec(), null, null, null,
					properties, null, new ToolResultLimiter(properties));

			Map<String, Object> out = service.describe(RUN_ID);

			assertThat(out).doesNotContainKey("ledger");
			assertThat(out).containsEntry("ledgerCounts", Map.of("start_import", 2));
			assertThat(fullLedgerRead[0]).as("describe 不得为计数读取完整台账正文").isFalse();
			Map<?, ?> keys = (Map<?, ?>) out.get("keys");
			assertThat(keys.containsKey("ledger")).isTrue();
		}
	}

}
