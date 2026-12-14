package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunKeyScope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * relay 顺序：B1 本轮 turn 事实存在 → HISTORY_WRITTEN → 清理 current → 删除 outbox。
 * 任何失败保留 outbox 可重入；空 outbox 不得报告完成。
 */
class TerminalOutboxRelayTest {

	private static final String RUN_ID = TestRunIds.of("session-relay", "relay");

	private static final String SESSION_ID = "session-relay";

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	@Test
	void factTurnMissingKeepsOutboxPending() {
		RunStore store = mock(RunStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store);
		OutboxRelayTestSupport.bindNoFact(relay, SESSION_ID);

		TerminalOutboxRelay.Result result = relay.relay(outbox(entries("e1")), false);

		assertThat(result.completed()).isFalse();
		assertThat(result.historyComplete()).isFalse();
		assertThat(result.reason()).isEqualTo("FACT_NOT_WRITTEN");
		assertThat(result.confirmedEntries()).isZero();
		verify(store, never()).markTerminalOutboxHistoryWritten(RUN_ID);
		verify(store, never()).deleteTerminalOutbox(RUN_ID, 0L);
	}

	@Test
	void factTurnPresentMarksWrittenThenClearsAndDeletes() {
		RunStore store = mock(RunStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store);
		OutboxRelayTestSupport.bindFactTurn(relay, SESSION_ID, RUN_ID);
		when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
		when(store.clearSessionCurrentStrict(SESSION_ID, RUN_ID)).thenReturn(true);
		when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);

		TerminalOutboxRelay.Result result = relay.relay(outbox(entries("e1", "e2")), false);

		assertThat(result.completed()).isTrue();
		assertThat(result.historyComplete()).isTrue();
		verify(store).markTerminalOutboxHistoryWritten(RUN_ID);
		verify(store).clearSessionCurrentStrict(SESSION_ID, RUN_ID);
		verify(store).deleteTerminalOutbox(RUN_ID, 0L);
	}

	@Test
	void currentCleanupFailureKeepsOutboxAndNextRelayResumesAfterHistoryWritten() {
		RunStore store = mock(RunStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store);
		OutboxRelayTestSupport.bindFactTurn(relay, SESSION_ID, RUN_ID);
		when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
		when(store.clearSessionCurrentStrict(SESSION_ID, RUN_ID))
			.thenThrow(new IllegalStateException("current cleanup unavailable"));
		TerminalOutbox outbox = outbox(entries("e1"));

		TerminalOutboxRelay.Result failed = relay.relay(outbox, false);

		assertThat(failed.completed()).isFalse();
		assertThat(failed.historyComplete()).as("turn 已确认，仅 current 失败不得误报不完整").isTrue();
		assertThat(failed.reason()).isEqualTo("CURRENT_NOT_CLEARED");
		verify(store, never()).deleteTerminalOutbox(RUN_ID, 0L);

		org.mockito.Mockito.doReturn(true).when(store).clearSessionCurrentStrict(SESSION_ID, RUN_ID);
		when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);
		TerminalOutboxRelay.Result resumed = relay.relay(outbox, true);

		assertThat(resumed.completed()).isTrue();
		assertThat(resumed.historyComplete()).isTrue();
		verify(store).deleteTerminalOutbox(RUN_ID, 0L);
	}

	@Test
	void emptyOutboxIsNeverReportedAsComplete() {
		RunStore store = mock(RunStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store);

		TerminalOutboxRelay.Result result = relay.relay(outbox(List.of()), false);

		assertThat(result.completed()).isFalse();
		assertThat(result.historyComplete()).isFalse();
		assertThat(result.reason()).isEqualTo("EMPTY_OUTBOX");
		verify(store, never()).markTerminalOutboxHistoryWritten(RUN_ID);
		verify(store, never()).deleteTerminalOutbox(RUN_ID, 0L);
	}

	@Test
	void completedRelayDoesNotClearRecoveryDueUpdatedByConcurrentRepair() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		AiProperties properties = new AiProperties();
		RunStore real = new RunStore(fake.redis, properties);
		RunStore store = spy(real);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store);
		OutboxRelayTestSupport.bindFactTurn(relay, SESSION_ID, RUN_ID);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_ID, USER_ID)) {
			TerminalOutbox outbox = outbox(entries("e1"));
			assertThat(real.commitTerminal(doneSnapshot(),
					"{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"3\"}", outbox.snapshotVersion(),
					outbox.toJson())).isEqualTo(RunStore.TerminalCommitResult.COMMITTED);
			real.markRecoveryDue(TENANT_ID, USER_ID, RUN_ID, 500L);
			String member = RunKeyScope.indexMember(TENANT_ID, USER_ID, RUN_ID);
			doAnswer(invocation -> {
				boolean deleted = (boolean) invocation.callRealMethod();
				if (deleted) {
					Map<String, String> replacement = new ConcurrentHashMap<>();
					replacement.put("payload", outbox.toJson());
					replacement.put("state", TerminalOutbox.PENDING);
					replacement.put("runEpoch", String.valueOf(outbox.runEpoch()));
					fake.hashTables.put(real.terminalOutboxKey(RUN_ID), replacement);
					real.markRecoveryDue(TENANT_ID, USER_ID, RUN_ID, 900L);
				}
				return deleted;
			}).when(store).deleteTerminalOutbox(RUN_ID, outbox.runEpoch());

			TerminalOutboxRelay.Result result = relay.relay(RUN_ID);

			assertThat(result.completed()).isTrue();
			assertThat(fake.zsetsByKey.get(RunStore.RECOVERY_DUE_INDEX))
					.as("relay 完成后不得无条件清除并发 repair 推进的新 score/member")
					.containsEntry(member, 900.0);
			assertThat(real.readTerminalOutbox(RUN_ID)).as("repair 创建的新 outbox 必须保留").isNotNull();
		}
	}

	private RunSnapshot doneSnapshot() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		snapshot.setCreatedAtMs(1L);
		snapshot.setStatus(RunSnapshot.DONE);
		return snapshot;
	}

	private TerminalOutbox outbox(List<TranscriptEntry> entries) {
		return new TerminalOutbox(RUN_ID, SESSION_ID, TENANT_ID, USER_ID, 0L, RunSnapshot.DONE, 3L, entries,
				false, 1L);
	}

	private static List<TranscriptEntry> entries(String... ids) {
		return java.util.Arrays.stream(ids)
			.map(id -> new TranscriptEntry(id, "assistant", RUN_ID, 1L, 2L, id, null, null, null, List.of(),
					java.util.Map.of(), null, null, null, null, null, null, null, null, null, null, null, null,
					null, null, null, List.of(), false, false, false, null))
			.toList();
	}

}
