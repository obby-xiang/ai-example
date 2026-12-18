package com.example.configmgr.ai.memory;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import com.example.configmgr.ai.config.AiModelConfig;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.context.ContextCompactor;
import com.example.configmgr.ai.context.ContextLimitResolver;
import com.example.configmgr.ai.context.ContextState;
import com.example.configmgr.ai.context.ContextTrigger;
import com.example.configmgr.ai.context.InMemoryContextStateStore;
import com.example.configmgr.ai.context.RollingSummarizer;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.observe.RedisDegradation;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiChatRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.test.util.ReflectionTestUtils;

import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <b>压缩 / 记忆窗口的写回必须落到 Redis 窗口</b>（KQC C-08 / C-13 回归）。
 *
 * <h2>被钉住的回归</h2>
 * 压缩与记忆窗口是<b>跨 run 的整窗改写</b>：L1 把旧工具结果换成占位符、L2 用摘要折叠旧轮、L3 丢最旧
 * 的轮次 —— 被改写的大多属于<b>别的 run</b>的块。若这类写回也走"按 run upsert"，改写会被跳过
 * （别的块以"当前窗口"为准），于是台账说压了、窗口却没动：下一轮模型仍看到原文（C-08 找不到占位符），
 * 压缩档位与占用也对不上（C-13）。
 *
 * <p>本组直接读<b>Redis 窗口</b>（{@code findByConversationId}）断言 L1/L2/L3 的产物真的可读回，
 * 且当前轮自己的消息仍然写得进去（轮末 converge 不受影响）。
 */
class MemoryCompactionWriteBackTest {

	private static final String SESSION_ID = "s-compaction-writeback";

	private static final String RUN_ID = "run-compaction-writeback";

	private static final long TENANT = 7L;

	private static final long USER = 701L;

	private static final String TOOL_PAYLOAD_MARKER = "原始工具结果正文";

	private static final String BIG_TOOL_PAYLOAD = TOOL_PAYLOAD_MARKER + "长".repeat(4_000);

	private final FakeMemoryRedis fake = new FakeMemoryRedis();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final java.util.concurrent.atomic.AtomicInteger windowReplacements = new java.util.concurrent.atomic.AtomicInteger();

	private final RedisChatMemoryRepository repository = new RedisChatMemoryRepository(this.fake.redis, this.codec,
			Duration.ofHours(24)) {
		@Override
		public boolean isWindowReplaced(String conversationId, MemoryWindowSnapshot baseline, List<Message> messages) {
			windowReplacements.incrementAndGet();
			return super.isWindowReplaced(conversationId, baseline, messages);
		}
	};

	private final AiProperties properties = new AiProperties();

	private final ChatMemory chatMemory = new AiModelConfig().chatMemory(this.repository, this.properties);

	/**
	 * 快照替身补上"创建时落历史"这一步（真实 {@code RunStore#create} 会写 {@code messageJson}，
	 * 进程内替身只顾了身份/状态/上下文）。不补的话本轮 converge 拿不到历史，
	 * "轮末写回仍按 run 合并"这一面就测不到。
	 */
	private final InMemoryRunStore store = new InMemoryRunStore(true) {
		@Override
		public RunSnapshot create(String runId, String sessionId, AiContext context, List<Message> history,
				MessageJsonCodec codec, Long providerId, String modelId, RunSnapshot.FrozenParams frozen) {
			RunSnapshot snapshot = super.create(runId, sessionId, context, history, codec, providerId, modelId, frozen);
			snapshot.setMessageJson(codec.serializeAll(history));
			save(snapshot);
			return snapshot;
		}

		@Override
		public java.util.Set<String> sessionRunIds(String sessionId) {
			// 会话→run 索引的进程内等价面：首轮探针不再因无 Redis 抛 AiStateUnavailableException。
			return java.util.Set.of(RUN_ID);
		}
	};

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final InMemoryContextStateStore contextStore = new InMemoryContextStateStore();

	private ContextCompactor compactor;

	private final ChatModel chatModel = mock(ChatModel.class);

	private final ChatClient chatClient = mock(ChatClient.class);

	private final ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);

	private final ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	/** B2 展示历史写点：轻装配下 transcript 为 null 会把终态写成 AI_TRANSCRIPT_WRITE_FAILED。 */
	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final ProviderRuntime runtime = new ProviderRuntime(7L, "deepseek", "test-model",
			"http://placeholder", "/chat/completions", "7|fp|u|p",
			org.springframework.ai.openai.OpenAiChatOptions.builder().build(), null, this.chatModel, this.chatClient);

	private ScheduledExecutorService watchdogExecutor;

	private RequestContextUtils.SafeCloseable identity;

	private ResilientChatService service;

	private PromptRecordingModel advisorModel;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(TENANT, USER);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "compaction-writeback-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.repository, this.codec,
				this.store, this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		// 真实装配里 transcript 是 @Autowired 字段；轻装配必须显式补一个可用写点，否则终态被判
		// AI_TRANSCRIPT_WRITE_FAILED 并提前退出轮末记忆收敛。
		when(this.transcript.isAppended(anyString(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
		ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
		this.repository.setActiveRunLookup(this.store::activeRunIds);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.contextBuilder.buildContextMessage(any())).thenReturn("workspace");
		when(this.sessionService.hasExistingSession(SESSION_ID)).thenReturn(true);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(this.runtime);
		when(this.providerRegistry.isUserParamsAllowed()).thenReturn(false);
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		// 当前轮的 run 归属需要非零起点（MemoryTurn.of 对 createdAt<=0 返回 null，合并会拒绝“无主消息”）。
		snapshot.setCreatedAtMs(System.currentTimeMillis());
		snapshot.setUpdatedAtMs(System.currentTimeMillis());
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
		stubFluentChain();
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		this.identity.close();
	}

	/** L1：旧 run 的工具结果被换成占位符 —— 必须能从 Redis 窗口读回（原文不再出现）。 */
	@Test
	void l1ClearedToolResultsAreReadableBackFromTheRedisWindow() {
		installCompactor(null);
		this.properties.getContext().setKeepToolPairs(0);
		seedContext("none", 85_000);
		seedWindow(l1Turns());

		runChat();

		assertThat(this.contextStore.read(SESSION_ID).level()).as("前置：压缩真的跑到了 L1").isEqualTo("L1");
		assertThat(toolPayload("c-1")).as("L1 占位符必须真的写进窗口（不是只写台账）")
			.startsWith(com.example.configmgr.ai.context.ToolResultClearing.PLACEHOLDER_PREFIX);
		assertThat(windowText()).as("原文不得再出现在窗口里").doesNotContain(TOOL_PAYLOAD_MARKER);
	}

	/** L2：摘要必须落进窗口，被折叠的旧轮不再出现；最近若干轮保留。 */
	@Test
	void l2SummaryIsReadableBackFromTheRedisWindow() {
		installCompactor((system, user, promptRuntime) -> "摘要正文");
		this.properties.getContext().setHysteresisPercent(100);
		seedContext("L1", 95_000);
		seedWindow(longTurns());

		runChat();

		assertThat(this.contextStore.read(SESSION_ID).level()).as("前置：压缩真的跑到了 L2").isEqualTo("L2");
		List<String> window = windowText();
		assertThat(window).as("L2 摘要必须真的写进窗口")
			.anyMatch(text -> text.startsWith(RollingSummarizer.SUMMARY_PREFIX));
		// 摘要必须留在窗口最前、且不被本轮收敛收养（否则它会漂到中间、占掉 pin 位置，窗口再压不下去）
		assertThat(window.get(0)).as("摘要在窗口最前").startsWith(RollingSummarizer.SUMMARY_PREFIX);
		assertThat(RunMemoryMerge.runIdOf(this.repository.findByConversationId(SESSION_ID).get(0)))
			.as("摘要不属于任何 run").isNull();
		assertThat(window).as("被摘要折叠的旧轮不得还在窗口里").doesNotContain("第1轮问题");
		assertThat(window).as("最近的轮次必须保留").contains("第9轮问题");
	}

	/** L3：被硬裁掉的旧轮必须从窗口消失（会话真的变短，而不是只改了台账）。 */
	@Test
	void l3TrimmedTurnsAreRemovedFromTheRedisWindow() {
		installCompactor(null);
		this.properties.getContext().setHysteresisPercent(100);
		seedContext("L2", 109_500);
		seedWindow(longTurns());

		runChat();

		assertThat(this.contextStore.read(SESSION_ID).level()).as("前置：压缩真的跑到了 L3").isEqualTo("L3");
		List<String> window = windowText();
		assertThat(window).as("L3 丢掉的最旧轮次不得还在窗口里").doesNotContain("第1轮问题");
		assertThat(window).contains("第9轮问题");
		assertThat(window).as("本轮自己的消息仍写回（轮末 converge 不受影响）").contains("你好", "好了");
	}

	/**
	 * <b>压缩写回与并发写者的交错</b>：压缩算完之后（快照已读）另一条 run 落了新消息 ⇒ 本次整窗写回
	 * 必须放弃：新消息不得被压缩前的旧内容覆盖，且放弃要 WARN + W1（否则台账说压了、窗口没动）。
	 */
	@Test
	void compactionWriteIsAbandonedAndCountedWhenAnotherWriterLands() {
		installCompactor(null);
		this.properties.getContext().setKeepToolPairs(0);
		seedContext("none", 85_000);
		seedWindow(l1Turns());
		long w1Before = RedisDegradation.count(RedisDegradation.W1_MEMORY_WRITE);
		RedisChatMemoryRepository otherInstance = new RedisChatMemoryRepository(this.fake.redis, this.codec,
				Duration.ofHours(24));
		java.util.concurrent.atomic.AtomicBoolean injected = new java.util.concurrent.atomic.AtomicBoolean();
		this.fake.beforeScript = () -> {
			if (!injected.compareAndSet(false, true)) {
				return;
			}
			// 压缩正在落盘前的这一拍，另一条 run 写下自己的成功轮（推进窗口版本）
			otherInstance.isRunUpserted(SESSION_ID, new MemoryTurn("run-concurrent", 99_000L),
					List.of(new UserMessage("并发写者的问题"), AssistantMessage.builder().content("并发写者的回答").build()),
					40, true);
		};

		runChat();

		assertThat(windowText()).as("并发写者的新消息不得被压缩的旧内容覆盖").contains("并发写者的问题", "并发写者的回答");
		// 被放弃的是"整窗替换"（摘要/裁剪不落地）；L1 的**清除**仍会经轮末收敛的单调规则落地 ——
		// 那是只减不增的无损动作（原文在台账/归档里），不构成对并发写者内容的覆盖。
		assertThat(windowText()).as("并发写者的块没有被整窗 payload 冲掉").contains("第一轮回答");
		assertThat(RedisDegradation.count(RedisDegradation.W1_MEMORY_WRITE))
			.as("放弃也是一次没落地的写回：必须计入 W1，不能静默").isEqualTo(w1Before + 1);
	}

	@Test
	void l2CasConflictRecomputesAgainstTheLatestWindowBeforeTheRealAdvisorReadsIt() {
		installCompactor((system, user, promptRuntime) -> "重算后的摘要");
		this.properties.getContext().setHysteresisPercent(100);
		seedContext("L1", 95_000);
		seedWindow(longTurns());
		useRealAdvisor();
		RedisChatMemoryRepository otherInstance = new RedisChatMemoryRepository(this.fake.redis, this.codec,
				Duration.ofHours(24));
		java.util.concurrent.atomic.AtomicBoolean injected = new java.util.concurrent.atomic.AtomicBoolean();
		this.fake.beforeScript = () -> {
			if (!injected.compareAndSet(false, true)) {
				return;
			}
			otherInstance.isRunUpserted(SESSION_ID, new MemoryTurn("run-concurrent", 99_000L),
					List.of(new UserMessage("并发写者的问题"), AssistantMessage.builder().content("并发写者的回答").build()),
					40, true);
		};

		runChat();

		List<String> window = windowText();
		assertThat(window).as("并发写者必须保留").contains("并发写者的问题", "并发写者的回答");
		assertThat(window).as("重算成功后不得留下摘要折叠前的原文").doesNotContain("第1轮问题");
		assertThat(window.stream().filter(text -> text.startsWith(RollingSummarizer.SUMMARY_PREFIX)))
			.as("窗口只有一份摘要").hasSize(1);
		assertThat(this.advisorModel.promptTexts).singleElement().satisfies(prompt -> {
			assertThat(prompt).as("真实 advisor 读到的是重算落库后的窗口").contains("并发写者的问题");
			assertThat(prompt).anyMatch(text -> text.startsWith(RollingSummarizer.SUMMARY_PREFIX));
			assertThat(prompt).doesNotContain("第1轮问题");
		});
	}

	@Test
	void resumedL2ReplacesTheRealWindowInsteadOfAppendingADigestToRawRuns() {
		installCompactor((system, user, promptRuntime) -> "续跑摘要");
		this.properties.getContext().setHysteresisPercent(100);
		seedContext("L1", 95_000);
		seedWindow(longTurns());
		seedSuspendedResume();
		useRealAdvisor();

		ResumeService.ResumeResult result = runResume();

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(this.store.isWritePermitted(RUN_ID, "测试写门")).as("续跑终局写门必须放行").isTrue();
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson()))
			.extracting(Message::getText)
			.as("压缩快照必须包含本轮消息")
			.contains("挂起问题", "好了");
		assertThat(this.windowReplacements).as("续跑必须走整窗写回").hasValue(1);
		assertThat(this.repository.findByConversationId(SESSION_ID))
			.as("system 只留快照，不得经续跑整窗写回混入记忆")
			.noneMatch(message -> message.getMessageType() == org.springframework.ai.chat.messages.MessageType.SYSTEM);
		List<String> window = windowText();
		assertThat(window).anyMatch(text -> text.startsWith(RollingSummarizer.SUMMARY_PREFIX));
		assertThat(window).as("续跑摘要折叠的原文不得被按 run 合并保留").doesNotContain("第1轮问题");
		assertThat(window).contains("挂起问题", "好了");
	}

	@Test
	void resumedL3ReplacesTheRealWindowBeforeDriving() {
		installCompactor(null);
		this.properties.getContext().setHysteresisPercent(100);
		seedContext("L2", 109_500);
		seedWindow(longTurns());
		seedSuspendedResume();
		useRealAdvisor();

		ResumeService.ResumeResult result = runResume();

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(this.windowReplacements).hasValue(1);
		List<String> window = windowText();
		assertThat(window).as("续跑 L3 裁掉的 run 不得被按 run 合并保留").doesNotContain("第1轮问题");
		assertThat(window).contains("第9轮问题", "挂起问题", "好了");
	}

	@Test
	void resumedCompactionCasFailureDoesNotWriteCompressedSnapshotOrDrive() {
		installCompactor((system, user, promptRuntime) -> "不得落库的摘要");
		this.properties.getContext().setHysteresisPercent(100);
		seedContext("L1", 95_000);
		seedWindow(longTurns());
		seedSuspendedResume();
		useRealAdvisor();
		RedisChatMemoryRepository otherInstance = new RedisChatMemoryRepository(this.fake.redis, this.codec,
				Duration.ofHours(24));
		// 续跑压缩在 CAS 冲突时会“重读 → 重算 → 重试”（最多 3 次）；要让最终结局是 STATE_UNKNOWN，
		// 必须让每一拍的 MERGE_CAS 都撞上真实并发写，而不是只撞第一次。注入本身会递归调用
		// upsertRun（同样走 MERGE_CAS），用 reentrancy 标志隔离，避免注入自激。
		java.util.concurrent.atomic.AtomicBoolean injecting = new java.util.concurrent.atomic.AtomicBoolean();
		java.util.concurrent.atomic.AtomicInteger remaining = new java.util.concurrent.atomic.AtomicInteger(3);
		this.fake.beforeScript = () -> {
			if (injecting.get() || remaining.get() <= 0) {
				return;
			}
			remaining.decrementAndGet();
			injecting.set(true);
			try {
				otherInstance.isRunUpserted(SESSION_ID, new MemoryTurn("run-concurrent", 99_000L),
						List.of(new UserMessage("并发写者的问题"),
								AssistantMessage.builder().content("并发写者的回答").build()),
						40, true);
			}
			finally {
				injecting.set(false);
			}
		};

		ResumeService.ResumeResult result = runResume();

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.STATE_UNKNOWN);
		assertThat(this.advisorModel.promptTexts).as("CAS 失败不得交棒模型").isEmpty();
		assertThat(this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson()))
			.extracting(Message::getText)
			.as("未落库的摘要不得进入快照")
			.noneMatch(text -> text.startsWith(RollingSummarizer.SUMMARY_PREFIX));
		assertThat(windowText()).contains("并发写者的问题", "第1轮问题");
		assertThat(windowText()).noneMatch(text -> text.startsWith(RollingSummarizer.SUMMARY_PREFIX));
	}

	@Test
	void advisorAndMaxMessagesCannotTrimAnActiveRunBlock() {
		this.properties.getMemory().setMaxMessages(2);
		MemoryTurn active = new MemoryTurn("run-active-a", 1_000L);
		this.repository.isRunUpserted(SESSION_ID, active,
				List.of(new UserMessage("活跃A问"), AssistantMessage.builder().content("活跃A答").build()), 40, true);
		seedActiveRun(active.runId());
		useRealAdvisor();

		runChat();

		assertThat(windowText()).as("活跃块与本轮完整块都保留，活跃 pin 优先于条数上限")
			.containsExactly("活跃A问", "活跃A答", "你好", "好了");
	}

	@Test
	void l3TrimsInactivePrefixWithoutDroppingAnActiveRun() {
		installCompactor(null);
		this.properties.getContext().setHysteresisPercent(100);
		seedContext("L2", 109_500);
		seedWindow(longTurns());
		seedActiveRun("run-old-2");
		useRealAdvisor();

		runChat();

		List<String> window = windowText();
		assertThat(window).as("更早的非活跃前缀仍可裁").doesNotContain("第1轮问题");
		assertThat(window).as("活跃 run 不得被 L3 裁掉").contains("第2轮问题", "第2轮回答");
	}

	// ───────────────────────── harness ─────────────────────────

	private void installCompactor(RollingSummarizer.Summarizer summarizer) {
		this.compactor = new ContextCompactor(this.properties,
				new ContextLimitResolver((providerId, modelId) -> 128000), this.contextStore,
				summarizer);
		ReflectionTestUtils.setField(this.service, "contextCompactor", this.compactor);
	}

	/** 会话的压缩基线（真值口径：压缩触发/滞回都看它）。 */
	private void seedContext(String level, int usedTokens) {
		ContextState state = ContextState.EMPTY
			.withCompaction(ContextTrigger.Level.fromWire(level), 0, 0, "seeded", System.currentTimeMillis())
			.withUsage(usedTokens, 0, 1, false, System.currentTimeMillis(), "test-model", 0, 0, 0);
		this.contextStore.write(SESSION_ID, state);
	}

	/** 每一轮一个 run（"每个用户轮次 = 新 run"），按起点依次写进窗口。 */
	private void seedWindow(List<List<Message>> turns) {
		long startedAt = 1_000L;
		for (int i = 0; i < turns.size(); i++) {
			this.repository.isRunUpserted(SESSION_ID, new MemoryTurn("run-old-" + (i + 1), startedAt), turns.get(i), 40,
					true);
			startedAt += 1_000L;
		}
	}

	private void seedActiveRun(String runId) {
		RunSnapshot snapshot = this.store.seedRun(runId, SESSION_ID);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setStatus(RunSnapshot.RUNNING);
		this.store.save(snapshot);
	}

	/** L1 素材：一条带大工具结果的旧轮 + 一条普通旧轮。 */
	private static List<List<Message>> l1Turns() {
		List<List<Message>> turns = new ArrayList<>();
		turns.add(List.of(new UserMessage("第一轮问题"),
				AssistantMessage.builder()
					.content("")
					.toolCalls(List.of(new AssistantMessage.ToolCall("c-1", "function", "list_items", "{}")))
					.build(),
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("c-1", "list_items", BIG_TOOL_PAYLOAD)))
					.build(),
				AssistantMessage.builder().content("第一轮回答").build()));
		turns.add(List.of(new UserMessage("第二轮问题"), AssistantMessage.builder().content("第二轮回答").build()));
		return turns;
	}

	/** L2/L3 素材：9 轮普通对话（> keep-recent-turns=6，因此有可折叠/可裁的旧轮）。 */
	private static List<List<Message>> longTurns() {
		List<List<Message>> turns = new ArrayList<>();
		for (int i = 1; i <= 9; i++) {
			turns.add(List.of(new UserMessage("第" + i + "轮问题"),
					AssistantMessage.builder().content("第" + i + "轮回答").build()));
		}
		return turns;
	}

	private void runChat() {
		this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), this.registry.of(RUN_ID));
	}

	private void seedSuspendedResume() {
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setTenantId(TENANT);
		snapshot.setUserId(USER);
		snapshot.setProviderId(7L);
		snapshot.setModelId("test-model");
		snapshot.setInFlightToolCalls(new ArrayList<>());
		List<Message> history = new ArrayList<>(this.repository.findByConversationId(SESSION_ID));
		history.add(new UserMessage("挂起问题"));
		snapshot.setMessageJson(this.codec.serializeAll(history));
		this.store.save(snapshot);
		when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
	}

	private ResumeService.ResumeResult runResume() {
		org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor executor = org.mockito.Mockito
			.mock(org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor.class);
		org.mockito.Mockito.doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(executor).execute(any(Runnable.class));
		ResumeService resumeService = new ResumeService(this.store, this.registry, this.codec, this.service,
				org.mockito.Mockito.mock(com.example.configmgr.ai.gate.SpToolCallingManager.class), executor,
				this.properties, this.cancellations, new com.example.configmgr.ai.tool.ToolResultLimiter(this.properties));
		ReflectionTestUtils.setField(resumeService, "contextCompactor", this.compactor);
		return resumeService.resume(RUN_ID);
	}

	private List<String> windowText() {
		return this.repository.findByConversationId(SESSION_ID).stream().map(Message::getText).toList();
	}

	private String toolPayload(String toolCallId) {
		for (Message message : this.repository.findByConversationId(SESSION_ID)) {
			if (message instanceof ToolResponseMessage toolResponse) {
				for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
					if (toolCallId.equals(response.id())) {
						return response.responseData();
					}
				}
			}
		}
		return "";
	}

	private void useRealAdvisor() {
		this.advisorModel = new PromptRecordingModel();
		ChatClient realClient = ChatClient.builder(this.advisorModel)
			.defaultAdvisors(new AiModelConfig().messageChatMemoryAdvisor(this.chatMemory))
			.build();
		ProviderRuntime realRuntime = new ProviderRuntime(7L, "deepseek", "test-model", "http://placeholder",
				"/chat/completions", "7|fp|u|p",
				org.springframework.ai.openai.OpenAiChatOptions.builder().build(), null, this.advisorModel,
				realClient);
		when(this.providerRegistry.current()).thenReturn(realRuntime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(realRuntime));
		when(this.providerRegistry.target(7L, "test-model")).thenReturn(java.util.Optional.of(
				new com.example.configmgr.ai.config.AiConfigService.ChatTarget(
						new com.example.configmgr.ai.config.AiConfigService.ResolvedProvider(7L, "deepseek",
								"http://placeholder", "/chat/completions", "test-model", "sk-test-0123456789", "fp", true),
						"test-model")));
		when(this.providerRegistry.forRequest(any(), any(), any())).thenReturn(realRuntime);
		when(this.providerRegistry.forFrozenRequest(any(), anyString(), any(), any(),
				anyBoolean(), any())).thenReturn(realRuntime);
	}

	private void stubFluentChain() {
		when(this.chatClient.prompt()).thenReturn(this.requestSpec);
		when(this.requestSpec.system(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.user(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.advisors(any(java.util.function.Consumer.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolContext(any(java.util.Map.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolCallbacks(any(java.util.List.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.stream()).thenReturn(this.streamSpec);
		when(this.streamSpec.chatResponse()).thenAnswer(invocation -> Flux.just(chunk("好了"), terminal()));
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal() {
		return new ChatResponse(
				List.of(new Generation(AssistantMessage.builder().content("").build(),
						org.springframework.ai.chat.metadata.ChatGenerationMetadata.builder().finishReason("stop").build())),
				org.springframework.ai.chat.metadata.ChatResponseMetadata.builder().model("test-model").build());
	}

	private static final class PromptRecordingModel implements ChatModel {

		private final List<List<String>> promptTexts = new java.util.concurrent.CopyOnWriteArrayList<>();

		@Override
		public ChatResponse call(org.springframework.ai.chat.prompt.Prompt prompt) {
			throw new UnsupportedOperationException("本用例只走流式调用");
		}

		@Override
		public Flux<ChatResponse> stream(org.springframework.ai.chat.prompt.Prompt prompt) {
			this.promptTexts.add(prompt.getInstructions().stream().map(Message::getText).toList());
			return Flux.just(chunk("好了"), terminal());
		}
	}

}
