package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 跨任务请求的完整续跑收尾链：{@link ConfirmGate#settleContextMismatch} 结算后，
 * 真实 {@link ResumeService} 重建 role:tool（含 rejected/TASK_CONTEXT_MISMATCH/未执行原因），
 * 真实 {@link ResilientChatService} 调用模型产出最终 assistant 并正常 done，下一轮历史仍保留该原因。
 */
class ResumeContextMismatchExitTest {

	private static final String RUN_ID = "run-context-mismatch-exit";

	private static final String SESSION_ID = "s-context-mismatch-exit";

	private static final long ORIGINAL_TASK_ID = 42L;

	private static final long CURRENT_TASK_ID = 7L;

	private static final String FINAL_TEXT = "当前页面属于任务 #7，与挂起的任务 #42 不同，本次调用未执行；本轮直接结束并向用户说明。";

	private static final String EXPECTED_MISMATCH_TEXT = "TASK_CONTEXT_MISMATCH：本次调用未执行 —— 当前页面上下文属于任务 #7，该调用挂起于任务 #42。结果已结算，无需重试，也不要调用任何工具、切换或导航任务、新建会话；本轮直接结束并向用户说明本次操作未执行。";

	private static final String SYSTEM_TEXT = "PERSONA 行\n\n## 当前工作区状态\n<workspace_state>\n页面：export\n"
		+ "任务: #42\n</workspace_state>\n";

	private final RequestContextUtils.SafeCloseable identity = RequestContextUtils.useContext(1L, 101L);

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = new ToolActivityBeacon();

	private final ThreadPoolTaskExecutor suspendExecutor = mock(ThreadPoolTaskExecutor.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final Map<String, TranscriptEntry> persistedTranscript = new LinkedHashMap<>();

	private ConversationTranscriptStore transcript;

	private ScheduledExecutorService watchdogExecutor;

	private RunRegistry registry;

	private SseChatEmitter out;

	private ResilientChatService chatService;

	private ConfirmGate gate;

	private SpToolCallingManager toolCallingManager;

	private ResumeService resumeService;

	@BeforeEach
	void setUp() {
		this.store.setDeepCopyPending(true);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "context-mismatch-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.registry = TestRunRegistryFactory.create(this.store, this.properties);
		this.out = this.registry.of(RUN_ID);
		this.chatService = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
			this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
			this.cancellations, this.beacon, this.watchdogExecutor);
		this.persistedTranscript.clear();
		this.transcript = mock(ConversationTranscriptStore.class);
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), anyInt()))
			.thenAnswer(invocation -> new ConversationTranscriptStore.ReadPage(
				List.copyOf(this.persistedTranscript.values()), this.persistedTranscript.size(), 1L, null,
				false, false));
		when(this.transcript.isAppended(anyString(), anyLong(), anyLong(), anyList(), anyLong()))
			.thenAnswer(invocation -> {
				List<TranscriptEntry> entries = invocation.getArgument(3);
				for (TranscriptEntry entry : entries) {
					this.persistedTranscript.put(entry.entryId(), entry);
				}
				return true;
			});
		when(this.transcript.isRemoved(anyString(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
		ReflectionTestUtils.setField(this.chatService, "transcript", this.transcript);
		ProviderRuntime runtime = new ProviderRuntime(7L, "openai", "test-model", "http://localhost",
			"/chat/completions", "7|fp", OpenAiChatOptions.builder().model("test-model").build(), null,
			this.chatModel, null);
		when(this.providerRegistry.current()).thenReturn(runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
		when(this.providerRegistry.target(7L, "test-model")).thenReturn(Optional.of(new AiConfigService.ChatTarget(
			new AiConfigService.ResolvedProvider(7L, "openai", "http://localhost", "/chat/completions",
				"test-model", "sk-test-0123456789", "fp", false), "test-model")));
		when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any()))
			.thenReturn(runtime);
		when(this.chatModel.getDefaultOptions()).thenReturn(OpenAiChatOptions.builder().model("test-model").build());
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk(FINAL_TEXT), terminal()));
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		when(this.contextBuilder.buildContextMessage(any(AiContext.class)))
			.thenReturn("## 当前工作区状态\n<workspace_state>\n页面：export\n任务: #42\n</workspace_state>\n");
		when(this.contextBuilder.buildContextMessage(any(AiContext.class), any()))
			.thenReturn("## 当前工作区状态\n<workspace_state>\n页面：export\n任务: #42\n</workspace_state>\n");
		when(this.sessionService.hasExistingSession(SESSION_ID)).thenReturn(true);
		when(this.chatMemory.get(anyString())).thenReturn(new ArrayList<>());
		when(this.cancellations.cancelState(anyString()))
			.thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenReturn((AutoCloseable) () -> {
		});
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.suspendExecutor).execute(any(Runnable.class));
		this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
			List.of());
		this.toolCallingManager = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
			this.codec, this.beacon, this.cancellations, this.limiter, List.of(), null, null, null, null,
			this.properties, null);
		this.toolCallingManager.setConversationTranscriptStore(this.transcript);
		this.resumeService = new ResumeService(this.store, this.registry, this.codec, this.chatService,
			this.toolCallingManager, this.suspendExecutor, this.properties, this.cancellations, this.limiter);
	}

	@AfterEach
	void tearDown() {
		if (this.watchdogExecutor != null) {
			this.watchdogExecutor.shutdownNow();
		}
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void confirmEntryMismatchRunsFullResumeChainToFinalAssistantDoneAndNextHistory() {
		runMismatchExit(PendingToolCall.KIND_CONFIRM, "create_task", "call-mismatch-confirm");
	}

	@Test
	void frontendEntryMismatchRunsFullResumeChainToFinalAssistantDoneAndNextHistory() {
		runMismatchExit(PendingToolCall.KIND_FRONTEND, "generative_form", "call-mismatch-frontend");
	}

	private void runMismatchExit(String kind, String name, String callId) {
		PendingToolCall pending = pendingEntry(kind, name, callId);
		seedSuspendedRun(pending);
		seedParkedPendingTranscript(kind, name, callId);
		FrameWire wire = FrameWire.attachTo(this.out);
		this.out.start(SESSION_ID);

		ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, callId, kind,
			ORIGINAL_TASK_ID, CURRENT_TASK_ID);
		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

		ResumeService.ResumeResult result = this.resumeService.resume(RUN_ID);
		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertParkedTranscriptRewrittenToTerminal(name, callId);

		// ① 模型请求历史：assistant tool_calls + role:tool 含 rejected / TASK_CONTEXT_MISMATCH / 未执行原因
		ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
		verify(this.chatModel).stream(promptCaptor.capture());
		ToolResponseMessage.ToolResponse modelToolResponse = singleToolResponse(
			promptCaptor.getValue().getInstructions(), callId);
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(modelToolResponse.responseData());
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.REJECTED.wire());
		assertThat(envelope.code()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(envelope.message())
			.isEqualTo(EXPECTED_MISMATCH_TEXT)
			.doesNotContain("返回原任务", "原任务未", "后再操作");

		// ② 最终 assistant 与 done 帧
		RunSnapshot finished = this.store.get(RUN_ID);
		assertThat(finished.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(finished.getSessionId()).isEqualTo(SESSION_ID);
		assertThat(finished.getFinalText()).contains(FINAL_TEXT);
		assertThat(AiContext.fromMap(finished.getContext()).getTaskId())
			.as("当前任务 B 不写回挂起任务 A 的快照上下文").isEqualTo(ORIGINAL_TASK_ID);
		List<Map<String, Object>> frames = wire.frames();
		assertThat(FrameContract.oneOfType(frames, "done")).isNotNull();
		assertThat(FrameContract.types(frames)).doesNotContain("error", "tool_start", "tool_result",
			"frontend_tool_result", "frontend_tool_request", "confirm_request", "confirm_decision");
		assertThat(String.join("\n", wire.payloads())).contains(FINAL_TEXT);

		// ③ 下一轮历史（快照 messageJson）仍保留 role:tool 原因与最终 assistant
		List<Message> nextHistory = this.codec.deserializeAll(finished.getMessageJson());
		ToolResponseMessage.ToolResponse nextToolResponse = singleToolResponse(nextHistory, callId);
		assertThat(nextToolResponse.responseData()).isEqualTo(modelToolResponse.responseData());
		AssistantMessage lastAssistant = nextHistory.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.reduce((first, second) -> second)
			.orElseThrow(() -> new AssertionError("下一轮历史缺少最终 assistant：" + nextHistory));
		assertThat(lastAssistant.getText()).contains(FINAL_TEXT);
		assertThat(nextHistory).anySatisfy(message -> assertThat(message).isInstanceOfSatisfying(
			AssistantMessage.class, assistant -> assertThat(assistant.getToolCalls())
				.extracting(AssistantMessage.ToolCall::id).contains(callId)));

		// ④ A 的任务/作业/文件/草稿与执行事实不变；无执行认领/台账
		PendingToolCall settled = this.store.pendingRaw(RUN_ID, callId);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(settled.getOutcome()).isEqualTo(ToolOutcome.REJECTED.wire());
		assertThat(settled.getCode()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(settled.getReason()).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(settled.getResultText()).isEqualTo(envelope.message());
		assertThat(settled.isTranscriptSegmentRequired()).isFalse();
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getExecutedBy()).isNull();
		assertThat(settled.getDraftTaskId()).isEqualTo(ORIGINAL_TASK_ID);
		assertThat(settled.getDraftRunId()).isEqualTo("draft-run-1");
		assertThat(settled.getCreatedTaskId()).isEqualTo(43L);
		assertThat(settled.getCreatedJobId()).isEqualTo(44L);
		assertThat(this.store.ledgerCounts(RUN_ID)).isEmpty();

		// ⑤ 终态写点再次过滤 mismatch 后旧 PENDING 不得复活，最终 assistant 正常落 transcript
		assertParkedTranscriptRewrittenToTerminal(name, callId);
		assertThat(this.persistedTranscript.values())
			.filteredOn(entry -> "assistant".equals(entry.kind()) && entry.toolCalls().isEmpty())
			.anySatisfy(entry -> assertThat(entry.text()).contains(FINAL_TEXT));
	}

	private void seedParkedPendingTranscript(String kind, String name, String callId) {
		List<TranscriptEntry.ToolCallView> calls = List.of(
			new TranscriptEntry.ToolCallView(callId, "function", name, "{\"taskId\":42}"));
		Map<String, Object> state = new LinkedHashMap<>();
		state.put("status", PendingToolCall.PENDING);
		state.put("transcriptSegmentRequired", true);
		state.put("transcriptReasoningVisible", true);
		state.put("kind", kind);
		state.put("userTextCode", "TOOL_RESULT_UNCERTAIN");
		TranscriptEntry assistant = TranscriptEntries.assistant(RUN_ID, 1L, 2L, "", calls, Map.of(callId, state));
		this.persistedTranscript.put(assistant.entryId(), assistant);
		TranscriptEntry tool = TranscriptEntries.tool(RUN_ID, 1L, 2L, callId, name, kind,
				PendingToolCall.PENDING, null)
			.withOutcome(ToolOutcome.UNKNOWN.wire(), null, null, null, null);
		this.persistedTranscript.put(tool.entryId(), tool);
	}

	private void assertParkedTranscriptRewrittenToTerminal(String name, String callId) {
		List<TranscriptEntry.ToolCallView> calls = List.of(
			new TranscriptEntry.ToolCallView(callId, "function", name, "{\"taskId\":42}"));
		TranscriptEntry assistant = this.persistedTranscript.get(TranscriptEntries.assistantEntryId(RUN_ID, calls));
		assertThat(assistant).isNotNull();
		assertThat(assistant.entryId()).isEqualTo(TranscriptEntries.assistantEntryId(RUN_ID, calls));
		Map<?, ?> state = (Map<?, ?>) assistant.toolCallStates().get(callId);
		assertThat(state).isNotNull();
		assertThat(state.get("status")).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(state.get("outcome")).isEqualTo(ToolOutcome.REJECTED.wire());
		assertThat(state.get("code")).isEqualTo(ErrorCodes.TASK_CONTEXT_MISMATCH);
		assertThat(state.get("transcriptSegmentRequired")).isEqualTo(false);
		assertThat(state.get("decision")).isEqualTo("rejected");
		assertThat(state.get("userTextCode")).isNotEqualTo("TOOL_RESULT_UNCERTAIN");
		TranscriptEntry tool = this.persistedTranscript.get(TranscriptEntries.toolEntryId(RUN_ID, callId));
		assertThat(tool).isNotNull();
		assertThat(tool.status()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
		assertThat(tool.outcome()).isEqualTo(ToolOutcome.REJECTED.wire());
		assertThat(tool.result()).isEqualTo(EXPECTED_MISMATCH_TEXT);
	}

	@Test
	void mismatchFirstMixedBatchKeepsMismatchEntryIdThroughResumeFinallyTerminalAndDone() {
		PendingToolCall mismatch = pendingEntry(PendingToolCall.KIND_FRONTEND, "generative_form", "m-1");
		PendingToolCall ordinarySettled = pendingEntry(PendingToolCall.KIND_FRONTEND, "excel_state", "o-1");
		ordinarySettled.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
		ordinarySettled.setOutcome(ToolOutcome.REJECTED.wire());
		ordinarySettled.setCode("EXCEL_TOOL_ARGUMENTS_REJECTED");
		ordinarySettled.setReason("EXCEL_TOOL_ARGUMENTS_REJECTED");
		ordinarySettled.setResultText("表格参数被拒");
		ordinarySettled.setResolvedAtMs(System.currentTimeMillis());
		PendingToolCall silent = pendingEntry(PendingToolCall.KIND_FRONTEND, "generative_form", "s-1");
		silent.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
		silent.setOutcome(ToolOutcome.REJECTED.wire());
		silent.setCode(ErrorCodes.FORM_SCHEMA_REJECTED);
		silent.setReason(ErrorCodes.FORM_SCHEMA_REJECTED);
		silent.setResultText("表单参数被拒");
		silent.setTranscriptSegmentRequired(false);
		silent.setResolvedAtMs(System.currentTimeMillis());
		PendingToolCall pendingFront = pendingEntry(PendingToolCall.KIND_FRONTEND, "generative_form", "p-1");
		pendingFront.setResultText("等待前端结果");
		List<PendingToolCall> ordered = List.of(mismatch, ordinarySettled, silent, pendingFront);
		seedSuspendedRun(ordered);
		seedParkedMixedTranscript(ordered);
		FrameWire wire = FrameWire.attachTo(this.out);
		this.out.start(SESSION_ID);
		this.out.toolStart(ordinarySettled);
		this.out.toolResult(ordinarySettled, false, "o-result");
		this.out.toolStart(pendingFront);

		ConfirmGate.Submission submission = this.gate.settleContextMismatch(RUN_ID, "m-1",
			PendingToolCall.KIND_FRONTEND, ORIGINAL_TASK_ID, CURRENT_TASK_ID);
		assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

		// 普通待决项存在时 ResumeService 不进入 finally，park 记录与待决项保持原样。
		ResumeService.ResumeResult unresolved = this.resumeService.resume(RUN_ID);
		assertThat(unresolved.outcome()).isEqualTo(ResumeService.Outcome.PENDING_UNRESOLVED);
		List<TranscriptEntry.ToolCallView> parkCalls = List.of(
			new TranscriptEntry.ToolCallView("m-1", "function", "generative_form", "{\"taskId\":42}"),
			new TranscriptEntry.ToolCallView("o-1", "function", "excel_state", "{\"taskId\":42}"),
			new TranscriptEntry.ToolCallView("p-1", "function", "generative_form", "{\"taskId\":42}"));
		String mismatchEntryId = TranscriptEntries.assistantEntryId(RUN_ID, parkCalls);
		TranscriptEntry beforeSettle = this.persistedTranscript.get(mismatchEntryId);
		assertThat(beforeSettle).isNotNull();
		assertThat(((Map<?, ?>) beforeSettle.toolCallStates().get("m-1")).get("status"))
			.isEqualTo(PendingToolCall.PENDING);
		assertThat(((Map<?, ?>) beforeSettle.toolCallStates().get("p-1")).get("status"))
			.isEqualTo(PendingToolCall.PENDING);

		ConfirmGate.Submission pendingSettled = this.gate.submitFrontendResult(RUN_ID, "p-1",
			"{\"ok\":true}", "r3-test", false, ToolOutcome.OK.wire(), null);
		assertThat(pendingSettled.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		ResumeService.ResumeResult resumed = this.resumeService.resume(RUN_ID);
		assertThat(resumed.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);

		RunSnapshot finished = this.store.get(RUN_ID);
		assertThat(finished.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(finished.getFinalText()).contains(FINAL_TEXT);
		List<Map<String, Object>> frames = wire.frames();
		assertThat(FrameContract.oneOfType(frames, "done")).isNotNull();
		assertThat(FrameContract.types(frames)).doesNotContain("error");
		assertThat(this.persistedTranscript).doesNotContainKeys(
			TranscriptEntries.assistantEntryId(RUN_ID, List.of(parkCalls.get(1), parkCalls.get(2))),
			TranscriptEntries.assistantEntryId(RUN_ID, List.of(parkCalls.get(2))));
		assertThat(this.persistedTranscript.keySet())
			.noneMatch(id -> id.contains(":assistant:o-1") || id.contains(":assistant:p-1") || id.contains("s-1"));
		TranscriptEntry assistant = this.persistedTranscript.get(mismatchEntryId);
		assertThat(assistant).isNotNull();
		assertThat(assistant.entryId()).isEqualTo(mismatchEntryId);
		assertThat(assistant.toolCalls()).extracting(TranscriptEntry.ToolCallView::id)
			.containsExactly("o-1", "p-1");
		assertThat(assistant.toolCallStates()).containsOnlyKeys("o-1", "p-1");
		assertThat(assistant.toolCallStates().values().stream()
			.map(state -> String.valueOf(((Map<?, ?>) state).get("status"))).toList())
			.containsExactly(PendingToolCall.REJECTED_ARGUMENTS, PendingToolCall.FRONTEND_RESULT);
		assertThat(assistant.toolCallStates().values())
			.noneMatch(state -> "TOOL_RESULT_UNCERTAIN".equals(((Map<?, ?>) state).get("userTextCode")));
		assertThat(this.persistedTranscript.values())
			.filteredOn(entry -> "assistant".equals(entry.kind()) && entry.toolCalls().isEmpty())
			.anySatisfy(entry -> assertThat(entry.text()).contains(FINAL_TEXT));
		assertThat(this.store.ledgerCounts(RUN_ID)).isEmpty();
	}

	private PendingToolCall pendingEntry(String kind, String name, String callId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(callId);
		pending.setName(name);
		pending.setType("function");
		pending.setArguments("{\"taskId\":42}");
		pending.setKind(kind);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setPreflight(Map.of("reportHash", "approved-hash"));
		pending.setDraftTaskId(ORIGINAL_TASK_ID);
		pending.setDraftRunId("draft-run-1");
		pending.setCreatedTaskId(43L);
		pending.setCreatedJobId(44L);
		pending.setReq(Boolean.TRUE);
		pending.setReqAtMs(111L);
		return pending;
	}

	private void seedSuspendedRun(PendingToolCall pending) {
		seedSuspendedRun(List.of(pending));
	}

	private void seedSuspendedRun(List<PendingToolCall> pendings) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setProviderId(7L);
		snapshot.setModelId("test-model");
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", ORIGINAL_TASK_ID, "ACTIVE",
			Map.of("pageId", "export", "selectedDefs", List.of("CURRENCY"), "selectionSynced", true)).toMap());
		snapshot.setMessageJson(this.codec.serializeAll(List.of(
			new SystemMessage(SYSTEM_TEXT), new UserMessage("继续任务 A"))));
		snapshot.setInFlightToolCalls(new ArrayList<>(pendings));
		this.store.save(snapshot);
		for (PendingToolCall pending : pendings) {
			this.store.putPending(RUN_ID, pending);
		}
	}

	private void seedParkedMixedTranscript(List<PendingToolCall> pendings) {
		List<TranscriptEntry.ToolCallView> calls = List.of(
			new TranscriptEntry.ToolCallView("m-1", "function", "generative_form", "{\"taskId\":42}"),
			new TranscriptEntry.ToolCallView("o-1", "function", "excel_state", "{\"taskId\":42}"),
			new TranscriptEntry.ToolCallView("p-1", "function", "generative_form", "{\"taskId\":42}"));
		List<PendingToolCall> visible = pendings.stream()
			.filter(pending -> !"s-1".equals(pending.getToolCallId())).toList();
		Map<String, String> statuses = new LinkedHashMap<>();
		for (PendingToolCall pending : visible) {
			statuses.put(pending.getToolCallId(), pending.getStatus());
		}
		Map<String, Object> states = TranscriptEntries.statesFrom(visible, statuses);
		TranscriptEntry assistant = TranscriptEntries.assistant(RUN_ID, 1L, 2L, "", calls, states);
		this.persistedTranscript.put(assistant.entryId(), assistant);
		for (PendingToolCall pending : visible) {
			TranscriptEntry tool = TranscriptEntries.tool(RUN_ID, 1L, 2L, pending.getToolCallId(),
					pending.getName(), pending.getKind(), pending.getStatus(), pending.getResultText())
				.withOutcome(pending.effectiveOutcome().wire(), null, null, null, null);
			this.persistedTranscript.put(tool.entryId(), tool);
		}
	}

	private static ToolResponseMessage.ToolResponse singleToolResponse(List<Message> history, String callId) {
		return history.stream()
			.filter(ToolResponseMessage.class::isInstance)
			.map(ToolResponseMessage.class::cast)
			.flatMap(message -> message.getResponses().stream())
			.filter(response -> callId.equals(response.id()))
			.findFirst()
			.orElseThrow(() -> new AssertionError("历史里缺少 toolCallId=" + callId + " 的 role:tool 消息：" + history));
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal() {
		return new ChatResponse(
			List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason("stop").build())),
			ChatResponseMetadata.builder().model("test-model").build());
	}

}
