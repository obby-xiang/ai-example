package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolMeta;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * T3-7 用例（A12/A14）：<b>统一终态判定函数</b> + <b>空回复即失败</b>（口径变更）。
 *
 * <h2>A12 的三种形态（都要判 FAILED + {@code EMPTY_REPLY}）</h2>
 * <ol>
 * <li><b>空串</b>：上游只给终帧、正文 0 字符（静默截断的典型产物）；</li>
 * <li><b>纯空白</b>：正文只有空格/换行（去空白后为空）；</li>
 * <li><b>空文本但本轮用过工具</b>：快照历史里已有本轮的 {@code assistant(tool_calls)}+{@code tool} 配对
 *     （即这一轮<b>做过事</b>），最终仍无正文 —— "用过工具"不豁免"没答任何东西"。</li>
 * </ol>
 *
 * <p>另附非空回复回归（原 {@code DONE} 行为不变）与 {@link RunSnapshot#isTerminal(String)} 的参数化断言
 * （RUNNING/SUSPENDED/DONE/FAILED/CANCELLED/REJECTED/null/未知串）。
 *
 * <p>帧序契约沿用 {@link FrameContract}：空回复的终帧是 {@code error}（此前是 {@code done}），
 * 且若本轮开过正文段，必须先 {@code message_end} 再终帧。
 */
class EmptyReplyTerminalTest {

	private static final String SESSION_ID = "s-empty-reply";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "empty-reply");

	/**
	 * 记录"失败终态已落库"的瞬间：并发用例用它把取消线程精确放到"写完 FAILED、还没发 error"这个窗口，
	 * 从而区分"锁只包住写"与"锁包住写 + 终帧"两种实现。
	 */
	private static final class FailureSignalingStore extends InMemoryRunStore {

		private final CountDownLatch failedWritten = new CountDownLatch(1);

		/**
		 * 已落库状态（生产 commitTerminal 读 Redis 里的旧状态；替身共享同一对象引用，
		 * 调用方在提交前已把状态改成终态，这里用落库状态还原生产语义）。
		 */
		private final Map<String, String> persistedStatus = new java.util.concurrent.ConcurrentHashMap<>();

		private boolean pendingReadFails;

		@Override
		public void save(RunSnapshot snapshot) {
			super.save(snapshot);
			this.persistedStatus.put(snapshot.getRunId(), snapshot.getStatus());
		}

		@Override
		public RunStore.TerminalCommitResult commitTerminal(RunSnapshot snapshot, String uiSnapshotJson,
															long snapshotVersion, String outboxJson) {
			String incoming = snapshot.getStatus();
			String stored = this.persistedStatus.get(snapshot.getRunId());
			if (stored == null) {
				return super.commitTerminal(snapshot, uiSnapshotJson, snapshotVersion, outboxJson);
			}
			snapshot.setStatus(stored);
			RunStore.TerminalCommitResult result;
			try {
				result = super.commitTerminal(snapshot, uiSnapshotJson, snapshotVersion, outboxJson);
			} finally {
				snapshot.setStatus(incoming);
			}
			if (result == RunStore.TerminalCommitResult.COMMITTED) {
				this.persistedStatus.put(snapshot.getRunId(), incoming);
				if (RunSnapshot.FAILED.equals(incoming)) {
					this.failedWritten.countDown();
				}
			}
			return result;
		}

		@Override
		public List<PendingToolCall> pendings(String runId) {
			if (this.pendingReadFails) {
				throw new IllegalStateException("strict pending evidence read failed");
			}
			return super.pendings(runId);
		}

		@Override
		public List<PendingToolCall> pendingsLenient(String runId) {
			if (this.pendingReadFails) {
				return List.of();
			}
			return super.pendingsLenient(runId);
		}

		@Override
		public boolean saveTerminalUnlessCancelled(RunSnapshot snapshot) {
			boolean written = super.saveTerminalUnlessCancelled(snapshot);
			if (written && RunSnapshot.FAILED.equals(snapshot.getStatus())) {
				this.failedWritten.countDown();
			}
			return written;
		}

		@Override
		public java.util.Set<String> sessionRunIds(String sessionId) {
			return java.util.Set.of("existing-run");
		}

	}

	private final FailureSignalingStore store = new FailureSignalingStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	/** 注册表桩：取用即返回同一个运行态（模型 = 下面那个 ChatModel 桩）。 */
	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "test-provider", "test-model",
			"http://localhost", "/chat/completions", "test|runtime", null, null, this.chatModel,
			mock(ChatClient.class));

	private final ChatMemory chatMemory = mock(ChatMemory.class);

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
		when(this.providerRegistry.target(any(), eq("test-model"))).thenReturn(java.util.Optional.of(
				new com.example.configmgr.ai.config.AiConfigService.ChatTarget(
						new com.example.configmgr.ai.config.AiConfigService.ResolvedProvider(null, "test-provider",
								"http://localhost", "/chat/completions", "test-model", "", "fp", false),
						"test-model", false)));
		when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any(), any()))
			.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "t3b-empty-reply-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		// 模型配置专项批①：模型侧改成从注册表取用（ProviderRuntime 包住 api/model/client 三件套）
		this.service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec,
				this.store, this.registry, this.toolRegistry, this.contextBuilder, this.sessionService,
				this.properties, this.cancellations, this.beacon, this.watchdogExecutor);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setModelId("test-model");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	@org.junit.jupiter.api.AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		this.identity.close();
	}

	// ── ① 空串 → FAILED + EMPTY_REPLY ──

	@Test
	void emptyTextTerminalBecomesFailedWithEmptyReplyCode() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).as("空回复先按 AR-05 仅模型步重试一次（retry 帧），仍空才发 error 终帧")
				.containsExactly("start", "retry", "error");
		assertThat(FrameContract.oneOfType(frames, "retry")).as("重试是一次为限的模型步重试")
				.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
				.containsEntry("emptyReply", true);
		assertThat(FrameContract.oneOfType(frames, "error"))
				.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
				.doesNotContainKey("truncated");
		FrameContract.assertConformant(frames);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).contains(ResilientChatService.EMPTY_REPLY_CODE);
		assertThat(snapshot.getFinalText()).isEqualTo("");
		assertThat(snapshot.getInFlightToolCalls()).isEmpty();
	}

	@Test
	void blankOnlyTextTerminalBecomesFailedWithEmptyReplyCode() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("   "), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.oneOfType(frames, "error")).as("纯空白正文与空串同口径：EMPTY_REPLY 终帧")
				.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).contains(ResilientChatService.EMPTY_REPLY_CODE);
	}

	/**
	 * 分片结果列表为空 ⇒ 不算工具调用，仍按空回复收口。
	 *
	 * <p>
	 * {@code ChatResponse} 构造器用 {@code List.copyOf} 复制结果列表，null 列表与 null 元素在
	 * 构造期即被拒绝，因此"results=null / [null]"不是本消费面可能出现的输入；列表内的
	 * {@code item != null} 守卫保留为防御。
	 */
	@Test
	void emptyGenerationListDoesNotCountAsToolCalls() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(
				new ChatResponse(List.of()),
				terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).as("结果列表为空 ⇒ 不算工具调用，仍按空回复收口")
				.containsExactly("start", "retry", "error");
		assertThat(FrameContract.oneOfType(frames, "error"))
				.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void emptyLengthReplyRetriesOnceBeforeTruncatedFailure() {
		this.properties.getResilience().setMaxAttempts(3);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "retry", "error");
		assertThat(FrameContract.oneOfType(frames, "retry"))
			.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
			.containsEntry("emptyReply", true);
		assertThat(FrameContract.oneOfType(frames, "error"))
			.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
			.containsEntry("truncated", true)
			.containsEntry("terminalSignal", "finishReason=length");
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).contains(ResilientChatService.EMPTY_REPLY_CODE);
		assertThat(snapshot.getFinalText()).isEmpty();
	}

	@Test
	void reasoningExhaustedOutputSkipsSameParameterRetry() {
		this.properties.getResilience().setMaxAttempts(3);
		ProviderRuntime exhausted = new ProviderRuntime(null, "test-provider", "test-model",
				"http://localhost", "/chat/completions", "test|runtime",
				org.springframework.ai.openai.OpenAiChatOptions.builder().maxTokens(16384).build(),
				null, this.chatModel, mock(ChatClient.class));
		when(this.providerRegistry.current()).thenReturn(exhausted);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(exhausted));
		when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any(), any()))
			.thenReturn(exhausted);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(terminal("length", 100, 8192, 8192)));
		RunSnapshot frozen = this.store.get(RUN_ID);
		frozen.setMaxTokens(8192);
		this.store.save(frozen);

		FrameWire wire = runTurn();

		verify(this.chatModel, org.mockito.Mockito.times(1)).stream(any(Prompt.class));
		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).as("思考耗尽输出上限时不得再做同参数重试")
			.containsExactly("start", "error");
		assertThat(FrameContract.oneOfType(frames, "error"))
			.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
			.containsEntry("truncated", true)
			.containsEntry("terminalSignal", "finishReason=length");
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).contains(ResilientChatService.EMPTY_REPLY_CODE);
		assertThat(snapshot.getFinalText()).isEmpty();
	}

	@Test
	void reasoningTailIsArchivedBeforeFailureTranscriptWrite() {
		this.properties.getResilience().setMaxAttempts(2);
		RunSnapshot frozen = this.store.get(RUN_ID);
		frozen.setMaxTokens(8192);
		frozen.setRequestText("问");
		this.store.save(frozen);
		String reasoningChunk = "推".repeat(100);
		List<ChatResponse> attempt = new ArrayList<>();
		for (int i = 0; i < 67; i++) {
			attempt.add(reasoning(reasoningChunk));
		}
		attempt.add(terminal("length", 100, 8192, 4096));
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.fromIterable(attempt), Flux.fromIterable(attempt));

		FrameWire wire = runTurn();

		assertThat(FrameContract.oneOfType(clientView(wire), "error"))
			.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
			.containsEntry("truncated", true);
		AssistantMessage failed = persistedHistory(RUN_ID).stream()
			.filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
			.filter(message -> ResilientChatService.EMPTY_REPLY_CODE.equals(message.getMetadata().get("errorCode")))
			.findFirst().orElse(null);
		assertThat(failed).as("失败终态的 B1 事实必须包含带完整思考的失败 assistant").isNotNull();
		assertThat(failed.getMetadata().get(ResilientChatService.REASONING_METADATA_KEY)).asString()
			.hasSize(67 * reasoningChunk.length() * 2);
	}

	@Test
	void productionMemoryAndChatClientRetryUsesOnlyFrozenHistoryAndPreservesOtherRuns() {
		org.springframework.ai.openai.OpenAiChatOptions initialOptions =
				org.springframework.ai.openai.OpenAiChatOptions.builder().maxTokens(8192).reasoningEffort("high").build();
		RecordingChatModel initialModel = new RecordingChatModel(initialOptions, Flux.just(terminal("length")),
				Flux.just(chunk("恢复正文"), terminal("stop")));
		ProviderRuntime initialRuntime = new ProviderRuntime(null, "test-provider", "test-model", "http://localhost",
				"/chat/completions", "test|runtime", initialOptions, null, initialModel,
				ChatClient.builder(initialModel).build());
		when(this.providerRegistry.current()).thenReturn(initialRuntime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(initialRuntime));
		ResilientChatService productionService = com.example.configmgr.ai.run.TestChatServices.create(
				this.providerRegistry, this.chatMemory, this.codec, this.store, this.registry, this.toolRegistry,
				this.contextBuilder, this.sessionService, this.properties, this.cancellations, this.beacon,
				this.watchdogExecutor);
		UserMessage otherRunUser = new UserMessage("其他run的问题");
		AssistantMessage otherRunAssistant = AssistantMessage.builder().content("其他run的回答")
			.properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "其他run的推理")).build();
		TestChatServices.factsOf(productionService).seedHistory(SESSION_ID, "other-run",
				List.of(otherRunUser, otherRunAssistant));
		SseChatEmitter out = this.registry.of(RUN_ID);

		productionService.chat(RUN_ID, new com.example.configmgr.ai.web.AiChatRequest(SESSION_ID, "本轮问题", null, null,
				null, null, null, null, null), out);

		assertThat(initialModel.prompts).hasSize(2);
		List<Message> secondUpstream = initialModel.prompts.get(1).getInstructions();
		assertThat(secondUpstream).hasSize(4);
		assertThat(secondUpstream.getFirst()).isInstanceOf(org.springframework.ai.chat.messages.SystemMessage.class);
		assertThat(secondUpstream.subList(1, 4)).extracting(Message::getText)
			.containsExactly("其他run的问题", "其他run的回答", "本轮问题");
		assertThat(secondUpstream).filteredOn(AssistantMessage.class::isInstance)
			.noneMatch(message -> ((AssistantMessage) message).getText().isEmpty());
		assertThat(secondUpstream).filteredOn(UserMessage.class::isInstance)
			.filteredOn(message -> "本轮问题".equals(message.getText())).hasSize(1);
		TurnFact otherTurn = TestChatServices.factsOf(productionService).turns(SESSION_ID).stream()
			.filter(turn -> turn.turnId().startsWith("other-run")).findFirst().orElseThrow();
		assertThat(B1TestFactStore.messagesOf(otherTurn)).extracting(Message::getText)
			.containsExactly("其他run的问题", "其他run的回答");
	}

	@Test
	void emptyLengthRetriesWithTheSameFrozenRuntimeAndRequestPolicy() throws Exception {
		this.properties.getResilience().setMaxAttempts(3);
		org.springframework.ai.openai.OpenAiChatOptions initialOptions =
				org.springframework.ai.openai.OpenAiChatOptions.builder().maxTokens(8192).reasoningEffort("high")
					.extraBody(Map.of("thinking", Map.of("type", "enabled"))).build();
		when(this.chatModel.getDefaultOptions()).thenReturn(initialOptions);
		ProviderRuntime initialRuntime = new ProviderRuntime(null, "test-provider", "test-model", "http://localhost",
				"/chat/completions", "test|runtime", initialOptions, null, this.chatModel, mock(ChatClient.class));
		when(this.providerRegistry.forFrozenRequest(any(), eq("test-model"), any(), any(), anyBoolean(), any(), any()))
			.thenReturn(initialRuntime);
		RunSnapshot seeded = this.store.get(RUN_ID);
		seeded.freezeParams(new RunSnapshot.FrozenParams(null, null, 8192, false));
		seeded.freezeRequestExtraBody(initialOptions.getExtraBody());
		this.mapper.readerForUpdating(seeded).readValue("{\"reasoningEffort\":\"high\"}");
		this.store.save(seeded);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")),
				Flux.just(chunk("恢复后的正文"), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.oneOfType(frames, "retry")).containsEntry("emptyReply", true);
		org.mockito.ArgumentCaptor<Prompt> prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(prompts.capture());
		org.springframework.ai.openai.OpenAiChatOptions firstWire =
				(org.springframework.ai.openai.OpenAiChatOptions) prompts.getAllValues().get(0).getOptions();
		org.springframework.ai.openai.OpenAiChatOptions secondWire =
				(org.springframework.ai.openai.OpenAiChatOptions) prompts.getAllValues().get(1).getOptions();
		assertThat(secondWire.getReasoningEffort()).isEqualTo(firstWire.getReasoningEffort()).isEqualTo("high");
		assertThat(secondWire.getExtraBody()).isEqualTo(firstWire.getExtraBody());
		assertThat(secondWire.getMaxTokens()).isEqualTo(firstWire.getMaxTokens()).isEqualTo(8192);
		assertThat(prompts.getAllValues().get(1).getInstructions())
			.isEqualTo(prompts.getAllValues().get(0).getInstructions());
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(this.store.get(RUN_ID).getFinalText()).isEqualTo("恢复后的正文");
	}

	@Test
	void emptyLengthRetryFramesExposeUsage() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(terminal("length", 11, 8192, 8192)),
					Flux.just(chunk("正文"), terminal("stop", 13, 21, 5)));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		Map<String, Object> retry = FrameContract.oneOfType(frames, "retry");
		assertThat(retry).containsEntry("emptyReply", true);
		assertThat((Map<String, Object>) retry.get("usage"))
			.containsEntry("completionTokens", 8192)
			.containsEntry("reasoningTokens", 8192);
		Map<String, Object> done = FrameContract.oneOfType(frames, "done");
		assertThat((Map<String, Object>) done.get("usage"))
			.containsEntry("completionTokens", 21)
			.containsEntry("reasoningTokens", 5);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(this.store.get(RUN_ID).getAttempts()).isEqualTo(2);
	}

	@Test
	void settledFrontendActionBeforeEmptyLengthStillAllowsOneModelRecovery() {
		PendingToolCall selected = new PendingToolCall();
		selected.setToolCallId("call-navigate");
		selected.setName("navigate_to");
		selected.setKind(PendingToolCall.KIND_FRONTEND);
		selected.setStatus(PendingToolCall.EXECUTED);
		selected.setOutcome(com.example.configmgr.ai.tool.ToolOutcome.OK.wire());
		selected.setExecuted(true);
		selected.setResultText("导航已提交");
		selected.setRequestedAtMs(1L);
		selected.setResolvedAtMs(1L);
		selected.setExecutedAtMs(1L);
		this.store.putPending(RUN_ID, selected);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")),
				Flux.just(chunk("继续确认配置项"), terminal("stop")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.ofType(clientView(wire), "retry")).hasSize(1);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(snapshot.getFinalText()).isEqualTo("继续确认配置项");
	}

	@Test
	void nonEmptyLengthAfterRetryFailsAsTruncated() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")),
				Flux.just(chunk("重试后半截"), terminal("length")));

		FrameWire wire = runTurn();

		Map<String, Object> error = FrameContract.oneOfType(clientView(wire), "error");
		assertThat(error).containsEntry("truncated", true);
		assertThat(String.valueOf(error.get("message"))).contains("重试");
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
	}

	@Test
	void emptyLengthRetryFailureStillEndsAsTruncatedEmptyReply() {
		this.properties.getResilience().setMaxAttempts(4);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "retry", "error");
		assertThat(FrameContract.oneOfType(frames, "error"))
			.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
			.containsEntry("truncated", true);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void visibleReasoningBeforeEmptyLengthRetriesOnceAndPreservesReasoning() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("第一段思考"), terminal("length")),
					Flux.just(reasoning("第二段思考"), chunk("恢复正文"), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.ofType(frames, "retry")).singleElement()
			.satisfies(frame -> assertThat(frame.get("reason").toString()).contains("未产出正文")
				.doesNotContain("未产出任何内容"));
		assertThat(FrameContract.ofType(frames, "delta"))
			.filteredOn(frame -> "reasoning".equals(frame.get("kind")))
			.extracting(frame -> frame.get("text"))
			.containsExactly("第一段思考", "第二段思考");
		FrameContract.assertConformant(frames);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(snapshot.getFinalText()).isEqualTo("恢复正文");
		assertThat(persistedHistory(RUN_ID).toString()).contains("第一段思考", "第二段思考");
	}

	@Test
	void completedReadOnlyToolsAllowOneRecoveryWithoutReexecutingTools() {
		List<String> names = List.of("kb_search", "list_config_defs", "get_config_def");
		names.forEach(name -> declareTool(name, ToolMeta.RiskLevel.READ));
		AtomicLong started = new AtomicLong();
		AtomicInteger calls = new AtomicInteger();
		List<Prompt> prompts = new ArrayList<>();
		when(this.beacon.startedCount(RUN_ID)).thenAnswer(invocation -> started.get());
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			prompts.add(invocation.getArgument(0));
			if (calls.getAndIncrement() == 0) {
				names.forEach(name -> seedExecutedTool(name));
				started.set(names.size());
				return Flux.just(reasoning("只读工具后的推理"), terminal("length"));
			}
			return Flux.just(chunk("根据只读结果恢复的回答"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.ofType(frames, "retry")).hasSize(1);
		assertThat(FrameContract.ofType(frames, "delta"))
			.filteredOn(frame -> "reasoning".equals(frame.get("kind")))
			.extracting(frame -> frame.get("text")).containsExactly("只读工具后的推理");
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(this.store.get(RUN_ID).getFinalText()).isEqualTo("根据只读结果恢复的回答");
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		assertThat(prompts).hasSize(2);
		List<Message> resumedHistory = prompts.get(1).getInstructions();
		for (String name : names) {
			String id = "call-" + name;
			assertThat(resumedHistory).anyMatch(message -> message instanceof AssistantMessage assistant
					&& assistant.getToolCalls().stream().anyMatch(call -> id.equals(call.id())));
			ToolResponseMessage.ToolResponse response = resumedHistory.stream()
					.filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
					.flatMap(message -> message.getResponses().stream())
					.filter(item -> id.equals(item.id())).findFirst().orElseThrow();
			assertThat(response.responseData()).isEqualTo(this.store.pending(RUN_ID, id).getResultText());
		}
		assertThat(this.store.ledger(RUN_ID)).hasSize(names.size());
		for (String name : names) {
			assertThat(this.store.ledger(RUN_ID).stream().filter(entry -> name.equals(entry.get("name")))).hasSize(1);
		}
	}

	@Test
	void visiblePrefixAndCompletedReadToolsRecoverOnceWithoutLosingContentOrReexecutingTools() {
		declareTool("kb_search", ToolMeta.RiskLevel.READ);
		AtomicLong started = new AtomicLong();
		AtomicInteger calls = new AtomicInteger();
		List<Prompt> prompts = new ArrayList<>();
		when(this.beacon.startedCount(RUN_ID)).thenAnswer(invocation -> started.get());
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			prompts.add(invocation.getArgument(0));
			if (calls.getAndIncrement() == 0) {
				seedExecutedTool("kb_search");
				started.set(1L);
				return Flux.just(reasoning("前导思考"), chunk("我先确认系统中"), terminal("length"));
			}
			return Flux.just(chunk("恢复后的完整回答"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.ofType(frames, "retry")).hasSize(1);
		assertThat(FrameContract.ofType(frames, "delta"))
				.filteredOn(frame -> "reasoning".equals(frame.get("kind")))
				.extracting(frame -> frame.get("text")).containsExactly("前导思考");
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(snapshot.getFinalText()).isEqualTo("我先确认系统中恢复后的完整回答");
		assertThat(persistedHistory(RUN_ID).toString().split("我先确认系统中", -1)).hasSize(2);
		assertThat(this.store.ledger(RUN_ID)).hasSize(1);
		assertThat(prompts).hasSize(2);
		assertThat(prompts.get(1).getInstructions().toString())
				.contains("call-kb_search", this.store.pending(RUN_ID, "call-kb_search").getResultText());
	}

	@ParameterizedTest
	@ValueSource(strings = {"missing", "mismatch"})
	void readOnlyToolHistoryWithoutMatchingPairBlocksRecovery(String fault) {
		declareTool("kb_search", ToolMeta.RiskLevel.READ);
		AtomicLong started = new AtomicLong();
		AtomicInteger calls = new AtomicInteger();
		when(this.beacon.startedCount(RUN_ID)).thenAnswer(invocation -> started.get());
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (calls.getAndIncrement() == 0) {
				seedExecutedPending("kb_search");
				List<Message> corrupted = new ArrayList<>();
				corrupted.add(assistantToolCall("call-kb_search", "kb_search"));
				if ("mismatch".equals(fault)) {
					corrupted.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
							"call-kb_search", "kb_search", "not-the-authoritative-result"))).build());
				}
				TestChatServices.factsOf(this.service).seedHistory(SESSION_ID, RUN_ID, corrupted);
				started.set(1L);
				return Flux.just(terminal("length"));
			}
			return Flux.just(chunk("不应忽略缺失或错误的工具历史"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		assertThat(FrameContract.ofType(clientView(wire), "retry")).isEmpty();
		verify(this.chatModel).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void readOnlyToolsSecondEmptyReplyFailsWithoutAThirdRequest() {
		declareTool("kb_search", ToolMeta.RiskLevel.READ);
		AtomicLong started = new AtomicLong();
		AtomicInteger calls = new AtomicInteger();
		when(this.beacon.startedCount(RUN_ID)).thenAnswer(invocation -> started.get());
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (calls.getAndIncrement() == 0) {
				seedExecutedTool("kb_search");
				started.set(1L);
				return Flux.just(reasoning("只读推理"), terminal("length"));
			}
			return Flux.just(terminal("length"));
		});

		FrameWire wire = runTurn();

		assertThat(FrameContract.ofType(clientView(wire), "retry")).hasSize(1);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		assertThat(this.store.ledger(RUN_ID)).hasSize(1);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void writeToolAfterEmptyLengthBlocksRecovery() {
		declareTool("select_definitions", ToolMeta.RiskLevel.WRITE);
		AtomicLong started = new AtomicLong();
		when(this.beacon.startedCount(RUN_ID)).thenAnswer(invocation -> started.get());
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			seedExecutedTool("select_definitions");
			started.set(1L);
			return Flux.just(reasoning("写工具后的推理"), terminal("length"));
		});

		FrameWire wire = runTurn();

		assertThat(FrameContract.ofType(clientView(wire), "retry")).isEmpty();
		verify(this.chatModel).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void writeToolAndVisiblePrefixLengthFailsWithoutRecovery() {
		declareTool("select_definitions", ToolMeta.RiskLevel.WRITE);
		AtomicLong started = new AtomicLong();
		when(this.beacon.startedCount(RUN_ID)).thenAnswer(invocation -> started.get());
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			seedExecutedTool("select_definitions");
			started.set(1L);
			return Flux.just(chunk("已处理部分内容"), terminal("length"));
		});

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.ofType(frames, "retry")).isEmpty();
		assertThat(FrameContract.oneOfType(frames, "error")).containsEntry("truncated", true);
		verify(this.chatModel).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void unknownToolRiskAfterEmptyLengthBlocksRecovery() {
		AtomicLong started = new AtomicLong();
		when(this.beacon.startedCount(RUN_ID)).thenAnswer(invocation -> started.get());
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			seedExecutedTool("unregistered_tool");
			started.set(1L);
			return Flux.just(reasoning("未知工具后的推理"), terminal("length"));
		});

		FrameWire wire = runTurn();

		assertThat(FrameContract.ofType(clientView(wire), "retry")).isEmpty();
		verify(this.chatModel).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void toolCallBeforeEmptyLengthBlocksRetry() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("工具前思考"), toolCallTerminal("length")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.types(clientView(wire))).doesNotContain("retry").contains("error");
		verify(this.chatModel).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void sideEffectBeforeEmptyLengthBlocksRetry() {
		when(this.beacon.startedCount(RUN_ID)).thenReturn(0L, 1L);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("副作用前思考"), terminal("length")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.types(clientView(wire))).doesNotContain("retry").contains("error");
		verify(this.chatModel).stream(any(Prompt.class));
	}

	@Test
	void strictPendingReadFailureBlocksEmptyReplyRecovery() {
		this.store.pendingReadFails = true;
		AtomicInteger calls = new AtomicInteger();
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (calls.getAndIncrement() == 0) {
				return Flux.just(terminal("length"));
			}
			return Flux.just(chunk("读取证据失败时不得恢复"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		assertThat(FrameContract.ofType(clientView(wire), "retry")).isEmpty();
		verify(this.chatModel).stream(any(Prompt.class));
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getError()).contains(ResilientChatService.EMPTY_REPLY_CODE);
	}

	@Test
	void pendingToolRoundBeforeEmptyLengthBlocksRetry() {
		RunSnapshot pending = this.store.get(RUN_ID);
		pending.setStatus(RunSnapshot.SUSPENDED);
		PendingToolCall call = new PendingToolCall();
		call.setToolCallId("call-pending");
		call.setName("list_config_defs");
		call.setArguments("{}");
		pending.setInFlightToolCalls(List.of(call));
		this.store.save(pending);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.types(clientView(wire))).doesNotContain("retry").contains("error");
		verify(this.chatModel).stream(any(Prompt.class));
	}

	@Test
	void exhaustedTotalBudgetBlocksEmptyLengthRetry() {
		this.properties.getResilience().setTotalBudget(java.time.Duration.ZERO);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.types(clientView(wire))).doesNotContain("retry").contains("error");
		verify(this.chatModel).stream(any(Prompt.class));
	}

	@Test
	void exhaustedAttemptBudgetBlocksEmptyLengthRetry() {
		this.properties.getResilience().setMaxAttempts(1);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.types(clientView(wire))).doesNotContain("retry").contains("error");
		verify(this.chatModel).stream(any(Prompt.class));
	}

	@Test
	void cancelDuringEmptyLengthRetryBackoffPreventsSecondUpstream() {
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("取消前思考"), terminal("length")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.oneOfType(clientView(wire), "done")).containsEntry("cancelled", true);
		verify(this.chatModel).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
	}

	@Test
	void cancelDuringEmptyLengthRetryExecutionKeepsCancelledTerminal() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("length")),
				Flux.error(new StreamViolationException(StreamViolationException.CANCELLED, "cancel during retry")));

		FrameWire wire = runTurn();

		assertThat(FrameContract.oneOfType(clientView(wire), "done")).containsEntry("cancelled", true);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
	}

	@Test
	void whitespaceOnlyLengthDoesNotRetry() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(chunk(" \n"), terminal("length")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).doesNotContain("retry").contains("error");
		assertThat(FrameContract.oneOfType(frames, "error")).containsEntry("truncated", true);
		verify(this.chatModel).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void emptyStopFollowedByLengthKeepsLatchedStopSignalAndMarksTruncatedAcrossRetry() {
		this.properties.getResilience().setMaxAttempts(3);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(terminal("stop"), terminal("length")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "retry", "error");
		assertThat(FrameContract.oneOfType(frames, "error"))
			.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
			.containsEntry("truncated", true)
			.containsEntry("terminalSignal", "finishReason=stop");
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	@Test
	void nonEmptyLengthWithoutReadHistoryFailsAsTruncated() {
		this.properties.getResilience().setMaxAttempts(3);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(chunk("半截正文"), terminal("length")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames))
			.containsExactly("start", "message_start", "delta", "message_end", "error");
		assertThat(FrameContract.oneOfType(frames, "error"))
			.containsEntry("truncated", true)
			.containsEntry("terminalSignal", "finishReason=length");
		verify(this.chatModel).stream(any(Prompt.class));
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getFinalText()).isEqualTo("半截正文");
	}

	// ── ② 纯空白 → FAILED + EMPTY_REPLY（且已开的正文段先收尾） ──

	@Test
	void whitespaceOnlyTextAlsoBecomesFailed() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(
				Flux.just(chunk(" "), chunk("\n"), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).as("空白分片照发 delta，但终帧是 error")
				.containsExactly("start", "message_start", "delta", "delta", "message_end", "error");
		assertThat(FrameContract.oneOfType(frames, "message_end")).as("轮终态前先关正文段（与 S5c-5 同契约）")
				.containsEntry("chars", 2L);
		assertThat(FrameContract.oneOfType(frames, "error"))
				.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE);
		FrameContract.assertConformant(frames);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.getFinalText()).isEqualTo(" \n");
	}

	// ── ③ 空文本但本轮用过工具 → 同样 FAILED + EMPTY_REPLY ──

	@Test
	void emptyTextAfterAToolRoundAlsoBecomesFailed() {
		// 造"本轮已用过工具"的事实：B1 里已有 assistant(tool_calls) + tool 配对
		AssistantMessage assistantWithToolCall = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "list_config_defs", "{}")))
			.build();
		ToolResponseMessage toolResponse = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("call-1", "list_config_defs", "OK")))
			.build();
		TestChatServices.factsOf(this.service).seedHistory(SESSION_ID, RUN_ID,
				List.of(new UserMessage("你好"), assistantWithToolCall, toolResponse));

		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.oneOfType(frames, "error"))
				.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).as("用过工具不豁免空回复").isEqualTo(RunSnapshot.FAILED);
		List<Message> persisted = persistedHistory(RUN_ID);
		assertThat(persisted).as("空正文不写成 assistant 消息（不污染下一轮记忆）")
				.noneMatch(message -> message instanceof AssistantMessage assistant
						&& assistant.getText().isEmpty() && !assistant.hasToolCalls()
						&& assistant.getMetadata().keySet().stream()
								.noneMatch(key -> !"messageType".equals(key)));
		assertThat(persisted).anyMatch(message -> message instanceof AssistantMessage assistant
				&& assistant.getToolCalls().stream().anyMatch(call -> "list_config_defs".equals(call.name())));
	}

	// ── ③b N2：取消事实先到 ⇒ 失败终局让位给取消终帧（不含 error） ──

	/**
	 * 空回复失败前取消已成立（取消登记表 CANCELLED，快照尚未被收尾改写）：失败出口必须让位给
	 * 取消收尾 —— 一轮只能有一条终帧（{@code done{cancelled:true}}），不能既有 {@code error} 又
	 * {@code done{cancelled:true}}。监视器（{@code finalizeMonitor}）与取消收尾同一把，轻装配下为空，
	 * 本用例因此锁的是"读取消事实 → 不写 FAILED"这一半语义。
	 */
	@Test
	void cancelledBeforeFailureEmitsOnlyCancelTerminal() {
		// 关掉"空回复仅模型步重试"，让本轮直接走到 emptyReply 的失败出口（否则取消会在重试退避里被看见，
		// 走的是另一条既有的取消路径，锁不住 N2 的"失败出口让位"）。
		this.properties.getResilience().setMaxAttempts(1);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).as("取消优先：不得再发 error 终帧").doesNotContain("error");
		assertThat(FrameContract.oneOfType(frames, "done")).as("取消侧发唯一终帧").containsEntry("cancelled", true);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(snapshot.isCancelled()).isTrue();
	}

	// ── ③c N2（返修）：失败写与取消并发 ⇒ error 必须在监视器内发出、且只有一条终帧 ──

	/**
	 * 失败写与取消<b>并发</b>时：本轮只能有一条终帧，且 {@code error} 必须在失败方仍持有 per-run
	 * 监视器时发出（"写终态 → 发终帧"同一临界区）。
	 *
	 * <p>交错由 {@link FailureSignalingStore} 精确控制：取消线程等到"FAILED 已落库"才出手，此刻失败方
	 * 仍持有监视器。
	 * <ul>
	 * <li>只把写快照放进锁（上一版）：取消线程立刻进入收尾，{@code error} 在锁外发出 ⇒
	 *     {@code errorInMonitor=false}，本用例红；</li>
	 * <li>整段进锁（本版）：取消被挡到 error 之后，看到终态/终帧已定 ⇒ 不改写、不补帧，终帧恰好一条。</li>
	 * </ul>
	 */
	@Test
	void concurrentCancelDuringFailureLeavesExactlyOneTerminalFrameUnderTheMonitor() throws Exception {
		// 关掉空回复重试，让本轮直走 emptyReply 的失败出口
		this.properties.getResilience().setMaxAttempts(1);
		ScheduledExecutorService retryExecutor = mock(ScheduledExecutorService.class);
		when(retryExecutor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
			.thenReturn(mock(ScheduledFuture.class));
		CancelledRunFinalizer finalizer = new CancelledRunFinalizer(
				new org.springframework.beans.factory.ObjectProvider<RecoveryCoordinator>() {
					@Override
					public RecoveryCoordinator getObject() {
						return null;
					}

					@Override
					public RecoveryCoordinator getObject(Object... args) {
						return null;
					}
				}, Runnable::run, this.properties, retryExecutor);
		Object monitor = finalizer.finalizeMonitor(RUN_ID);
		this.service.setCancelFinalizer(finalizer);

		SseChatEmitter out = mock(SseChatEmitter.class);
		AtomicInteger terminals = new AtomicInteger();
		AtomicBoolean errorInMonitor = new AtomicBoolean();
		AtomicBoolean archived = new AtomicBoolean();
		when(out.terminalFrameArchived()).thenAnswer(invocation -> archived.get());
		doAnswer(invocation -> {
			archived.set(true);
			terminals.incrementAndGet();
			return null;
		}).when(out).done(anyMap(), any(), anyMap(), anyMap());
		doAnswer(invocation -> {
			archived.set(true);
			terminals.incrementAndGet();
			// 关键断言点：error 帧被调用时，失败方是否仍持有 per-run 监视器
			errorInMonitor.set(Thread.holdsLock(monitor));
			return null;
		}).when(out).error(anyString(), anyString());
		doAnswer(invocation -> {
			archived.set(true);
			terminals.incrementAndGet();
			errorInMonitor.set(Thread.holdsLock(monitor));
			return null;
		}).when(out).error(anyString(), anyString(), anyMap());

		Thread canceller = new Thread(() -> {
			try {
				if (!this.store.failedWritten.await(5, TimeUnit.SECONDS)) {
					return;
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				return;
			}
			this.service.cancelParked(RUN_ID);
		}, "t-cancel-during-failure");

		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("stop")));
		canceller.start();
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")), out);
		canceller.join(5000);

		assertThat(terminals.get()).as("error 与 done{cancelled:true} 只能有一条").isEqualTo(1);
		assertThat(errorInMonitor.get())
			.as("失败终帧必须在 per-run 监视器内发出（写终态 → 发终帧同一临界区）")
			.isTrue();
		verify(out, never()).done(anyMap(), any(), anyMap(), anyMap());
	}

	// ── ④ 非空回复回归：原 DONE 行为不变 ──

	@Test
	void nonEmptyTextStillEndsWithDone() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("你好"), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "message_start", "delta", "message_end",
				"done");
		assertThat(FrameContract.oneOfType(frames, "done")).containsEntry("cancelled", false);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(snapshot.getFinalText()).isEqualTo("你好");
	}

	// ── ⑥ 批次2（AR-05）：EMPTY_REPLY 只在"零产出 + 零副作用"时重试一次 ──

	/**
	 * 空回复 ⇒ <b>仅模型步</b>再试一次：{@code retry} 帧（additive {@code emptyReply=true}）后
	 * 第二次拿到正文 ⇒ 正常 {@code done}。不追加用户消息、不重执行工具（本用例零工具）。
	 */
	@Test
	void emptyReplyRetriesTheModelStepExactlyOnce() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(terminal("stop")),
				Flux.just(chunk("第二次答出来了"), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).as("空回复先发 retry，再走正常成功帧序")
				.containsExactly("start", "retry", "message_start", "delta", "message_end", "done");
		assertThat(FrameContract.oneOfType(frames, "retry"))
				.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE)
				.containsEntry("emptyReply", true);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(snapshot.getFinalText()).isEqualTo("第二次答出来了");
	}

	/** 第一 attempt 已超过首包阈值但未耗尽段预算；第二 attempt 仍须拥有自己的完整首包窗口。 */
	@Test
	void emptyReplyRetryAnchorsFirstByteTimeoutToSecondAttempt() {
		this.properties.getResilience().setFirstByteTimeout(java.time.Duration.ofSeconds(2));
		this.properties.getResilience().setInterEventTimeout(java.time.Duration.ofHours(1));
		this.properties.getResilience().setTotalBudget(java.time.Duration.ofSeconds(8));
		AtomicLong secondAttemptStartedAt = new AtomicLong();
		Flux<ChatResponse> firstAttempt = Flux.concat(
				Flux.just(reasoning("隐藏推理")),
				Flux.just(terminal("stop")).delaySubscription(java.time.Duration.ofMillis(2200L)));
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(firstAttempt, Flux.defer(() -> {
			secondAttemptStartedAt.set(System.currentTimeMillis());
			return Flux.<ChatResponse>never();
		}));

		FrameWire wire = runTurn();

		long secondAttemptMs = System.currentTimeMillis() - secondAttemptStartedAt.get();
		Map<String, Object> error = FrameContract.oneOfType(clientView(wire), "error");
		assertThat(error).containsEntry("code", StreamViolationException.FIRST_BYTE_TIMEOUT);
		assertThat(secondAttemptMs).as("第二 attempt 必须先用自己的 2s 首包窗口，不能继承第一 attempt 的静默")
				.isGreaterThanOrEqualTo(1500L);
	}

	/**
	 * 两次空回复 + 仅 2 次尝试预算：仍必须先发一次 retry，再用唯一终帧收口（不得静默退出）。
	 */
	@Test
	void twoEmptyRepliesWithTwoAttemptsStillEndWithOneRetryAndFailedTerminal() {
		this.properties.getResilience().setMaxAttempts(2);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(terminal("stop")), Flux.just(terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).as("一次 retry + 一个 error 终帧，不得无终态退出")
			.containsExactly("start", "retry", "error");
		assertThat(FrameContract.oneOfType(frames, "error"))
			.containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
	}

	/**
	 * 只有思考、正文和工具均为空且无副作用时允许一次模型步恢复；首段思考只保留、不重发。
	 */
	@Test
	void reasoningOnlyEmptyStopRetriesOnceWithoutReemittingTheFirstSegment() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("先想一下"), terminal("stop")),
					Flux.just(chunk("恢复后的正文"), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.ofType(frames, "retry")).hasSize(1);
		assertThat(FrameContract.ofType(frames, "delta"))
			.filteredOn(frame -> "reasoning".equals(frame.get("kind")))
			.extracting(frame -> frame.get("text"))
			.containsExactly("先想一下");
		FrameContract.assertConformant(frames);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(snapshot.getFinalText()).isEqualTo("恢复后的正文");
		assertThat(persistedHistory(RUN_ID).toString()).contains("先想一下");
		assertThat(persistedHistory(RUN_ID).toString().split("先想一下", -1)).hasSize(2);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
	}

	@Test
	void twoReasoningOnlyRepliesFailAfterOneRetryWithoutLosingEitherSegment() {
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("第一次推理"), terminal("stop")),
					Flux.just(reasoning("第二次推理"), terminal("stop")));

		FrameWire wire = runTurn();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.ofType(frames, "retry")).hasSize(1);
		assertThat(FrameContract.ofType(frames, "delta"))
			.filteredOn(frame -> "reasoning".equals(frame.get("kind")))
			.extracting(frame -> frame.get("text"))
			.containsExactly("第一次推理", "第二次推理");
		Map<String, Object> error = FrameContract.oneOfType(frames, "error");
		assertThat(error).containsEntry("code", ResilientChatService.EMPTY_REPLY_CODE);
		assertThat((String) error.get("message")).isNotBlank().doesNotContain("finishReason", "runId");
		FrameContract.assertConformant(frames);
		verify(this.chatModel, org.mockito.Mockito.times(2)).stream(any(Prompt.class));
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(persistedHistory(RUN_ID).toString()).contains("第一次推理", "第二次推理");
	}

	// ── ⑤ 终态判定函数（参数化，A13/A14） ──

	@ParameterizedTest(name = "isTerminal({0}) == {1}")
	@CsvSource({
			"RUNNING, false",
			"SUSPENDED, false",
			"DONE, true",
			"FAILED, true",
			"CANCELLED, true",
			"REJECTED, false",
			"done, false",
			"UNKNOWN_STATUS, false"
	})
	void isTerminalMatchesTheUnifiedRule(String status, boolean expected) {
		assertThat(RunSnapshot.isTerminal(status)).isEqualTo(expected);
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = { "", " ", "RUNNING " })
	void isTerminalIsStrictAboutNullAndUnknownStrings(String status) {
		assertThat(RunSnapshot.isTerminal(status)).as("null/空串/未知串都不是终态").isFalse();
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private void declareTool(String name, ToolMeta.RiskLevel risk) {
		ToolMeta meta = new ToolMeta();
		meta.setName(name);
		meta.setRiskLevel(risk);
		meta.setChannel(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.getMeta(name)).thenReturn(meta);
	}

	private void seedExecutedTool(String name) {
		PendingToolCall pending = seedExecutedPending(name);
		TestChatServices.factsOf(this.service).seedHistory(SESSION_ID, RUN_ID, List.of(
				assistantToolCall(pending.getToolCallId(), name),
				ToolResponseMessage.builder().responses(List.of(
						new ToolResponseMessage.ToolResponse(pending.getToolCallId(), name, pending.getResultText())))
						.build()));
	}

	private PendingToolCall seedExecutedPending(String name) {
		String id = "call-" + name;
		long now = System.currentTimeMillis();
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setName(name);
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setRequestedAtMs(now);
		pending.setTranscriptSegmentRequired(false);
		this.store.putPending(RUN_ID, pending);
		this.store.claimExecution(RUN_ID, id, "test-instance");
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome("ok");
		pending.setResultText("{\"ok\":true}");
		pending.setExecutedAtMs(now);
		pending.setResolvedAtMs(now);
		this.store.isExecutionCompletedWithLedger(RUN_ID, pending, pending.getResultText(), 0L,
				"test-instance", false);
		return pending;
	}

	private static AssistantMessage assistantToolCall(String id, String name) {
		return AssistantMessage.builder().content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, "{}"))).build();
	}

	private List<Message> persistedHistory(String runId) {
		return TestChatServices.factsOf(this.service).turns(SESSION_ID).stream()
				.filter(turn -> runId.equals(turn.turnId()))
				.reduce((first, second) -> second)
				.map(B1TestFactStore::messagesOf)
				.orElseThrow(() -> new AssertionError("B1 没有本轮 turn: " + runId));
	}

	private FrameWire runTurn() {
		this.store.seedArchive(RUN_ID,
				FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		UiSnapshotTestWiring.seedSnapshotForArchive(this.store, RUN_ID, 1L, 101L);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")), out);
		return wire;
	}

	/**
	 * <b>客户端最终持有的完整帧流</b> = 归档帧 ∪ 实时流帧，按 seq 归并去重。
	 *
	 * <p>
	 * B1（2026-10-20）起 delta 也入档，归档本身就是客户端完整流的超集；这里仍按 seq
	 * 去重合并（归档优先），于是"归档与实时两条通道给的是同一份帧"这一点也被顺带锁住。
	 */
	private List<Map<String, Object>> clientView(FrameWire wire) {
		Map<Long, Map<String, Object>> bySeq = new LinkedHashMap<>();
		for (Map<String, Object> frame : FrameWire.normalize(this.store.events(RUN_ID))) {
			bySeq.putIfAbsent(((Number) frame.get("seq")).longValue(), frame);
		}
		for (Map<String, Object> frame : wire.frames()) {
			if (frame.get("seq") instanceof Number number) {
				bySeq.putIfAbsent(number.longValue(), frame);
			}
		}
		List<Map<String, Object>> all = new ArrayList<>(bySeq.values());
		all.sort(Comparator.comparingLong(frame -> ((Number) frame.get("seq")).longValue()));
		return all;
	}

	private static final class RecordingChatModel implements ChatModel {

		private final org.springframework.ai.openai.OpenAiChatOptions options;
		private final Flux<ChatResponse> responses;
		private final List<Prompt> prompts = new ArrayList<>();

		private RecordingChatModel(org.springframework.ai.openai.OpenAiChatOptions options, Flux<ChatResponse> responses) {
			this.options = options;
			this.responses = responses;
		}

		private RecordingChatModel(org.springframework.ai.openai.OpenAiChatOptions options, Flux<ChatResponse> first,
				Flux<ChatResponse> second) {
			this.options = options;
			this.responses = Flux.defer(() -> this.prompts.size() == 1 ? first : second);
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			this.prompts.add(prompt);
			return this.responses;
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			this.prompts.add(prompt);
			return this.responses.blockFirst();
		}

		@Override
		public org.springframework.ai.chat.prompt.ChatOptions getDefaultOptions() {
			return this.options;
		}
	}

	private static final class RunBlocksRepository implements com.example.configmgr.ai.memory.RunUpsertChatMemoryRepository {

		private final List<Message> window = new ArrayList<>();
		private int deleteCalls;

		@Override
		public List<Message> findByConversationId(String conversationId) {
			return List.copyOf(this.window);
		}

		@Override
		public List<String> findConversationIds() {
			return List.of(SESSION_ID);
		}

		@Override
		public void saveAll(String conversationId, List<Message> messages) {
			this.window.clear();
			this.window.addAll(messages);
		}

		@Override
		public void deleteByConversationId(String conversationId) {
			this.deleteCalls++;
			this.window.clear();
		}

		@Override
		public boolean upsertRun(String conversationId, com.example.configmgr.ai.memory.MemoryTurn turn,
				List<Message> messages, int maxMessages, boolean replaceRunBlock) {
			this.window.addAll(messages);
			return true;
		}

		@Override
		public com.example.configmgr.ai.memory.MemoryWindowSnapshot readWindow(String conversationId) {
			return null;
		}

		@Override
		public boolean replaceWindow(String conversationId,
				com.example.configmgr.ai.memory.MemoryWindowSnapshot baseline, List<Message> messages) {
			this.window.clear();
			this.window.addAll(messages);
			return true;
		}
	}

	private static ChatClient chatClient(Flux<ChatResponse> responses) {
		ChatClient client = mock(ChatClient.class);
		ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
		ChatClient.StreamResponseSpec stream = mock(ChatClient.StreamResponseSpec.class);
		when(client.prompt()).thenReturn(spec);
		when(spec.system(anyString())).thenReturn(spec);
		when(spec.user(anyString())).thenReturn(spec);
		when(spec.advisors(any(java.util.function.Consumer.class))).thenReturn(spec);
		when(spec.toolContext(anyMap())).thenReturn(spec);
		when(spec.toolCallbacks(anyList())).thenReturn(spec);
		when(spec.stream()).thenReturn(stream);
		when(stream.chatResponse()).thenReturn(responses);
		return client;
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal(String finishReason) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason(finishReason).build())));
	}

	private static ChatResponse terminal(String finishReason, int promptTokens, int completionTokens, int reasoningTokens) {
		org.springframework.ai.chat.metadata.DefaultUsage usage = new org.springframework.ai.chat.metadata.DefaultUsage(
				promptTokens, completionTokens, promptTokens + completionTokens, Map.of("reasoningTokens", reasoningTokens));
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason(finishReason).build())),
				org.springframework.ai.chat.metadata.ChatResponseMetadata.builder().usage(usage).build());
	}

	private static ChatResponse toolCallTerminal(String finishReason) {
		AssistantMessage assistant = AssistantMessage.builder().content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("call-length", "function", "list_config_defs", "{}")))
			.build();
		return new ChatResponse(List.of(new Generation(assistant,
				ChatGenerationMetadata.builder().finishReason(finishReason).build())));
	}

	/**
	 * 思考分片（L-91）：Spring AI 1.1.7 用 {@code AssistantMessage} metadata 键
	 * {@code reasoningContent} 携带思考文本（与产品侧 {@code REASONING_METADATA_KEY} 同一拼写）。
	 */
	private static ChatResponse reasoning(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
			.content("")
			.properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, text))
			.build())));
	}
}
