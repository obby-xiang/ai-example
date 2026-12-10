package com.example.configmgr.ai.run;

import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 取消终态只走 outbox：CANCELLED 状态随 payload 持久化；current 清理失败时保留可重入，
 * 不把“部分写入/未清理”包装成完整。旧归档 cancel 段恢复用例随归档重建删除。
 */
class CancelTranscriptRecoveryTest {

	private static final String RUN_ID = "run-cancel-outbox";

	private static final String SESSION_ID = "session-cancel-outbox";

	@Test
	void cancelledOutboxStaysPendingWhenCurrentCleanupFailsThenResumes() {
		RunStore store = mock(RunStore.class);
		ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
		TerminalOutboxRelay relay = new TerminalOutboxRelay(store, transcript);
		List<TranscriptEntry> entries = List.of(TranscriptEntries.user(RUN_ID, 1L, 1L, "问"));
		TerminalOutbox outbox = new TerminalOutbox(RUN_ID, SESSION_ID, 1L, 101L, 0L, RunSnapshot.CANCELLED,
				3L, entries, false, 1L);
		when(transcript.readPage(SESSION_ID, 1L, 101L, null, 500)).thenReturn(page(entries));
		when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
		when(store.clearSessionCurrentStrict(SESSION_ID, RUN_ID))
				.thenThrow(new IllegalStateException("current cleanup unavailable"));

		TerminalOutboxRelay.Result pending = relay.relay(outbox, false);

		assertThat(pending.completed()).isFalse();
		assertThat(pending.historyComplete()).as("entries 已全部确认，仅清理失败不得误报历史不完整").isTrue();
		assertThat(pending.reason()).isEqualTo("CURRENT_NOT_CLEARED");
		verify(store, never()).deleteTerminalOutbox(RUN_ID, 0L);

		org.mockito.Mockito.doReturn(true).when(store).clearSessionCurrentStrict(SESSION_ID, RUN_ID);
		when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);

		TerminalOutboxRelay.Result complete = relay.relay(outbox, true);

		assertThat(complete.completed()).isTrue();
		assertThat(complete.historyComplete()).isTrue();
		verify(store).deleteTerminalOutbox(RUN_ID, 0L);
	}

	@Test
	void cancelledStatusRoundTripsInOutboxPayload() {
		TerminalOutbox outbox = new TerminalOutbox(RUN_ID, SESSION_ID, 1L, 101L, 0L, RunSnapshot.CANCELLED,
				3L, List.of(TranscriptEntries.user(RUN_ID, 1L, 1L, "问")), false, 1L);

		TerminalOutbox parsed = TerminalOutbox.fromJson(outbox.toJson());

		assertThat(parsed.status()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(parsed.entries()).hasSize(1);
	}

	private static ConversationTranscriptStore.ReadPage page(List<TranscriptEntry> entries) {
		return new ConversationTranscriptStore.ReadPage(entries, entries.size(), 1L, null, false, false);
	}

}
