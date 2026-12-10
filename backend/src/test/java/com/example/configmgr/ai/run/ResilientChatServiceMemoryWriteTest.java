package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.context.ContextCompactor;
import com.example.configmgr.ai.context.ContextLimitResolver;
import com.example.configmgr.ai.context.InMemoryContextStateStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MemoryTurn;
import com.example.configmgr.ai.memory.MemoryWindowSnapshot;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.RunMemoryMerge;
import com.example.configmgr.ai.memory.RunUpsertChatMemoryRepository;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 记忆边界的生产写入面：{@link ResilientChatService} 注入<b>按轮合并</b>仓储
 * （{@link RunUpsertChatMemoryRepository}）后，轮末收敛直落 {@code upsertRun} —— 不经
 * {@code MessageWindowChatMemory.add} 的整窗覆盖，也不再先 {@code clear}，更不用整窗 {@code saveAll}
 * （那会把同会话另一条 run 的成功轮删掉）。
 *
 * <p>四条锁：
 * <ol>
 * <li>普通收尾：一次 {@code upsertRun}，{@link ChatMemory} 的 {@code clear/add} 与 {@code saveAll} 零调用；</li>
 * <li>{@code upsertRun} 失败：旧历史保持可读，本轮仍正常收尾；</li>
 * <li>失败只 WARN 的旧口径保留，但<b>同时</b>进统一降级计数
 * （{@link RedisDegradation#W1_MEMORY_WRITE}，{@code /api/ai/health} 的
 * {@code redis.degradations} 可见）—— 刷新可能丢本轮历史，不能只留一行会被轮询刷掉的日志；</li>
 * <li>空窗：仍是一次写入（只清本 run 的块），不把"空"当成"不写"；</li>
 * <li>窗口裁剪/思考元数据语义不变（沿用 {@code trimKeepingToolPairs} / maxMessages）；</li>
 * <li>两条 run 先后收敛到同一个会话：<b>两条都在窗口里</b>（按各自起点排序）—— 这是本批的验收面。</li>
 * </ol>
 *
 * <p><b>不重试、不改写协议</b>：一次失败的写只记一次计数（在 {@code persistMemory} 的唯一 catch 里），
 * 不重放、不改变 `upsertRun` 的调用形态。
 */
@ExtendWith(OutputCaptureExtension.class)
class ResilientChatServiceMemoryWriteTest {

	private static final String RUN_ID = "run-memory-write";

	private static final String SESSION_ID = "s-memory-write";

	private static final String RUN_B_ID = "run-memory-write-b";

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

	private final RecordingRepository repository = new RecordingRepository();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	@BeforeEach
	void setUp() {
		// 快照读口按真实 Redis 语义返回副本：取消收尾先原地改终态再 commitTerminal，
		// 同一引用会让替身读成"已是终态"而拒绝提交，记忆写回因此被跳过。
		this.store.setDeepCopySnapshot(true);
		// 运行期键/进程内注册表一律按身份拼键：整条用例在本轮身份作用域内跑（与生产驱动线程一致）。
		this.identityScope = RequestContextUtils.useContext(TENANT_ID, USER_ID);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		// 续跑按快照冻结的 provider/model 精确绑定（不再走 current()）：target + forFrozenRequest 两条读口。
		AiConfigService.ChatTarget target = new AiConfigService.ChatTarget(
				new AiConfigService.ResolvedProvider(1L, "test-provider", "http://localhost",
						"/chat/completions", "test-model", "k", "fp", false),
				"test-model", true);
		when(this.providerRegistry.target(any(), anyString())).thenReturn(java.util.Optional.of(target));
		when(this.providerRegistry.forFrozenRequest(any(), anyString(), any(), any(),
				org.mockito.ArgumentMatchers.anyBoolean(), any(), any())).thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "memory-write-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.repository, this.codec,
				this.store, this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		// 终态 transcript 写点已进入生产路径：注入永远接受的替身，否则终帧会被 AI_TRANSCRIPT_WRITE_FAILED 拒绝，
		// 连带跳过记忆收敛（本类要断言的是记忆写回，不是 transcript 的持久化实现）。
		com.example.configmgr.ai.history.ConversationTranscriptStore transcript = mock(
				com.example.configmgr.ai.history.ConversationTranscriptStore.class);
		when(transcript.append(any(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
		ReflectionTestUtils.setField(this.service, "transcript", transcript);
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
		// 按轮记忆写回要求本轮起点（MemoryTurn 的所有权字段）：0 会被当成"无归属"而跳过写回；
		// 终态 transcript 排序同样要求 createdAtMs/turnStartedAtMs 都为正。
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

	@Test
	void normalFinishWritesOnceThroughTheRunScopedEntryAndNeverClearsChatMemory() {
		RunSnapshot seeded = this.store.get(RUN_ID);
		seeded.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("第一轮问题"))));
		this.store.save(seeded);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("答案"), terminal("stop")));

		runTurn();

		assertThat(this.repository.writes).isEqualTo(1);
		List<Message> written = this.repository.findByConversationId(SESSION_ID);
		assertThat(written).hasSize(2);
		assertThat(written.get(0)).isInstanceOf(UserMessage.class);
		assertThat(((AssistantMessage) written.get(1)).getText()).isEqualTo("答案");
		assertThat(this.repository.ops).as("按轮合并写入口（不是整窗 saveAll）").containsExactly("upsertRun");
		verify(this.chatMemory, never()).clear(anyString());
		verify(this.chatMemory, never()).add(anyString(), anyList());
	}

	@Test
	void failedRunUpsertKeepsTheOldHistoryAndDoesNotClearFirst() {
		List<Message> old = List.of(new UserMessage("旧历史"));
		this.repository.seed(SESSION_ID, old);
		this.repository.failOnWrite = true;
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("新答案"), terminal("stop")));

		runTurn();

		assertThat(this.repository.findByConversationId(SESSION_ID)).hasSize(1)
			.first()
			.isInstanceOf(UserMessage.class);
		assertThat(this.repository.ops).containsExactly("upsertRun");
		assertThat(this.store.get(RUN_ID).getStatus()).as("记忆写失败不得让本轮对话失败").isEqualTo(RunSnapshot.DONE);
		verify(this.chatMemory, never()).clear(anyString());
	}

	/**
	 * 记忆写回失败必须<b>同时</b>满足两条：WARN 保留（现场可读）与统一降级计数恰好 +1（/health 可见）。
	 *
	 * <p>旧口径只有 WARN：日志会被轮询节拍刷掉，且无法按事件聚合 —— 而这里的失败意味着
	 * <b>刷新可能丢掉本轮历史</b>，属于必须可观测的降级。
	 *
	 * <p>kill：在 catch 之外再计一次（或同时计 WARN/计数两处）⇒ 计数变成 2，本用例变红。
	 */
	@Test
	void failedRunUpsertIsCountedExactlyOnceAndStillWarns(CapturedOutput output) {
		this.repository.failOnWrite = true;
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("新答案"), terminal("stop")));
		long before = RedisDegradation.count(RedisDegradation.W1_MEMORY_WRITE);

		runTurn();

		assertThat(RedisDegradation.count(RedisDegradation.W1_MEMORY_WRITE))
			.as("一次失败的整窗写 = 一次降级计数（不重试、不重复计）").isEqualTo(before + 1);
		assertThat(output.getAll()).as("WARN 必须保留（带 stage 与 sessionId）")
			.contains("memory convergence failed")
			.contains(SESSION_ID);
	}

	/** 正常写回不得把降级计数打脏（"从没失败过"与"计数面没接线"必须可区分）。 */
	@Test
	void successfulRunUpsertDoesNotTouchTheDegradationCounter() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("答案"), terminal("stop")));
		long before = RedisDegradation.count(RedisDegradation.W1_MEMORY_WRITE);

		runTurn();

		assertThat(RedisDegradation.count(RedisDegradation.W1_MEMORY_WRITE)).isEqualTo(before);
	}

	@Test
	void nullWindowIsWarnedNotTreatedAsDelete() {
		List<Message> old = List.of(new UserMessage("旧历史"));
		this.repository.seed(SESSION_ID, old);

		this.service.persistMemory(RUN_ID, SESSION_ID, null, "null-window");

		assertThat(this.repository.writes).as("null 不得被当作空窗写回").isZero();
		assertThat(this.repository.ops).isEmpty();
		assertThat(this.repository.findByConversationId(SESSION_ID)).hasSize(1);
	}

	@Test
	void emptyWindowStillWritesOnceAndRemovesOnlyThisRunsBlock() {
		RunSnapshot seeded = this.store.get(RUN_ID);
		seeded.setMessageJson(this.codec.serializeAll(List.of(new SystemMessage("只有系统提示"))));
		this.store.save(seeded);
		// 另一个 run 的成功轮：空窗收敛只清本 run 的块，别的 run 的块必须保留（不删整窗）
		this.repository.upsertRun(SESSION_ID, new MemoryTurn("run-old", 1_000L), List.of(new UserMessage("旧历史")), 40,
				true);
		this.repository.ops.clear();
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.error(new StreamViolationException(StreamViolationException.CANCELLED, "本轮已取消")));

		this.store.seedArchive(RUN_ID, FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		// 已有归档流必须配权威 UI 快照：缺快照时终态投影按生产语义失败关闭，根本走不到取消收尾。
		UiSnapshotTestWiring.seedSnapshotForArchive(this.store, RUN_ID, TENANT_ID, USER_ID);
		SseChatEmitter out = this.registry.of(RUN_ID);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new SystemMessage("只有系统提示")), out);

		assertThat(this.repository.ops).containsExactly("upsertRun");
		assertThat(this.repository.findByConversationId(SESSION_ID)).extracting(Message::getText)
			.as("空的收敛不删别的 run 的块").containsExactly("旧历史");
		assertThat(this.repository.deletes).isZero();
		verify(this.chatMemory, never()).clear(anyString());
	}

	@Test
	void maxMessagesStillTrimsTheWindowKeepingToolPairs() {
		this.properties.getMemory().setMaxMessages(2);
		RunSnapshot seeded = this.store.get(RUN_ID);
		seeded.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("第一轮问题"),
				AssistantMessage.builder().content("第一轮回答").build())));
		this.store.save(seeded);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("第二轮回答"), terminal("stop")));

		SseChatEmitter out = runTurn();

		assertThat(this.repository.findByConversationId(SESSION_ID)).hasSize(2);
		assertThat(((AssistantMessage) this.repository.findByConversationId(SESSION_ID).get(1)).getText())
			.isEqualTo("第二轮回答");
		// 输入历史 + 本轮回答 = 3 条；maxMessages=2 ⇒ 裁掉最旧一条（第一轮问题）
		assertThat(this.repository.findByConversationId(SESSION_ID).get(0)).isInstanceOf(AssistantMessage.class);
	}

	/**
	 * 同一会话的两条 run 先后收敛：<b>两条都在窗口里</b>，按各自快照创建时刻排序。
	 *
	 * <p>这是"挂起轮 A + 新轮 B 整窗覆盖互删"在服务写入口上的验收面：任一 run 的收敛都不得删掉
	 * 另一条 run 的成功轮（{@code /history} 只读这份窗口）。
	 */
	@Test
	void twoRunsConvergingOnTheSameSessionBothStayInTheWindow() {
		RunSnapshot runA = this.store.get(RUN_ID);
		runA.setCreatedAtMs(1_000L);
		this.store.save(runA);
		RunSnapshot runB = this.store.seedRun(RUN_B_ID, SESSION_ID);
		runB.setTenantId(TENANT_ID);
		runB.setUserId(USER_ID);
		runB.setModelId("test-model");
		runB.setContext(AiContext.empty().toMap());
		runB.setCreatedAtMs(2_000L);
		runB.setTurnStartedAtMs(1_999L);
		this.store.save(runB);
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("A答"), terminal("stop")))
			.thenReturn(Flux.just(chunk("B答"), terminal("stop")));

		drive(RUN_ID, "A问");
		drive(RUN_B_ID, "B问");

		List<Message> window = this.repository.findByConversationId(SESSION_ID);
		assertThat(window).extracting(Message::getText).as("两条 run 的成功轮都必须留在窗口里")
			.containsExactly("A问", "A答", "B问", "B答");
		assertThat(RunMemoryMerge.runIdOf(window.get(0))).isEqualTo(RUN_ID);
		assertThat(RunMemoryMerge.runIdOf(window.get(3))).isEqualTo(RUN_B_ID);
	}

	private void drive(String runId, String question) {
		RunSnapshot snapshot = this.store.get(runId);
		snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage(question))));
		this.store.save(snapshot);
		this.store.seedArchive(runId, FrameContract.fixture("start", 1L, "runId", runId, "sessionId", SESSION_ID));
		UiSnapshotTestWiring.seedSnapshotForArchive(this.store, runId, TENANT_ID, USER_ID);
		this.service.driveResumed(runId, SESSION_ID, AiContext.empty(), new ArrayList<>(List.of(new UserMessage(question))),
				this.registry.of(runId));
	}

	@Test
	void parkedCancellationSettlesHistoryFramesAndEstimatedContext() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setModelId("test-model");
		snapshot.setAssistantContent("未完成的半截正文");
		snapshot.setAssistantMetadata(Map.of("provider_trace", "opaque-value"));
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-parked-cancel");
		pending.setName("start_publish");
		pending.setType("function");
		pending.setArguments("{}");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(pending)));
		snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("请发布"))));
		this.store.save(snapshot);
		this.store.putPending(RUN_ID, pending);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);
		// 归档已由 out.start 建立，但权威 UI 快照必须显式铺：缺快照时终态投影失败关闭，
		// 取消收尾与记忆写回都不会发生（生产语义，不放宽）。
		UiSnapshotTestWiring.seedSnapshotForArchive(this.store, RUN_ID, TENANT_ID, USER_ID);
		InMemoryContextStateStore contextStore = new InMemoryContextStateStore();
		ReflectionTestUtils.setField(this.service, "contextCompactor", new ContextCompactor(this.properties,
				new ContextLimitResolver((providerId, modelId) -> 128000), contextStore, null));
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);
		ResumeService resume = new ResumeService(this.store, this.registry, this.codec, this.service,
				mock(SpToolCallingManager.class), mock(ThreadPoolTaskExecutor.class),
				this.properties, this.cancellations, new ToolResultLimiter(this.properties));

		ResumeService.ResumeResult result = resume.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_CANCELLED);
		assertThat(FrameContract.types(wire.frames())).contains("done");
		assertThat(FrameContract.oneOfType(wire.frames(), "done")).containsEntry("cancelled", true)
			.containsEntry("userStopped", true);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(this.store.pending(RUN_ID, "call-parked-cancel").getStatus()).isEqualTo(PendingToolCall.CANCELLED);
		assertThat(contextStore.read(SESSION_ID).usedTokens()).isPositive();
		assertThat(contextStore.read(SESSION_ID).est()).isTrue();
		assertThat(this.repository.findByConversationId(SESSION_ID)).anySatisfy(message -> {
			assertThat(message).isInstanceOf(AssistantMessage.class);
			AssistantMessage assistant = (AssistantMessage) message;
			assertThat(assistant.getText()).isEqualTo("未完成的半截正文");
			assertThat(assistant.getMetadata()).containsEntry("provider_trace", "opaque-value")
				.containsEntry("stopped", true);
		});
	}

	@Test
	void replacementCharactersAreObservedWithoutChangingText(CapturedOutput output) {
		String original = "前\uFFFD中\uFFFD后";
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk(original), terminal("stop")));

		SseChatEmitter out = runTurn();

		assertThat(this.store.events(RUN_ID)).filteredOn(frame -> "delta".equals(frame.get("type")))
			.singleElement()
			.satisfies(frame -> assertThat(frame.get("text")).isEqualTo(original));
		assertThat(this.repository.findByConversationId(SESSION_ID)).last()
			.satisfies(message -> assertThat(message.getText()).isEqualTo(original));
		assertThat(output.getAll()).contains("replacementCount=2", "textLength=" + original.length(),
				"firstReplacementOffset=" + original.indexOf('\uFFFD'), "runId=" + RUN_ID)
			.doesNotContain("text=" + original);
		assertThat(out.lastIssuedSeq()).isPositive();
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private SseChatEmitter runTurn() {
		this.store.seedArchive(RUN_ID, FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		UiSnapshotTestWiring.seedSnapshotForArchive(this.store, RUN_ID, TENANT_ID, USER_ID);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("第一轮问题")), out);
		wire.frames();
		return out;
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal(String finishReason) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason(finishReason).build())));
	}

	/** 记录型仓储：按轮合并（真合并，不是打桩），并能注失败以验证旧历史保留。 */
	private static final class RecordingRepository implements RunUpsertChatMemoryRepository {

		private final Map<String, List<Message>> store = new LinkedHashMap<>();

		private final List<String> ops = new ArrayList<>();

		private List<Message> lastWrite = List.of();

		private int writes;

		private int deletes;

		private boolean failOnWrite;

		/** 会话级合并版本（与真实仓储同口径：每次成功写入 +1，供整窗写回的 CAS 基线用）。 */
		private long version;

		void seed(String conversationId, List<Message> messages) {
			this.store.put(conversationId, new ArrayList<>(messages));
		}

		@Override
		public List<String> findConversationIds() {
			return new ArrayList<>(this.store.keySet());
		}

		@Override
		public List<Message> findByConversationId(String conversationId) {
			return List.copyOf(this.store.getOrDefault(conversationId, List.of()));
		}

		@Override
		public boolean upsertRun(String conversationId, MemoryTurn turn, List<Message> messages, int maxMessages,
				boolean replaceRunBlock) {
			this.ops.add("upsertRun");
			this.writes++;
			if (this.failOnWrite) {
				throw new IllegalStateException("redis down");
			}
			List<Message> merged = RunMemoryMerge.merge(this.store.getOrDefault(conversationId, List.of()), messages,
					turn, replaceRunBlock, maxMessages);
			this.lastWrite = List.copyOf(merged);
			if (merged.isEmpty()) {
				this.store.remove(conversationId);
				this.deletes++;
			}
			else {
				this.store.put(conversationId, new ArrayList<>(merged));
			}
			this.version++;
			return true;
		}

		@Override
		public MemoryWindowSnapshot readWindow(String conversationId) {
			return new MemoryWindowSnapshot(this.version, 0L, findByConversationId(conversationId));
		}

		@Override
		public boolean replaceWindow(String conversationId, MemoryWindowSnapshot baseline, List<Message> messages) {
			this.ops.add("replaceWindow");
			if (this.failOnWrite) {
				throw new IllegalStateException("redis down");
			}
			if (baseline == null || baseline.version() != this.version) {
				return false;
			}
			this.writes++;
			this.lastWrite = messages == null ? List.of() : List.copyOf(messages);
			if (messages == null || messages.isEmpty()) {
				this.store.remove(conversationId);
				this.deletes++;
			}
			else {
				this.store.put(conversationId, new ArrayList<>(messages));
			}
			this.version++;
			return true;
		}

		@Override
		public void saveAll(String conversationId, List<Message> messages) {
			this.ops.add("saveAll");
			this.writes++;
			this.lastWrite = messages == null ? List.of() : List.copyOf(messages);
			if (this.failOnWrite) {
				throw new IllegalStateException("redis down");
			}
			if (messages == null || messages.isEmpty()) {
				this.store.remove(conversationId);
				this.deletes++;
				return;
			}
			this.store.put(conversationId, new ArrayList<>(messages));
		}

		@Override
		public void deleteByConversationId(String conversationId) {
			this.ops.add("delete");
			this.store.remove(conversationId);
			this.deletes++;
		}

	}

}
