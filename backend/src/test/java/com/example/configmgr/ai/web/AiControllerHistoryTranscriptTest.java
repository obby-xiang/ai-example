package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.context.ContextStateStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.resultview.ListTasksResultViewProvider;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B2：{@code /history} 的读点 —— transcript 读页优先且<b>只投影本页</b>；已提交压缩事实来自
 * {@link ContextStateStore}；读失败可见（503），不伪装成空历史。
 *
 * <h2>当前契约（与旧实现不同）</h2>
 * <ul>
 * <li>分页由 {@code readPage(sessionId, before, latest)} 承担（游标 {@code before} + 页大小
 * {@code latest}），控制器不再做 offset 切片，也不再回落 {@code chat:mem}；</li>
 * <li>压缩事件来自 {@code ContextStateStore#events}（不是 run 事件日志），按 {@code atMs,eventId}
 * 升序输出；</li>
 * <li>transcript 读异常 ⇒ 503（不得把"读不出来"当成"没有历史"）。</li>
 * </ul>
 */
class AiControllerHistoryTranscriptTest {

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ChatMemoryRepository chatMemoryRepository = mock(ChatMemoryRepository.class);

	private final SessionGate sessionGate = mock(SessionGate.class);

	private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

	private final RunStore runStore = mock(RunStore.class);

	private final AiAvailability availability = mock(AiAvailability.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final ContextStateStore contextStateStore = mock(ContextStateStore.class);

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@org.junit.jupiter.api.BeforeEach
	void bindIdentity() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private List<com.example.configmgr.ai.resultview.ToolResultViewProvider> resultViewProviders = List.of();

	private MockMvc mockMvc() {
		AiController controller = new AiController(this.availability, provider(), provider(), provider(),
				this.chatMemory, this.sessionGate, mock(ConfirmGate.class), this.runStore,
				mock(RunRegistry.class), mock(CancellationRegistry.class), this.redisAvailability,
				mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(controller, "transcript", this.transcript);
		ReflectionTestUtils.setField(controller, "contextStateStore", this.contextStateStore);
		ReflectionTestUtils.setField(controller, "resultViewProviders", this.resultViewProviders);
		return com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();
	}

	private void stubPage(List<TranscriptEntry> entries, long total, String nextCursor, boolean hasMore) {
		when(this.transcript.readPage(anyString(), any(), any())).thenReturn(new ConversationTranscriptStore.ReadPage(
				entries, total, 7L, nextCursor, hasMore, false));
	}

	@Test
	void transcriptFromProductionToolEntriesProjectsByAuthoritativeOutcome() throws Exception {
		PendingToolCall okCreate = transcriptTool("tool-ok-create", "create_task", ToolOutcome.OK, null,
				"任务 #41 已创建", 41L);
		TranscriptEntry okCreateEntry = productionToolEntry(okCreate);
		assertThat(okCreateEntry.outcome()).isEqualTo(ToolOutcome.OK.wire());
		stubPage(List.of(okCreateEntry), 1L, null, false);
		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData").value("任务 #41 已创建"))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].userTextCode").doesNotExist());

		PendingToolCall okNoop = transcriptTool("tool-ok-noop", "navigate_to", ToolOutcome.OK,
				"UI_ALREADY_ON_PAGE", "已打开任务 #7", null);
		TranscriptEntry okNoopEntry = productionToolEntry(okNoop);
		assertThat(okNoopEntry.outcome()).isEqualTo(ToolOutcome.OK.wire());
		stubPage(List.of(okNoopEntry), 1L, null, false);
		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData").value("已打开任务 #7"))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].userTextCode").doesNotExist());

		PendingToolCall failed = transcriptTool("tool-failed", "start_export", ToolOutcome.FAILED,
				"FUTURE_CODE", "FUTURE_CODE：raw internal detail", null);
		TranscriptEntry failedEntry = productionToolEntry(failed);
		assertThat(failedEntry.outcome()).isEqualTo(ToolOutcome.FAILED.wire());
		stubPage(List.of(failedEntry), 1L, null, false);
		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData")
						.value("本次操作未完成，请稍后重试或联系管理员。"))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].userTextCode")
						.value("TOOL_FAILED_GENERIC"));

		PendingToolCall unknown = transcriptTool("tool-unknown", "run_job", ToolOutcome.UNKNOWN,
				"UI_BUDGET_EXHAUSTED", "UI_BUDGET_EXHAUSTED：已滚动/高亮后预算耗尽", null);
		TranscriptEntry unknownEntry = productionToolEntry(unknown);
		assertThat(unknownEntry.outcome()).isEqualTo(ToolOutcome.UNKNOWN.wire());
		stubPage(List.of(unknownEntry), 1L, null, false);
		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData")
						.value(org.hamcrest.Matchers.containsString("结果尚未确认")))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData")
						.value(org.hamcrest.Matchers.containsString("先核对")))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].userTextCode")
						.value("TOOL_RESULT_UNCERTAIN"));

		PendingToolCall timeout = transcriptTool("tool-timeout", "run_job", ToolOutcome.TIMEOUT,
				ToolOutcome.CODE_TOOL_TIMEOUT, "TIMEOUT：raw", null);
		TranscriptEntry timeoutEntry = productionToolEntry(timeout);
		assertThat(timeoutEntry.outcome()).isEqualTo(ToolOutcome.TIMEOUT.wire());
		stubPage(List.of(timeoutEntry), 1L, null, false);
		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData")
						.value(org.hamcrest.Matchers.containsString("结果尚未确认")))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].userTextCode")
						.value("TOOL_TIMEOUT"));

		TranscriptEntry missingOutcome = TranscriptEntries.tool("run-a", 1L, 10L, "tool-missing",
				"navigate_to", "BACKEND", "EXECUTED", "已打开任务 #7");
		stubPage(List.of(missingOutcome), 1L, null, false);
		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData")
						.value(org.hamcrest.Matchers.containsString("结果尚未确认")))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].userTextCode")
						.value("TOOL_RESULT_UNCERTAIN"));
	}

	private static PendingToolCall transcriptTool(String toolCallId, String name, ToolOutcome outcome, String code,
	                                              String result, Long taskId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setExecuted(true);
		pending.setOutcome(outcome.wire());
		pending.setCode(code);
		pending.setResultText(result);
		pending.setCreatedTaskId(taskId);
		return pending;
	}

	private static TranscriptEntry productionToolEntry(PendingToolCall pending) {
		ToolResponseMessage response = ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse(pending.getToolCallId(), pending.getName(),
						pending.getResultText())))
				.build();
		List<TranscriptEntry> entries = TranscriptEntries.fromRunTerminal(List.of(response),
				Map.of(pending.getToolCallId(), pending), "run-a", 1L, true,
				Map.of(pending.getToolCallId(), "EXECUTED"), id -> true);
		assertThat(entries).hasSize(1);
		return entries.getFirst();
	}

	@Test
	void readsTranscriptPageNotWorkingMemory() throws Exception {
		stubPage(List.of(TranscriptEntries.user("run-a", 1L, 10L, "原话"),
				TranscriptEntries.assistant("run-a", 1L, 20L, "原文回答", null, null)), 2L, null, false);
		when(this.chatMemory.get("1001")).thenReturn(List.of(
				new org.springframework.ai.chat.messages.UserMessage("被压缩后的摘要")));

		mockMvc().perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[0].type").value("USER"))
			.andExpect(jsonPath("$.data.messages[0].text").value("原话"))
			.andExpect(jsonPath("$.data.messages[0].runId").value("run-a"))
			.andExpect(jsonPath("$.data.messages[1].text").value("原文回答"))
			// total/revision 是 Java long → 线上十进制字符串；必须同时钉类型与字面值，
			// 不能只写 .value(2)/.value(7)：MockMvc 在类型不匹配时会按期望类型重新求值，
			// 把线上的 "7" 重映射成数字 7 而“假绿”。
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("2"))
			.andExpect(jsonPath("$.data.revision").isString())
			.andExpect(jsonPath("$.data.revision").value("7"))
			.andExpect(jsonPath("$.data.feedbacks").doesNotExist());
	}

	@Test
	void historyReasoningSegmentsExposeTheirRecordedFrameTimestamps() throws Exception {
		TranscriptEntry.SegmentView reasoning = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
				.readerFor(TranscriptEntry.SegmentView.class)
				.without(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
				.readValue("{\"kind\":\"reasoning\",\"text\":\"历史思考\",\"seq\":2,"
						+ "\"startedAt\":\"1000\",\"endedAt\":\"3000\",\"lastFrameAt\":\"2500\"}");
		TranscriptEntry assistant = TranscriptEntries.assistant("run-a", 1L, 20L, "正文", null, null)
				.withSegments(List.of(reasoning));
		stubPage(List.of(assistant), 1L, null, false);

		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				// startedAt/endedAt/lastFrameAt 是 Long（线上十进制字符串），同样必须钉住类型
				.andExpect(jsonPath("$.data.messages[0].segments[0].startedAt").isString())
				.andExpect(jsonPath("$.data.messages[0].segments[0].startedAt").value("1000"))
				.andExpect(jsonPath("$.data.messages[0].segments[0].endedAt").isString())
				.andExpect(jsonPath("$.data.messages[0].segments[0].endedAt").value("3000"))
				.andExpect(jsonPath("$.data.messages[0].segments[0].lastFrameAt").isString())
				.andExpect(jsonPath("$.data.messages[0].segments[0].lastFrameAt").value("2500"));
	}

	@Test
	void transcriptToolEntriesExposeToolCallsAndResponses() throws Exception {
		TranscriptEntry toolEntry = productionToolEntry(transcriptTool("c-1", "list_tasks", ToolOutcome.OK, null,
				"工具原文", null));
		stubPage(List.of(TranscriptEntries.user("run-a", 1L, 10L, "问题"),
				TranscriptEntries.assistant("run-a", 1L, 20L, "",
						List.of(new TranscriptEntry.ToolCallView("c-1", "function", "list_tasks", "{}")),
						Map.of("c-1", Map.of("status", "EXECUTED", "kind", "BACKEND"))),
				toolEntry),
				3L, null, false);

		mockMvc().perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].type").value("ASSISTANT"))
			.andExpect(jsonPath("$.data.messages[1].toolCalls[0].id").value("c-1"))
			.andExpect(jsonPath("$.data.messages[1].toolCallStates.c-1.status").value("EXECUTED"))
			.andExpect(jsonPath("$.data.messages[2].type").value("TOOL"))
			.andExpect(jsonPath("$.data.messages[2].toolResponses[0].id").value("c-1"))
			.andExpect(jsonPath("$.data.messages[2].toolResponses[0].responseData").value("工具原文"));
	}

	@Test
	void transcriptToolEntriesKeepTruncationAndUserTextCode() throws Exception {
		TranscriptEntry truncatedTool = new TranscriptEntry("run-a:tool:c-1", "tool", "run-a", 1L, 30L,
				null, null, null, null, null, null,
				"c-1", "list_tasks", "BACKEND", "SKIPPED",
				"未执行：本轮工具调用步数已达上限",
				com.example.configmgr.common.ErrorCodes.TOOL_STEP_LIMIT,
				true, com.example.configmgr.ai.tool.TruncationContract.STRATEGY_HEAD, 900, 100,
				null, null, com.example.configmgr.ai.tool.ToolOutcome.SKIPPED.wire(), null, null, null);
		stubPage(List.of(truncatedTool), 1L, null, false);

		mockMvc().perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[0].toolResponses[0].userTextCode")
				.value(com.example.configmgr.common.ErrorCodes.TOOL_STEP_LIMIT))
			.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData")
				.value("本轮工具调用次数已用完，这一步没有执行；AI 会用已有信息继续回答。"))
			.andExpect(jsonPath("$.data.messages[0].toolResponses[0].truncated").value(true))
			.andExpect(jsonPath("$.data.messages[0].toolResponses[0].noticeCode").value("model_view_truncated"))
			.andExpect(jsonPath("$.data.messages[0].toolResponses[0].originalChars").value(900))
			.andExpect(jsonPath("$.data.messages[0].toolResponses[0].returnedChars").value(100));
	}

	@Test
	void transcriptSuccessfulListTasksReturnsHistoricalResultViewWithoutCurrentDatabase() throws Exception {
		Task today = new Task();
		today.setId(99L);
		today.setType(Task.TaskType.EXPORT);
		today.setTitle("今天的标题");
		today.setCurrentStep("EXPORT");
		today.setStatus(Task.TaskStatus.ACTIVE);
		TaskService taskService = mock(TaskService.class);
		when(taskService.findAll()).thenReturn(List.of(today));
		this.resultViewProviders = List.of(new ListTasksResultViewProvider(taskService, new AiProperties()));
		String historicalText = "（共 2 条，本次返回 2 条）\n"
				+ "- #7 [EXPORT] 当时的标题 步骤:EXPORT 状态:ACTIVE\n"
				+ "- #8 [IMPORT] 另一条 步骤:SELECT_DEFS 状态:ACTIVE";
		TranscriptEntry entry = productionToolEntry(transcriptTool("tool-list-ok", "list_tasks", ToolOutcome.OK,
				null, historicalText, null));
		stubPage(List.of(entry), 1L, null, false);

		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView.kind").value("table"))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView.id").value("rv-tool-list-ok"))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView.data.inline.rows[0].id").isString())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView.data.inline.rows[0].id").value("7"))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView.data.inline.rows[0].title")
						.value("当时的标题"))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView.data.inline.rows[1].id").isString())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView.data.inline.rows[1].id").value("8"));

		verify(taskService, never()).findAll();
	}

	@Test
	void transcriptNonSuccessfulListTasksDoesNotProduceResultView() throws Exception {
		TaskService taskService = mock(TaskService.class);
		this.resultViewProviders = List.of(new ListTasksResultViewProvider(taskService, new AiProperties()));
		String historicalText = "- #7 [EXPORT] 当时的标题 步骤:EXPORT 状态:ACTIVE";
		for (ToolOutcome outcome : List.of(ToolOutcome.FAILED, ToolOutcome.CANCELLED, ToolOutcome.UNKNOWN)) {
			TranscriptEntry entry = productionToolEntry(transcriptTool("tool-list-" + outcome.wire(), "list_tasks",
					outcome, null, historicalText, null));
			stubPage(List.of(entry), 1L, null, false);

			mockMvc().perform(get("/api/ai/history/1001"))
					.andExpect(status().isOk())
					.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView").doesNotExist());
		}

		verify(taskService, never()).findAll();
	}

	@Test
	void transcriptUnparseableOkListTasksFallsBackToRawTextWithoutResultView() throws Exception {
		TaskService taskService = mock(TaskService.class);
		this.resultViewProviders = List.of(new ListTasksResultViewProvider(taskService, new AiProperties()));
		String rawText = "- #7 [IMPORT] 旧形态只有三列";
		TranscriptEntry entry = productionToolEntry(transcriptTool("tool-list-bad", "list_tasks", ToolOutcome.OK,
				null, rawText, null));
		stubPage(List.of(entry), 1L, null, false);

		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData").value(rawText))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView").doesNotExist());

		verify(taskService, never()).findAll();
	}

	@Test
	void transcriptCanSupportFailureFallsBackToRawTextWithoutResultView() throws Exception {
		this.resultViewProviders = List.of(new com.example.configmgr.ai.resultview.ToolResultViewProvider() {
			@Override
			public boolean canSupport(String toolName) {
				throw new IllegalStateException("canSupport broken");
			}

			@Override
			public com.example.configmgr.ai.resultview.ResultView build(String toolCallId, String toolName,
					String resultText) {
				return null;
			}
		});
		String rawText = "（共 2 条，本次返回 2 条）\n"
				+ "- #7 [EXPORT] 当时的标题 步骤:EXPORT 状态:ACTIVE\n"
				+ "- #8 [IMPORT] 另一条 步骤:SELECT_DEFS 状态:ACTIVE";
		TranscriptEntry entry = productionToolEntry(transcriptTool("tool-list-broken", "list_tasks", ToolOutcome.OK,
				null, rawText, null));
		stubPage(List.of(entry), 1L, null, false);

		mockMvc().perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].responseData").value(rawText))
				.andExpect(jsonPath("$.data.messages[0].toolResponses[0].resultView").doesNotExist());
	}

	/** 分页由读页口承担：只投影本页，resultView provider 只被调用本页次数。 */
	@Test
	void onlyTheRequestedPageIsProjected() throws Exception {
		stubPage(List.of(productionToolEntry(transcriptTool("c-19", "list_tasks", ToolOutcome.OK, null, "[]",
				null))), 20L, "c-19", true);
		java.util.concurrent.atomic.AtomicInteger builds = new java.util.concurrent.atomic.AtomicInteger();
		this.resultViewProviders = List.of(new com.example.configmgr.ai.resultview.ToolResultViewProvider() {
			@Override
			public boolean canSupport(String toolName) {
				return "list_tasks".equals(toolName);
			}

			@Override
			public com.example.configmgr.ai.resultview.ResultView build(String toolCallId, String toolName,
					String resultText) {
				builds.incrementAndGet();
				return null;
			}
		});

		mockMvc().perform(get("/api/ai/history/1001").param("before", "19").param("latest", "1"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("20"))
			.andExpect(jsonPath("$.data.count").value(1))
			.andExpect(jsonPath("$.data.hasMore").value(true))
			.andExpect(jsonPath("$.data.nextCursor").value("c-19"));

		org.assertj.core.api.Assertions.assertThat(builds.get())
			.as("只投影本页（1 条），不得为 20 条全量构造 resultView").isEqualTo(1);
	}

	/** 空 transcript ⇒ 空历史（不再回落 chat:mem）。 */
	@Test
	void emptyTranscriptReturnsEmptyHistoryWithoutMemoryFallback() throws Exception {
		when(this.transcript.readPage(anyString(), any(), any()))
			.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
		when(this.chatMemory.get("1001")).thenReturn(List.of(
				new org.springframework.ai.chat.messages.UserMessage("旧会话")));

		mockMvc().perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.count").value(0))
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("0"))
			.andExpect(jsonPath("$.data.messages").isEmpty());
	}

	@Test
	void historyReturnsCompactionEventsInOrder() throws Exception {
		stubPage(List.of(TranscriptEntries.user("run-a", 1L, 10L, "q")), 1L, null, false);
		when(this.contextStateStore.events("1001")).thenReturn(List.of(
				Map.of("eventId", "r:c2", "runId", "r", "atMs", 200L, "anchorToolCallId", "c-2"),
				Map.of("eventId", "r:c1", "runId", "r", "atMs", 100L, "anchorToolCallId", "c-1")));

		mockMvc().perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.events[0].eventId").value("r:c1"))
			.andExpect(jsonPath("$.data.events[0].anchorToolCallId").value("c-1"))
			.andExpect(jsonPath("$.data.events[1].eventId").value("r:c2"));
	}

	@Test
	void transcriptReadFailureIsVisibleNotFakeEmpty() throws Exception {
		when(this.transcript.readPage(anyString(), any(), any()))
			.thenThrow(new IllegalStateException("Redis 不可用"));

		mockMvc().perform(get("/api/ai/history/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").exists());
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
