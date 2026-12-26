package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.ReasoningOrigin;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link HostForm#parkAll} 的<b>多条目挂起</b>单点：同一批表单必须
 * 外置成一张完整的挂起面，续跑只有在<b>全部</b>回灌后才驱动一次模型；挂起写失败必须把条目收敛成
 * 终态，绝不能留下"看不见的 PENDING"挡住后续续跑。
 */
class HostFormParkAllTest {

	private static final String RUN_ID = "run-host-park-all";

	private static final String SESSION_ID = "s-host-park-all";

	private static final String CALL_1 = "call-draft-1";

	private static final String CALL_2 = "call-draft-2";

	private static final String MODEL_CALL = "call-model-review";

	private static final String MODEL_TEXT = "先确认复核人，再提交复核。";

	private static final String MODEL_REASONING = "需要先调用 start_review，由宿主挂复核人表单。";

	private RequestContextUtils.SafeCloseable identity;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final AiProperties properties = new AiProperties();

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private TestHostForm form;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.properties.getPark().setEnabled(true);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		this.form = new TestHostForm(this.store, this.registry, this.gate, this.codec, this.properties);
		seedRun(this.store);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void partialFeedbackKeepsTheModelUndriven() {
		assertThat(this.form.parkBatch(RUN_ID, history(), List.of(
				TestHostForm.call(CALL_1, "CURRENCY"), TestHostForm.call(CALL_2, "RATE")))).isTrue();
		settle(this.store, CALL_1);

		ResumeService.ResumeResult result = resumeService().resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.PENDING_UNRESOLVED);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		verify(this.chatService, never()).driveResumed(any(), any(), any(), any(), any());
	}

	@Test
	void allFeedbackDrivesTheModelExactlyOnce() {
		assertThat(this.form.parkBatch(RUN_ID, history(), List.of(
				TestHostForm.call(CALL_1, "CURRENCY"), TestHostForm.call(CALL_2, "RATE")))).isTrue();
		settle(this.store, CALL_1);
		settle(this.store, CALL_2);
		ResumeService service = resumeService();

		ResumeService.ResumeResult first = service.resume(RUN_ID);
		assertThat(first.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<Message>> history = ArgumentCaptor.forClass(List.class);
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), history.capture(),
				eq(this.emitter));
		assertThat(toolMessage(history.getValue()).getResponses())
			.extracting(ToolResponseMessage.ToolResponse::id)
			.containsExactlyInAnyOrder(CALL_1, CALL_2);

		ResumeService.ResumeResult second = service.resume(RUN_ID);
		assertThat(second.outcome()).isNotEqualTo(ResumeService.Outcome.ACCEPTED);
		verify(this.chatService, times(1)).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any(),
				eq(this.emitter));
	}

	@Test
	void saveSuspendedFailureConvergesEveryDraftToFailedTerminal() {
		FailingSaveStore failing = new FailingSaveStore();
		seedRun(failing);
		TestHostForm failingForm = new TestHostForm(failing, this.registry, this.gate, this.codec, this.properties);

		assertThat(failingForm.parkBatch(RUN_ID, history(), List.of(
				TestHostForm.call(CALL_1, "CURRENCY"), TestHostForm.call(CALL_2, "RATE")))).isFalse();

		List<PendingToolCall> pendings = failing.pendingsLenient(RUN_ID);
		assertThat(pendings).hasSize(2).allSatisfy(pending -> {
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
			assertThat(pending.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
			assertThat(pending.isExecuted()).isFalse();
		});
		assertThat(pendings).as("不能留下看不见的 PENDING 挡住续跑")
			.noneMatch(pending -> PendingToolCall.PENDING.equals(pending.getStatus()));
		verify(this.emitter, never()).suspended(any(), anyString(), anyString(), anyString());
		verify(this.gate, never()).publishRequestsForParkedBatch(anyString(), any());
	}

	@Test
	void nullPendingEntryIsSkippedWhenParkingAndLoggingIds() {
		RunStore mockStore = mock(RunStore.class);
		when(mockStore.get(RUN_ID)).thenReturn(new RunSnapshot());
		TestHostForm nullEntryForm = new TestHostForm(mockStore, this.registry, this.gate, this.codec, this.properties);
		List<PendingToolCall> pendings = new ArrayList<>();
		pendings.add(null);

		assertThat(nullEntryForm.parkBatch(RUN_ID, history(), pendings)).isTrue();
	}

	@Test
	void nullPendingEntryIsSkippedWhenConvergingAfterParkFailure() {
		RunStore failingStore = mock(RunStore.class);
		when(failingStore.get(RUN_ID)).thenReturn(new RunSnapshot());
		doThrow(new IllegalStateException("redis down")).when(failingStore).saveSuspended(
				anyString(), any(), any(), anyList(), anyList(), eq(this.codec), any());
		TestHostForm failingForm = new TestHostForm(failingStore, this.registry, this.gate, this.codec,
				this.properties);
		List<PendingToolCall> pendings = new ArrayList<>();
		pendings.add(null);

		assertThat(failingForm.parkBatch(RUN_ID, history(), pendings)).isFalse();
	}

	@Test
	void explicitAssistantContentIsPreservedWhileHostAssistantStaysBlank() {
		CapturingSaveStore capture = new CapturingSaveStore();
		seedRun(capture);
		TestHostForm captureForm = new TestHostForm(capture, this.registry, this.gate, this.codec, this.properties);
		Map<String, Object> metadata = modelMetadata();
		List<Message> initialHistory = modelHistoryWithToolPair();

		assertThat(captureForm.parkBatch(RUN_ID, initialHistory, List.of(TestHostForm.form(CALL_1)),
				MODEL_TEXT, metadata)).isTrue();

		assertThat(capture.savedAssistantContent).isEqualTo(MODEL_TEXT);
		assertThat(capture.savedAssistantMetadata).isEqualTo(metadata);
		assertThat(capture.get(RUN_ID).getAssistantContent()).isEqualTo(MODEL_TEXT);
		assertThat(capture.get(RUN_ID).getAssistantMetadata()).isEqualTo(metadata);
		assertOriginalPairAndBlankHostAssistant(capture.savedHistory);

		settle(capture, CALL_1);
		ResumeService.ResumeResult result = resumeService(capture).resume(RUN_ID);
		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<Message>> resumed = ArgumentCaptor.forClass(List.class);
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), resumed.capture(),
				eq(this.emitter));
		List<Message> resumedHistory = resumed.getValue();
		assertOriginalPair(resumedHistory);
		assertThat(assistantByToolCall(resumedHistory, CALL_1).getText()).isEmpty();
		assertThat(toolResponseIds(resumedHistory)).containsExactlyInAnyOrder(MODEL_CALL, CALL_1);
	}

	@Test
	void snapshotAssistantContentIsPreservedWhileHostAssistantStaysBlank() {
		CapturingSaveStore capture = new CapturingSaveStore();
		seedRun(capture);
		RunSnapshot snapshot = capture.get(RUN_ID);
		Map<String, Object> metadata = modelMetadata();
		snapshot.setAssistantContent(MODEL_TEXT);
		snapshot.setAssistantMetadata(new LinkedHashMap<>(metadata));
		capture.save(snapshot);
		TestHostForm captureForm = new TestHostForm(capture, this.registry, this.gate, this.codec, this.properties);

		assertThat(captureForm.parkBatch(RUN_ID, modelHistoryWithToolPair(), List.of(TestHostForm.form(CALL_1))))
			.isTrue();

		assertThat(capture.savedAssistantContent).isEqualTo(MODEL_TEXT);
		assertThat(capture.savedAssistantMetadata).isEqualTo(metadata);
		assertThat(capture.get(RUN_ID).getAssistantContent()).isEqualTo(MODEL_TEXT);
		assertThat(capture.get(RUN_ID).getAssistantMetadata()).isEqualTo(metadata);
		assertOriginalPairAndBlankHostAssistant(capture.savedHistory);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private static Map<String, Object> modelMetadata() {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", MODEL_REASONING);
		metadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		metadata.put(ReasoningOrigin.KEY_MODEL_ID, "model-a");
		metadata.put("vendorOpaqueField", Map.of("nested", List.of("x", "y")));
		return metadata;
	}

	private static List<Message> modelHistoryWithToolPair() {
		AssistantMessage modelAssistant = AssistantMessage.builder()
			.content(MODEL_TEXT)
			.properties(modelMetadata())
			.toolCalls(List.of(new AssistantMessage.ToolCall(MODEL_CALL, "function", AiToolNames.START_REVIEW, "{}")))
			.build();
		ToolResponseMessage modelResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse(MODEL_CALL, AiToolNames.START_REVIEW,
					"已收到提交复核请求")))
			.build();
		return List.of(new UserMessage("提交复核"), modelAssistant, modelResponse);
	}

	private static void assertOriginalPairAndBlankHostAssistant(List<Message> saved) {
		assertOriginalPair(saved);
		AssistantMessage host = assistantByToolCall(saved, CALL_1);
		assertThat(host.getText()).isEmpty();
		assertThat(host.getMetadata()).containsOnlyKeys("messageType", "toolCallStates", "reasoningContent",
				ReasoningOrigin.KEY_PROVIDER_ID, ReasoningOrigin.KEY_MODEL_ID);
		assertThat(host.getMetadata().get("messageType")).isEqualTo(MessageType.ASSISTANT);
		assertThat(host.getMetadata().get("reasoningContent")).isEqualTo(MODEL_REASONING);
		assertThat(host.getMetadata().get(ReasoningOrigin.KEY_PROVIDER_ID)).isEqualTo("7");
		assertThat(host.getMetadata().get(ReasoningOrigin.KEY_MODEL_ID)).isEqualTo("model-a");
		assertThat(host.getMetadata()).doesNotContainKey("vendorOpaqueField");
		assertThat(host.getMetadata().get("toolCallStates")).isInstanceOf(Map.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> states = (Map<String, Object>) host.getMetadata().get("toolCallStates");
		assertThat(states).containsKey(CALL_1);
		assertThat(host.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly(CALL_1);
	}

	private static void assertOriginalPair(List<Message> saved) {
		AssistantMessage model = assistantByToolCall(saved, MODEL_CALL);
		assertThat(model.getText()).isEqualTo(MODEL_TEXT);
		assertThat(model.getMetadata()).containsEntry("reasoningContent", MODEL_REASONING);
		assertThat(model.getMetadata()).containsEntry(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		assertThat(model.getMetadata()).containsEntry(ReasoningOrigin.KEY_MODEL_ID, "model-a");
		assertThat(model.getMetadata()).containsEntry("vendorOpaqueField", Map.of("nested", List.of("x", "y")));
		assertThat(model.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly(MODEL_CALL);
		assertThat(saved.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filter(assistant -> MODEL_TEXT.equals(assistant.getText()))
			.count()).isEqualTo(1);
		assertThat(saved.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filter(assistant -> MODEL_REASONING.equals(assistant.getMetadata().get("reasoningContent")))
			.count()).as("协议层模型与宿主两条工具 assistant 均携带同源 reasoningContent 供 DeepSeek thinking-mode 回放")
			.isEqualTo(2);
		assertThat(toolResponseIds(saved)).contains(MODEL_CALL);
	}

	private static AssistantMessage assistantByToolCall(List<Message> history, String toolCallId) {
		return history.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filter(assistant -> assistant.getToolCalls().stream()
				.anyMatch(call -> toolCallId.equals(call.id())))
			.findFirst()
			.orElseThrow(() -> new AssertionError("历史里没有 toolCallId=" + toolCallId + " 的 assistant：" + history));
	}

	private static List<String> toolResponseIds(List<Message> history) {
		List<String> ids = new ArrayList<>();
		for (Message message : history) {
			if (message instanceof ToolResponseMessage response) {
				for (ToolResponseMessage.ToolResponse item : response.getResponses()) {
					ids.add(item.id());
				}
			}
		}
		return ids;
	}

	private ResumeService resumeService() {
		return resumeService(this.store);
	}

	private ResumeService resumeService(InMemoryRunStore targetStore) {
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("已执行");
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));
		return new ResumeService(targetStore, this.registry, this.codec, this.chatService, this.toolCallingManager,
				this.executor, this.properties, this.cancellations, this.limiter);
	}

	private void seedRun(InMemoryRunStore target) {
		RunSnapshot snapshot = target.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setMessageJson(this.codec.serializeAll(history()));
		target.save(snapshot);
	}

	private static void settle(InMemoryRunStore target, String toolCallId) {
		PendingToolCall pending = target.pending(RUN_ID, toolCallId);
		pending.setStatus(PendingToolCall.FRONTEND_RESULT);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("已设置（页面草案）");
		pending.setResolvedAtMs(System.currentTimeMillis());
		target.putPending(RUN_ID, pending);
	}

	private static List<Message> history() {
		return List.of(new UserMessage("导出 CNY"));
	}

	private static ToolResponseMessage toolMessage(List<Message> history) {
		return history.stream()
			.filter(ToolResponseMessage.class::isInstance)
			.map(ToolResponseMessage.class::cast)
			.findFirst()
			.orElseThrow(() -> new AssertionError("续跑历史里没有 role:tool：" + history));
	}

	/** 只暴露 parkAll 的具体宿主：生产类不新增公开面。 */
	private static final class TestHostForm extends HostForm {

		private TestHostForm(com.example.configmgr.ai.run.RunStore store, RunRegistry registry, ConfirmGate gate,
				MessageJsonCodec codec, AiProperties properties) {
			super(store, registry, gate, codec, properties);
		}

		private boolean parkBatch(String runId, List<Message> history, List<PendingToolCall> pendings) {
			return shouldParkAll(runId, history, pendings);
		}

		private boolean parkBatch(String runId, List<Message> history, List<PendingToolCall> pendings,
				String assistantContent, Map<String, Object> assistantMetadata) {
			return shouldParkAll(runId, history, pendings, assistantContent, assistantMetadata);
		}

		private static PendingToolCall call(String toolCallId, String taskId) {
			String arguments = "{\"page\":\"export\",\"taskId\":" + taskId + "}";
			return frontendTool(toolCallId, AiToolNames.NAVIGATE_TO, arguments);
		}

		private static PendingToolCall form(String toolCallId) {
			return frontendTool(toolCallId, "generative_form", "{\"form\":{}}");
		}
	}

	private static final class CapturingSaveStore extends InMemoryRunStore {

		private String savedAssistantContent;

		private Map<String, Object> savedAssistantMetadata;

		private List<Message> savedHistory = List.of();

		@Override
		public void saveSuspended(String runId, String assistantContent, String fullText,
				List<PendingToolCall> items, List<Message> history, MessageJsonCodec codec,
				Map<String, Object> assistantMetadata) {
			this.savedAssistantContent = assistantContent;
			this.savedAssistantMetadata = assistantMetadata == null ? null : new LinkedHashMap<>(assistantMetadata);
			this.savedHistory = new ArrayList<>(history);
			super.saveSuspended(runId, assistantContent, fullText, items, history, codec, assistantMetadata);
		}
	}

	/** 复现"写了一条或多条待决条目后快照写失败"的中间窗口。 */
	private static final class FailingSaveStore extends InMemoryRunStore {

		@Override
		public void saveSuspended(String runId, String assistantContent, String fullText,
				List<PendingToolCall> items, List<Message> history, MessageJsonCodec codec,
				Map<String, Object> assistantMetadata) {
			for (PendingToolCall item : items) {
				item.setRequestedAtMs(System.currentTimeMillis());
				putPending(runId, item);
			}
			throw new IllegalStateException("redis down");
		}
	}

}
