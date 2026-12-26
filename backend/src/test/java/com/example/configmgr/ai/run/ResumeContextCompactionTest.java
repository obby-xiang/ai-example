package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.context.ContextCompactor;
import com.example.configmgr.ai.context.ContextLimitResolver;
import com.example.configmgr.ai.context.ContextState;
import com.example.configmgr.ai.context.ContextTrigger;
import com.example.configmgr.ai.context.InMemoryContextStateStore;
import com.example.configmgr.ai.context.TestProviderRuntime;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.context.ToolResultClearing;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.form.ImportPrepareForm;
import com.example.configmgr.ai.gate.HostLaunchFinalFact;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 续跑前的压缩（上下文统计与压缩专项批①的<b>第二个</b>调用点）。
 *
 * <p>
 * 为什么必须单独测：首轮与续跑是两套历史来源（{@code chat:mem:} vs {@code ai:run:} 快照）。
 * 压缩只挂在首轮 ⇒ "同一会话换个入口进来就不压了"，而这种分叉在人工冒烟里几乎看不出来
 * （挂起→续跑是低频路径）。本用例断言三件事：
 * <ol>
 * <li>续跑重建出来的工具响应<b>也</b>能被 L1 清到（挂起期执行的结果往往正是最大的一块）；</li>
 * <li>压缩后的历史<b>写回快照</b>（否则下一轮的 converge 会拿未压缩的那份覆盖回来）；</li>
 * <li>{@code resume} 的响应体如实报告 {@code contextCompaction}（运维/取证面）。</li>
 * </ol>
 */
class ResumeContextCompactionTest {

	private static final String RUN_ID = "run-resume-ctx";

	private static final String SESSION_ID = "s-resume-ctx";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	/** 真实写出器 + 帧线：本组要断言"续跑也发 context 帧、且位置合法"，mock 的 emitter 看不见帧序。 */
	private SseChatEmitter emitter;

	private FrameWire wire;

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final AiProperties properties = new AiProperties();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final InMemoryContextStateStore contextStore = new InMemoryContextStateStore();

	private final ContextCompactor compactor = new ContextCompactor(this.properties,
			new ContextLimitResolver((providerId, modelId) ->
					providerId != null && providerId > 0L && "test-model".equals(modelId) ? 128_000 : null),
			this.contextStore, null);

	/** 投递身份作用域：写出器按身份解析后才能归档/取号。 */
	private RequestContextUtils.SafeCloseable identity;

	private final ResumeService service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
			this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);

	@BeforeEach
	void setUpEmitter() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		this.emitter = new SseChatEmitter(RUN_ID, this.store, RunStoreFrameStore.of(this.store),
				Runnable::run, 256, AiProperties.ResultBudget.Ui.DEFAULT_MAX_FRAME_BYTES,
				com.example.configmgr.common.sse.SseWriteBudget.direct(), null, null, null);
		this.wire = FrameWire.attachTo(this.emitter);
		// start 由原轮发出（生产上已在归档里），此处模拟"客户端已看过 start"的视角
		this.emitter.start(SESSION_ID);
		when(this.chatService.isMemoryWindowReplaced(any(), any(), any(), any())).thenReturn(true);
		// 续跑会重建权威 SYSTEM：轻装配替身必须给出非空文本（否则 fail-closed 成 503）。
		when(this.chatService.systemPromptText(any(AiContext.class)))
			.thenReturn("SYSTEM");
	}

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void resumeClearsOldToolResultsAndPersistsTheCompactedHistory() {
		seedSuspendedRun();
		// 上一轮真值越线：81000 / (128000 - 13000) = 70.4% ≥ L1
		this.contextStore.write(SESSION_ID, ContextState.EMPTY.withUsage(81000, 0, 1, false,
				System.currentTimeMillis() - 10_000, "test-model", 7L, 3000, 4000, 20));
		ReflectionTestUtils.setField(this.service, "contextCompactor", this.compactor);
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.chatService.disclosedToolTokens(any(AiContext.class))).thenReturn(4000);
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("导入作业已启动");
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));
		// 交棒后的真实轮次会产出正文帧：用它来断言"context 帧早于首个 delta"
		doAnswer(invocation -> {
			SseChatEmitter out = invocation.getArgument(4);
			out.isTextStarted();
			out.delta("已清理");
			out.isTextEnded(3);
			out.done(Map.of("promptTokens", 70000, "completionTokens", 10, "totalTokens", 70010), "test-model",
					Map.of("cancelled", false), Map.of("usedTokens", 70000, "limitTokens", 128000, "percent", 54.7,
							"level", "L1", "est", false, "circuit", "closed"));
			return null;
		}).when(this.chatService).driveResumed(any(), any(), any(), any(), any());

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("contextCompaction", "L1");

		// ── I-1：续跑也发 context 帧，位置 = 晚于 start、早于首个 delta（帧序不变量同样成立）──
		List<Map<String, Object>> frames = this.wire.frames();
		FrameContract.assertConformant(frames);
		assertThat(FrameContract.types(frames)).containsExactly("start", "context", "message_start", "delta",
				"message_end", "done");
		Map<String, Object> contextFrame = FrameContract.oneOfType(frames, "context");
		assertThat(contextFrame).containsEntry("level", "L1").containsEntry("turns", 0L)
			.containsEntry("lostTokens", 0L).containsEntry("reason", "l1_tool_result_clearing")
			.containsEntry("est", true)
			.containsKeys("before", "after");

		// ── I-1：级别随交棒传给驱动侧（否则续跑轮的 done.context.level 恒为 none）──
		verify(this.chatService).noteCompaction(RUN_ID, "L1");

		// ① 最旧的几对被清成占位符（pin 最近 5 对）
		RunSnapshot snapshot = this.store.get(RUN_ID);
		List<Message> history = this.codec.deserializeAll(snapshot.getMessageJson());
		List<String> toolData = new ArrayList<>();
		history.stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
			.forEach(message -> message.getResponses().forEach(response -> toolData.add(response.responseData())));
		assertThat(toolData.get(0)).isEqualTo(ToolResultClearing.PLACEHOLDER_TEXT);
		// ② 压缩后的历史已写回快照（否则下一轮 converge 会把原文覆盖回来）
		assertThat(toolData.stream().filter(ToolResultClearing::isAlreadyCleared).count()).isGreaterThanOrEqualTo(1);
		// L1 不删消息：重建的 SYSTEM + 1 user + 6×(assistant+tool) + 挂起轮的 assistant + 重建的 tool = 16 条
		assertThat(history).hasSize(16);
		// ③ 真值重置为压缩后的估算基线（等下一次真值回填）
		assertThat(this.contextStore.read(SESSION_ID).est()).isTrue();
		assertThat(this.contextStore.read(SESSION_ID).level()).isEqualTo("L1");
	}

	@Test
	void resumeWithoutCompactionReportsNone() {
		seedSuspendedRun();
		this.contextStore.write(SESSION_ID, ContextState.EMPTY.withUsage(1000, 0, 1, false,
				System.currentTimeMillis() - 10_000, "test-model", 7L, 0, 0, 0));
		ReflectionTestUtils.setField(this.service, "contextCompactor", this.compactor);
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.chatService.disclosedToolTokens(any(AiContext.class))).thenReturn(0);
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("导入作业已启动");
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.body()).containsEntry("contextCompaction", "none");
		assertThat(this.contextStore.archiveCount()).isZero();
		assertThat(FrameContract.types(this.wire.frames())).as("未压缩 ⇒ 一帧不发").containsExactly("start");
		verify(this.chatService, never()).noteCompaction(any(), any());
	}

	/**
	 * 复核 N-a：交棒被拒（池饱和）时，已登记的级别交接位必须就地清掉。
	 *
	 * <p>
	 * 为什么必须清：交接位是"一轮一个、读完即删"的一次性槽位。池饱和意味着这一轮<b>不会</b>被
	 * 驱动 ⇒ {@code resumedTurn} 永远不来取 ⇒ 槽位留到进程结束（runId 不复用，不致命，
	 * 但容量论证与排障都会失真：看上去"压过 L1"，其实这一轮没跑）。
	 */
	@Test
	void poolSaturationClearsTheCompactionHandoffSlot() {
		seedSuspendedRun();
		armCompactingResume();
		doThrow(new RejectedExecutionException("pool full")).when(this.executor).execute(any(Runnable.class));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.POOL_SATURATED);
		assertThat(result.body()).containsEntry("resumed", false).containsEntry("reason", "SUSPEND_POOL_SATURATED");
		InOrder order = inOrder(this.chatService);
		order.verify(this.chatService).noteCompaction(RUN_ID, "L1");
		order.verify(this.chatService).clearCompaction(RUN_ID);
	}

	/**
	 * 复核 N-b：{@code context} 帧发不出去（客户端已断 / emitter 已关）不得影响续跑成败。
	 *
	 * <p>
	 * 发帧是观测面，续跑是业务面。二者若耦合，一个已经断开的客户端能让一轮续跑变成 500 ——
	 * 而挂起轮的续跑本来就是给"离开后又回来"的客户端用的，恰好是最容易撞上断连的路径。
	 */
	@Test
	void contextFrameFailureDoesNotBlockResume() {
		seedSuspendedRun();
		armCompactingResume();
		SseChatEmitter broken = mock(SseChatEmitter.class);
		doThrow(new IllegalStateException("emitter closed")).when(broken).context(any());
		when(this.registry.of(RUN_ID)).thenReturn(broken);

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("resumed", true).containsEntry("contextCompaction", "L1");
		// 帧失败 ≠ 交接丢失：级别仍要传给驱动侧，否则本轮 done.context.level 会退化成 none
		verify(this.chatService).noteCompaction(RUN_ID, "L1");
		verify(this.chatService, never()).clearCompaction(any());
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(), any(), eq(broken));
	}

	/**
	 * <b>续跑压缩的阶段信号（2026-10-29）</b>：L1 只是本地清工具结果 ⇒ <b>不公告</b> compacting。
	 *
	 * <p>续跑的初始保活相位是 {@code streaming}（不是压缩/准备），第一条阶段帧因此是
	 * {@code heartbeat{phase=streaming}}；{@code context} 帧之后仍然没有 compacting —— 用户不会在没有
	 * 模型摘要的轮次里看到"正在压缩"。
	 *
	 * <p>证红方式（旧实现）：续跑在同步压缩之前无条件公告 {@code compacting} ⇒ 本用例的阶段相位断言变红。
	 */
	@Test
	void resumeL1CompactionAnnouncesOnlyTheStreamingStage() {
		seedSuspendedRun();
		armCompactingResume();
		ScheduledExecutorService stageScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "resume-stage-keepalive");
			thread.setDaemon(true);
			return thread;
		});
		try {
			stubKeepalive(stageScheduler);
			doAnswer(invocation -> {
				// 交棒后的真实轮次会产出终帧（与上面的用例同形，便于整条流收敛）
				SseChatEmitter out = invocation.getArgument(4);
				out.isTextStarted();
				out.delta("已清理");
				out.isTextEnded(3);
				out.done(Map.of(), "test-model", Map.of("cancelled", false),
						Map.of("usedTokens", 70000, "limitTokens", 128000, "percent", 54.7, "level", "L1",
								"est", false, "circuit", "closed"));
				return null;
			}).when(this.chatService).driveResumed(any(), any(), any(), any(), any());

			ResumeService.ResumeResult result = this.service.resume(RUN_ID);

			assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
			List<Map<String, Object>> frames = this.wire.frames();
			FrameContract.assertConformant(frames);
			// 阶段帧：start 之后、context 之前，且是心跳（无业务 seq）
			assertThat(FrameContract.types(frames)).containsSubsequence("start", "heartbeat", "context", "done");
			assertThat(stagePhases()).containsExactly(TurnKeepalive.PHASE_STREAMING);
			assertThat(FrameContract.oneOfType(frames, FrameContract.HEARTBEAT)).containsEntry("elapsedMs", 0L)
				.doesNotContainKey("seq");
			assertThat(this.store.events(RUN_ID)).extracting(frame -> frame.get("type"))
				.as("阶段帧不入归档").doesNotContain(FrameContract.HEARTBEAT);
		}
		finally {
			stageScheduler.shutdownNow();
		}
	}

	/**
	 * <b>续跑真实 L2 摘要</b>：相位序列 {@code streaming → compacting → streaming}，
	 * 摘要结束立即恢复 {@code streaming}（前端阶段条随即退场）。
	 */
	@Test
	void resumeRealL2AnnouncesStreamingThenCompactingThenStreaming() {
		seedLongSuspendedRun();
		armCompactingResume();
		long now = System.currentTimeMillis();
		// 已压过 L1（谱系 L1 ⇒ 本次最多升一级到 L2）；滞回可解锁，且触发比落在 L2 区间
		this.contextStore.write(SESSION_ID, ContextState.EMPTY
			.withUsage(72000, 25000, 1, false, now, "test-model", 3000, 4000, 0)
			.withCompaction(ContextTrigger.Level.L1, 0, 0, "seed", now));
		java.util.concurrent.atomic.AtomicInteger summaries = new java.util.concurrent.atomic.AtomicInteger();
		ReflectionTestUtils.setField(this.service, "contextCompactor",
				new ContextCompactor(this.properties,
						new ContextLimitResolver((providerId, modelId) ->
								providerId != null && providerId > 0L && "test-model".equals(modelId) ? 128_000 : null),
						this.contextStore,
						(system, user, runtime) -> {
							summaries.incrementAndGet();
							return "摘要正文";
						}));
		when(this.chatService.runtimeForCompaction(eq(RUN_ID)))
			.thenReturn(TestProviderRuntime.runtime());

		ScheduledExecutorService stageScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "resume-l2-stage-keepalive");
			thread.setDaemon(true);
			return thread;
		});
		try {
			stubKeepalive(stageScheduler);

			ResumeService.ResumeResult result = this.service.resume(RUN_ID);

			assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
			assertThat(result.body()).containsEntry("contextCompaction", "L2");
			assertThat(summaries.get()).as("模型摘要真的发生").isPositive();
			assertThat(stagePhases()).containsExactly(TurnKeepalive.PHASE_STREAMING,
					TurnKeepalive.PHASE_COMPACTING, TurnKeepalive.PHASE_STREAMING);
		}
		finally {
			stageScheduler.shutdownNow();
		}
	}

	/** 越线真值 + 压缩设施装配 + 同步执行器（池未饱和的公共前置）。 */
	private void armCompactingResume() {
		// 上一轮真值越线：81000 / (128000 - 13000) = 70.4% ≥ L1
		this.contextStore.write(SESSION_ID, ContextState.EMPTY.withUsage(81000, 0, 1, false,
				System.currentTimeMillis() - 10_000, "test-model", 7L, 3000, 4000, 20));
		ReflectionTestUtils.setField(this.service, "contextCompactor", this.compactor);
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.chatService.disclosedToolTokens(any(AiContext.class))).thenReturn(4000);
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("导入作业已启动");
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));
	}

	/** 驱动侧保活桩：真实定时器 + 立即公告（相位由生产代码传入，不在用例里写死）。 */
	private void stubKeepalive(ScheduledExecutorService scheduler) {
		when(this.chatService.startKeepalive(eq(RUN_ID), any(SseChatEmitter.class), anyString(), eq(true)))
			.thenAnswer(invocation -> TurnKeepalive.startWithStageFrame(RUN_ID,
					invocation.getArgument(1, SseChatEmitter.class), scheduler, 5_000L,
					invocation.getArgument(2, String.class)));
	}

	private List<String> stagePhases() {
		return FrameContract.ofType(this.wire.frames(), FrameContract.HEARTBEAT).stream()
			.map(frame -> String.valueOf(frame.get("phase")))
			.toList();
	}

	/** 够 L2 切窗的长历史：7 轮旧正文 + 挂起轮的既有 7 段（共 8 段，keep-recent-turns=6 ⇒ 摘要 2 段）。 */
	private void seedLongSuspendedRun() {
		seedSuspendedRun();
		RunSnapshot snapshot = this.store.get(RUN_ID);
		List<Message> history = new ArrayList<>(this.codec.deserializeAll(snapshot.getMessageJson()));
		List<Message> older = new ArrayList<>();
		for (int i = 1; i <= 7; i++) {
			older.add(new UserMessage("旧问题 " + i));
			older.add(AssistantMessage.builder().content("旧回答 " + i + " " + "答".repeat(20)).build());
		}
		older.addAll(history);
		snapshot.setMessageJson(this.codec.serializeAll(older));
		this.store.save(snapshot);
	}

	@Test
	void cancellationDuringHistoryRebuildSkipsApprovedTool() {
		seedSuspendedRun();
		PendingToolCall approved = entry();
		approved.setKind(PendingToolCall.KIND_CONFIRM);
		approved.setStatus(PendingToolCall.APPROVED);
		approved.setExecuted(false);
		approved.setExecutedBy(null);
		approved.setOutcome(null);
		approved.setResultText(null);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(approved)));
		this.store.save(snapshot);
		this.store.seedPending(RUN_ID, approved);
		AtomicBoolean cancelled = new AtomicBoolean();
		when(this.cancellations.cancelState(RUN_ID)).thenAnswer(invocation -> cancelled.get()
				? CancellationRegistry.CancelState.CANCELLED : CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenAnswer(invocation -> {
				cancelled.set(true);
				return new Prompt(List.of());
			});
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("发布作业已启动");

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		verify(this.toolCallingManager, never()).resolvePending(eq(RUN_ID), any(Prompt.class),
				any(PendingToolCall.class));
		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ALREADY_CANCELLED);
		verify(this.chatService).cancelParked(RUN_ID);
	}

	// ── Task 3：导出/预检固定成功收尾，跳过 L2 ─────────────────────────────

	@Test
	void hostExportSuccessSkipsL2CompactionAndHandsOffFixedReply() {
		PendingToolCall pending = exportHostEntry(7L, ToolOutcome.OK.wire(), true);
		seedHostLaunchRun(new ArrayList<>(List.of(pending)), List.of(pending), true, null);
		AtomicInteger summaries = installCountingL2Compactor();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("resumed", true);
		assertThat(summaries.get()).as("合格批次跳过 L2，摘要模型不得被调用").isZero();
		assertThat(this.contextStore.archiveCount()).as("未发生压缩提交").isZero();
		List<Object[]> drives = driveArgs();
		assertThat(drives).hasSize(1);
		assertThat(drives.getFirst()).hasSize(6);
		assertThat(drives.getFirst()[0]).isEqualTo(RUN_ID);
		assertThat(drives.getFirst()[1]).isEqualTo(SESSION_ID);
		assertThat(drives.getFirst()[4]).isSameAs(this.emitter);
		assertThat(drives.getFirst()[5]).isEqualTo("导出作业已提交，进度请在当前页面查看。");
		verify(this.chatService, never()).runtimeForCompaction(any());
		verify(this.chatService, never()).noteCompaction(any(), any());
	}

	@Test
	void hostPrecheckSuccessUsesEnglishFixedReplyWhenSnapshotLanguageIsEnglish() {
		PendingToolCall pending = precheckHostEntry(7L);
		seedHostLaunchRun(new ArrayList<>(List.of(pending)), List.of(pending), true, "EN");
		AtomicInteger summaries = installCountingL2Compactor();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(summaries.get()).isZero();
		assertThat(this.contextStore.archiveCount()).isZero();
		List<Object[]> drives = driveArgs();
		assertThat(drives).hasSize(1);
		assertThat(drives.getFirst()).hasSize(6);
		assertThat(drives.getFirst()[5]).isEqualTo(
				"The precheck job has been submitted. Check the current page for results.");
		verify(this.chatService, never()).runtimeForCompaction(any());
	}

	@Test
	void oldFinalFactWithUnrelatedResumeDoesNotTakeFixedShortcut() {
		PendingToolCall oldSuccess = exportHostEntry(7L, ToolOutcome.OK.wire(), true);
		PendingToolCall current = ordinaryEntry("call-current", "check_job_status", "当前普通结果");
		seedHostLaunchRun(new ArrayList<>(List.of(current)), List.of(oldSuccess, current), false, null);
		armCompactingResume();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertNormalResumeWithL1(result);
	}

	@Test
	void failedHostStartDoesNotTakeFixedShortcut() {
		PendingToolCall oldSuccess = exportHostEntry(8L, ToolOutcome.OK.wire(), true);
		PendingToolCall failed = exportHostEntry(7L, ToolOutcome.FAILED.wire(), true);
		seedHostLaunchRun(new ArrayList<>(List.of(failed)), List.of(oldSuccess, failed), false, null);
		armCompactingResume();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertNormalResumeWithL1(result);
	}

	@Test
	void cancelledHostStartDoesNotTakeFixedShortcut() {
		PendingToolCall oldSuccess = exportHostEntry(8L, ToolOutcome.OK.wire(), true);
		PendingToolCall cancelled = exportHostEntry(7L, ToolOutcome.CANCELLED.wire(), true);
		seedHostLaunchRun(new ArrayList<>(List.of(cancelled)), List.of(oldSuccess, cancelled), false, null);
		armCompactingResume();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertNormalResumeWithL1(result);
	}

	@Test
	void hostStartWithoutFinalFactDoesNotTakeFixedShortcut() {
		PendingToolCall oldSuccess = exportHostEntry(8L, ToolOutcome.OK.wire(), true);
		PendingToolCall noFact = exportHostEntry(7L, ToolOutcome.OK.wire(), false);
		seedHostLaunchRun(new ArrayList<>(List.of(noFact)), List.of(oldSuccess, noFact), false, null);
		armCompactingResume();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertNormalResumeWithL1(result);
	}

	@Test
	void mixedMultiCardBatchDoesNotTakeFixedShortcut() {
		PendingToolCall host = exportHostEntry(7L, ToolOutcome.OK.wire(), true);
		PendingToolCall extra = ordinaryEntry("call-extra", "list_tasks", "额外工具结果");
		seedHostLaunchRun(new ArrayList<>(List.of(host, extra)), List.of(host, extra), false, null);
		armCompactingResume();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertNormalResumeWithL1(result);
	}

	@Test
	void newParkedFormBlocksFixedShortcut() {
		PendingToolCall host = exportHostEntry(7L, ToolOutcome.OK.wire(), true);
		seedHostLaunchRun(new ArrayList<>(List.of(host)), List.of(host), false, null);
		armCompactingResume();
		ExportStartForm form = mock(ExportStartForm.class);
		when(form.parkIfDueAtExportResult(any(), any(), any())).thenReturn(ExportStartForm.ParkResult.PARKED);
		ReflectionTestUtils.setField(this.service, "exportStartForm", form);

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("resumed", false)
			.containsEntry("reason", "EXPORT_START_CONFIRM_PARKED");
		assertThat(driveArgs()).isEmpty();
	}

	private void assertNormalResumeWithL1(ResumeService.ResumeResult result) {
		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("resumed", true).containsKey("contextCompaction");
		List<Object[]> drives = driveArgs();
		assertThat(drives).hasSize(1);
		assertThat(drives.getFirst()).hasSize(5);
		assertThat(drives.getFirst()[4]).isSameAs(this.emitter);
	}

	private AtomicInteger installCountingL2Compactor() {
		AtomicInteger summaries = new AtomicInteger();
		ReflectionTestUtils.setField(this.service, "contextCompactor",
				new ContextCompactor(this.properties,
						new ContextLimitResolver((providerId, modelId) ->
								"test-model".equals(modelId) ? 128_000 : null),
						this.contextStore,
						(system, user, runtime) -> {
							summaries.incrementAndGet();
							return "摘要正文";
						}));
		when(this.chatService.runtimeForCompaction(eq(RUN_ID))).thenReturn(TestProviderRuntime.runtime());
		long now = System.currentTimeMillis();
		this.contextStore.write(SESSION_ID, ContextState.EMPTY
			.withUsage(72000, 25000, 1, false, now, "test-model", 3000, 4000, 0)
			.withCompaction(ContextTrigger.Level.L1, 0, 0, "seed", now));
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.chatService.disclosedToolTokens(any(AiContext.class))).thenReturn(4000);
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("旧内部消息");
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));
		return summaries;
	}

	private List<Object[]> driveArgs() {
		return mockingDetails(this.chatService).getInvocations().stream()
			.filter(invocation -> "driveResumed".equals(invocation.getMethod().getName()))
			.map(invocation -> invocation.getArguments())
			.toList();
	}

	private void seedHostLaunchRun(List<PendingToolCall> inFlight, List<PendingToolCall> stored,
	                               boolean longHistory, String language) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", 7L, null).toMap());
		snapshot.setModelId("test-model");
		snapshot.setProviderId(7L);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		if (language != null) {
			snapshot.setLanguage(language);
		}
		List<Message> history = new ArrayList<>();
		if (longHistory) {
			for (int i = 1; i <= 7; i++) {
				history.add(new UserMessage("旧问题 " + i));
				history.add(AssistantMessage.builder().content("旧回答 " + i + " " + "答".repeat(20)).build());
			}
		}
		history.add(new UserMessage("请启动导出"));
		snapshot.setMessageJson(this.codec.serializeAll(history));
		snapshot.setInFlightToolCalls(new ArrayList<>(inFlight));
		this.store.save(snapshot);
		for (PendingToolCall pending : stored) {
			this.store.seedPending(RUN_ID, pending);
		}
	}

	private static PendingToolCall exportHostEntry(long taskId, String outcome, boolean withFinalFact) {
		String message = "经用户确认，导出作业已创建（作业 #501）。";
		PendingToolCall pending = hostBase(ExportStartForm.toolCallId(RUN_ID, taskId), "start_export",
				taskId, outcome, message);
		if (withFinalFact) {
			Map<String, Object> target = new LinkedHashMap<>();
			target.put("taskId", String.valueOf(taskId));
			target.put("jobId", "501");
			target.put("defCodes", List.of("MERP_HTAX_SS_140"));
			target.put("configSummary", "MERP_HTAX_SS_140");
			target.put("conditions", Map.of("fields", List.of()));
			target.put("conditionSummary", "不筛选（全部数据）");
			pending.setPreflight(Map.of("reportHash", "approved-hash",
					HostLaunchFinalFact.PREFLIGHT_KEY, new HostLaunchFinalFact(target, message).toMap()));
		} else {
			pending.setPreflight(Map.of("reportHash", "approved-hash"));
		}
		return pending;
	}

	private static PendingToolCall precheckHostEntry(long taskId) {
		String message = "经用户确认，预检作业已创建（作业 #601）。";
		PendingToolCall pending = hostBase(ImportPrepareForm.toolCallId(RUN_ID, taskId), "start_precheck",
				taskId, ToolOutcome.OK.wire(), message);
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("taskId", String.valueOf(taskId));
		target.put("jobId", "601");
		target.put("mode", "ZIP");
		target.put("defCodes", List.of("MERP_HTAX_SS_140"));
		target.put("configSummary", "MERP_HTAX_SS_140");
		target.put("files", List.of(Map.of("uploadFileId", "up-1", "fileName", "import.zip", "type", "zip",
				"coveredDefCodes", List.of("MERP_HTAX_SS_140"))));
		target.put("serverFiles", List.of(Map.of("defCode", "MERP_HTAX_SS_140", "fileName", "a.xlsx",
				"fileType", "excel")));
		pending.setPreflight(Map.of("reportHash", "approved-hash",
				HostLaunchFinalFact.PREFLIGHT_KEY, new HostLaunchFinalFact(target, message).toMap()));
		return pending;
	}

	private static PendingToolCall hostBase(String toolCallId, String name, long taskId, String outcome,
	                                        String message) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setType("function");
		pending.setArguments("{\"taskId\":\"" + taskId + "\"}");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(outcome);
		pending.setResultText(message);
		pending.setExecuted(true);
		pending.setExecutedBy("instance-old");
		pending.setHostIssued(true);
		pending.setTranscriptReasoningVisible(false);
		pending.setCreatedTaskId(taskId);
		pending.setCreatedJobId("start_precheck".equals(name) ? 601L : 501L);
		pending.setJobStatus("RUNNING");
		return pending;
	}

	private static PendingToolCall ordinaryEntry(String toolCallId, String name, String resultText) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setType("function");
		pending.setArguments("{}");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText(resultText);
		pending.setExecuted(true);
		pending.setExecutedBy("instance-old");
		return pending;
	}

	private void seedSuspendedRun() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", 7L, null).toMap());
		snapshot.setModelId("test-model");
		snapshot.setProviderId(7L);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		List<Message> history = new ArrayList<>();
		history.add(new UserMessage("请启动导出"));
		for (int i = 1; i <= 6; i++) {
			history.add(AssistantMessage.builder()
				.content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall("c-" + i, "function", "list_tasks", "{}")))
				.build());
			history.add(ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse("c-" + i, "list_tasks",
						"任务列表内容".repeat(100))))
				.build());
		}
		snapshot.setMessageJson(this.codec.serializeAll(history));
		PendingToolCall inFlight = entry();
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(inFlight)));
		this.store.save(snapshot);
		this.store.seedPending(RUN_ID, entry());
	}

	private static PendingToolCall entry() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-inflight");
		pending.setName("start_export");
		pending.setType("function");
		pending.setArguments("{\"taskId\":7}");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("导出作业已启动");
		pending.setExecuted(true);
		pending.setExecutedBy("instance-old");
		return pending;
	}

}
