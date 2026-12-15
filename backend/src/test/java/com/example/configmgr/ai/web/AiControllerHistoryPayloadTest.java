package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.history.SyntheticMessages;
import com.example.configmgr.ai.resultview.ListTasksResultViewProvider;
import com.example.configmgr.ai.run.AppendResult;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ConversationDelta;
import com.example.configmgr.ai.run.ConversationEventCandidate;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.ConversationSnapshotProjector;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunExecutionContext;
import com.example.configmgr.ai.run.RunIds;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R-144 B-1：{@code GET /api/ai/history/{sessionId}} 的载荷断言（此前零覆盖）。
 *
 * <p>载荷面一律用 {@link ChatMemory} 桩（T5 裁决：history 读的是 ChatMemory，不是 RunStore），
 * 构造模板照抄 {@link AiControllerHistoryDeleteTest}（固定参数表 {@code new AiController(...)}，
 * 不动构造器签名）。断言面四条：
 * <ol>
 * <li>ASSISTANT 条目带 {@code toolCallStates}，逐 {@code toolCallId} 各读其态（一轮多工具、状态各异）；</li>
 * <li>{@code kind} 随同通道透出；</li>
 * <li>旧载荷（metadata 无该键）⇒ 后端不产 {@code toolCallStates} 字段；</li>
 * <li>既有五字段（type/text/toolCalls/toolResponses/timestamp）逐字未变；</li>
 * <li>AR-12：assistant 已有 {@code metadata.reasoningContent} 以 additive 键透出，且不产计时字段；
 * synthetic 条目（压缩摘要/收尾）不透出该键与任何内部 metadata。</li>
 * </ol>
 */
class AiControllerHistoryPayloadTest {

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

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ChatMemoryRepository chatMemoryRepository = mock(ChatMemoryRepository.class);

	private static final String TRANSCRIPT_RUN = "run-history-payload";

	private static final String LIVE_USER_TEXT_RUN = TestRunIds.of("s-history-payload", "user-text-code");

	private static final String LIVE_CREATE_TASK_RUN = TestRunIds.of("s-history-payload", "create-task-user-text");

	private static final long TRANSCRIPT_AT_MS = 1_700_000_000_000L;

	/** B1 事实存储：/history 的唯一读源；每个用例按消息序列 seed。 */
	private final com.example.configmgr.ai.run.B1TestFactStore facts =
			new com.example.configmgr.ai.run.B1TestFactStore();

	private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

	private final RunStore runStore = mock(RunStore.class);

	private final AiAvailability availability = mock(AiAvailability.class);

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller(this.availability)).build();

	@Test
	void assistantToolCallStatesAreExposedPerToolCallId() throws Exception {
		AssistantMessage assistant = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(
					new AssistantMessage.ToolCall("tc-1", "function", "start_publish", "{}"),
					new AssistantMessage.ToolCall("tc-2", "function", "download_export_files", "{}")))
			.properties(Map.of("toolCallStates", Map.of(
					"tc-1", Map.of("status", "EXECUTED", "kind", "CONFIRM"),
					"tc-2", Map.of("status", "BLOCKED", "kind", "FRONTEND"))))
			.build();
		seedB1(List.of(assistant));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[0].type").value("ASSISTANT"))
			.andExpect(jsonPath("$.data.messages[0].toolCallStates.tc-1.status").value("EXECUTED"))
			.andExpect(jsonPath("$.data.messages[0].toolCallStates.tc-1.kind").value("CONFIRM"))
			.andExpect(jsonPath("$.data.messages[0].toolCallStates.tc-2.status").value("BLOCKED"))
			.andExpect(jsonPath("$.data.messages[0].toolCallStates.tc-2.kind").value("FRONTEND"));
	}

	@Test
	void oldPayloadWithoutToolCallStatesProducesNoField() throws Exception {
		AssistantMessage assistant = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("tc-1", "function", "start_publish", "{}")))
			.properties(Map.of("timestamp", "2026-10-12T00:00:00Z"))
			.build();
		seedB1(List.of(assistant));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[0].toolCallStates").doesNotExist())
			.andExpect(jsonPath("$.data.messages[0].type").value("ASSISTANT"))
			.andExpect(jsonPath("$.data.messages[0].text").value(""))
			.andExpect(jsonPath("$.data.messages[0].toolCalls[0].id").value("tc-1"));
	}

	/**
	 * AR-12（只写不跑）：历史 assistant 已有的 {@code metadata.reasoningContent} 原样透出；
	 * 只读展示，不透出计时（即使 metadata 里恰好有 {@code startedAt/endedAt} 也不下发）。
	 */
	@Test
	void assistantReasoningContentIsAdditiveWithoutTimingFields() throws Exception {
		AssistantMessage assistant = AssistantMessage.builder()
			.content("答复正文")
			.properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "先看任务再决定",
					"startedAt", 1_000L, "endedAt", 2_000L))
			.build();
		seedB1(List.of(assistant));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[0].reasoningContent").value("先看任务再决定"))
			.andExpect(jsonPath("$.data.messages[0].startedAt").doesNotExist())
			.andExpect(jsonPath("$.data.messages[0].endedAt").doesNotExist());
	}

	/**
	 * 移除数据库完整历史（Task 1）：{@code GET /api/ai/history/{sessionId}/messages} 不再有处理器
	 * （404）。记忆窗口端点 {@code GET /api/ai/history/{sessionId}} 保持原契约，由本类其余用例覆盖。
	 */
	@Test
	void databaseFullHistoryEndpointIsRemoved() throws Exception {
		this.mockMvc.perform(get("/api/ai/history/1001/messages"))
			.andExpect(status().isNotFound());
	}

	/**
	 * 截断专项：旧 {@code /history}（记忆窗口）以 additive 可选 {@code truncated} 字段回显
	 * {@code finish_reason=length} 的持久标记；未截断/其他角色不产该键（"没说" ≠ "没截断"）。
	 */
	@Test
	void truncatedAssistantExposesAdditiveFlagOnOldHistoryEndpoint() throws Exception {
		AssistantMessage truncated = AssistantMessage.builder()
			.content("被截断的回答")
			.properties(Map.of(ResilientChatService.TRUNCATED_KEY, true))
			.build();
		AssistantMessage complete = AssistantMessage.builder().content("完整回答").build();
		UserMessage user = new UserMessage("问题");
		seedB1(List.of(user, truncated, complete));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[0].truncated").doesNotExist())
			.andExpect(jsonPath("$.data.messages[1].type").value("ASSISTANT"))
			.andExpect(jsonPath("$.data.messages[1].truncated").value(true))
			.andExpect(jsonPath("$.data.messages[1].stopped").doesNotExist())
			.andExpect(jsonPath("$.data.messages[2].truncated").doesNotExist());
	}

	/**
	 * C2：一轮完成后记忆里 {@code role:tool} 的 {@code responseData} 是统一信封 JSON（模型侧形态），
	 * 但 {@code /history} 是回显通道 —— 必须解包成 {@code message} 原文，不能把整段 JSON 甩给前端。
	 */
	@Test
	void envelopeResponseDataIsUnwrappedToPlainMessageInHistory() throws Exception {
		String envelopeJson = com.example.configmgr.ai.tool.ToolResultEnvelope
			.ok("导入作业已启动（作业 #4242）", "{\"taskId\":7}").toJson();
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "start_import", envelopeJson)))
			.build();
		seedB1(List.of(toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].type").value("TOOL"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].id").value("tc-1"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].name").value("start_import"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData")
				.value("导入作业已启动（作业 #4242）"));
	}

	@Test
	void userTextCodeMatchesAcrossLiveToolResultAndHistory() throws Exception {
		String code = com.example.configmgr.common.ErrorCodes.TOOL_STEP_LIMIT;
		LiveArchive live = liveArchive(LIVE_USER_TEXT_RUN);
		SseChatEmitter out = live.out();
		com.example.configmgr.ai.run.PendingToolCall pending = new com.example.configmgr.ai.run.PendingToolCall();
		pending.setToolCallId("tc-user-text");
		pending.setName("list_tasks");
		pending.setKind(com.example.configmgr.ai.run.PendingToolCall.KIND_BACKEND);
		pending.setStatus(com.example.configmgr.ai.run.PendingToolCall.SKIPPED);
		pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.SKIPPED.wire());
		pending.setCode(code);

		out.toolResult(pending, false, "内部排障原文");

		ConversationEventCandidate toolResult = live.archived().get(0);
		org.assertj.core.api.Assertions.assertThat(toolResult.kind()).isEqualTo("tool_result");
		Map<String, Object> frame = toolResult.payload();
		org.assertj.core.api.Assertions.assertThat(frame)
				.containsEntry("code", code)
				.containsEntry("userTextCode", code);
		org.assertj.core.api.Assertions.assertThat(String.valueOf(frame.get("result")))
				.contains("这一步没有执行").doesNotContain("内部排障原文");

		pending.setKind(com.example.configmgr.ai.run.PendingToolCall.KIND_FRONTEND);
		out.frontendToolResult(pending, "内部排障原文");
		ConversationEventCandidate frontendResult = live.archived().get(1);
		org.assertj.core.api.Assertions.assertThat(frontendResult.kind()).isEqualTo("frontend_tool_result");
		Map<String, Object> frontendFrame = frontendResult.payload();
		org.assertj.core.api.Assertions.assertThat(frontendFrame)
				.containsEntry("code", code)
				.containsEntry("userTextCode", code);
		org.assertj.core.api.Assertions.assertThat(String.valueOf(frontendFrame.get("result")))
				.contains("这一步没有执行").doesNotContain("内部排障原文");

		String envelopeJson = com.example.configmgr.ai.tool.ToolResultEnvelope
				.failed(code, "内部排障原文", "{}").toJson();
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse("tc-user-text", "list_tasks", envelopeJson)))
				.build();
		seedB1(List.of(toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].userTextCode").value(code))
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData")
						.value(org.hamcrest.Matchers.containsString("这一步没有执行")))
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].locale").doesNotExist());
	}

	@Test
	void createTaskUserTextUsesStructuredFactsAcrossLiveAndHistory() throws Exception {
		LiveArchive live = liveArchive(LIVE_CREATE_TASK_RUN);
		SseChatEmitter out = live.out();

		assertCreateTaskLiveFrame(live.archived(), out, "created", 41L, "已创建导出任务 #999", true,
				"CREATE_TASK_SUCCESS", "任务 #41 已创建");
		assertCreateTaskLiveFrame(live.archived(), out, "reused", 42L, "本次复用任务 #998", true,
				"CREATE_TASK_SUCCESS", "任务 #42 已创建");
		assertCreateTaskLiveFrame(live.archived(), out, "create-only", 43L, "Task #997 created without opening the wizard", false,
				"CREATE_TASK_CREATE_ONLY", "任务 #43 已创建");

		String modelText = "Task #996 was created without opening the wizard";
		com.example.configmgr.ai.tool.ToolResultEnvelope envelope = new com.example.configmgr.ai.tool.ToolResultEnvelope(
				true, null, "ok", false, Map.of("taskId", "43", "openWizard", false), null, modelText,
				false, null, modelText.length(), modelText.length(), null);
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse("tc-create-only", "create_task", envelope.toJson())))
				.build();
		seedB1(List.of(toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].userTextCode").doesNotExist())
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData")
						.value("Task #996 was created without opening the wizard"));
	}

	@Test
	void historyToolProjectionIsOutcomeAwareForSuccessAndUnknown() throws Exception {
		com.example.configmgr.ai.tool.ToolResultEnvelope ok =
				new com.example.configmgr.ai.tool.ToolResultEnvelope(true, "UI_ALREADY_ON_PAGE", "ok", false,
						Map.of(), null, "已打开任务 #7", false, null, 0, 0, null);
		ToolResponseMessage okMessage = ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse("call-ok", "navigate_to", ok.toJson())))
				.build();
		seedB1(List.of(okMessage));

		this.mockMvc.perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData").value("已打开任务 #7"))
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].userTextCode").doesNotExist());

		com.example.configmgr.ai.tool.ToolResultEnvelope unknown =
				new com.example.configmgr.ai.tool.ToolResultEnvelope(false, "UI_BUDGET_EXHAUSTED", "unknown", false,
						Map.of(), null, "UI_BUDGET_EXHAUSTED：已滚动/高亮后预算耗尽，不要重复执行。", false, null, 0, 0, null);
		ToolResponseMessage unknownMessage = ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse("call-unknown", "run_job", unknown.toJson())))
				.build();
		seedB1(List.of(unknownMessage));

		this.mockMvc.perform(get("/api/ai/history/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData")
						.value(org.hamcrest.Matchers.containsString("结果尚未确认")))
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData")
						.value(org.hamcrest.Matchers.containsString("先核对")))
				.andExpect(jsonPath("$.data.messages[1].toolResponses[0].userTextCode")
						.value("TOOL_RESULT_UNCERTAIN"));
	}

	private static void assertCreateTaskLiveFrame(
			List<ConversationEventCandidate> archived,
			SseChatEmitter out, String callId, long taskId, String modelText,
			boolean openWizard, String expectedCode, String expectedText) {
		com.example.configmgr.ai.run.PendingToolCall pending = new com.example.configmgr.ai.run.PendingToolCall();
		pending.setToolCallId(callId);
		pending.setName("create_task");
		pending.setKind(com.example.configmgr.ai.run.PendingToolCall.KIND_BACKEND);
		pending.setStatus(com.example.configmgr.ai.run.PendingToolCall.EXECUTED);
		pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());
		pending.setArguments("{\"type\":\"EXPORT\",\"openWizard\":" + openWizard + "}");
		pending.setCreatedTaskId(taskId);

		out.toolResult(pending, false, modelText);

		Map<String, Object> frame = archived.getLast().payload();
		org.assertj.core.api.Assertions.assertThat(frame).containsEntry("userTextCode", expectedCode);
		org.assertj.core.api.Assertions.assertThat(frame.get("result")).isEqualTo(expectedText);
		org.assertj.core.api.Assertions.assertThat(frame.get("target"))
				.asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
				.containsEntry("taskId", String.valueOf(taskId))
				.doesNotContainKey("jobId");
	}

	private static LiveArchive liveArchive(String runId) {
		InMemoryRunStore frameStore = new InMemoryRunStore();
		ConversationEventStore conversationEvents = mock(ConversationEventStore.class);
		ConversationSnapshotProjector conversationProjector = mock(ConversationSnapshotProjector.class);
		List<ConversationEventCandidate> archived = new ArrayList<>();
		String conversationId = RunIds.conversationIdOf(runId);
		frameStore.seedHeldRunEpoch(runId, 1L);
		frameStore.registerExecutionContext(new RunExecutionContext(conversationId, runId, "turn-history-payload",
				new ClaimToken("owner-history-payload", 1L, Instant.now().plusSeconds(300))));
		ConversationViewSnapshot base = new ConversationViewSnapshot(conversationId, 12L, 5L, runId,
				RunSnapshot.RUNNING, List.of(), List.of(), false);
		when(conversationProjector.project(conversationId)).thenReturn(base);
		when(conversationProjector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
				.thenAnswer(invocation -> invocation.getArgument(0));
		when(conversationEvents.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
			ConversationEventCandidate candidate = invocation.getArgument(0);
			archived.add(candidate);
			return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
					100L + archived.size(), candidate.version(), base.coveredSeq(), 0L, false, "{}");
		});
		AiProperties properties = new AiProperties();
		RunRegistry registry = new RunRegistry(frameStore, properties, conversationEvents, conversationProjector,
				new ToolResultLimiter(properties));
		return new LiveArchive(registry.of(runId), archived);
	}

	private record LiveArchive(SseChatEmitter out, List<ConversationEventCandidate> archived) {
	}

	@Test
	void existingFiveFieldsAreUnchanged() throws Exception {
		AssistantMessage assistant = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("tc-1", "function", "start_publish", "{}")))
			.properties(Map.of("timestamp", "t1001"))
			.build();
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "start_publish",
					com.example.configmgr.ai.tool.ToolResultEnvelope.ok("OK", "{}").toJson())))
			.metadata(Map.of("timestamp", "ts-2"))
			.build();
		seedB1(List.of(assistant, toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[0].type").value("ASSISTANT"))
			.andExpect(jsonPath("$.data.messages[0].text").value(""))
			.andExpect(jsonPath("$.data.messages[0].toolCalls[0].id").value("tc-1"))
			.andExpect(jsonPath("$.data.messages[0].timestamp").value(TRANSCRIPT_AT_MS))
			.andExpect(jsonPath("$.data.messages[1].type").value("TOOL"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].id").value("tc-1"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].name").value("start_publish"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData").value("OK"))
			.andExpect(jsonPath("$.data.messages[1].timestamp").value(TRANSCRIPT_AT_MS));
	}

	// ── R-154 #16 分页参数 ──

	@Test
	void paginationDefaultsToFullSemantics() throws Exception {
		seedB1(List.of(new UserMessage("m0"), new UserMessage("m1"),
				new UserMessage("m2")));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.count").value(3))
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("3"))
			.andExpect(jsonPath("$.data.hasMore").value(false))
			.andExpect(jsonPath("$.data.messages.length()").value(3))
			.andExpect(jsonPath("$.data.messages[0].text").value("m0"))
			.andExpect(jsonPath("$.data.messages[2].text").value("m2"));
	}

	@Test
	void paginationCursorSlicesWindowInOrder() throws Exception {
		seedB1(List.of(new UserMessage("m0"), new UserMessage("m1"),
				new UserMessage("m2"), new UserMessage("m3"), new UserMessage("m4")));

		// 游标口径（当前端点只认 before/latest）：before=4 表示"取第 4 条之前"，再取最近 2 条 ⇒ m1,m2。
		this.mockMvc.perform(get("/api/ai/history/1001").param("before", "4").param("latest", "2"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.count").value(2))
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("5"))
			.andExpect(jsonPath("$.data.hasMore").value(true))
			.andExpect(jsonPath("$.data.messages.length()").value(2))
			.andExpect(jsonPath("$.data.messages[0].text").value("m1"))
			.andExpect(jsonPath("$.data.messages[1].text").value("m2"));
	}

	@Test
	void paginationHasMoreReflectsOlderMessagesBeforeSlice() throws Exception {
		seedB1(List.of(new UserMessage("m0"), new UserMessage("m1"),
				new UserMessage("m2"), new UserMessage("m3"), new UserMessage("m4")));

		this.mockMvc.perform(get("/api/ai/history/1001").param("latest", "2"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.count").value(2))
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("5"))
			.andExpect(jsonPath("$.data.hasMore").value(true))
			.andExpect(jsonPath("$.data.messages[0].text").value("m3"))
			.andExpect(jsonPath("$.data.messages[1].text").value("m4"));
	}

	@Test
	void paginationLimitZeroReturnsEmptySliceWithTotal() throws Exception {
		seedB1(List.of(new UserMessage("m0"), new UserMessage("m1")));

		this.mockMvc.perform(get("/api/ai/history/1001").param("latest", "0"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.count").value(0))
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("2"))
			.andExpect(jsonPath("$.data.hasMore").value(false))
			.andExpect(jsonPath("$.data.messages.length()").value(0));
	}

	@Test
	void paginationNegativeOffsetAndLimitClampToZero() throws Exception {
		seedB1(List.of(new UserMessage("m0"), new UserMessage("m1")));

		this.mockMvc.perform(get("/api/ai/history/1001").param("latest", "-1"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.count").value(0))
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("2"))
			.andExpect(jsonPath("$.data.hasMore").value(false))
			.andExpect(jsonPath("$.data.messages.length()").value(0));
	}

	@Test
	void paginationOffsetBeyondTotalReturnsEmptySliceWithTotal() throws Exception {
		seedB1(List.of(new UserMessage("m0"), new UserMessage("m1")));

		this.mockMvc.perform(get("/api/ai/history/1001").param("before", "1"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.count").value(0))
			.andExpect(jsonPath("$.data.total").isString())
			.andExpect(jsonPath("$.data.total").value("2"))
			.andExpect(jsonPath("$.data.hasMore").value(false))
			.andExpect(jsonPath("$.data.messages.length()").value(0));
	}

	// ── L-78：历史面重新派生结果视图 ──

	/**
	 * L-78（真机 E2E 批② NFEZUI 域 Z-06 转正）：{@code resultView} 是**帧内字段**，
	 * 历史重建此前只带 {@code toolCallStates} ⇒ 刷新后卡面回落旧文本形态。
	 *
	 * <p>修法 = 历史侧**按工具名从注册表重新派生**：不新增任何持久面（🏛️「AI 对话数据不落库」），
	 * 读侧投影与帧侧同形。只对**成功结局**出视图（与帧路径 `resultViewOf` 同口径）。
	 *
	 * <p>Task 6（BZ-33）：历史侧的行值取自<b>当时那次调用的结果原文</b>，
	 * 不再重取实时库 —— 本用例故意让实时库返回空列表，行仍必须来自历史文本。
	 */
	@Test
	void historyDerivesResultViewByToolName() throws Exception {
		TaskService taskService = mock(TaskService.class);
		when(taskService.findAll()).thenReturn(List.of());

		AiController controller = controller(this.availability);
		ReflectionTestUtils.setField(controller, "historyResultViewResolver",
				new HistoryResultViewResolver(List.of(new ListTasksResultViewProvider(taskService, new AiProperties()))));
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		ToolResponseMessage ok = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "list_tasks",
					com.example.configmgr.ai.tool.ToolResultEnvelope.ok(
							"- #7 [IMPORT] 发布用例 步骤:PUBLISH 状态:ACTIVE", "{}").toJson())))
			.build();
		seedB1(List.of(ok));

		mvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.kind").value("table"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.id").value("rv-tc-1"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.columns[0].key").value("id"))
			// 行 id 来自 long（历史文本解析）→ 线上十进制字符串
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[0].id").isString())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[0].id").value("7"));
	}

	/**
	 * BZ-33（S3）：<b>历史 {@code list_tasks} 不得被当前库改写</b>。
	 *
	 * <p>缺陷（修复前实测）：历史投影走的是与实时帧同一个 {@code build}，
	 * 而它只做 {@code taskService.findAll()} —— {@code /history} 因此每次刷新都用<b>今天</b>的任务表
	 * 重造归档卡面：任务被改名/推进/删除后，归档表格与同轮 assistant 文本自相矛盾；
	 * {@code meta.truncated{shownRows,totalRows}} 也跟着重算，"共 N 条"可变成与当时不同的数字。
	 *
	 * <p>判据：实时库返回一条<b>完全不同</b>的任务（#9，新标题），历史文本记的是当时的 #7；
	 * 卡面必须显示 #7 的原标题，且 {@code findAll()} <b>一次都不许被调用</b>。
	 */
	@Test
	void historyListViewKeepsTheResultOfThatMomentNotTheCurrentDatabase() throws Exception {
		Task renamedToday = new Task();
		renamedToday.setId(9L);
		renamedToday.setType(Task.TaskType.EXPORT);
		renamedToday.setTitle("今天的标题");
		renamedToday.setCurrentStep("EXPORT");
		renamedToday.setStatus(Task.TaskStatus.COMPLETED);
		TaskService taskService = mock(TaskService.class);
		when(taskService.findAll()).thenReturn(List.of(renamedToday));

		AiController controller = controller(this.availability);
		ReflectionTestUtils.setField(controller, "historyResultViewResolver",
				new HistoryResultViewResolver(List.of(new ListTasksResultViewProvider(taskService, new AiProperties()))));
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		String historicalText = "- #7 [IMPORT] 当时的标题 步骤:PRECHECK 状态:ACTIVE\n"
				+ "- #8 [EXPORT] 另一条 步骤:SELECT_DEFS 状态:ACTIVE";
		ToolResponseMessage ok = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "list_tasks",
					com.example.configmgr.ai.tool.ToolResultEnvelope.ok(historicalText, "{}").toJson())))
			.build();
		seedB1(List.of(ok));

		mvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[0].id").isString())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[0].id").value("7"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[0].title")
				.value("当时的标题"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[0].step")
				.value("PRECHECK"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[1].id").isString())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView.data.inline.rows[1].id").value("8"));

		verify(taskService, never()).findAll();
	}

	/**
	 * BZ-33 的另一面：历史文本不是当前行格式（旧会话/其它形态）时<b>不出视图</b>，
	 * 也不得偷偷回落到实时库 —— 宁可让卡面回到原始文本形态，也不能用今天的库冒充当时的结果。
	 */
	@Test
	void unparseableHistoryTextYieldsNoViewInsteadOfLiveRows() throws Exception {
		TaskService taskService = mock(TaskService.class);
		when(taskService.findAll()).thenReturn(List.of());

		AiController controller = controller(this.availability);
		ReflectionTestUtils.setField(controller, "historyResultViewResolver",
				new HistoryResultViewResolver(List.of(new ListTasksResultViewProvider(taskService, new AiProperties()))));
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		ToolResponseMessage ok = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "list_tasks",
					com.example.configmgr.ai.tool.ToolResultEnvelope.ok("- #7 [IMPORT] 旧形态只有三列", "{}").toJson())))
			.build();
		seedB1(List.of(ok));

		mvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView").doesNotExist());

		verify(taskService, never()).findAll();
	}

	/** 失败结局不出视图（与帧路径同口径：视图是"成功结果"的投影，失败走旧卡面）。 */
	@Test
	void historySkipsResultViewForFailedOutcome() throws Exception {
		TaskService taskService = mock(TaskService.class);
		when(taskService.findAll()).thenReturn(List.of());
		AiController controller = controller(this.availability);
		ReflectionTestUtils.setField(controller, "historyResultViewResolver",
				new HistoryResultViewResolver(List.of(new ListTasksResultViewProvider(taskService, new AiProperties()))));
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		ToolResponseMessage failed = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "list_tasks",
					com.example.configmgr.ai.tool.ToolResultEnvelope.failed("TOOL_FAILED", "任务列表读取失败", "{}")
						.toJson())))
			.build();
		seedB1(List.of(failed));

		mvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].resultView").doesNotExist());
	}

	/**
	 * A10 R-15：模型侧截断是持久事实 —— 历史通道把信封五字段透出，刷新后前端仍能重建角标。
	 * 未截断/旧数据不产这些键（载荷形状逐字不变）。
	 */
	@Test
	void truncatedToolResponseExposesTruncationFieldsInHistory() throws Exception {
		String truncated = new com.example.configmgr.ai.tool.ToolResultEnvelope(true, null, "ok", false, null, null,
				"前 64KB…", true, "head", 25_000, 19_000, "Result truncated for model view.")
			.toJson();
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "get_row_count", truncated)))
			.build();
		seedB1(List.of(toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData").value("前 64KB…"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].truncated").value(true))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].noticeCode").value("model_view_truncated"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].originalChars").value(25_000))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].returnedChars").value(19_000))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].strategy").value("head"))
			// legacy 别名 truncatedReason 已退役（与 ToolResultDualChannelContractTest 同口径）
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].truncatedReason").doesNotExist());
	}

	@Test
	void wrappedModelSideEnvelopeIsReducedToMessageInHistory() throws Exception {
		// L-70：生产记忆是 toModelJson 的产物（声明 + <tool_result> 外壳 + 信封 JSON）。
		String modelJson = com.example.configmgr.ai.tool.ToolResultEnvelope.ok("导入作业已启动", "{}")
			.toModelJson((com.example.configmgr.ai.tool.ToolResultLimiter) null);
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "start_import", modelJson)))
			.build();
		seedB1(List.of(toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData").value("导入作业已启动"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].truncated").doesNotExist());
	}

	@Test
	void untruncatedToolResponseProducesNoTruncationFields() throws Exception {
		String envelope = com.example.configmgr.ai.tool.ToolResultEnvelope.ok("完整结果", "{}").toJson();
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "get_row_count", envelope)))
			.build();
		seedB1(List.of(toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData").value("完整结果"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].truncated").doesNotExist())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].noticeCode").doesNotExist());
	}

	@Test
	void truncatedModelSideWrappedEnvelopeStillExposesTruncationFields() throws Exception {
		// 生产形态：记忆里的 responseData 是 toModelJson 的产物（带 <tool_result> 定界外壳）。
		String longMessage = "x".repeat(25_000);
		String modelJson = com.example.configmgr.ai.tool.ToolResultEnvelope.ok(longMessage, "{}")
			.toModelJson(new com.example.configmgr.ai.tool.ToolResultLimiter(new AiProperties()), "get_row_count");
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "get_row_count", modelJson)))
			.build();
		seedB1(List.of(toolResponse));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].truncated").value(true))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].noticeCode").value("model_view_truncated"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].originalChars").value(25_000))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData").value(
					org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("<tool_result>"))));
	}

	@Test
	void rejectedToolWithNullCodeProjectsHistoryWithout500() throws Exception {
		ToolResponseMessage rejected = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("tc-rejected", "start_export",
					com.example.configmgr.ai.tool.ToolResultEnvelope
						.rejected(null, "用户拒绝了该操作，工具未执行。", "{}")
						.toJson())))
			.build();
		seedB1(List.of(rejected));

		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.messages[1].type").value("TOOL"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].responseData")
				.value("本次操作未完成，请稍后重试或联系管理员。"))
			.andExpect(jsonPath("$.data.messages[1].toolResponses[0].userTextCode")
				.value("TOOL_FAILED_GENERIC"));
	}

	@SuppressWarnings("unchecked")
	private com.example.configmgr.ai.history.ConversationTranscriptStore.ReadPage transcriptPage(String sessionId,
			Long before, Integer latest) {
		List<com.example.configmgr.ai.history.TranscriptEntry> entries = transcriptEntries(sessionId);
		int total = entries.size();
		int endExclusive = total;
		if (before != null) {
			endExclusive = (int) Math.max(0L, Math.min((long) total, before - 1L));
		}
		int limit = latest == null ? total : Math.max(0, latest);
		int start = limit == 0 ? endExclusive : Math.max(0, endExclusive - limit);
		List<com.example.configmgr.ai.history.TranscriptEntry> page =
				start >= endExclusive ? List.of() : entries.subList(start, endExclusive);
		boolean hasMore = limit > 0 && start > 0;
		String nextCursor = hasMore ? String.valueOf(start + 1L) : null;
		return new com.example.configmgr.ai.history.ConversationTranscriptStore.ReadPage(
				List.copyOf(page), total, 1L, nextCursor, hasMore, false);
	}

	/**
	 * 直接按 {@link com.example.configmgr.ai.history.TranscriptEntry} 的公开形状构造条目：
	 * 每条 ChatMemory 消息 → 一条明确 entry，不经过会过滤 synthetic / 推导工具归属的
	 * {@code TranscriptEntries#fromRunTerminal}。字段口径与 {@code AiController.transcriptItem}
	 * 的读取位置逐项对齐（kind/text/atMs/toolCalls/toolCallStates/reasoning/truncated/result）。
	 */
	private List<com.example.configmgr.ai.history.TranscriptEntry> transcriptEntries(String sessionId) {
		List<org.springframework.ai.chat.messages.Message> messages = this.chatMemory.get(sessionId);
		if (messages == null || messages.isEmpty()) {
			return List.of();
		}
		List<com.example.configmgr.ai.history.TranscriptEntry> out = new java.util.ArrayList<>(messages.size());
		for (int i = 0; i < messages.size(); i++) {
			org.springframework.ai.chat.messages.Message message = messages.get(i);
			// transcriptItem 的 timestamp 读的是 entry.atMs()（不是 metadata.timestamp）。
			long atMs = TRANSCRIPT_AT_MS + i;
			if (message instanceof UserMessage user) {
				out.add(com.example.configmgr.ai.history.TranscriptEntries.user(TRANSCRIPT_RUN, atMs, atMs,
						user.getText()));
			}
			else if (message instanceof AssistantMessage assistant) {
				out.add(assistantEntry(assistant, atMs));
			}
			else if (message instanceof ToolResponseMessage tool) {
				for (ToolResponseMessage.ToolResponse response : tool.getResponses()) {
					// 生产 transcript 存用户面原文 + 写入时的 outcome/code/截断事实；这里按同一形状构造，
					// 不把模型信封留给读取侧二次解包。
					com.example.configmgr.ai.tool.ToolResultEnvelope envelope = parseEnvelope(response.responseData());
					String result = envelope == null ? response.responseData() : envelope.message();
					String code = envelope == null ? null : envelope.code();
					com.example.configmgr.ai.tool.ToolOutcome outcome = envelope == null ? null
							: com.example.configmgr.ai.tool.ToolOutcome.fromWire(envelope.outcome());
					Boolean truncated = envelope != null && envelope.truncated() ? Boolean.TRUE : null;
					Integer originalChars = truncated == null ? null : envelope.originalChars();
					Integer returnedChars = truncated == null ? null : envelope.returnedChars();
					out.add(new com.example.configmgr.ai.history.TranscriptEntry(
							com.example.configmgr.ai.history.TranscriptEntries.toolEntryId(TRANSCRIPT_RUN, response.id()),
							"tool", TRANSCRIPT_RUN, atMs, atMs, null, null, null, null, null, null,
							response.id(), response.name(), "BACKEND", "EXECUTED", result, code,
							truncated, envelope == null ? null : envelope.strategy(), originalChars, returnedChars,
							null, null, outcome == null ? null : outcome.wire(), null, null, null, null, null, null, null));
				}
			}
		}
		return out;
	}

	@SuppressWarnings("unchecked")
	private static com.example.configmgr.ai.tool.ToolResultEnvelope parseEnvelope(String responseData) {
		try {
			return com.example.configmgr.ai.tool.ToolResultEnvelope.fromJson(responseData);
		} catch (RuntimeException ex) {
			return null;
		}
	}

	private static com.example.configmgr.ai.history.TranscriptEntry assistantEntry(AssistantMessage assistant,
			long atMs) {
		List<com.example.configmgr.ai.history.TranscriptEntry.ToolCallView> calls = assistant.getToolCalls().stream()
			.map(call -> new com.example.configmgr.ai.history.TranscriptEntry.ToolCallView(call.id(), call.type(),
					call.name(), call.arguments()))
			.toList();
		Map<String, Object> metadata = assistant.getMetadata() == null ? Map.of() : assistant.getMetadata();
		Map<String, Object> states = metadata.get("toolCallStates") instanceof Map<?, ?> map
				? (Map<String, Object>) map : Map.of();
		String reasoning = metadata.get(ResilientChatService.REASONING_METADATA_KEY) instanceof String text ? text : null;
		Boolean truncated = Boolean.TRUE.equals(metadata.get(ResilientChatService.TRUNCATED_KEY))
				? Boolean.TRUE : null;
		com.example.configmgr.ai.history.TranscriptEntry entry = new com.example.configmgr.ai.history.TranscriptEntry(
				com.example.configmgr.ai.history.TranscriptEntries.assistantEntryId(TRANSCRIPT_RUN, calls),
				"assistant", TRANSCRIPT_RUN, atMs, atMs, assistant.getText(), reasoning, null, truncated, calls,
				states, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
				null);
		String origin = metadata.get("origin") instanceof String value ? value : null;
		return entry.withOrigin(origin);
	}

	@Test
	void historyExposesDegradedFlagForPartialFactRead() throws Exception {
		seedB1(List.of(new UserMessage("问题")));
		this.facts.setDegraded(true);
		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.degraded").value(true));
		this.facts.setDegraded(false);
		this.mockMvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.degraded").value(false));
	}

	/**
	 * 把一组 Spring AI 消息按 B1 契约 seed：assistant(tool_call)+tool(result) 必须同轮相邻；
	 * 只有 tool 结果的旧用例（transcript 原子条目形态）补一条同轮 assistant 调用，保证事实可投影。
	 * 每条消息/每组工具对独占一轮，startedAt 依次递增，保持旧 /history 的时间戳与分页口径。
	 */
	private void seedB1(List<org.springframework.ai.chat.messages.Message> messages) {
		this.facts.reset();
		this.facts.create("1001", java.time.Instant.now());
		int turnIndex = 0;
		int index = 0;
		while (index < messages.size()) {
			org.springframework.ai.chat.messages.Message current = messages.get(index);
			List<org.springframework.ai.chat.messages.Message> turn = new java.util.ArrayList<>();
			if (current instanceof AssistantMessage assistant && assistant.hasToolCalls()
					&& index + 1 < messages.size()
					&& messages.get(index + 1) instanceof ToolResponseMessage) {
				turn.add(assistant);
				turn.add(messages.get(index + 1));
				index += 2;
			} else if (current instanceof ToolResponseMessage tool) {
				turn.add(syntheticToolCall(tool));
				turn.add(tool);
				index += 1;
			} else {
				turn.add(current);
				index += 1;
			}
			com.example.configmgr.ai.run.MessageTurnFactAdapter.AdaptedTurn adapted =
					new com.example.configmgr.ai.run.MessageTurnFactAdapter().adapt(
							TRANSCRIPT_RUN + "-t" + turnIndex, 1L, "req-" + turnIndex, "DONE",
							java.time.Instant.ofEpochMilli(TRANSCRIPT_AT_MS + turnIndex), turn);
			this.facts.append("1001", adapted.turn());
			turnIndex++;
		}
	}

	private static AssistantMessage syntheticToolCall(ToolResponseMessage tool) {
		List<AssistantMessage.ToolCall> calls = tool.getResponses().stream()
				.map(response -> new AssistantMessage.ToolCall(response.id(), "function",
						StringUtils.defaultIfBlank(response.name(), "tool"), "{}"))
				.toList();
		return AssistantMessage.builder().content("").toolCalls(calls).build();
	}

	private AiController controller(AiAvailability availability) {
		AiController built = new AiController(availability, provider(), this.chatMemory,
				this.chatMemoryRepository, mock(ConfirmGate.class), this.runStore,
				mock(RunRegistry.class), mock(CancellationRegistry.class), this.redisAvailability,
				mock(ThreadPoolTaskExecutor.class), displayProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(built, "conversationFactStore", this.facts);
		return built;
	}

	private static AiProperties displayProperties() {
		return new AiProperties();
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
