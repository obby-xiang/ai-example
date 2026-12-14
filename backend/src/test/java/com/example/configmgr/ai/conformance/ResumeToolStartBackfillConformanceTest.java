package com.example.configmgr.ai.conformance;

import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.FakeStartImportTool;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.fact.ConversationSnapshot;
import com.example.configmgr.ai.fact.FakeFactRedis;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.PendingCardFact;
import com.example.configmgr.ai.fact.PendingStatus;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.projection.ProjectionMessage;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.FakeLeaseRedis;
import com.example.configmgr.ai.run.FakeRenewScheduler;
import com.example.configmgr.ai.run.LeaseService;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.RecoveryViewMapper;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeCommand;
import com.example.configmgr.ai.run.ResumeDecision;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.run.UiSnapshotTestWiring;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * <b>续跑侧的帧册不变量：每个被执行工具恰一条 {@code tool_start}，且先于它的结局帧</b>
 * （真实集群调研 {@code suspend-kill-a} 的产品侧缺口）。
 *
 * <h2>被钉住的缺陷</h2>
 * {@code saveSuspended}（状态先对外成立）→ {@code suspended} 帧 → 本批 {@code tool_start} → 请求帧：
 * 原实例若死在 {@code tool_start} <b>落档之前</b>，归档里就<b>永远</b>没有这一帧；而接管/续跑
 * （{@code RecoveryCoordinator#execute} → {@code resolvePending}）只发 {@code tool_result}、
 * 从不补 {@code tool_start} ⇒ 该轮帧册永久停在"有结局、没有开始"，前端无法把工具卡与结果帧配对。
 *
 * <h2>本批口径</h2>
 * 续跑在执行结算的入口<b>幂等补发</b>缺失的 {@code tool_start}：先读事件日志（跨实例）判断
 * 这个 {@code toolCallId} 是否已有 {@code tool_start}，没有才补一帧；已有则不补（不重复）。
 * 首个用例在未修的代码上必红（{@code tool_start} 计数 0）。
 */
class ResumeToolStartBackfillConformanceTest {

	private static final String SESSION_ID = "s-resume-start-backfill";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "resume-start-backfill");

	private static final String CALL_ID = "call-import-1";

	private static final String TURN_ID = "turn-resume-start-backfill";

	/** 让"原实例"死在 {@code tool_start} 落档之前：吞掉接下来的 N 次 {@code tool_start}。 */
	private final AtomicInteger suppressedStarts = new AtomicInteger();

	/** 模拟"补发之后、结局帧之前"的进程死亡：让下一次台账写抛错（结局帧因此不会落档）。 */
	private final AtomicInteger ledgerCrashes = new AtomicInteger();

	private final FakeStartImportTool tool = new FakeStartImportTool();

	private final InMemoryRunStore store = new InMemoryRunStore() {
		@Override
		public com.example.configmgr.ai.run.RunStore.ClaimResult tryClaimExecution(String runId,
				String toolCallId, String executedBy, com.example.configmgr.ai.run.ClaimToken claim) {
			return tryClaimExecution(runId, toolCallId, executedBy);
		}

		@Override
		public boolean isExecutionCompletedWithLedger(String runId, PendingToolCall pending, String resultText,
				long claimedEpoch, String claimedBy, boolean respectCancel,
				com.example.configmgr.ai.run.ClaimToken claim) {
			return isExecutionCompletedWithLedger(runId, pending, resultText, claimedEpoch, claimedBy, respectCancel);
		}

		@Override
		public void putPending(String runId, PendingToolCall pending,
				com.example.configmgr.ai.run.ClaimToken claim) {
			putPending(runId, pending);
		}

		@Override
		public com.example.configmgr.ai.run.RunStore.DecisionClaim tryApplyDecision(String runId,
				PendingToolCall pending, com.example.configmgr.ai.run.ClaimToken claim) {
			return tryApplyDecision(runId, pending);
		}

		@Override
		public com.example.configmgr.ai.run.RunStore.DecisionClaim tryRepairDecision(String runId,
				PendingToolCall pending, String expectedGuard,
				com.example.configmgr.ai.run.ClaimToken claim) {
			return tryRepairDecision(runId, pending, expectedGuard);
		}

		@Override
		public com.example.configmgr.ai.run.RunStore.DecisionClaim tryApplyClaimedFrontendResult(
				String runId, PendingToolCall pending, String claimantId, String executionToken,
				com.example.configmgr.ai.run.ClaimToken claim) {
			return tryApplyDecision(runId, pending);
		}

		@Override
		public void appendLedger(String runId, PendingToolCall pending, String resultText) {
			if (ResumeToolStartBackfillConformanceTest.this.ledgerCrashes
				.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
				throw new IllegalStateException("模拟进程死在续跑结算中途（tool_start 已落档、tool_result 未落档）");
			}
			super.appendLedger(runId, pending, resultText);
		}

		@Override
		public boolean isWritePermitted(String runId, String action) {
			return true;
		}

		@Override
		public boolean isWritePermitted(String runId, com.example.configmgr.ai.run.ClaimToken claim, String action) {
			return true;
		}
	};

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final AiProperties properties = new AiProperties();

	private final FrameStore frames = new FrameStore() {
		private final java.util.concurrent.atomic.AtomicLong seq = new java.util.concurrent.atomic.AtomicLong();

		@Override
		public long nextSeq(String runId) {
			return this.seq.incrementAndGet();
		}

		@Override
		public void append(String runId, java.util.Map<String, Object> frame) {
			ResumeToolStartBackfillConformanceTest.this.store.appendEvent(runId, frame);
		}

		@Override
		public long lastSeq(String runId) {
			return readFrom(runId, 0L, 0).stream()
				.mapToLong(frame -> frame.get("seq") instanceof Number number ? number.longValue() : 0L)
				.max()
				.orElse(0L);
		}

		@Override
		public java.util.List<java.util.Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			java.util.List<java.util.Map<String, Object>> out = new java.util.ArrayList<>();
			for (java.util.Map<String, Object> frame : ResumeToolStartBackfillConformanceTest.this.store
				.events(runId)) {
				Object raw = frame.get("seq");
				long seqNo = raw instanceof Number number ? number.longValue() : 0L;
				if (seqNo > afterSeq && (limit <= 0 || out.size() < limit)) {
					out.add(frame);
				}
			}
			return out;
		}

		@Override
		public FrameStore.AppendResult appendAndAllocateSeq(String runId, java.util.Map<String, Object> frame,
				FrameStore.PayloadFactory payloadFactory, long expectedEpoch) {
			long seq = nextSeq(runId);
			if (seq <= 0L) {
				return FrameStore.AppendResult.skipped();
			}
			frame.put("seq", seq);
			byte[] payload = payloadFactory == null ? null : payloadFactory.payload(frame);
			if (payloadFactory != null && payload == null) {
				return FrameStore.AppendResult.skipped();
			}
			append(runId, frame);
			return new FrameStore.AppendResult(seq, payload);
		}

		@Override
		public FrameStore.ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			return new FrameStore.ReadResult(readFrom(runId, afterSeq, limit), false, false, 0L, 0L);
		}

		@Override
		public FrameStore.ReadResult replayMeta(String runId, long afterSeq) {
			return new FrameStore.ReadResult(java.util.List.of(), false, false, 0L, 0L);
		}

		@Override
		public java.util.OptionalLong lastSeqIfKnown(String runId) {
			return java.util.OptionalLong.of(lastSeq(runId));
		}

		@Override
		public java.util.List<FrameStore.RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			return java.util.List.of();
		}

		@Override
		public FrameStore.RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return null;
		}

		@Override
		public void forget(String runId) {
		}
	};

	private SseChatEmitter emitter;

	private SseChatEmitter buildEmitter() {
		return new SseChatEmitter(RUN_ID, this.store, this.frames,
			Runnable::run, AiProperties.Sse.DEFAULT_DELIVERY_QUEUE_CAPACITY,
			AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
			com.example.configmgr.common.sse.SseWriteBudget.direct(), null, null, null) {
		@Override
		public void toolStart(PendingToolCall pending) {
			if (ResumeToolStartBackfillConformanceTest.this.suppressedStarts
				.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
				// 原实例在落档之前死亡：归档里从来不会有这一帧（不占号、不留洞）
				return;
			}
			super.toolStart(pending);
		}
	};
	}

	/** 单写出器替身：把"同一轮的写出器"固定成上面那个可控实例（其余语义走真实现）。 */
	private RunRegistry registry;

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final ThreadPoolTaskExecutor taskExecutor = mock(ThreadPoolTaskExecutor.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private ConfirmGate gate;

	private final ClaimCoordinator gateClaims = mock(ClaimCoordinator.class);

	private final ClaimToken gateToken = new ClaimToken("gate-owner", 1L,
			java.time.Instant.now().plusSeconds(60));

	private SpToolCallingManager manager;

	private RecoveryCoordinator coordinator;

	private ConversationFactStore facts;

	private FakeFactRedis factRedis;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.properties.getPark().setEnabled(true);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.gateClaims.tryClaim(org.mockito.ArgumentMatchers.any(ClaimRequest.class)))
				.thenReturn(Optional.of(this.gateToken));
		when(this.gateClaims.release(anyString(), any(ClaimToken.class))).thenReturn(true);
		when(this.toolRegistry.matchesContext(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.isContextMatched(org.mockito.ArgumentMatchers.eq("start_import"),
				any(AiContext.class))).thenReturn(true);
		// 确认卡：后端可执行 + 高风险 ⇒ 首轮进确认门、放行后由后端委托执行
		when(this.toolRegistry.channelOf("start_import")).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf("start_import")).thenReturn(ToolMeta.RiskLevel.DANGER);
		when(this.toolRegistry.allCallbacks()).thenReturn(List.of(MethodToolCallbackProvider.builder()
				.toolObjects(this.tool)
				.build()
				.getToolCallbacks()));
		this.emitter = buildEmitter();
		this.registry = TestRunRegistryFactory.create(this.store, null, this.emitter);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTurnId(TURN_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setRequestText("启动导入任务 7");
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setContext(AiContext.of("tasks", null, null, null, null).toMap());
		this.store.save(snapshot);
		this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of());
		this.gate.setClaimCoordinator(this.gateClaims);
		this.manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate, this.toolRegistry, this.codec,
				this.beacon, this.cancellations, new ToolResultLimiter(this.properties), List.of());
		this.factRedis = new FakeFactRedis();
		this.facts = new ConversationFactStore(this.factRedis.redis, this.properties, Clock.systemUTC());
		this.facts.create(SESSION_ID, Instant.now());
		ReflectionTestUtils.setField(this.manager, "conversationFactStore", this.facts);
		this.coordinator = realCoordinator(this.manager);
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.taskExecutor).execute(any(Runnable.class));
		when(this.chatService.systemPromptText(any(AiContext.class),
				org.mockito.ArgumentMatchers.anyBoolean())).thenReturn("SYSTEM");
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(prompt());
	}

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	/**
	 * <b>核心用例</b>：原实例在 park 公布之后、{@code tool_start} 落档之前死亡（归档里没有该帧），
	 * 另一个实例接管并把这张已批准的确认卡执行完 —— 必须恰好补出一条 {@code tool_start}，
	 * 且它在 {@code tool_result} 之前。未修的代码在这里得到 0 条。
	 */
	@Test
	void crossInstanceResumeBackfillsTheMissingToolStartBeforeTheResult() {
		parkWithMissingToolStart();

		RecoveryExecutionResult result = this.coordinator.execute(SESSION_ID, RUN_ID,
				new ResumeCommand("tool:" + CALL_ID, ResumeDecision.APPROVE, 1));

		assertThat(result.outcome()).isEqualTo("APPROVED");
		List<Map<String, Object>> events = this.store.events(RUN_ID);
		assertThat(countOf(events, "tool_start", CALL_ID))
			.as("接管方必须补发原实例没来得及落档的 tool_start（帧册：每个被执行工具恰一条）")
			.isEqualTo(1);
		assertThat(countOf(events, "tool_result", CALL_ID)).as("工具恰执行一次、结局帧恰一条").isEqualTo(1);
		assertThat(indexOf(events, "tool_start", CALL_ID))
			.as("补发的 tool_start 必须早于对应的 tool_result")
			.isLessThan(indexOf(events, "tool_result", CALL_ID));
		assertThat(indexOf(events, "suspended", null))
			.as("挂起公告仍先于工具帧（首轮帧序不受影响）")
			.isLessThan(indexOf(events, "tool_start", CALL_ID));
		assertThat(this.tool.invocations.get()).as("恰执行一次（不重放副作用）").isEqualTo(1);
		assertThat(this.store.pending(RUN_ID, CALL_ID).isExecuted()).isTrue();
	}

	/** 归档里已有原实例的 {@code tool_start} ⇒ 续跑<b>不得</b>再补一条（重复会让前端重复建段）。 */
	@Test
	void resumeKeepsExactlyOneToolStartWhenTheOriginalOneIsAlreadyArchived() {
		parkKeepingToolStart();

		RecoveryExecutionResult result = this.coordinator.execute(SESSION_ID, RUN_ID,
				new ResumeCommand("tool:" + CALL_ID, ResumeDecision.APPROVE, 1));

		assertThat(result.outcome()).isEqualTo("APPROVED");
		List<Map<String, Object>> events = this.store.events(RUN_ID);
		assertThat(countOf(events, "tool_start", CALL_ID)).as("已有 start ⇒ 不重复补发").isEqualTo(1);
		assertThat(countOf(events, "tool_result", CALL_ID)).isEqualTo(1);
		assertThat(indexOf(events, "tool_start", CALL_ID)).isLessThan(indexOf(events, "tool_result", CALL_ID));
		assertThat(this.tool.invocations.get()).isEqualTo(1);
	}

	/**
	 * <b>补发之后、结局帧之前</b>进程死亡（台账写抛错 ⇒ 没有 {@code tool_result}）：
	 * 归档里此刻应已有补发的 {@code tool_start}；下一次续跑不得再补一条，结局帧恰一条。
	 */
	@Test
	void aCrashBetweenBackfillAndResultDoesNotDuplicateTheStartOnTheNextResume() {
		parkWithMissingToolStart();
		this.ledgerCrashes.set(1);

		RecoveryExecutionResult crashed = this.coordinator.execute(SESSION_ID, RUN_ID,
				new ResumeCommand("tool:" + CALL_ID, ResumeDecision.APPROVE, 1));
		assertThat(crashed.outcome()).as("台账写失败 ⇒ 生产续跑返回 UNAVAILABLE，不伪造成功")
			.isEqualTo("UNAVAILABLE");

		List<Map<String, Object>> afterCrash = this.store.events(RUN_ID);
		assertThat(countOf(afterCrash, "tool_start", CALL_ID)).as("补发已在崩溃前落档").isEqualTo(1);
		assertThat(countOf(afterCrash, "tool_result", CALL_ID)).as("崩溃发生在结局帧之前").isZero();

		RecoveryExecutionResult second = this.coordinator.execute(SESSION_ID, RUN_ID,
				new ResumeCommand("tool:" + CALL_ID, ResumeDecision.APPROVE, 1));

		assertThat(second.outcome()).isEqualTo("APPROVED");
		List<Map<String, Object>> events = this.store.events(RUN_ID);
		assertThat(countOf(events, "tool_start", CALL_ID)).as("再次续跑不得重复补发").isEqualTo(1);
		assertThat(countOf(events, "tool_result", CALL_ID)).as("结局帧恰一条（认领已失 ⇒ 不再执行）").isEqualTo(1);
		assertThat(indexOf(events, "tool_start", CALL_ID)).isLessThan(indexOf(events, "tool_result", CALL_ID));
		assertThat(this.tool.invocations.get()).as("第二次续跑不得重放副作用").isEqualTo(1);
	}

	/** 重复续跑：一轮已经跑完（快照 RUNNING）之后再挂一次，不产生任何新帧、不重复补发。 */
	@Test
	void repeatedResumeAfterACompletedRoundAddsNoFrames() {
		parkWithMissingToolStart();
		assertThat(this.coordinator.execute(SESSION_ID, RUN_ID,
				new ResumeCommand("tool:" + CALL_ID, ResumeDecision.APPROVE, 1)).outcome())
			.isEqualTo("APPROVED");
		int framesAfterFirst = this.store.events(RUN_ID).size();

		RecoveryExecutionResult again = this.coordinator.execute(SESSION_ID, RUN_ID,
				new ResumeCommand("tool:" + CALL_ID, ResumeDecision.APPROVE, 1));

		assertThat(again.outcome()).isEqualTo("ALREADY_SETTLED");
		assertThat(this.store.events(RUN_ID)).as("重复续跑不产生新帧").hasSize(framesAfterFirst);
		assertThat(countOf(this.store.events(RUN_ID), "tool_start", CALL_ID)).isEqualTo(1);
		assertThat(countOf(this.store.events(RUN_ID), "tool_result", CALL_ID)).isEqualTo(1);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	/** 首轮 park，且原实例死在 {@code tool_start} 落档之前（归档里只有 suspended + confirm_request）。 */
	private void parkWithMissingToolStart() {
		this.suppressedStarts.set(1);
		assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
			.as("park 是控制流：请求帧公布后线程交还")
			.isInstanceOf(RunParkedException.class);
		assertThat(countOf(this.store.events(RUN_ID), "tool_start", CALL_ID))
			.as("复现前提：归档里确实没有这一帧")
			.isZero();
		assertThat(countOf(this.store.events(RUN_ID), "confirm_request", CALL_ID))
			.as("复现前提：卡已公布（决策可由另一实例落库）")
			.isEqualTo(1);
		seedTurn();
	}

	/** 首轮 park，保留原实例的 {@code tool_start}（对照组）。 */
	private void parkKeepingToolStart() {
		this.suppressedStarts.set(0);
		assertThatThrownBy(() -> this.manager.executeToolCalls(prompt(), response()))
			.isInstanceOf(RunParkedException.class);
		assertThat(countOf(this.store.events(RUN_ID), "tool_start", CALL_ID)).isEqualTo(1);
		seedTurn();
	}

	private RecoveryCoordinator realCoordinator(SpToolCallingManager tools) {
		FakeLeaseRedis leaseRedis = new FakeLeaseRedis();
		LeaseService leases = new LeaseService(leaseRedis.redis, this.properties, new FakeRenewScheduler(), "inst-c");
		ClaimCoordinator baseClaims = new ClaimCoordinator(leases, this.facts, System::currentTimeMillis);
		ClaimCoordinator claims = spy(baseClaims);
		doAnswer(invocation -> {
			Optional<ClaimToken> token = baseClaims.tryClaim(invocation.getArgument(0));
			token.ifPresent(issued -> this.factRedis.redis.opsForValue().set(
					ClaimCoordinator.claimKey(SESSION_ID), issued.fence() + "|" + issued.ownerToken()));
			return token;
		}).when(claims).tryClaim(any());
		RunStore runs = spy(this.store);
		doReturn(true).when(runs).isWritePermitted(anyString(), any(ClaimToken.class), anyString());
		doAnswer(invocation -> {
			String runId = invocation.getArgument(0);
			PendingToolCall pending = invocation.getArgument(1);
			RunStore.DecisionClaim decision = this.store.tryApplyDecision(runId, pending);
			if (!decision.won() && decision.recorded() == null) {
				PendingToolCall stored = this.store.pending(runId, pending.getToolCallId());
				if (stored != null && !PendingToolCall.PENDING.equals(stored.getStatus())) {
					return new RunStore.DecisionClaim(false, stored.getStatus() + "|restored");
				}
			}
			return decision;
		}).when(runs).tryApplyDecision(anyString(), any(PendingToolCall.class), any(ClaimToken.class));
		doAnswer(invocation -> {
			this.store.save(invocation.getArgument(0, RunSnapshot.class));
			return true;
		}).when(runs).save(any(RunSnapshot.class), any(ClaimToken.class));
		doAnswer(invocation -> {
			String turnId = invocation.getArgument(0);
			String newRunId = invocation.getArgument(1);
			String sessionId = invocation.getArgument(2);
			RunSnapshot created = this.store.seedRun(newRunId, sessionId);
			created.setTurnId(turnId);
			this.store.save(created);
			return created;
		}).when(runs).createWithTurnId(anyString(), anyString(), anyString(), any(), any(), any(), any(),
				anyString(), any(), anyMap(), anyString(), anyString(), anyLong(), any(), anyBoolean());
		when(this.chatService.emitterFor(anyString())).thenReturn(this.registry.of(RUN_ID));
		UiSnapshotTestWiring.stubProjection(this.chatService, new ModelProjection("SYSTEM",
				List.of(new ProjectionMessage("user", "启动导入任务 7")), List.of()));
		doAnswer(invocation -> {
			String drivenRunId = invocation.getArgument(0);
			RunSnapshot driven = this.store.get(drivenRunId);
			if (driven != null) {
				driven.setStatus(RunSnapshot.DONE);
				this.store.save(driven);
			}
			return null;
		}).when(this.chatService).driveResumed(anyString(), anyString(), any(AiContext.class), any(), any());
		RecoveryCoordinator real = new RecoveryCoordinator(this.facts, runs, new RecoveryViewMapper(),
				RecoveryViewMapper.NO_RESULT_VIEW, claims, tools, this.chatService);
		real.setDriveExecutor(Runnable::run);
		return real;
	}

	private void seedTurn() {
		long epoch = this.facts.currentEpoch(SESSION_ID);
		Instant now = Instant.now();
		TurnFact turn = new TurnFact(TURN_ID, 1L, epoch, "req", now, RunSnapshot.RUNNING, List.of(
				new MessageFact("m-user", 1L, "user", "FINAL",
						List.of(new PartFact("p-user", 1, "text", "启动导入任务 7"))),
				new MessageFact("m-assistant", 2L, "assistant", "FINAL",
						List.of(new PartFact(CALL_ID, 1, "tool_call", CALL_ID))),
				new MessageFact("m-tool", 3L, "tool", "FINAL",
						List.of(new PartFact(CALL_ID, 1, "tool_result", "占位结果")))));
		this.facts.replaceTurn(SESSION_ID, turn);
	}

	private static int indexOf(List<Map<String, Object>> events, String type, String toolCallId) {
		for (int i = 0; i < events.size(); i++) {
			Map<String, Object> frame = events.get(i);
			if (!type.equals(String.valueOf(frame.get("type")))) {
				continue;
			}
			if (toolCallId == null || toolCallId.equals(String.valueOf(frame.get("toolCallId")))) {
				return i;
			}
		}
		return -1;
	}

	private static long countOf(List<Map<String, Object>> events, String type, String toolCallId) {
		return events.stream()
			.filter(frame -> type.equals(String.valueOf(frame.get("type"))))
			.filter(frame -> toolCallId.equals(String.valueOf(frame.get("toolCallId"))))
			.count();
	}

	private Prompt prompt() {
		List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
			.toolObjects(this.tool)
			.build()
			.getToolCallbacks());
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(callbacks)
			.toolContext(Map.of("runId", RUN_ID))
			.build();
		return new Prompt(List.of(new UserMessage("启动导入任务 7")), options);
	}

	private static ChatResponse response() {
		AssistantMessage assistant = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", "start_import",
					"{\"taskId\":7}")))
			.build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

}
