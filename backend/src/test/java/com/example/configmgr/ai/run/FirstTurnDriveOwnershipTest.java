package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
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
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>首轮的驱动所有权</b>（2026-10-29）：首轮 {@code chat} 必须先取得续跑权，再进入模型/预检。
 *
 * <h2>被钉住的缺陷</h2>
 * 首轮 {@code chat()} 建完快照就直奔模型调用，<b>从不抢续跑权租约</b>：
 * <ul>
 * <li>跨实例：另一实例的僵尸扫描看到的证据是"快照 RUNNING + 没有租约 + 业务活动已超龄"
 *     ⇒ 判死并接管 —— 而首轮驱动线程其实还在长预检/首包等待里 ⇒ 一轮两个驱动方
 *     （重复帧、settle 分叉、历史分叉）；</li>
 * <li>同实例：租约是可重入的，光"持租"也挡不住（见 {@code ResumeZombieTakeoverRecheckTest}）。</li>
 * </ul>
 *
 * <h2>本批口径</h2>
 * 任何压缩、快照创建或模型调用之前取得租约，并按 {@code lease.renew-interval} <b>续租</b>
 * （与续跑同一条心跳）；终态写（{@code RunStore#persist}）释放，进程内驱动标记兜底停续租。
 */
class FirstTurnDriveOwnershipTest {

	private static final String SESSION_ID = "s-first-turn-owner";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "first-turn-owner");

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final FakeRenewScheduler renewScheduler = new FakeRenewScheduler();

	private final LeaseService leases = new LeaseService(this.fake.redis, this.properties, this.renewScheduler,
			"inst-a");

	/** 另一实例的租约视图（跨实例抢租的唯一造法：同一份 Redis，不同 owner）。 */
	private final LeaseService otherInstance = new LeaseService(this.fake.redis, this.properties,
			new FakeRenewScheduler(), "inst-b");

	private final InMemoryRunStore store = new InMemoryRunStore() {
		@Override
		public RunSnapshot createWithTurnId(String turnId, String runId, String sessionId,
				com.example.configmgr.ai.tool.AiContext context,
				List<org.springframework.ai.chat.messages.Message> history,
				MessageJsonCodec codec, Long providerId, String modelId, RunSnapshot.FrozenParams frozen,
				java.util.Map<String, Object> requestExtraBody, String clientRequestId, String requestText,
				long turnStartedAtMs, String reasoningEffort, boolean reasoningReplayEnabled) {
			RunSnapshot snapshot = create(runId, sessionId, context, history, codec, providerId, modelId, frozen);
			snapshot.setTurnId(org.apache.commons.lang3.StringUtils.defaultIfBlank(turnId,
					java.util.UUID.randomUUID().toString()));
			snapshot.setClientRequestId(clientRequestId);
			snapshot.setRequestText(requestText);
			snapshot.setTurnStartedAtMs(turnStartedAtMs);
			snapshot.freezeRequestExtraBody(requestExtraBody);
			snapshot.freezeReasoningPolicies(reasoningEffort, reasoningReplayEnabled);
			save(snapshot);
			return snapshot;
		}
	};

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final ChatModel chatModel = mock(ChatModel.class);

	private final ChatClient chatClient = mock(ChatClient.class);

	private final ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);

	private final ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(1L, "test-provider", "test-model",
			"http://localhost", "/chat/completions", "test|runtime",
			org.springframework.ai.openai.OpenAiChatOptions.builder().build(), null, this.chatModel, this.chatClient);

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	private final java.util.concurrent.atomic.AtomicReference<com.example.configmgr.ai.context.ContextCompactor.Plan> compactionPlan =
			new java.util.concurrent.atomic.AtomicReference<>();

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.store.useLeaseFacility(this.leases);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "first-turn-owner-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(this.runtime));
		when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		when(this.sessionService.ensure(SESSION_ID)).thenReturn(true);
		when(this.chatMemory.get(SESSION_ID))
			.thenReturn(new ArrayList<>(List.of(new UserMessage("你好"), new AssistantMessage("你好呀"))));
		stubFluentChain();
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		this.identity.close();
	}

	/**
	 * 模型调用那一刻：本实例已经持有这一轮的续跑权（另一实例抢不到），续租任务在跑；
	 * 终态落库后租约被释放、续租停止。
	 */
	@Test
	void firstTurnAcquiresTheRunLeaseBeforeTheModelCallAndReleasesItAtTheTerminal() {
		AtomicLong epochAtModelCall = new AtomicLong(-1L);
		AtomicBoolean otherInstanceTookOver = new AtomicBoolean();
		AtomicLong renewActiveAtModelCall = new AtomicLong(-1L);
		when(this.streamSpec.chatResponse()).thenAnswer(invocation -> {
			epochAtModelCall.set(this.store.heldRunEpoch(RUN_ID));
			// 另一实例此刻去抢同一轮的续跑权：能抢到就说明"僵尸扫描可以接管"，首轮会被双驱动
			otherInstanceTookOver.set(this.otherInstance
				.tryAcquireFenced(this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID), this.properties.getLease().getTtl())
				.isPresent());
			renewActiveAtModelCall.set(this.renewScheduler.activeCount());
			return Flux.just(chunk("好了"), terminal());
		});

		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out);

		assertThat(epochAtModelCall.get()).as("模型调用前必须已取得续跑权（epoch > 0）").isPositive();
		assertThat(otherInstanceTookOver.get()).as("持租期间另一实例不得抢到（否则僵尸扫描可接管并双驱动）")
			.isFalse();
		assertThat(renewActiveAtModelCall.get()).as("驾驶期必须有续租心跳（与续跑同一条调度）").isEqualTo(1L);

		assertThat(this.store.heldRunEpoch(RUN_ID)).as("终态写释放本实例的续跑权").isZero();
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).as("终态后租约键应被删（不留 TTL 空窗）").isNull();
		assertThat(this.renewScheduler.activeCount()).as("轮次结束后不得留下仍在续租的僵尸任务").isZero();

		List<Map<String, Object>> frames = wire.frames();
		assertThat(FrameContract.oneOfType(frames, "done")).as("正常轮次恰好一条 done（oneOfType 自带唯一性）")
			.isNotNull();
		assertThat(FrameContract.types(frames)).as("不得出现失败帧").doesNotContain("error");
	}

	@Test
	void unavailableLeaseStopsTheFirstTurnBeforeAnyModelOrToolCall() {
		this.fake.goDown();
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire.attachTo(out);

		org.assertj.core.api.Assertions.assertThatThrownBy(
				() -> this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out))
			.isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class)
			.extracting("code")
			.isEqualTo(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE);

		verify(this.chatClient, never()).prompt();
		verify(this.chatModel, never()).stream(any(org.springframework.ai.chat.prompt.Prompt.class));
		assertThat(this.store.get(RUN_ID)).as("取租失败不得创建快照").isNull();
		assertThat(this.renewScheduler.activeCount()).as("未持租不得登记续租").isZero();
	}

	@Test
	void acquiredOutcomeWithANullLeaseFailsClosedAndClearsTheDrivingToken() {
		LeaseService emptyLease = new LeaseService(this.fake.redis, this.properties, this.renewScheduler, "inst-a") {
			@Override
			public AcquireResult acquireFenced(String key, String fenceKey, java.time.Duration ttl, String owner) {
				return new AcquireResult(AcquireOutcome.ACQUIRED, null, true);
			}
		};
		this.store.useLeaseFacility(emptyLease);
		SseChatEmitter out = this.registry.of(RUN_ID);

		org.assertj.core.api.Assertions.assertThatThrownBy(
				() -> this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out))
			.isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);

		verify(this.chatClient, never()).prompt();
		assertThat(this.service.isDriving(RUN_ID)).isFalse();
	}

	@Test
	void unavailableLeaseFailsBeforeTheL2SummaryModelCall() {
		installL2Compactor();
		this.fake.goDown();
		SseChatEmitter out = this.registry.of(RUN_ID);

		org.assertj.core.api.Assertions.assertThatThrownBy(
				() -> this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out))
			.isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);

		verify(this.chatModel, never()).call(any(org.springframework.ai.chat.prompt.Prompt.class));
		verify(this.chatModel, never()).stream(any(org.springframework.ai.chat.prompt.Prompt.class));
	}

	@Test
	void firstTurnModelCallBeforeSnapshotKeepsTheNewLeaseWithoutL2Plan() {
		installL2Compactor();
		AtomicInteger renewalsAtModelCall = new AtomicInteger(-1);
		when(this.chatModel.stream(any(org.springframework.ai.chat.prompt.Prompt.class))).thenAnswer(invocation -> {
			this.renewScheduler.tick();
			renewalsAtModelCall.set((int) this.renewScheduler.activeCount());
			return Flux.just(chunk("好了"), terminal());
		});
		SseChatEmitter out = this.registry.of(RUN_ID);

		this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out);

		assertThat(this.compactionPlan.get()).as("B2 首轮不再在快照创建前跑 L2 plan").isNull();
		assertThat(renewalsAtModelCall.get()).as("快照未建立时不得因存活判据误还新租约").isEqualTo(1);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
	}

	private com.example.configmgr.ai.context.InMemoryContextStateStore installL2Compactor() {
		com.example.configmgr.ai.context.InMemoryContextStateStore contextStore =
				new com.example.configmgr.ai.context.InMemoryContextStateStore();
		contextStore.write(SESSION_ID, com.example.configmgr.ai.context.ContextState.EMPTY
				.withCompaction(com.example.configmgr.ai.context.ContextTrigger.Level.L1, 1, 0, "fixture", 1L));
		com.example.configmgr.ai.context.ContextCompactor compactor = org.mockito.Mockito.spy(
				new com.example.configmgr.ai.context.ContextCompactor(this.properties,
						new com.example.configmgr.ai.context.ContextLimitResolver((providerId, modelId) -> 65536),
						contextStore, com.example.configmgr.ai.context.ContextSummaryClient.production(this.properties)));
		org.mockito.Mockito.doAnswer(invocation -> {
			com.example.configmgr.ai.context.ContextCompactor.Plan plan =
					(com.example.configmgr.ai.context.ContextCompactor.Plan) invocation.callRealMethod();
			this.compactionPlan.set(plan);
			return plan;
		}).when(compactor).plan(any(com.example.configmgr.ai.context.ContextCompactor.Request.class), any(), any());
		org.springframework.test.util.ReflectionTestUtils.setField(this.service, "contextCompactor", compactor);
		String longTurn = "旧对话内容".repeat(1500);
		List<org.springframework.ai.chat.messages.Message> history = new ArrayList<>();
		for (int index = 0; index < 8; index++) {
			history.add(new UserMessage(longTurn));
			history.add(new AssistantMessage(longTurn));
		}
		com.example.configmgr.ai.run.TestChatServices.seedHistory(this.service, SESSION_ID, history);
		return contextStore;
	}

	// ───────────────────────── 辅助 ─────────────────────────

	/**
	 * <b>长预检不得被僵尸接管造成双驱动</b>：首轮建好快照、取得续跑权之后有一段长预检/首包等待
	 * （这里用上游 {@code chatResponse()} 首包那一笔把时间钉住）。预检期间：
	 * <ol>
	 * <li>另一实例抢不到这一轮的续跑权（跨实例的唯一接管入口被堵住）；</li>
	 * <li>整轮只有<b>一次</b>模型调用、<b>一条</b>终帧 —— 没有第二个驱动方。</li>
	 * </ol>
	 */
	@Test
	void aLongPreflightKeepsOwnershipSoNoTakeoverCanDoubleDrive() throws Exception {
		CountDownLatch preflightEntered = new CountDownLatch(1);
		CountDownLatch preflightRelease = new CountDownLatch(1);
		when(this.streamSpec.chatResponse()).thenAnswer(invocation -> {
			preflightEntered.countDown();
			preflightRelease.await(10, TimeUnit.SECONDS);
			return Flux.just(chunk("好了"), terminal());
		});

		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		ExecutorService worker = Executors.newSingleThreadExecutor();
		try {
			Future<?> turn = worker.submit(
					() -> this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out));
			assertThat(preflightEntered.await(10, TimeUnit.SECONDS)).as("首轮必须走到预检那一笔").isTrue();

			assertThat(this.store.heldRunEpoch(RUN_ID)).as("预检期本实例持租").isPositive();
			assertThat(this.otherInstance.tryAcquireFenced(this.store.runLeaseKey(RUN_ID), this.store.fenceKey(RUN_ID),
					this.properties.getLease().getTtl())).as("预检期另一实例抢不到（僵尸扫描无从接管）").isEmpty();
			assertContinuationRejectedByHeldClaim();

			preflightRelease.countDown();
			turn.get(15, TimeUnit.SECONDS);
		}
		finally {
			preflightRelease.countDown();
			worker.shutdownNow();
		}

		verify(this.chatModel, times(1)).stream(any(org.springframework.ai.chat.prompt.Prompt.class));
		assertThat(FrameContract.oneOfType(wire.frames(), "done")).as("恰好一条终帧（oneOfType 自带唯一性）")
			.isNotNull();
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
	}

	@Test
	void legacyModeKeepsLocalDriverRegisteredUntilTheTurnEnds() throws Exception {
		this.properties.getResume().setZombieAge(java.time.Duration.ZERO);
		this.store.useLeaseFacility(null);
		CountDownLatch modelEntered = new CountDownLatch(1);
		CountDownLatch releaseModel = new CountDownLatch(1);
		when(this.streamSpec.chatResponse()).thenAnswer(invocation -> {
			modelEntered.countDown();
			releaseModel.await(10, TimeUnit.SECONDS);
			return Flux.just(chunk("好了"), terminal());
		});
		SseChatEmitter out = this.registry.of(RUN_ID);
		ExecutorService worker = Executors.newSingleThreadExecutor();
		try {
			Future<?> turn = worker.submit(
					() -> this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out));
			assertThat(modelEntered.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(this.service.isDriving(RUN_ID)).as("legacy 模型期间必须保留本地驱动登记").isTrue();
			assertContinuationRejectedByHeldClaim();

			releaseModel.countDown();
			turn.get(15, TimeUnit.SECONDS);
		}
		finally {
			releaseModel.countDown();
			worker.shutdownNow();
		}
		assertThat(this.service.isDriving(RUN_ID)).as("收尾必须按原 token 条件摘除").isFalse();
	}

	/**
	 * <b>相邻取消</b>：取消落在"快照已建、驱动所有权已取得"之后、模型调用之前 ⇒
	 * 取消收尾接手（唯一 {@code done{cancelled:true}}），并把刚取得的续跑权交还。
	 *
	 * <p>这是本批改动最容易踩坏的相邻路径：所有权是新加的，取消出口必须先把它收干净，
	 * 否则"用户点了停止"的轮会留下一个续租到 TTL 的僵尸租约（下一次续跑要白等一个 TTL）。
	 */
	@Test
	void aCancelRightAfterTheSnapshotIsCreatedEndsWithOneCancellationTerminalAndReleasesTheLease() {
		AtomicInteger cancelStateCalls = new AtomicInteger();
		// 第 1 次（压缩后/建快照前）未取消；其后（交棒前那一拍）取消 —— 取消落在建快照之后
		when(this.cancellations.cancelState(anyString())).thenAnswer(invocation -> cancelStateCalls
			.incrementAndGet() <= 1 ? CancellationRegistry.CancelState.NOT_CANCELLED
					: CancellationRegistry.CancelState.CANCELLED);

		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out);

		verify(this.chatClient, never()).prompt();
		assertThat(this.store.get(RUN_ID).getStatus()).as("取消落库").isEqualTo(RunSnapshot.CANCELLED);
		assertThat(FrameContract.oneOfType(wire.frames(), "done")).as("取消终帧恰好一条")
			.containsEntry("cancelled", true);
		assertThat(FrameContract.types(wire.frames())).as("取消不补失败帧").doesNotContain("error");
		assertThat(this.store.heldRunEpoch(RUN_ID)).as("取消收尾/收尾 finally 必须交还刚取得的续跑权").isZero();
		assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).isNull();
		assertThat(this.renewScheduler.activeCount()).as("不得留下仍在续租的僵尸任务").isZero();
	}

	/**
	 * <b>D→V→A→F</b>：park 退出已把首轮创建的 epoch=1 归还、决策侧取得 epoch=2 并接管续租之后，
	 * 首轮收尾的 {@code releaseDriveOwnership} 才执行。它必须只释放<b>本线程这一任</b>：
	 * 已不是自己的那一任 ⇒ 不停新驱动的续租、不删新租约（否则续跑校验 LOST、run 停在 SUSPENDED）。
	 */
	@Test
	void lateFirstTurnReleaseAfterHandoffDoesNotStopOrDeleteTheNewDriversLease() throws Exception {
		CountDownLatch modelEntered = new CountDownLatch(1);
		CountDownLatch releaseModel = new CountDownLatch(1);
		when(this.streamSpec.chatResponse()).thenAnswer(invocation -> {
			modelEntered.countDown();
			assertThat(releaseModel.await(10, TimeUnit.SECONDS)).isTrue();
			return Flux.error(new RunParkedException(RUN_ID, "call-park", "CONFIRM"));
		});

		SseChatEmitter out = this.registry.of(RUN_ID);
		ExecutorService worker = Executors.newSingleThreadExecutor();
		try {
			Future<?> turn = worker.submit(
					() -> this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null), out));
			assertThat(modelEntered.await(10, TimeUnit.SECONDS)).as("首轮必须走到模型调用").isTrue();
			long firstEpoch = this.store.heldRunEpoch(RUN_ID);
			assertThat(firstEpoch).isPositive();
			assertThat(this.renewScheduler.activeCount()).as("首轮续租在跑").isEqualTo(1);

			// V：park 退出归还首轮创建者句柄
			LeaseService.Lease creator = this.leases
				.heldLease(this.store.runLeaseKey(RUN_ID), "inst-a")
				.orElseThrow();
			assertThat(this.leases.isReleased(creator)).isTrue();
			// A：决策侧取得新 epoch 并接管续租
			LeaseService.Lease fresh = this.store.tryAcquireRunLease(RUN_ID).orElseThrow();
			assertThat(fresh.epoch()).isGreaterThan(firstEpoch);
			this.leases.markDriving(fresh, () -> true);
			assertThat(this.renewScheduler.activeCount()).isEqualTo(1);
			int renewalsBefore = this.fake.renewCalls.get();

			releaseModel.countDown();
			turn.get(15, TimeUnit.SECONDS);

			assertThat(this.store.heldRunEpoch(RUN_ID)).as("首轮迟到的释放不得删新租约").isEqualTo(fresh.epoch());
			assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).isEqualTo(fresh.epoch() + "|inst-a");
			assertThat(this.renewScheduler.activeCount()).as("首轮迟到的释放不得停新续租").isEqualTo(1);
			assertThat(this.renewScheduler.tick()).as("第一拍续租任务数").isEqualTo(1);
			assertThat(this.renewScheduler.tick()).as("第二拍续租任务数").isEqualTo(1);
			assertThat(this.fake.renewCalls.get()).as("两拍恰各续一次").isEqualTo(renewalsBefore + 2);
			assertThat(this.renewScheduler.activeCount()).as("两拍后续租任务仍在").isEqualTo(1);
			assertThat(this.fake.string(this.store.runLeaseKey(RUN_ID))).isEqualTo(fresh.epoch() + "|inst-a");
			assertThat(this.fake.expiry(this.store.runLeaseKey(RUN_ID))).as("续租写回配置的租约 TTL")
				.isEqualTo(this.properties.getLease().getTtl());
		}
		finally {
			releaseModel.countDown();
			worker.shutdownNow();
		}
	}

	private void stubFluentChain() {
		when(this.chatClient.prompt()).thenReturn(this.requestSpec);
		when(this.requestSpec.system(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.user(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.advisors(any(java.util.function.Consumer.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolContext(any(java.util.Map.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolCallbacks(any(java.util.List.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.stream()).thenReturn(this.streamSpec);
		when(this.streamSpec.chatResponse()).thenReturn(Flux.just(chunk("好了"), terminal()));
		when(this.chatModel.stream(any(org.springframework.ai.chat.prompt.Prompt.class)))
			.thenAnswer(invocation -> this.streamSpec.chatResponse());
	}

	/**
	 * 新的单飞入口：会话 claim 已被本进程的在飞首轮持有 ⇒ continuation 只能得到 CLAIM_HELD，
	 * 不得再驱动一次（替代已删除的旧僵尸接管入口）。
	 */
	private void assertContinuationRejectedByHeldClaim() {
		ConversationFactStore facts = mock(ConversationFactStore.class);
		when(facts.ownerAccess(SESSION_ID)).thenReturn(ConversationFactStore.OwnerAccess.OWNED);
		ClaimCoordinator claims = new ClaimCoordinator(this.leases, facts, System::currentTimeMillis);
		ClaimToken held = claims.tryClaim(new ClaimRequest(SESSION_ID, RUN_ID, "first-turn", "owner-drive"))
			.orElseThrow();
		try {
			ResilientChatService chat = mock(ResilientChatService.class);
			RecoveryCoordinator coordinator = new RecoveryCoordinator(facts, this.store,
					new RecoveryViewMapper(), RecoveryViewMapper.NO_RESULT_VIEW, claims,
					mock(com.example.configmgr.ai.gate.SpToolCallingManager.class), chat);
			RecoveryExecutionResult result = coordinator.executeContinuation(SESSION_ID, RUN_ID,
					RecoveryCoordinator.ContinuationCause.FRONTEND_RESULT, "dispatch-ownership");
			assertThat(result.outcome()).as("首轮仍在 RUNNING ⇒ continuation 前置即拒绝，不得再驱动")
				.isEqualTo("NOT_SUSPENDED");
			verify(chat, never()).driveResumed(anyString(), anyString(), any(), any(), any());
		}
		finally {
			claims.release(SESSION_ID, held);
		}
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
