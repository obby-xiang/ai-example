package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 终态提交的原子面：{@code ai:run}/{@code ai:runstate}/{@code ai:uisnap}/{@code ai:uiver}/{@code ai:termout}
 * 必须在同一 run 槽的一次 Lua 中同成同败；取消优先与首个终态获胜由同一条脚本裁决。
 */
class RunStoreTerminalOutboxAtomicTest {

	private static final String SESSION_ID = "session-terminal-outbox";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "terminal-outbox");

	private static final String UI_SNAPSHOT_JSON = "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"9\"}";

	private final AiProperties properties = new AiProperties();

	@Test
	void terminalCommitWritesRunStateUiSnapshotAndOutboxInOneScript() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = new RunStore(fake.redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunSnapshot snapshot = doneSnapshot();
			TerminalOutbox outbox = outbox();

			RunStore.TerminalCommitResult result = store.commitTerminal(snapshot, UI_SNAPSHOT_JSON,
					outbox.snapshotVersion(), outbox.toJson());

			assertThat(result).isEqualTo(RunStore.TerminalCommitResult.COMMITTED);
			assertThat(fake.scriptBodies.stream().filter(body -> body.contains("TERMINAL_COMMIT_OUTBOX")).count())
				.as("run/runstate/uisnap/uiver/termout 必须一次脚本写入").isEqualTo(1);
			assertThat(fake.string(store.runKey(RUN_ID))).contains("\"status\":\"DONE\"");
			assertThat(fake.string(store.runStateKey(RUN_ID))).isEqualTo(RunSnapshot.DONE);
			assertThat(fake.string(store.uiSnapshotKey(RUN_ID))).isEqualTo(UI_SNAPSHOT_JSON);
			assertThat(fake.string(store.uiSnapshotVersionKey(RUN_ID))).isEqualTo("9");
			assertThat(fake.hashTables.get(store.terminalOutboxKey(RUN_ID)))
				.containsEntry("state", TerminalOutbox.PENDING)
				.containsEntry("payload", outbox.toJson())
				.containsEntry("runEpoch", String.valueOf(outbox.runEpoch()));
			assertThat(fake.expiry(store.runKey(RUN_ID)))
				.isEqualTo(this.properties.getEffectiveSessionContentTtl());
			assertThat(fake.expiry(store.terminalOutboxKey(RUN_ID)))
				.as("outbox 与 run 同槽同 TTL").isEqualTo(fake.expiry(store.runKey(RUN_ID)));
			assertThat(FakeLeaseRedis.slot(store.terminalOutboxKey(RUN_ID)))
				.isEqualTo(FakeLeaseRedis.slot(store.runKey(RUN_ID)));
		}
	}

	@Test
	void terminalCommitRefusesToOverwriteFirstTerminal() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = new RunStore(fake.redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			fake.strings.put(store.runKey(RUN_ID), "{\"runId\":\"" + RUN_ID + "\",\"status\":\"DONE\"}");
			fake.strings.put(store.runStateKey(RUN_ID), RunSnapshot.DONE);
			RunSnapshot failed = doneSnapshot();
			failed.setStatus(RunSnapshot.FAILED);
			TerminalOutbox outbox = outbox();

			RunStore.TerminalCommitResult result = store.commitTerminal(failed, UI_SNAPSHOT_JSON,
					outbox.snapshotVersion(), outbox.toJson());

			assertThat(result).isEqualTo(RunStore.TerminalCommitResult.ALREADY_TERMINAL);
			assertThat(fake.string(store.runStateKey(RUN_ID))).isEqualTo(RunSnapshot.DONE);
			assertThat(fake.string(store.runKey(RUN_ID))).contains("\"status\":\"DONE\"");
			assertThat(fake.hashTables.get(store.terminalOutboxKey(RUN_ID)))
				.as("首个终态获胜：不得写第二份 outbox").isNull();
		}
	}

	@Test
	void cancelledTerminalWinsOverLaterFailureButNotOverEarlierDone() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = new RunStore(fake.redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunSnapshot cancelled = doneSnapshot();
			cancelled.setStatus(RunSnapshot.CANCELLED);
			cancelled.setCancelled(true);
			TerminalOutbox outbox = outbox();
			assertThat(store.commitTerminal(cancelled, UI_SNAPSHOT_JSON, 9L, outbox.toJson()))
				.isEqualTo(RunStore.TerminalCommitResult.COMMITTED);
			assertThat(fake.string(store.runStateKey(RUN_ID))).isEqualTo(RunSnapshot.CANCELLED);

			RunSnapshot failed = doneSnapshot();
			failed.setStatus(RunSnapshot.FAILED);
			assertThat(store.commitTerminal(failed, UI_SNAPSHOT_JSON, 9L, outbox.toJson()))
				.as("取消优先：FAILED 不得覆盖 CANCELLED")
				.isEqualTo(RunStore.TerminalCommitResult.CANCELLED_PRIORITY);
			assertThat(fake.string(store.runStateKey(RUN_ID))).isEqualTo(RunSnapshot.CANCELLED);
		}
	}

	@Test
	void terminalCommitRegistersOutboxOnTheBoundedRecoveryIndexUntilScoreCasCleared() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = new RunStore(fake.redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			TerminalOutbox outbox = outbox();
			assertThat(store.commitTerminal(doneSnapshot(), UI_SNAPSHOT_JSON, outbox.snapshotVersion(),
					outbox.toJson())).isEqualTo(RunStore.TerminalCommitResult.COMMITTED);
		}

		var candidates = store.recoveryDueRecords(System.currentTimeMillis() + 1L, 10).stream()
			.filter(candidate -> RUN_ID.equals(candidate.ref().runId()))
			.toList();
		assertThat(candidates).hasSize(1);

		assertThat(store.isRecoveryCandidateRemoved(candidates.getFirst())).isTrue();

		assertThat(store.recoveryDueRecords(System.currentTimeMillis() + 1L, 10))
			.extracting(candidate -> candidate.ref().runId())
			.doesNotContain(RUN_ID);
	}

	@Test
	void repeatedCancelledCommitIsIdempotentAndKeepsFirstOutbox() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = new RunStore(fake.redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunSnapshot cancelled = doneSnapshot();
			cancelled.setStatus(RunSnapshot.CANCELLED);
			cancelled.setCancelled(true);
			TerminalOutbox outbox = outbox();
			assertThat(store.commitTerminal(cancelled, UI_SNAPSHOT_JSON, 9L, outbox.toJson()))
				.isEqualTo(RunStore.TerminalCommitResult.COMMITTED);
			String firstPayload = fake.hashTables.get(store.terminalOutboxKey(RUN_ID)).get("payload");

			assertThat(store.commitTerminal(cancelled, UI_SNAPSHOT_JSON, 9L, outbox.toJson()))
				.as("第二次取消提交不得改写首个终态/outbox")
				.isEqualTo(RunStore.TerminalCommitResult.ALREADY_TERMINAL);
			assertThat(fake.string(store.runStateKey(RUN_ID))).isEqualTo(RunSnapshot.CANCELLED);
			assertThat(fake.hashTables.get(store.terminalOutboxKey(RUN_ID)).get("payload")).isEqualTo(firstPayload);
		}
	}

	@Test
	void terminalCommitNeverRegressesAHigherUiSnapshotVersion() {
		FakeLeaseRedis fake = new FakeLeaseRedis();
		RunStore store = new RunStore(fake.redis, this.properties);
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			fake.strings.put(store.uiSnapshotVersionKey(RUN_ID), "10");
			fake.strings.put(store.uiSnapshotKey(RUN_ID), "{\"runId\":\"" + RUN_ID + "\",\"coveredSeq\":\"10\"}");
			TerminalOutbox outbox = outbox();

			assertThat(store.commitTerminal(doneSnapshot(), UI_SNAPSHOT_JSON, 5L, outbox.toJson()))
				.isEqualTo(RunStore.TerminalCommitResult.COMMITTED);

			assertThat(fake.string(store.uiSnapshotVersionKey(RUN_ID))).isEqualTo("10");
			assertThat(fake.string(store.uiSnapshotKey(RUN_ID))).contains("\"coveredSeq\":\"10\"");
		}
	}

	private RunSnapshot doneSnapshot() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(1L);
		snapshot.setStatus(RunSnapshot.DONE);
		return snapshot;
	}

	private TerminalOutbox outbox() {
		List<TranscriptEntry> entries = List.of(TranscriptEntries.user(RUN_ID, 1L, 2L, "问"));
		return new TerminalOutbox(RUN_ID, SESSION_ID, 1L, 101L, 0L, RunSnapshot.DONE, 9L, entries,
				false, 3L);
	}

}
