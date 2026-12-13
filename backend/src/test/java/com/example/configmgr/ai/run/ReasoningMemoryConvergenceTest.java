package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <b>L-98</b>：思考全文的<b>写入面</b> —— 落定（{@link ResilientChatService} 的 finish）与
 * 取消半截（cancelTerminal）两条路径，都必须把本轮的 reasoning 全文随 assistant 消息写进
 * 快照与对话记忆（metadata 键 {@value ResilientChatService#REASONING_METADATA_KEY}）。
 *
 * <p>
 * 为什么两条路径都要写：记忆是下一轮请求的唯一历史来源。只写正文不写思考 ⇒ 下一轮
 * {@code ReasoningAwareOpenAiChatModel} 拿不到 {@code reasoning_content}（DeepSeek 带 tools 直接 400）；
 * 取消路径漏写 ⇒ 用户停一次之后，那条历史在后续每一轮都是"缺思考"的。
 *
 * <p>
 * 体积口径：<b>不做人造截断</b>，思考全文随会话记忆走（Redis 会话 TTL 24h 兜底）。
 */
class ReasoningMemoryConvergenceTest {

	private static final String SESSION_ID = "s-reasoning-memory";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "reasoning-memory");

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private RequestContextUtils.SafeCloseable identityScope;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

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

	@BeforeEach
	void setUp() {
		// 快照读口按真实 Redis 语义返回副本：失败/取消收尾先原地改终态再 commitTerminal，
		// 同一引用会让替身读成"已是终态"而拒绝提交，记忆写回因此被跳过。
		this.store.setDeepCopySnapshot(true);
		// 运行期键/进程内注册表一律按身份拼键：整条用例在本轮身份作用域内跑（与生产驱动线程一致）。
		this.identityScope = RequestContextUtils.useContext(TENANT_ID, USER_ID);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		// 续跑按快照冻结的 provider/model 精确绑定：target + forFrozenRequest 两条读口。
		AiConfigService.ChatTarget target = new AiConfigService.ChatTarget(
				new AiConfigService.ResolvedProvider(1L, "test-provider", "http://localhost", "/chat/completions",
						"test-model", "k", "fp", false),
				"test-model", true);
		when(this.providerRegistry.target(any(), anyString())).thenReturn(java.util.Optional.of(target));
		when(this.providerRegistry.forFrozenRequest(any(), anyString(), any(), any(), anyBoolean(), any(), any()))
			.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "l98-reasoning-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		// 归属显式铺：写出器/续跑/记忆写回一律按记录身份定键（0/0 记录会被判身份不可确认）。
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		// 首笔快照必须冻结模型身份：续跑只按快照的 provider/model 精确绑定。
		snapshot.setModelId("test-model");
		// 本轮请求原话：B1 投影据此追加当前 user，终态收敛据此截取当前轮，避免跨轮重复落盘。
		snapshot.setRequestText("1+1 为什么等于 2？");
		// 按轮记忆写回要求本轮起点：0 会被当成"无归属"而跳过写回；终态 transcript 排序也读它。
		snapshot.setCreatedAtMs(1_000L);
		snapshot.setTurnStartedAtMs(999L);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	// ── ① 落定路径 ────────────────────────────────────────────────────────────

	@Test
	void finishWritesTheWholeReasoningIntoMemoryAndSnapshot() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(reasoning("先想一步。"), reasoning("再想一步。"),
				chunk("答案是 2"), terminal("stop")));

		FrameWire wire = runTurn();

		assertThat(wire.frames()).as("思考段按后端帧契约上屏（展示开关只属于前端，不是后端帧契约）")
			.anyMatch(frame -> "reasoning".equals(frame.get("kind")));
		String streamedReasoning = wire.frames().stream()
			.filter(frame -> "delta".equals(frame.get("type")) && "reasoning".equals(frame.get("kind")))
			.map(frame -> (String) frame.get("text"))
			.collect(java.util.stream.Collectors.joining());
		assertThat(streamedReasoning).as("思考帧按到达顺序拼接后是全文").isEqualTo("先想一步。再想一步。");
		AssistantMessage assistant = lastMemoryAssistant();
		assertThat(assistant.getText()).isEqualTo("答案是 2");
		assertThat(assistant.getMetadata()).as("思考全文（两片拼接，不截断）随 assistant 消息进记忆")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "先想一步。再想一步。");
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(lastPersistedAssistantFact().metadata()).as("B1 事实与投影同源")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "先想一步。再想一步。");
	}

	@Test
	void reasoningOnlyFailureKeepsEmptyAssistantInProjectionForNextRequest() {
		this.properties.getResilience().setMaxAttempts(1);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("只想了这一步。"), terminal("length")));

		runTurn();

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
		MessageFact failed = lastPersistedAssistantFact();
		assertThat(failed.parts()).as("失败 assistant 正文为空")
			.noneMatch(part -> "text".equals(part.kind()) && StringUtils.isNotEmpty(part.payload()));
		assertThat(failed.metadata()).containsEntry(ResilientChatService.REASONING_METADATA_KEY, "只想了这一步。");

		List<Message> nextRequest = nextRequestHistory();
		AssistantMessage projected = nextRequest.stream()
			.filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
			.filter(message -> message.getText().isEmpty()).findFirst().orElse(null);
		assertThat(projected).as("空正文 reasoning 事实必须进入下一次请求投影").isNotNull();
		assertThat(projected.getMetadata()).containsEntry(ResilientChatService.REASONING_METADATA_KEY, "只想了这一步。");
	}

	@Test
	void finishKeepsLongReasoningUntruncated() {
		String longReasoning = "长思考。".repeat(2000);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning(longReasoning), chunk("好"), terminal("stop")));

		runTurn();

		assertThat(lastMemoryAssistant().getMetadata())
			.as("体积口径：不做人造截断（" + longReasoning.length() + " 字全文保留）")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, longReasoning);
	}

	@Test
	void finishWithoutReasoningDoesNotFabricateTheKey() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("直接回答"), terminal("stop")));

		runTurn();

		assertThat(lastMemoryAssistant().getMetadata()).doesNotContainKey(ResilientChatService.REASONING_METADATA_KEY);
	}

	// ── ② 取消半截路径 ────────────────────────────────────────────────────────

	@Test
	void cancelTerminalWritesThePartialReasoningAndKeepsTheStoppedMark() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(reasoning("想了第一步，"), chunk("半截")),
				Flux.error(new StreamViolationException(StreamViolationException.CANCELLED, "本轮对话已被取消"))));

		FrameWire wire = runTurn();

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		AssistantMessage assistant = lastMemoryAssistant();
		assertThat(assistant.getText()).isEqualTo("半截");
		assertThat(assistant.getMetadata()).as("取消半截：stopped 与思考全文并存")
			.containsEntry(ResilientChatService.STOPPED_KEY, true)
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "想了第一步，");
		assertThat(assistant.getMetadata()).as("取消不是截断：不得误标 truncated").doesNotContainKey(
				ResilientChatService.TRUNCATED_KEY);
		Map<String, Object> done = doneFrame(wire);
		assertThat(done).containsEntry("cancelled", true);
		assertThat(done).as("取消终帧不得出现 truncated（缺键 = 未截断）")
			.doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
	}

	// ── ②′ 模型输出截断（finish_reason=length）：实时 + 持久两面同判据 ─────────

	@Test
	void finishWithLengthFailsTurnWithTruncatedErrorFrame() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(reasoning("先想"), chunk("半截回答"),
				terminal("length")));

		FrameWire wire = runTurn();

		assertThat(errorFrame(wire)).as("length 是失败终态：错误帧带截断事实与终态信号")
			.containsEntry("code", com.example.configmgr.common.ErrorCodes.UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL)
			.containsEntry("truncated", true)
			.containsEntry("terminalSignal", "finishReason=length");
		assertThat(wire.frames()).as("失败终局不得再出 done 帧")
			.noneMatch(frame -> "done".equals(frame.get("type")));
		RunSnapshot snapshot = this.store.get(RUN_ID);
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.FAILED);
		assertThat(snapshot.asMap()).as("快照保留本轮正文").containsEntry("finalText", "半截回答");
		AssistantMessage assistant = lastMemoryAssistant();
		assertThat(assistant.getText()).as("正文不被截断改写").isEqualTo("半截回答");
		assertThat(assistant.getMetadata())
			.as("思考全文与失败码随消息保留；截断事实在终帧，不在历史 metadata")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "先想")
			.containsEntry(com.example.configmgr.ai.history.TranscriptEntries.ERROR_CODE_KEY,
					com.example.configmgr.common.ErrorCodes.UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL)
			.doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
		assertThat(lastPersistedAssistantFact().metadata()).as("B1 事实与投影同源")
			.containsEntry(com.example.configmgr.ai.history.TranscriptEntries.ERROR_CODE_KEY,
					com.example.configmgr.common.ErrorCodes.UPSTREAM_STREAM_INCOMPLETE_AFTER_PARTIAL)
			.doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
	}

	@Test
	void finishWithStopDoesNotMarkTruncated() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("完整回答"), terminal("stop")));

		FrameWire wire = runTurn();

		assertThat(lastMemoryAssistant().getMetadata()).doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
		assertThat(lastPersistedAssistantFact().metadata()).doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
		assertThat(doneFrame(wire)).as("正常 stop 不是截断").doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
	}

	// ── ③ 记忆整体覆盖写路径（convergeMemory）不许吃掉元数据 ──────────────────

	@Test
	void convergeMemoryKeepsPreviousRoundsReasoningWhileAppendingTheNewOne() {
		// 上一轮已落在 B1：续跑历史由事实投影重建，当前 user 由请求原话追加，
		// 终态收敛按"最后一个真实 user"截取当前轮，上一轮的 assistant 不重复落盘。
		TestChatServices.seedHistory(this.service, SESSION_ID, List.of(new UserMessage("上一轮的问题"),
				AssistantMessage.builder()
					.content("上一轮的回答")
					.properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "上一轮的思考"))
					.build()));

		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("这一轮的思考"), chunk("这一轮的回答"), terminal("stop")));

		runTurn();

		List<Message> written = nextRequestHistory();
		assertThat(written).hasSize(4);
		assertThat(written.get(1).getMetadata()).as("历史轮次的思考不因整体覆盖写而丢失")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "上一轮的思考");
		assertThat(written.get(3).getMetadata()).containsEntry(ResilientChatService.REASONING_METADATA_KEY,
				"这一轮的思考");
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private FrameWire runTurn() {
		this.store.seedArchive(RUN_ID, FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		UiSnapshotTestWiring.seedSnapshotForArchive(this.store, RUN_ID, TENANT_ID, USER_ID);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("1+1 为什么等于 2？")),
				out);
		wire.frames();
		return wire;
	}

	/** 终帧（done），断言本轮确实产出终态；缺帧直接失败。 */
	private static Map<String, Object> doneFrame(FrameWire wire) {
		return wire.frames().stream()
			.filter(frame -> "done".equals(frame.get("type")))
			.findFirst()
			.orElseThrow(() -> new AssertionError("本轮没有 done 终帧：" + wire.types()));
	}

	/** 失败终帧（error），断言本轮确实以失败收尾；缺帧直接失败。 */
	private static Map<String, Object> errorFrame(FrameWire wire) {
		return wire.frames().stream()
			.filter(frame -> "error".equals(frame.get("type")))
			.findFirst()
			.orElseThrow(() -> new AssertionError("本轮没有 error 终帧：" + wire.types()));
	}

	/**
	 * 下一次模型请求会拿到的历史：走服务真实的 B1 投影（b1History），只去掉 system。
	 * 不读 ChatMemory：B2 起事实存储是唯一记忆写口。
	 */
	@SuppressWarnings("unchecked")
	private List<Message> nextRequestHistory() {
		List<Message> history = (List<Message>) ReflectionTestUtils.invokeMethod(this.service, "b1History",
				this.store.get(RUN_ID));
		return history.stream()
			.filter(message -> message.getMessageType() != MessageType.SYSTEM)
			.toList();
	}

	private AssistantMessage lastMemoryAssistant() {
		List<Message> written = nextRequestHistory();
		Message last = written.getLast();
		assertThat(last).isInstanceOf(AssistantMessage.class);
		return (AssistantMessage) last;
	}

	/** 落盘事实里的最后一条 assistant：证明 metadata 经事实 JSON 往返后仍然原样。 */
	private MessageFact lastPersistedAssistantFact() {
		List<TurnFact> turns = TestChatServices.factsOf(this.service).turns(SESSION_ID);
		TurnFact last = turns.getLast();
		return last.messages().stream()
			.filter(message -> "assistant".equals(message.role()))
			.reduce((first, second) -> second)
			.orElseThrow(() -> new AssertionError("B1 事实里没有 assistant 消息"));
	}

	private static ChatResponse reasoning(String text) {
		return new ChatResponse(List.of(new Generation(
				AssistantMessage.builder().content("").properties(Map.of("reasoningContent", text)).build())));
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal(String finishReason) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason(finishReason).build())));
	}

}
