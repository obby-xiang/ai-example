package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.HostFormParkFailedException;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>park 的控制流口径</b>：{@link RunParkedException} 从工具挂起点穿出模型流时，
 * {@link ResilientChatService} 必须<b>直接结束本次执行</b> —— 不发终帧、不判失败、不重试、
 * 不把快照写成终态。
 *
 * <p>为什么不能按普通异常处理：那会把"合法的挂起态（等人）"变成"这一轮失败了"，
 * 决策到达后 ResumeService 的重建依据（SUSPENDED + pending）就没了。
 *
 * <p>证红：把 {@code runAttempts} 里的 park 分支删掉 ⇒ 本用例变成 error 帧 + FAILED（红）。
 */
class ResilientChatServiceParkTest {

	private static final String RUN_ID = "run-service-park";

	private static final String SESSION_ID = "s-service-park";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "prov", "model", "http://localhost",
			"/chat/completions", "k", null, null, this.chatModel, mock(ChatClient.class));

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		when(this.providerRegistry.target(any(), eq("model"))).thenReturn(java.util.Optional.of(
				new AiConfigService.ChatTarget(new AiConfigService.ResolvedProvider(null, "prov", "http://localhost",
						"/chat/completions", "model", "", "fp", false), "model")));
		when(this.providerRegistry.forFrozenRequest(any(), eq("model"), any(), any(), anyBoolean(), any()))
			.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor();
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
		when(this.transcript.isAppended(anyString(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), eq(500)))
			.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		// 真实 park 现场：saveSuspended 已把快照写成 SUSPENDED（park 只负责交还线程）
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("model");
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
		this.store.seedArchive(RUN_ID, FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void hostToolResultFactLineReadsJsonWithoutChangingUserMessageText() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("host-start-review-run-service-park");
		pending.setName(AiToolNames.START_REVIEW);
		pending.setResultText("{\"taskId\":7,\"reviewerId\":\"102\",\"reviewerName\":\"复核人02\","
				+ "\"reviewStatus\":\"PENDING_REVIEW\",\"currentStep\":\"REVIEW\",\"reviewPrecheckJobId\":41}");

		String line = ReflectionTestUtils.invokeMethod(this.service, "hostToolFactLine", pending, "");

		assertThat(line).isEqualTo(
				"- 复核：taskId=7，reviewerId=102，reviewerName=复核人02，reviewStatus=PENDING_REVIEW，currentStep=REVIEW，reviewPrecheckJobId=41");
	}

	@Test
	void parkedTurnEndsSilentlyWithoutTerminalFrameOrRetry() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.error(new RunParkedException(RUN_ID, "call-1", "CONFIRM")));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(wire.types()).as("park 不发终帧、不补 error（客户端断开时也没人收）")
			.doesNotContain("done", "error");
		verify(this.chatModel, times(1)).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).as("快照保持 SUSPENDED（合法恢复态）")
			.isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(this.store.get(RUN_ID).getError()).as("park 不是失败").isNull();
		verify(this.beacon).clear(RUN_ID);
		verify(this.cancellations).unregister(RUN_ID);
	}

	/**
	 * <b>I1</b>：park 不得回写状态 —— {@code saveSuspended} 早已把快照写成 SUSPENDED，
	 * 而续跑轮在交棒前被置 RUNNING；旧实现会在 parkTurn 里把 RUNNING 改回 SUSPENDED，
	 * 那是"用一条无效回写掩盖另一个问题"（真实 park 现场根本走不到），也会让
	 * "RUNNING 但无人驱动"的诊断信息被抹掉。
	 */
	@Test
	void parkDoesNotWriteBackSnapshotStatus() {
		RunSnapshot running = this.store.get(RUN_ID);
		running.setStatus(RunSnapshot.RUNNING);
		this.store.save(running);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.error(new RunParkedException(RUN_ID, "call-1", "CONFIRM")));
		SseChatEmitter out = this.registry.of(RUN_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(this.store.get(RUN_ID).getStatus())
			.as("park 只交还线程，不改快照状态（saveSuspended 负责 SUSPENDED）")
			.isEqualTo(RunSnapshot.RUNNING);
	}

	/** 挂起前累加到的 reasoning 必须按原 park toolCallId 回填到成功快照。 */
	@Test
	void parkedReasoningIsRestoredForOriginalParkToolCall() {
		seedParkedSnapshot("call-1", null);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
				Flux.just(reasoningChunk("完整思考")),
				Flux.error(new RunParkedException(RUN_ID, "call-1", PendingToolCall.KIND_CONFIRM))));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(this.store.get(RUN_ID).getAssistantMetadata()).containsEntry("reasoningContent", "完整思考");
		assertThat(wire.types()).doesNotContain("done", "error");
	}

	/** 首次正常 settle 前，部分 metadata 按严格真前缀延长为当前响应完整值。 */
	@Test
	void parkedReasoningExtendsPartialMetadataWhenCurrentResponseIsStrictPrefix() {
		seedParkedSnapshot("call-1", "前缀");
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
				Flux.just(reasoningChunk("前缀-完整")),
				Flux.error(new RunParkedException(RUN_ID, "call-1", PendingToolCall.KIND_CONFIRM))));
		SseChatEmitter out = this.registry.of(RUN_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(this.store.get(RUN_ID).getAssistantMetadata())
			.as("首次 settle 前，部分 metadata 按严格真前缀延长为完整当前响应")
			.containsEntry("reasoningContent", "前缀-完整");
	}

	/** 首次正常 settle 前，空串 metadata 仍可恢复当前响应完整值。 */
	@Test
	void parkedReasoningReplacesEmptyMetadataWhenNoToolHopSettled() {
		seedParkedSnapshot("call-1", "");
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
				Flux.just(reasoningChunk("完整思考")),
				Flux.error(new RunParkedException(RUN_ID, "call-1", PendingToolCall.KIND_CONFIRM))));
		SseChatEmitter out = this.registry.of(RUN_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(this.store.get(RUN_ID).getAssistantMetadata())
			.as("首次 settle 前，空串 metadata 可恢复当前响应")
			.containsEntry("reasoningContent", "完整思考");
	}

	/** 首次正常 settle 前的 retry prefix 与当前累计按严格真前缀延长恢复。 */
	@Test
	void retryPrefixBeforeAnySettledToolHopIsRestored() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setAssistantMetadata(Map.of("reasoningContent", "首轮"));
		this.store.save(snapshot);
		AtomicInteger calls = new AtomicInteger();
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (calls.getAndIncrement() == 0) {
				return Flux.just(reasoningOnlyReplyChunk("首轮前缀"));
			}
			RunSnapshot parked = this.store.get(RUN_ID);
			PendingToolCall pending = new PendingToolCall();
			pending.setToolCallId("call-retry");
			pending.setName("create_task");
			pending.setKind(PendingToolCall.KIND_CONFIRM);
			pending.setStatus(PendingToolCall.PENDING);
			parked.setInFlightToolCalls(new ArrayList<>(List.of(pending)));
			this.store.save(parked);
			return Flux.error(new RunParkedException(RUN_ID, "call-retry", PendingToolCall.KIND_CONFIRM));
		});
		SseChatEmitter out = this.registry.of(RUN_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(this.store.get(RUN_ID).getAssistantMetadata())
			.as("首次 settle 前 retry prefix 与当前累计按真前缀延长恢复")
			.containsEntry("reasoningContent", "首轮前缀");
		verify(this.chatModel, times(2)).stream(any(Prompt.class));
	}

	/** 新 park（不同 toolCallId，即使 reasoning 为空）不得被旧 park 的 reasoning 回填。 */
	@Test
	void parkedReasoningIsNotWrittenIntoNewerParkForAnotherToolCall() {
		seedParkedSnapshot("call-newer", null);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
				Flux.just(reasoningChunk("旧思考")),
				Flux.error(new RunParkedException(RUN_ID, "call-older", PendingToolCall.KIND_CONFIRM))));
		SseChatEmitter out = this.registry.of(RUN_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(this.store.get(RUN_ID).getAssistantMetadata()).doesNotContainKey("reasoningContent");
	}

	/** 前端工具挂起走同一个 RunParkedException 出口：按自己的 toolCallId 回填 reasoning 且不发终帧。 */
	@Test
	void parkedFrontendTurnRestoresReasoningForItsOwnToolCallWithoutTerminalFrame() {
		seedParkedSnapshot("call-fe", null);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
				Flux.just(reasoningChunk("表单思考")),
				Flux.error(new RunParkedException(RUN_ID, "call-fe", PendingToolCall.KIND_FRONTEND))));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(this.store.get(RUN_ID).getAssistantMetadata()).containsEntry("reasoningContent", "表单思考");
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(wire.types()).doesNotContain("done", "error");
	}

	/** 非 park 的正常错误仍按失败收尾（本批没有把失败路径一起改掉）。 */
	@Test
	void hostFormParkFailedCauseKeepsSuspendedWithoutDoneOrRetry() {
		RunSnapshot running = this.store.get(RUN_ID);
		running.setStatus(RunSnapshot.RUNNING);
		this.store.save(running);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.error(new RuntimeException("wrapped",
				new HostFormParkFailedException(RUN_ID, 42L, "start_precheck",
						"Import precheck confirmation was not parked runId=" + RUN_ID))));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).as("受控挂起失败必须保持/恢复 SUSPENDED，不得写 DONE/FAILED")
			.isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(snapshot.getError()).isNull();
		assertThat(snapshot.getFinalText()).isNull();
		assertThat(wire.types()).as("可恢复未知只投递中性 unconfirmed，不发 done")
			.contains("error")
			.doesNotContain("done");
		assertThat(out.isTerminalFrameArchived()).as("unconfirmed 不入归档，后续仍可显式 resume").isFalse();
		verify(this.chatModel, times(1)).stream(any(Prompt.class));
	}

	@Test
	void startReviewParkFailedCauseRestoresSuspendedAndFailedInFlightInSameWrite() {
		RunSnapshot running = this.store.get(RUN_ID);
		running.setStatus(RunSnapshot.RUNNING);
		running.setInFlightToolCalls(new ArrayList<>());
		this.store.save(running);
		PendingToolCall failed = new PendingToolCall();
		failed.setToolCallId("call-review-1");
		failed.setName(AiToolNames.START_REVIEW);
		failed.setType("function");
		failed.setKind(PendingToolCall.KIND_CONFIRM);
		failed.setStatus(PendingToolCall.BLOCKED);
		failed.setOutcome(ToolOutcome.FAILED.wire());
		failed.setCode("HOST_FORM_PARK_FAILED");
		failed.setExecuted(false);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.error(new RuntimeException("wrapped",
				new SpToolCallingManager.StartReviewParkFailedException(RUN_ID, 42L,
						"Review confirmation was not parked runId=" + RUN_ID,
						new IllegalStateException("save failed"), List.of(failed)))));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(snapshot.getInFlightToolCalls()).hasSize(1);
		PendingToolCall restored = snapshot.getInFlightToolCalls().getFirst();
		assertThat(restored.getToolCallId()).isEqualTo("call-review-1");
		assertThat(restored.getName()).isEqualTo(AiToolNames.START_REVIEW);
		assertThat(restored.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
		assertThat(restored.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
		assertThat(restored.getCode()).isEqualTo("HOST_FORM_PARK_FAILED");
		assertThat(restored.isExecuted()).isFalse();
		assertThat(snapshot.getError()).isNull();
		assertThat(wire.types()).contains("error").doesNotContain("done");
		verify(this.chatModel, times(1)).stream(any(Prompt.class));
	}

	@Test
	void preflightPendingWriteUnavailableKeepsSuspendedAndEmitsUnconfirmed() {
		RunSnapshot running = this.store.get(RUN_ID);
		running.setStatus(RunSnapshot.RUNNING);
		this.store.save(running);
		PendingToolCall failed = precheckFailedPending("call-preflight-1", ToolOutcome.CODE_PRECHECK_FAILED);
		SpToolCallingManager.PendingSettlementWriteUnavailableException controlled =
			new SpToolCallingManager.PendingSettlementWriteUnavailableException(RUN_ID, failed,
				new AiStateUnavailableException("simulated pending write failure"));
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
			Flux.just(reasoningChunk("已有思考")),
			Flux.error(new RuntimeException("wrapped", controlled))));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(snapshot.isPendingSettlementWriteUnconfirmed()).isTrue();
		assertThat(snapshot.getInFlightToolCalls()).singleElement().satisfies(restored -> {
			assertThat(restored.getToolCallId()).isEqualTo("call-preflight-1");
			assertThat(restored.getName()).isEqualTo("create_task");
			assertThat(restored.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
			assertThat(restored.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
			assertThat(restored.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_FAILED);
			assertThat(restored.isExecuted()).isFalse();
			assertThat(restored.getResultText()).isEqualTo(failed.getResultText());
		});
		assertThat(snapshot.getError()).isNull();
		assertThat(snapshot.getFinalText()).isNull();
		List<Map<String, Object>> frames = FrameWire.normalize(wire.frames());
		assertThat(frames).filteredOn(frame -> "error".equals(frame.get("type"))).singleElement()
			.satisfies(frame -> assertThat(frame)
				.containsEntry("code", "AI_REDIS_UNAVAILABLE")
				.containsEntry("unconfirmed", true));
		assertThat(frames).as("不得走普通失败分类写 UPSTREAM_STREAM_ERROR_AFTER_PARTIAL")
			.noneMatch(frame -> "error".equals(frame.get("type"))
				&& "UPSTREAM_STREAM_ERROR_AFTER_PARTIAL".equals(frame.get("code")));
		assertThat(wire.types()).doesNotContain("done");
		assertThat(out.isTerminalFrameArchived()).isFalse();
		verify(this.chatModel, times(1)).stream(any(Prompt.class));
		assertThat(out.subscriberCount()).isZero();

		FrameWire later = FrameWire.attachTo(out);
		ResilientChatService.emitRecoverableUnknown(RUN_ID, SESSION_ID, 1, out);
		assertThat(later.size()).as("重复出口不得向新订阅再发 unconfirmed").isZero();
	}

	@Test
	void preflightUnavailablePendingWriteUnavailableWithoutVisibleOutputAlsoEmitsUnconfirmed() {
		RunSnapshot running = this.store.get(RUN_ID);
		running.setStatus(RunSnapshot.RUNNING);
		this.store.save(running);
		PendingToolCall failed = precheckFailedPending("call-preflight-2", ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
		SpToolCallingManager.PendingSettlementWriteUnavailableException controlled =
			new SpToolCallingManager.PendingSettlementWriteUnavailableException(RUN_ID, failed,
				new AiStateUnavailableException("simulated pending write failure"));
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.error(new RuntimeException("wrapped", controlled)));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		assertThat(snapshot.isPendingSettlementWriteUnconfirmed()).isTrue();
		assertThat(snapshot.getInFlightToolCalls()).singleElement().satisfies(restored -> {
			assertThat(restored.getToolCallId()).isEqualTo("call-preflight-2");
			assertThat(restored.getStatus()).isEqualTo(PendingToolCall.PRECHECK_FAILED);
			assertThat(restored.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
			assertThat(restored.getCode()).isEqualTo(ToolOutcome.CODE_PRECHECK_UNAVAILABLE);
			assertThat(restored.isExecuted()).isFalse();
		});
		assertThat(snapshot.getError()).isNull();
		assertThat(snapshot.getFinalText()).isNull();
		List<Map<String, Object>> frames = FrameWire.normalize(wire.frames());
		assertThat(frames).filteredOn(frame -> "error".equals(frame.get("type"))).singleElement()
			.satisfies(frame -> assertThat(frame)
				.containsEntry("code", "AI_REDIS_UNAVAILABLE")
				.containsEntry("unconfirmed", true));
		assertThat(wire.types()).doesNotContain("done");
		assertThat(out.isTerminalFrameArchived()).isFalse();
		verify(this.chatModel, times(1)).stream(any(Prompt.class));
	}

	@Test
	void pendingSettlementWriteUnavailableDoesNotOverrideCancelledSnapshot() {
		RunSnapshot cancelled = this.store.get(RUN_ID);
		cancelled.setStatus(RunSnapshot.CANCELLED);
		cancelled.setCancelled(true);
		cancelled.setUserStopped(true);
		this.store.save(cancelled);
		PendingToolCall failed = precheckFailedPending("call-preflight-3", ToolOutcome.CODE_PRECHECK_FAILED);
		SpToolCallingManager.PendingSettlementWriteUnavailableException controlled =
			new SpToolCallingManager.PendingSettlementWriteUnavailableException(RUN_ID, failed,
				new AiStateUnavailableException("simulated pending write failure"));
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(
			Flux.just(reasoningChunk("已有思考")),
			Flux.error(new RuntimeException("wrapped", controlled))));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(snapshot.isCancelled()).isTrue();
		assertThat(snapshot.isPendingSettlementWriteUnconfirmed()).isFalse();
		assertThat(snapshot.getInFlightToolCalls()).isEmpty();
		assertThat(wire.types()).doesNotContain("done");
	}

	@Test
	void recoverableUnknownEndingIsNotRepeatedForLaterSubscriber() {
		RunSnapshot running = this.store.get(RUN_ID);
		running.setStatus(RunSnapshot.RUNNING);
		this.store.save(running);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire first = FrameWire.attachTo(out);

		ResilientChatService.emitRecoverableUnknown(RUN_ID, SESSION_ID, 1, out);

		assertThat(FrameWire.normalize(first.frames())).singleElement().satisfies(frame -> assertThat(frame)
			.containsEntry("type", "error").containsEntry("code", "AI_REDIS_UNAVAILABLE")
			.containsEntry("unconfirmed", true));
		assertThat(out.subscriberCount()).isZero();

		FrameWire second = FrameWire.attachTo(out);
		ResilientChatService.emitRecoverableUnknown(RUN_ID, SESSION_ID, 1, out);

		assertThat(second.size()).as("首轮已投递 unconfirmed，后续重复出口不得再发").isZero();
	}

	@Test
	void ordinaryFailureStillEndsWithAnErrorFrame() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.error(new IllegalStateException("boom")));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("问题")), out);

		assertThat(wire.types()).contains("error");
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	private static PendingToolCall precheckFailedPending(String toolCallId, String code) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("create_task");
		pending.setType("function");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PRECHECK_FAILED);
		pending.setOutcome(ToolOutcome.FAILED.wire());
		pending.setCode(code);
		pending.setReason(code);
		pending.setExecuted(false);
		pending.setResultText("未批准·未执行：" + code);
		return pending;
	}

	private void seedParkedSnapshot(String toolCallId, String metadataReasoning) {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("create_task");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(pending)));
		snapshot.setAssistantMetadata(metadataReasoning == null ? null : Map.of("reasoningContent", metadataReasoning));
		this.store.save(snapshot);
	}

	private static ChatResponse reasoningChunk(String reasoning) {
		AssistantMessage message = AssistantMessage.builder()
			.content("")
			.properties(Map.of("reasoningContent", reasoning))
			.build();
		return new ChatResponse(List.of(new Generation(message)));
	}

	private static ChatResponse reasoningOnlyReplyChunk(String reasoning) {
		AssistantMessage message = AssistantMessage.builder()
			.content("")
			.properties(Map.of("reasoningContent", reasoning))
			.build();
		return new ChatResponse(List.of(new Generation(message,
			ChatGenerationMetadata.builder().finishReason("stop").build())));
	}

}
