package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.context.ContextLimitResolver;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 帧面与运行面的接线（上下文统计与压缩专项批①）：{@code done.context} 子对象、压缩时的
 * {@code context} 帧（帧类型集 15 → 16 的唯一新增）、以及"帧序不变量不被新帧打破"。
 *
 * <p>
 * 这组用例刻意走<b>真实</b>的 {@link ResilientChatService#driveResumed}（续跑路径：一条 Prompt 就够，
 * 不必桩 ChatClient 链）—— 断言对象是"帧里到底有什么"，而不是"某个方法被调了几次"。
 */
@ExtendWith(TenantContextExtension.class)
class ContextFrameWiringTest {

	private static final String SESSION_ID = "s-ctx";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "ctx");

	private static final String ASSISTANT_MESSAGE_ID = RUN_ID + ":m2";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(1L, "test-provider", "test-model",
			"http://localhost", "/chat/completions", "test|runtime", null, null, this.chatModel, null);

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	@BeforeEach
	void setUp() {
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(this.runtime));
		when(this.providerRegistry.target(org.mockito.ArgumentMatchers.eq(1L),
				org.mockito.ArgumentMatchers.eq(this.runtime.modelId())))
			.thenReturn(Optional.of(new com.example.configmgr.ai.config.AiConfigService.ChatTarget(
					new com.example.configmgr.ai.config.AiConfigService.ResolvedProvider(1L,
							this.runtime.providerCode(), this.runtime.baseUrl(), this.runtime.completionsPath(),
							this.runtime.modelId(), "", "fp", false),
					this.runtime.modelId(), false)));
		when(this.providerRegistry.forFrozenRequest(org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.eq(this.runtime.modelId()), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
			.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "ctx-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		ReflectionTestUtils.setField(this.service, "contextLimitResolver",
				new ContextLimitResolver((providerId, modelId) -> 128_000));
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setModelId(this.runtime.modelId());
		snapshot.setProviderId(1L);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(1_700_000_000_000L);
		snapshot.setTurnStartedAtMs(1_699_999_999_000L);
		snapshot.setContext(AiContext.of("tasks", null, null, null, null).toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
	}

	/** 一条带 usage 的终帧响应（必须带 finishReason：完成帧校验的唯一判据）。 */
	private static ChatResponse response(String text, Integer prompt, Integer completion) {
		return new ChatResponse(
				List.of(new Generation(AssistantMessage.builder().content(text).build(),
						ChatGenerationMetadata.builder().finishReason("stop").build())),
				ChatResponseMetadata.builder().model("test-model")
					.usage(new DefaultUsage(prompt, completion, prompt + completion))
					.build());
	}

	private SseChatEmitter emitter() {
		RunSnapshot run = new RunSnapshot();
		run.setRunId(RUN_ID);
		run.setTurnId("turn-ctx");
		run.setSessionId(SESSION_ID);
		run.setTenantId(1L);
		run.setUserId(101L);
		RunStore protocolStore = mock(RunStore.class);
		when(protocolStore.get(RUN_ID)).thenReturn(run);
		when(protocolStore.claimFor(RUN_ID)).thenReturn(
				new ClaimToken("ctx-owner", 3L, java.time.Instant.now()));
		when(protocolStore.heldRunEpoch(RUN_ID)).thenReturn(11L);
		String conversationId = RunIds.conversationIdOf(RUN_ID);
		ConversationEventStore events = mock(ConversationEventStore.class);
		ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
		ConversationViewSnapshot base = new ConversationViewSnapshot(conversationId, 12L, 0L, RUN_ID,
				RunSnapshot.RUNNING, List.of(), List.of(), false);
		when(projector.project(conversationId)).thenReturn(base);
		when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
				.thenAnswer(invocation -> invocation.getArgument(0));
		when(events.activeRunEvents(anyString(), anyString(),
				org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of());
		when(events.head(conversationId)).thenReturn(new ConversationEventStore.ConversationHead(
				12L, 0L, RUN_ID, RunSnapshot.RUNNING, 1L, 0L));
		long[] seq = {0L};
		when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
			ConversationEventCandidate candidate = invocation.getArgument(0);
			seq[0]++;
			return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
					seq[0], candidate.version(), seq[0], 0L, false, "{}");
		});
		return new SseChatEmitter(RUN_ID, protocolStore, events, projector, null);
	}

	private List<Map<String, Object>> framesOf(com.example.configmgr.ai.conformance.FrameWire wire) {
		return wire.frames();
	}

	/** 正常一轮：{@code done.context} 带真值 + 上限 + 百分比，且帧序不变量照旧成立。 */
	@Test
	void doneFrameCarriesContextSubObject() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("你好", 42000, 900)));
		SseChatEmitter out = emitter();
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")), out);

		List<Map<String, Object>> frames = framesOf(wire);
		FrameContract.assertConformant(frames);
		Map<String, Object> done = FrameContract.oneOfType(frames, "done");
		assertThat(done.get("context")).isInstanceOf(Map.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> context = (Map<String, Object>) done.get("context");
		assertThat(context).containsKey("usedTokens").containsEntry("est", false).containsEntry("level", "none");
		assertThat(((Number) context.get("limitTokens")).intValue()).isEqualTo(128000);
		assertThat(((Number) context.get("usedTokens")).intValue()).isEqualTo(42000);
		assertThat(((Number) context.get("percent")).doubleValue()).isEqualTo(32.8d);
		assertThat(context).containsKeys("budget", "summaryVersion", "summaryCoveredSeq");
	}

	/** 上游全程无 usage ⇒ {@code est=true}（前端 ≈ 的唯一来源），且 done.usage 也标 estimate。 */
	@Test
	void missingUsageIsMarkedAsEstimate() {
		// 有终帧（finishReason）但完全没有 usage —— 这才是"上游不给 usage"的真实形态
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(
				List.of(new Generation(AssistantMessage.builder().content("好").build(),
						ChatGenerationMetadata.builder().finishReason("stop").build())))));
		SseChatEmitter out = emitter();
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")), out);

		Map<String, Object> done = FrameContract.oneOfType(framesOf(wire), "done");
		@SuppressWarnings("unchecked")
		Map<String, Object> context = (Map<String, Object>) done.get("context");
		@SuppressWarnings("unchecked")
		Map<String, Object> usage = (Map<String, Object>) done.get("usage");
		assertThat(context).containsEntry("est", true);
		assertThat(usage).containsEntry("est", true).containsEntry("source", "estimate");
	}

	/**
	 * 上下文帧（帧类型集 15 → 16 的唯一新增）不破任何帧序不变量。
	 *
	 * <p>
	 * 断言对象是<b>整条帧流</b>（不是"方法被调用过"）：{@code context} 是非终帧、非工具帧，
	 * 插在 {@code start} 之后、正文之前时，6 条不变量必须全部照旧成立。kill：把
	 * {@code context} 排在终帧之后（或让 {@code emit} 跳过取号）⇒ 本条红。
	 */
	@Test
	void contextFrameIsLegalAnywhereBeforeTheTerminal() {
		SseChatEmitter out = emitter();
		FrameWire wire = FrameWire.attachTo(out);

		out.start(SESSION_ID);
		out.context(Map.of("level", "ACTIVE", "reason", "PLANNED", "est", false));
		out.textStart();
		out.delta("好的");
		out.textEnd(2);
		out.done(Map.of("promptTokens", 60000, "completionTokens", 10, "totalTokens", 60010, "est", false, "source",
				"stream", "frames", 1, "dirty", 0), "test-model", Map.of("cancelled", false),
				Map.of("usedTokens", 60000, "limitTokens", 128000, "percent", 46.9, "level", "ACTIVE", "est", false,
						"circuit", "closed"));

		List<Map<String, Object>> frames = framesOf(wire);
		FrameContract.assertConformant(frames);
		assertThat(FrameContract.types(frames)).containsExactly("start", "context", "message_start", "delta",
				"message_end", "done");
		Map<String, Object> contextFrame = FrameContract.oneOfType(frames, "context");
		assertThat(contextFrame).containsEntry("level", "ACTIVE").containsEntry("reason", "PLANNED");
		assertThat(contextFrame.get("seq")).isEqualTo(2L);
	}

	/** 缺少 B1 事实存储 ⇒ 驱动 fail-closed（绝不凭无投影历史继续跑或伪装计量为 0）。 */
	@Test
	void missingFactStoreFailsClosedInsteadOfOmittingContextKey() {
		ResilientChatService bare = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec,
				this.store, this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		ReflectionTestUtils.setField(bare, "conversationFactStore", null);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(response("你好", 42000, 900)));
		SseChatEmitter out = emitter();
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		org.assertj.core.api.Assertions.assertThatThrownBy(
				() -> bare.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")), out))
			.isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class)
			.hasMessageContaining("B1 store and B2 projection must be wired together");
		assertThat(FrameContract.types(framesOf(wire))).doesNotContain("done", "error");
	}

	/**
	 * 上游越窗（上下文专项批③；设计稿 §3.5 L3）⇒ 终帧错误码 {@code CONTEXT_OVERFLOW}，且<b>不重试</b>。
	 *
	 * <p>
	 * 为什么必须单独一条：越窗是"请求太大"，重发同一份请求只会再超一次。若被归成
	 * {@code UPSTREAM_STREAM_ERROR}（断流类），重试次数会白烧在一份注定失败的请求上，
	 * 用户看到的还是含糊的"上游流错误"。
	 */
	@Test
	void contextOverflowIsMappedToItsOwnCodeWithoutRetry() {
		byte[] body = "{\"error\":{\"message\":\"This model's maximum context length is 128000 tokens\"}}"
			.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.error(
				org.springframework.web.reactive.function.client.WebClientResponseException.create(400, "Bad Request",
						org.springframework.http.HttpHeaders.EMPTY, body, null)));
		SseChatEmitter out = emitter();
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")), out);

		List<Map<String, Object>> frames = framesOf(wire);
		FrameContract.assertConformant(frames);
		assertThat(FrameContract.oneOfType(frames, "error")).containsEntry("code", "CONTEXT_OVERFLOW");
		org.mockito.Mockito.verify(this.chatModel, org.mockito.Mockito.times(1)).stream(any(Prompt.class));
	}

	@Test
	void deltaArchiveFieldsCarryTextPartKindAndOpenState() {
		Archive archive = archive();
		archive.emitter().delta("你好");

		assertThat(archive.archived()).hasSize(1);
		ConversationEventCandidate candidate = archive.archived().getFirst();
		assertThat(candidate.kind()).isEqualTo("delta");
		assertThat(candidate.replay()).isEqualTo("delta");
		assertThat(candidate.messageId()).isEqualTo(ASSISTANT_MESSAGE_ID);
		assertThat(candidate.partId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":text");
		assertThat(candidate.open()).isTrue();
		assertThat(candidate.closed()).isFalse();
		assertThat(candidate.payload())
				.containsEntry("partKind", "text")
				.containsEntry("role", "ASSISTANT")
				.containsEntry("delta", "你好")
				.doesNotContainKeys("type", "seq", "text");
	}

	@Test
	void reasoningDeltaArchivesReasoningStartAndDeltaFields() {
		Archive archive = archive();
		archive.emitter().reasoningDelta("想一想");

		assertThat(archive.archived()).hasSize(2);
		ConversationEventCandidate start = archive.archived().get(0);
		assertThat(start.kind()).isEqualTo("message_start");
		assertThat(start.replay()).isEqualTo("delta");
		assertThat(start.messageId()).isEqualTo(ASSISTANT_MESSAGE_ID);
		assertThat(start.partId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":reasoning");
		assertThat(start.open()).isTrue();
		assertThat(start.closed()).isFalse();
		assertThat(start.payload())
				.containsEntry("partKind", "reasoning")
				.containsEntry("role", "ASSISTANT")
				.doesNotContainKeys("type", "seq", "text");

		ConversationEventCandidate delta = archive.archived().get(1);
		assertThat(delta.kind()).isEqualTo("delta");
		assertThat(delta.replay()).isEqualTo("delta");
		assertThat(delta.messageId()).isEqualTo(ASSISTANT_MESSAGE_ID);
		assertThat(delta.partId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":reasoning");
		assertThat(delta.open()).isTrue();
		assertThat(delta.closed()).isFalse();
		assertThat(delta.payload())
				.containsEntry("partKind", "reasoning")
				.containsEntry("role", "ASSISTANT")
				.containsEntry("delta", "想一想")
				.doesNotContainKeys("type", "seq", "text");
	}

	@Test
	void messageBoundaryArchivesOpenAndClosedStates() {
		Archive archive = archive();
		archive.emitter().textStart();
		archive.emitter().textEnd(2);

		assertThat(archive.archived()).hasSize(2);
		ConversationEventCandidate start = archive.archived().get(0);
		assertThat(start.kind()).isEqualTo("message_start");
		assertThat(start.replay()).isEqualTo("delta");
		assertThat(start.messageId()).isEqualTo(ASSISTANT_MESSAGE_ID);
		assertThat(start.partId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":text");
		assertThat(start.open()).isTrue();
		assertThat(start.closed()).isFalse();
		assertThat(start.payload())
				.containsEntry("partKind", "text")
				.containsEntry("role", "ASSISTANT");

		ConversationEventCandidate end = archive.archived().get(1);
		assertThat(end.kind()).isEqualTo("message_end");
		assertThat(end.replay()).isEqualTo("delta");
		assertThat(end.messageId()).isEqualTo(ASSISTANT_MESSAGE_ID);
		assertThat(end.partId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":text");
		assertThat(end.open()).isFalse();
		assertThat(end.closed()).isTrue();
		assertThat(end.payload())
				.containsEntry("partKind", "text")
				.containsEntry("role", "ASSISTANT")
				.containsEntry("chars", 2);
	}

	@Test
	void toolStartAndResultArchiveToolPartFields() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-archive-1");
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setArguments("{}");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());
		Archive archive = archive();

		archive.emitter().toolStart(pending);
		archive.emitter().toolResult(pending, false, "结果");

		assertThat(archive.archived()).hasSize(2);
		ConversationEventCandidate start = archive.archived().get(0);
		assertThat(start.kind()).isEqualTo("tool_start");
		assertThat(start.replay()).isEqualTo("delta");
		assertThat(start.messageId()).isEqualTo(ASSISTANT_MESSAGE_ID);
		assertThat(start.partId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":tool:1");
		assertThat(start.open()).isTrue();
		assertThat(start.closed()).isFalse();
		assertThat(start.payload())
				.containsEntry("partKind", "tool")
				.containsEntry("role", "ASSISTANT")
				.containsEntry("toolKind", PendingToolCall.KIND_BACKEND)
				.containsEntry("status", "running")
				.containsEntry("toolCallId", "call-archive-1");

		ConversationEventCandidate result = archive.archived().get(1);
		assertThat(result.kind()).isEqualTo("tool_result");
		assertThat(result.replay()).isEqualTo("delta");
		assertThat(result.messageId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":r");
		assertThat(result.partId()).isEqualTo(ASSISTANT_MESSAGE_ID + ":tool:1");
		assertThat(result.open()).isFalse();
		assertThat(result.closed()).isTrue();
		assertThat(result.payload())
				.containsEntry("partKind", "tool")
				.containsEntry("role", "ASSISTANT")
				.containsEntry("toolKind", PendingToolCall.KIND_BACKEND)
				.containsEntry("toolCallId", "call-archive-1");
	}

	@Test
	void confirmRequestArchiveCarriesConfirmKind() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-confirm-1");
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments("{\"taskId\":7}");
		pending.setCardId("tool:call-confirm-1");
		pending.setCardVersion(1);
		Archive archive = archive();

		archive.emitter().confirmRequest(pending);

		assertThat(archive.archived()).hasSize(1);
		ConversationEventCandidate candidate = archive.archived().getFirst();
		assertThat(candidate.kind()).isEqualTo("confirm_request");
		assertThat(candidate.replay()).isNull();
		assertThat(candidate.messageId()).isNull();
		assertThat(candidate.partId()).isNull();
		assertThat(candidate.open()).isNull();
		assertThat(candidate.closed()).isNull();
		assertThat(candidate.payload())
				.containsEntry("kind", "CONFIRM")
				.containsEntry("toolCallId", "call-confirm-1");
	}

	@Test
	void confirmRequestWithoutKindDefaultsToConfirmInArchive() {
		Archive archive = archive();
		Map<String, Object> raw = new java.util.LinkedHashMap<>();
		raw.put("type", "confirm_request");
		raw.put("toolCallId", "call-confirm-default");

		ReflectionTestUtils.invokeMethod(archive.emitter(), "emit", raw);

		assertThat(archive.archived()).hasSize(1);
		ConversationEventCandidate candidate = archive.archived().getFirst();
		assertThat(candidate.kind()).isEqualTo("confirm_request");
		assertThat(candidate.payload())
				.containsEntry("kind", "CONFIRM")
				.containsEntry("toolCallId", "call-confirm-default");
	}

	@Test
	void doneErrorAndHeartbeatAreNotArchived() {
		Archive archive = archive();
		archive.emitter().done(Map.of("promptTokens", 1, "completionTokens", 1, "totalTokens", 2),
				"test-model", Map.of("cancelled", false), null);
		archive.emitter().error("AI_RUN_FAILED", "失败");
		archive.emitter().heartbeat(Map.of("phase", "stage"));

		assertThat(archive.archived()).isEmpty();

		Map<String, Object> done = new java.util.LinkedHashMap<>();
		done.put("type", "done");
		Map<String, Object> error = new java.util.LinkedHashMap<>();
		error.put("type", "error");
		Map<String, Object> heartbeat = new java.util.LinkedHashMap<>();
		heartbeat.put("type", "heartbeat");
		ReflectionTestUtils.invokeMethod(archive.emitter(), "emit", done);
		ReflectionTestUtils.invokeMethod(archive.emitter(), "emit", error);
		ReflectionTestUtils.invokeMethod(archive.emitter(), "emit", heartbeat);

		assertThat(archive.archived()).isEmpty();
	}

	private Archive archive() {
		RunStore archiveStore = mock(RunStore.class);
		String conversationId = RunIds.conversationIdOf(RUN_ID);
		when(archiveStore.claimFor(RUN_ID)).thenReturn(
				new ClaimToken("archive-owner", 3L, java.time.Instant.now()));
		when(archiveStore.heldRunEpoch(RUN_ID)).thenReturn(11L);
		ConversationEventStore events = mock(ConversationEventStore.class);
		ConversationSnapshotProjector projector = mock(ConversationSnapshotProjector.class);
		ConversationViewSnapshot base = new ConversationViewSnapshot(conversationId, 12L, 5L, RUN_ID,
				RunSnapshot.RUNNING, List.of(), List.of(), false);
		when(projector.project(conversationId)).thenReturn(base);
		when(projector.applyCandidate(any(ConversationViewSnapshot.class), any(ConversationDelta.class)))
				.thenAnswer(invocation -> invocation.getArgument(0));
		List<ConversationEventCandidate> archived = new ArrayList<>();
		when(events.append(any(ConversationEventCandidate.class))).thenAnswer(invocation -> {
			ConversationEventCandidate candidate = invocation.getArgument(0);
			archived.add(candidate);
			return new AppendResult(candidate.conversationId(), candidate.runId(), candidate.eventId(),
					100L + archived.size(), candidate.version(), base.coveredSeq(), 0L, false, "{}");
		});
		return new Archive(new SseChatEmitter(RUN_ID, archiveStore, events, projector, null), archived);
	}

	private record Archive(SseChatEmitter emitter, List<ConversationEventCandidate> archived) {
	}

}
