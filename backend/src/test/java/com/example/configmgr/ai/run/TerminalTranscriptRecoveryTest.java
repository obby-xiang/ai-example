package com.example.configmgr.ai.run;

import com.example.configmgr.ai.history.TranscriptEntry;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 终态恢复只走 outbox/统一投影：拒绝与系统错误事实仍进条目，entryId 稳定且不重复；
 * 旧归档重建恢复链已删除，不再有“从 Stream 反推 transcript”的用例。
 */
class TerminalTranscriptRecoveryTest {

	private static final String RUN_ID = "run-terminal-recovery";

	@Test
	void terminalProjectionKeepsRejectedToolAndSystemErrorOnce() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", "session-1"), 1L);
		projector.recordFrame(frame("tool_start", "toolCallId", "call-rejected", "name", "create_task",
				"kind", PendingToolCall.KIND_CONFIRM, "args", "{}"), 2L);
		projector.recordFrame(frame("tool_result", "toolCallId", "call-rejected", "result", "已拒绝",
				"status", PendingToolCall.REJECTED, "outcome", "rejected", "executed", false), 3L);
		projector.recordFrame(frame("message_start", "kind", "text"), 4L);
		projector.recordFrame(frame("delta", "kind", "text", "text", "失败说明"), 5L);

		List<TranscriptEntry> entries = projector.terminalEntries(new UiRunProjector.TerminalEntryRequest(
				RunSnapshot.FAILED, "AI_RUN_FAILED", "失败", false, "问", 10L, 11L));

		assertThat(entries).extracting(TranscriptEntry::entryId).containsExactly(
				RUN_ID + ":user", RUN_ID + ":assistant:call-rejected", RUN_ID + ":tool:call-rejected",
				RUN_ID + ":assistant:text-5");
		TranscriptEntry tool = entries.get(2);
		assertThat(tool.status()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(tool.outcome()).isEqualTo("rejected");
		TranscriptEntry text = entries.get(3);
		assertThat(text.errorCode()).isEqualTo("AI_RUN_FAILED");
		assertThat(text.outcome()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void terminalEntryIdsStayStableAndDoNotDuplicateAcrossRereads() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("start", "sessionId", "session-1"), 1L);
		projector.recordFrame(frame("delta", "kind", "text", "text", "正文"), 2L);
		UiRunProjector.TerminalEntryRequest request = new UiRunProjector.TerminalEntryRequest(
				RunSnapshot.DONE, null, null, false, "问", 10L, 11L);

		List<TranscriptEntry> first = projector.terminalEntries(request);
		List<TranscriptEntry> second = projector.terminalEntries(request);

		assertThat(second).extracting(TranscriptEntry::entryId)
				.containsExactlyElementsOf(first.stream().map(TranscriptEntry::entryId).toList());
		assertThat(second).extracting(TranscriptEntry::text)
				.containsExactlyElementsOf(first.stream().map(TranscriptEntry::text).toList());
	}

	private static Map<String, Object> frame(String type, Object... pairs) {
		Map<String, Object> frame = new LinkedHashMap<>();
		frame.put("type", type);
		frame.put("atMs", 1000L);
		for (int i = 0; i + 1 < pairs.length; i += 2) {
			frame.put(String.valueOf(pairs[i]), pairs[i + 1]);
		}
		return frame;
	}

}
