package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 第二发现面：due 缺失但 run 索引里仍有终态 outbox 时，startup 仍会 relay 并完成
 * current 清理/outbox 删除，且绝不调用 resume 驱动模型。
 */
class StartupRunIndexOutboxFallbackTest {

	private static final String RUN_ID = "run-index-outbox";

	@Test
	void startupRelaysOutboxFromRunIndexWhenDueIsMissing() throws Exception {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			RunStore store = mock(RunStore.class);
			ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);
			TerminalOutboxRelay relay = new TerminalOutboxRelay(store, transcript);
			TerminalOutbox outbox = new TerminalOutbox(RUN_ID, "session-index", 1L, 101L, 0L, RunSnapshot.DONE,
					3L, List.of(TranscriptEntries.user(RUN_ID, 1L, 1L, "问")), false, 1L);
			when(store.readTerminalOutbox(RUN_ID)).thenReturn(new RunStore.TerminalOutboxState(
					outbox, TerminalOutbox.PENDING, 0L));
			when(transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
					.thenReturn(new ConversationTranscriptStore.ReadPage(outbox.entries(), 1L, 1L, null, false, false));
			when(store.markTerminalOutboxHistoryWritten(RUN_ID)).thenReturn(true);
			when(store.clearSessionCurrentStrict("session-index", RUN_ID)).thenReturn(true);
			when(store.deleteTerminalOutbox(RUN_ID, 0L)).thenReturn(true);

			ResumeService resume = mock(ResumeService.class);
			when(resume.listTerminalOutboxRunsFromRunIndex(0L, StartupResumeRunner.RUN_INDEX_PAGE_SIZE))
					.thenReturn(List.of(runItem()));
			when(resume.relayTerminalOutbox(RUN_ID)).thenAnswer(invocation -> relay.relay(RUN_ID).historyComplete());
			StartupResumeRunner runner = new StartupResumeRunner(resume, store, new AiProperties(),
					mock(AiAvailability.class));
			List<Map<String, Object>> candidates = new ArrayList<>();

			ReflectionTestUtils.invokeMethod(runner, "appendRunIndexOutboxCandidates", "identity:1:101", candidates);

			assertThat(candidates).extracting(item -> item.get("runId")).containsExactly(RUN_ID);
			Object result = pipelineResult();
			ReflectionTestUtils.invokeMethod(runner, "processTerminalOutbox", RUN_ID, RunSnapshot.DONE,
					1L, 101L, budget(), result);

			verify(resume).relayTerminalOutbox(RUN_ID);
			verify(store).clearSessionCurrentStrict("session-index", RUN_ID);
			verify(store).deleteTerminalOutbox(RUN_ID, 0L);
			verify(resume, never()).resume(anyString(), anyBoolean());
			assertThat((List<?>) result.getClass().getDeclaredMethod("resumed").invoke(result)).hasSize(1);
		}
	}

	@Test
	void mixedCandidatesKeepDueCursorFromDuePageOnly() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			ResumeService resume = mock(ResumeService.class);
			when(resume.listTerminalOutboxRunsFromRunIndex(0L, StartupResumeRunner.RUN_INDEX_PAGE_SIZE))
					.thenReturn(List.of(runItem("run-index-only")));
			StartupResumeRunner runner = new StartupResumeRunner(resume, mock(RunStore.class), new AiProperties(),
					mock(AiAvailability.class));
			Map<String, Object> due = new LinkedHashMap<>();
			due.put("runId", "run-due");
			due.put("dueAtMs", 123L);
			List<Map<String, Object>> candidates = new ArrayList<>();
			candidates.add(due);

			Object cursor = ReflectionTestUtils.invokeMethod(runner, "appendRunIndexOutboxCandidates",
					"identity:1:101", candidates);

			assertThat(candidates).extracting(item -> item.get("runId"))
					.containsExactly("run-due", "run-index-only");
			assertThat((Long) ReflectionTestUtils.invokeMethod(cursor, "dueAtMs"))
					.as("run-index 候选不得把 due 游标退化为 0").isEqualTo(123L);
		}
	}

	@Test
	void runIndexSecondFaceUsesOneBoundedPageAndWrapsAtPageEnd() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			ResumeService resume = mock(ResumeService.class);
			List<Map<String, Object>> fullPage = new ArrayList<>();
			for (int i = 0; i < StartupResumeRunner.RUN_INDEX_PAGE_SIZE; i++) {
				fullPage.add(runItem("run-page-" + i));
			}
			when(resume.listTerminalOutboxRunsFromRunIndex(0L, StartupResumeRunner.RUN_INDEX_PAGE_SIZE))
					.thenReturn(fullPage);
			when(resume.listTerminalOutboxRunsFromRunIndex((long) StartupResumeRunner.RUN_INDEX_PAGE_SIZE,
					StartupResumeRunner.RUN_INDEX_PAGE_SIZE)).thenReturn(List.of(runItem("tail")));
			StartupResumeRunner runner = new StartupResumeRunner(resume, mock(RunStore.class), new AiProperties(),
					mock(AiAvailability.class));
			List<Map<String, Object>> candidates = new ArrayList<>();

			ReflectionTestUtils.invokeMethod(runner, "appendRunIndexOutboxCandidates", "identity:1:101", candidates);

			assertThat(candidates).hasSize(StartupResumeRunner.RUN_INDEX_PAGE_SIZE);
			Map<?, ?> offsets = (Map<?, ?>) ReflectionTestUtils.getField(runner, "runIndexOffsets");
			assertThat((Long) offsets.get("identity:1:101"))
					.isEqualTo((long) StartupResumeRunner.RUN_INDEX_PAGE_SIZE);

			candidates.clear();
			ReflectionTestUtils.invokeMethod(runner, "appendRunIndexOutboxCandidates", "identity:1:101", candidates);

			assertThat(candidates).hasSize(1);
			assertThat((Long) offsets.get("identity:1:101"))
					.as("页尾不足一页 ⇒ 回绕到 0，不无界累加").isZero();
		}
	}

	private static Map<String, Object> runItem(String runId) {
		Map<String, Object> item = runItem();
		item.put("runId", runId);
		return item;
	}

	private static Map<String, Object> runItem() {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("runId", RUN_ID);
		item.put("tenantId", 1L);
		item.put("userId", 101L);
		item.put("status", RunSnapshot.DONE);
		item.put("outboxPending", true);
		return item;
	}

	private static Object budget() throws Exception {
		Class<?> type = Class.forName("com.example.configmgr.ai.run.StartupResumeRunner$PipelineBudget");
		var constructor = type.getDeclaredConstructor(int.class, int.class, long.class);
		constructor.setAccessible(true);
		return constructor.newInstance(10, 10, 180_000L);
	}

	private static Object pipelineResult() throws Exception {
		Class<?> type = Class.forName("com.example.configmgr.ai.run.StartupResumeRunner$PipelineResult");
		var constructor = type.getDeclaredConstructor(List.class, List.class, List.class, List.class);
		constructor.setAccessible(true);
		return constructor.newInstance(new ArrayList<>(), new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
	}

}
