package com.example.configmgr.ai.run;

import com.example.configmgr.ai.history.TranscriptEntry;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 系统拒绝/工具拒绝在统一投影上的唯一事实：工具条目只出现一次，assistant 状态与工具同源；
 * 旧归档候选归属（claimed/correction）用例随归档重建删除，不再保留旧实现兼容。
 */
class SystemRejectedTranscriptTest {

	private static final String RUN_ID = "run-system-rejected";

	@Test
	void rejectedToolIsProjectedOnceWithSameStateOnAssistantAndTool() {
		UiRunProjector projector = new UiRunProjector(RUN_ID);
		projector.recordFrame(frame("tool_start", "toolCallId", "call-1", "name", "start_import",
				"kind", PendingToolCall.KIND_CONFIRM, "args", "{\"target\":\"x\"}"), 1L);
		projector.recordFrame(frame("tool_result", "toolCallId", "call-1", "result", "系统拒绝",
				"status", PendingToolCall.REJECTED, "outcome", "rejected", "code", "AI_TOOL_REJECTED"), 2L);

		List<TranscriptEntry> entries = projector.terminalEntries(new UiRunProjector.TerminalEntryRequest(
				RunSnapshot.DONE, null, null, false, "问", 10L, 11L));

		assertThat(entries).filteredOn(entry -> "tool".equals(entry.kind())).hasSize(1);
		TranscriptEntry tool = entries.stream().filter(entry -> "tool".equals(entry.kind())).findFirst().orElseThrow();
		assertThat(tool.status()).isEqualTo(PendingToolCall.REJECTED);
		assertThat(tool.outcome()).isEqualTo("rejected");
		assertThat(tool.code()).isEqualTo("AI_TOOL_REJECTED");
		TranscriptEntry assistant = entries.stream()
				.filter(entry -> "assistant".equals(entry.kind()) && !entry.toolCalls().isEmpty())
				.findFirst().orElseThrow();
		assertThat(assistant.toolCallStates()).containsKey("call-1");
		assertThat(assistant.toolCallStates().get("call-1")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
				.containsEntry("status", PendingToolCall.REJECTED)
				.containsEntry("outcome", "rejected");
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
