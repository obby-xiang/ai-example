package com.example.configmgr.ai.run;

import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * relay 顺序：全部 entryId 确认 → HISTORY_WRITTEN → 严格条件清理 current → 删除 outbox。
 * 部分写入只补缺失条目；任何失败保留 outbox 可重入。
 */
class TerminalOutboxRelayTest {

	private static final String RUN_ID = "run-relay";

	private static final String SESSION_ID = "session-relay";

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	@Test
	void partialTranscriptWriteOnlyAppendsMissingEntriesAndStaysPending() {
		RunStore store = mock(RunStore.class);
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store, transcript);
		List<TranscriptEntry> entries = entries("e1", "e2");
		TerminalOutbox outbox = outbox(entries);

		when(transcript.readPage(SESSION_ID, TENANT_ID, USER_ID, null, 500))
			.thenReturn(page(List.of(entries.getFirst())));
		when(transcript.append(eq(SESSION_ID), eq(TENANT_ID), eq(USER_ID), any(), eq(0L)))
			.thenReturn(true);
		when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
		when(store.clearSessionCurrentStrict(SESSION_ID, RUN_ID)).thenReturn(true);
		when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);

		TerminalOutboxRelay.Result first = relay.relay(outbox, false);

		assertThat(first.completed()).as("只确认到一个条目 ⇒ 不得推进 HISTORY_WRITTEN").isFalse();
		assertThat(first.confirmedEntries()).isEqualTo(1);
		verify(store, never()).markTerminalOutboxHistoryWritten(RUN_ID);
		verify(store, never()).deleteTerminalOutbox(RUN_ID, 0L);
		ArgumentCaptor<List<TranscriptEntry>> appended = ArgumentCaptor.forClass(List.class);
		verify(transcript).append(eq(SESSION_ID), eq(TENANT_ID), eq(USER_ID), appended.capture(), eq(0L));
		assertThat(appended.getValue()).extracting(TranscriptEntry::entryId)
			.as("已确认的 e1 不得重复写入").containsExactly("e2");

		when(transcript.readPage(SESSION_ID, TENANT_ID, USER_ID, null, 500))
			.thenReturn(page(entries));
		TerminalOutboxRelay.Result second = relay.relay(outbox, false);

		assertThat(second.completed()).isTrue();
		assertThat(second.historyComplete()).isTrue();
		verify(store).markTerminalOutboxHistoryWritten(RUN_ID);
		verify(store).clearSessionCurrentStrict(SESSION_ID, RUN_ID);
		verify(store).deleteTerminalOutbox(RUN_ID, 0L);
	}

	@Test
	void currentCleanupFailureKeepsOutboxAndNextRelayResumesAfterHistoryWritten() {
		RunStore store = mock(RunStore.class);
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store, transcript);
		List<TranscriptEntry> entries = entries("e1");
		TerminalOutbox outbox = outbox(entries);
		when(transcript.readPage(SESSION_ID, TENANT_ID, USER_ID, null, 500)).thenReturn(page(entries));
		when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
		when(store.clearSessionCurrentStrict(SESSION_ID, RUN_ID))
			.thenThrow(new IllegalStateException("current cleanup unavailable"));

		TerminalOutboxRelay.Result failed = relay.relay(outbox, false);

		assertThat(failed.completed()).isFalse();
		assertThat(failed.historyComplete()).as("entries 已全部确认，仅 current 失败不得误报不完整").isTrue();
		assertThat(failed.reason()).isEqualTo("CURRENT_NOT_CLEARED");
		verify(store, never()).deleteTerminalOutbox(RUN_ID, 0L);

		org.mockito.Mockito.doReturn(true).when(store).clearSessionCurrentStrict(SESSION_ID, RUN_ID);
		when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);
		TerminalOutboxRelay.Result resumed = relay.relay(outbox, true);

		assertThat(resumed.completed()).isTrue();
		assertThat(resumed.historyComplete()).isTrue();
		verify(transcript, org.mockito.Mockito.times(1))
			.readPage(SESSION_ID, TENANT_ID, USER_ID, null, 500);
		verify(store).deleteTerminalOutbox(RUN_ID, 0L);
	}

	@Test
	void truncatedPagesStillConfirmPresentEntriesAndComplete() {
		RunStore store = mock(RunStore.class);
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store, transcript);
		List<TranscriptEntry> entries = entries("e1");
		TerminalOutbox outbox = outbox(entries);
		when(transcript.readPage(SESSION_ID, TENANT_ID, USER_ID, null, 500))
			.thenReturn(new ConversationTranscriptStore.ReadPage(entries, entries.size(), 1L, null, false, true));
		when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
		when(store.clearSessionCurrentStrict(SESSION_ID, RUN_ID)).thenReturn(true);
		when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);

		TerminalOutboxRelay.Result result = relay.relay(outbox, false);

		assertThat(result.completed()).isTrue();
		assertThat(result.historyComplete()).isTrue();
	}

	@Test
	void emptyOutboxIsNeverReportedAsComplete() {
		RunStore store = mock(RunStore.class);
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store, transcript);
		TerminalOutbox outbox = outbox(List.of());

		TerminalOutboxRelay.Result result = relay.relay(outbox, false);

		assertThat(result.completed()).isFalse();
		assertThat(result.historyComplete()).isFalse();
		assertThat(result.reason()).isEqualTo("EMPTY_OUTBOX");
		verify(store, never()).markTerminalOutboxHistoryWritten(RUN_ID);
		verify(store, never()).deleteTerminalOutbox(RUN_ID, 0L);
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

	private static ConversationTranscriptStore.ReadPage page(List<TranscriptEntry> entries) {
		return new ConversationTranscriptStore.ReadPage(entries, entries.size(), 1L, null, false, false);
	}

}
