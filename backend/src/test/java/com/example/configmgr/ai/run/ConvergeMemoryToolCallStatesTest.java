package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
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

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R-144 B-2 + S0 实证：{@link ResilientChatService#convergeMemory} 的状态 join。
 *
 * <p>状态源替身 = {@link InMemoryRunStore}（T5 只限定 B-1 载荷面不用它，B-2 可用它作状态源）；
 * 驱动 {@code driveResumed} 的终态路径（finish / emptyReply / cancelTerminal）让 convergeMemory
 * 真实运行，从 {@link ChatMemory#add} 捕获写回记忆窗口的消息并断言 {@code toolCallStates} 内容。
 *
 * <p>覆盖：终态直写、T2 升格判据（正/反/台账）、定序 + WARN（CANCELLED / DONE / FAILED 三路），
 * 以及 S0 的三条路径（取消挂起中 / 取消已 settle / 超时）—— 后三例同时是 S0「convergeMemory
 * 是否可见当轮终态」的运行时实证。
 */
class ConvergeMemoryToolCallStatesTest {

	private static final String RUN_ID = "run-converge";

	private static final String SESSION_ID = "s-converge";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	/** 注册表桩（模型配置专项批①）：取用即返回同一个运行态。 */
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

	/** 租户/用户身份上下文：{@code RunStore} 的读写按键要它（同类用例的既有做法）。 */
	private RequestContextUtils.SafeCloseable identity;

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	private ListAppender<ILoggingEvent> appender;

	@BeforeEach
	void setUp() {
		// 快照读口按真实 Redis 语义返回副本：失败/取消收尾会先原地改终态再 commitTerminal，
		// 同一引用会让替身把它读成"已是终态"而拒绝提交，记忆收敛因此被跳过。
		this.store.setDeepCopySnapshot(true);
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		when(this.providerRegistry.target(org.mockito.ArgumentMatchers.isNull(),
				org.mockito.ArgumentMatchers.eq(this.runtime.modelId())))
			.thenReturn(java.util.Optional.of(new com.example.configmgr.ai.config.AiConfigService.ChatTarget(
					new com.example.configmgr.ai.config.AiConfigService.ResolvedProvider(null,
							this.runtime.providerCode(), this.runtime.baseUrl(), this.runtime.completionsPath(),
							this.runtime.modelId(), "", "fp", false),
					this.runtime.modelId(), false)));
		when(this.providerRegistry.forFrozenRequest(org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.eq(this.runtime.modelId()), org.mockito.ArgumentMatchers.any(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyBoolean(),
				org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
			.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "r144-converge-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec,
				this.store, this.registry, this.toolRegistry, this.contextBuilder, this.sessionService,
				this.properties, this.cancellations, this.beacon, this.watchdogExecutor);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		this.appender = new ListAppender<>();
		this.appender.start();
		((Logger) LoggerFactory.getLogger(ResilientChatService.class)).addAppender(this.appender);
	}

	@AfterEach
	void tearDown() {
		((Logger) LoggerFactory.getLogger(ResilientChatService.class)).detachAppender(this.appender);
		this.watchdogExecutor.shutdownNow();
		if (this.identity != null) {
			this.identity.close();
		}
	}

	// ── 终态直写 + T3 kind 携载 ──

	@Test
	void precheckFailedEntryIsTerminalWithGateOutcome() {
		// 真实闸门结算 PRECHECK_FAILED 时同时写 outcome=failed（SpToolCallingManager 的批前置预检出口），
		// 夹具必须按这个形状铺：缺 outcome 不是现行生产载荷，本条不为它保留兼容。
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-precheck");
		pending.setName("start_import");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PRECHECK_FAILED);
		pending.setOutcome(ToolOutcome.FAILED.wire());

		Map<String, Object> state = this.service.resolveToolCallState(RUN_ID, pending, RunSnapshot.SUSPENDED,
				"c-precheck");

		assertThat(state).containsEntry("status", PendingToolCall.PRECHECK_FAILED)
			.containsEntry("outcome", ToolOutcome.FAILED.wire())
			.containsEntry("code", ToolOutcome.CODE_PRECHECK_FAILED);
	}

	@Test
	void terminalEntryStatusIsCarriedPerToolCall() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.EXECUTED, true, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.EXECUTED)
			.containsEntry("kind", PendingToolCall.KIND_CONFIRM);
	}

	/** P1-10：SKIPPED 是终态，历史段状态照常写 outcome=skipped 与 code=UPSTREAM_FAILED。 */
	@Test
	void skippedEntryIsCarriedAsSkippedOutcome() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		PendingToolCall skipped = pending("tc-1", PendingToolCall.SKIPPED, false, PendingToolCall.KIND_CONFIRM);
		skipped.setOutcome(ToolOutcome.SKIPPED.wire());
		skipped.setCode(ToolOutcome.CODE_UPSTREAM_FAILED);
		this.store.seedPending(RUN_ID, skipped);

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.SKIPPED)
			.containsEntry("outcome", ToolOutcome.SKIPPED.wire())
			.containsEntry("code", ToolOutcome.CODE_UPSTREAM_FAILED);
	}

	// ── T2 升格判据 ──

	@Test
	void approvedWithExecutedFlagUpgradesToExecuted() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.APPROVED, true, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.EXECUTED);
	}

	@Test
	void approvedWithoutExecutedAndWithoutLedgerStaysApproved() {
		// 反向例（T2 升格判据不误触发）：APPROVED + executed=false + 台账未命中 ⇒ 保持 APPROVED（前端映射 pending）。
		// 该分支要求快照非终态；convergeMemory 三个调用点均在终态快照下运行，故直接调 resolveToolCallState 验证。
		Map<String, Object> state = this.service.resolveToolCallState(RUN_ID,
				pending("tc-1", PendingToolCall.APPROVED, false, PendingToolCall.KIND_CONFIRM),
				RunSnapshot.RUNNING, "tc-1");

		assertThat(state).containsEntry("status", PendingToolCall.APPROVED)
			.containsEntry("kind", PendingToolCall.KIND_CONFIRM);
	}

	/**
	 * M1：未决条目（PENDING/APPROVED）不写 {@code outcome} —— 结局还没产生，写 unknown 会让前端
	 * 的 unknown→failed 兜底把"等待中"卡面覆盖成失败。缺键 = 前端按 status 展示。
	 */
	@Test
	void unresolvedEntriesOmitOutcomeSoFrontendKeepsPendingCard() {
		Map<String, Object> pendingState = this.service.resolveToolCallState(RUN_ID,
				pending("tc-1", PendingToolCall.PENDING, false, PendingToolCall.KIND_CONFIRM),
				RunSnapshot.RUNNING, "tc-1");
		assertThat(pendingState).containsEntry("status", PendingToolCall.PENDING).doesNotContainKey("outcome");

		Map<String, Object> approvedState = this.service.resolveToolCallState(RUN_ID,
				pending("tc-1", PendingToolCall.APPROVED, false, PendingToolCall.KIND_CONFIRM),
				RunSnapshot.RUNNING, "tc-1");
		assertThat(approvedState).containsEntry("status", PendingToolCall.APPROVED).doesNotContainKey("outcome");
	}

	@Test
	void approvedWithLedgerHitUpgradesToExecuted() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.APPROVED, false, PendingToolCall.KIND_CONFIRM));
		this.store.seedLedger(RUN_ID, "tc-1", "start_publish", "OK");

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.EXECUTED);
	}

	// ── R-160 M1：决策元数据三字段（decision/decidedAt/submittedValues） ──

	@Test
	void approvedDecisionMetadataSurvivesT2UpgradeToExecuted() {
		// T2 升格 EXECUTED 不抹掉已发生的决策：decision 由条目态（APPROVED）派生，decidedAt ← resolvedAtMs。
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		PendingToolCall pending = pending("tc-1", PendingToolCall.APPROVED, true, PendingToolCall.KIND_CONFIRM);
		pending.setResolvedAtMs(1_700_000_000_000L);
		this.store.seedPending(RUN_ID, pending);

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.EXECUTED)
			.containsEntry("decision", "approved")
			.containsEntry("decidedAt", 1_700_000_000_000L)
			.doesNotContainKey("submittedValues"); // 限 FRONTEND：确认门不带 submittedValues
	}

	@Test
	void rejectedDecisionIsDerivedWithDecidedAt() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		PendingToolCall pending = pending("tc-1", PendingToolCall.REJECTED, false, PendingToolCall.KIND_CONFIRM);
		pending.setResolvedAtMs(1_700_000_000_000L);
		this.store.seedPending(RUN_ID, pending);

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.REJECTED)
			.containsEntry("decision", "rejected")
			.containsEntry("decidedAt", 1_700_000_000_000L);
	}

	@Test
	void cancelledEntryCarriesCancelDecision() {
		// 批G · S13：用户停止也是一次决策 —— 历史载荷必须带 decision=cancel，
		// 否则前端刷新后把「已取消」的确认卡读成「已超时」。
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		PendingToolCall pending = pending("tc-1", PendingToolCall.CANCELLED, false, PendingToolCall.KIND_CONFIRM);
		pending.setResolvedAtMs(1_700_000_000_000L);
		this.store.seedPending(RUN_ID, pending);

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.CANCELLED)
			.containsEntry("decision", "cancel")
			.containsEntry("decidedAt", 1_700_000_000_000L);
	}

	@Test
	void frontendResultCarriesSubmittedValuesRawText() {
		// submittedValues ← resultText 原文（限 kind==FRONTEND、成功终态 outcome=ok，且整段原文是
		// 完整 JSON 对象文档；解析与失败兜底在前端）。
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		PendingToolCall pending = pending("tc-1", PendingToolCall.FRONTEND_RESULT, true, PendingToolCall.KIND_FRONTEND);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText("{\"region\":\"HB\"}");
		this.store.seedPending(RUN_ID, pending);

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.FRONTEND_RESULT)
			.containsEntry("submittedValues", "{\"region\":\"HB\"}")
			.doesNotContainKey("decision"); // FRONTEND_RESULT 非决策态，decision 不派生
	}

	// ── 定序 + WARN（快照终态 vs 条目非终态） ──

	/**
	 * L-75 语义变更（原 `pendingWithCancelledSnapshotFallsBackToCancelledAndWarns`）：取消收尾**先收敛
	 * 条目、再写记忆** —— 于是"快照已 CANCELLED 而条目仍 PENDING"这个混合态在取消路径上不再出现，
	 * 也就**不再需要**「以轮次终态为准」的兜底 WARN（该兜底分支保留，见下一条 DONE 快照用例）。
	 *
	 * <p>为什么必须改：兜底只补 `status`，`decision` 仍取自条目态 ⇒ 刷新后卡面读成「已超时」。
	 * 断言从「有 WARN」升级为「**无 WARN + 决策=cancel 落地**」（真值更强，且钉住新定序）。
	 */
	@Test
	void cancelSnapshotSettlesPendingBeforeMemorySoNoFallbackWarnIsNeeded() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.PENDING, false, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.error(new StreamViolationException(
				StreamViolationException.CANCELLED, "取消")));

		assertThat(toolCallState(windowed, 1, "tc-1"))
			.containsEntry("status", PendingToolCall.CANCELLED)
			.containsEntry("decision", "cancel");
		assertThat(this.appender.list).noneMatch(event -> event.getLevel() == Level.WARN
				&& event.getFormattedMessage().contains(RUN_ID)
				&& (event.getFormattedMessage().contains("history segment state follows turn terminal")
						|| event.getFormattedMessage().contains("turn terminal not used for segment state")));
	}

	@Test
	void pendingWithDoneSnapshotFallsBackToDoneAndWarns() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.PENDING, false, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", RunSnapshot.DONE);
		assertThat(this.appender.list).anyMatch(event -> event.getLevel() == Level.WARN
				&& event.getFormattedMessage().contains("history segment state follows turn terminal")
				&& event.getFormattedMessage().contains("runId=" + RUN_ID)
				&& event.getFormattedMessage().contains("turnState=" + RunSnapshot.DONE));
	}

	@Test
	void pendingWithFailedSnapshotFallsBackToEntryAndWarns() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.PENDING, false, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.just(terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.PENDING);
		assertThat(this.appender.list).anyMatch(event -> event.getLevel() == Level.WARN
				&& event.getFormattedMessage().contains("turn terminal not used for segment state, falling back to entry state")
				&& event.getFormattedMessage().contains("runId=" + RUN_ID)
				&& event.getFormattedMessage().contains("turnState=" + RunSnapshot.FAILED));
	}

	// ── S0 实证：cancel/timeout 路径下 convergeMemory 是否可见当轮终态 ──

	/** S0 路径②（取消已 settle、轮未收尾）：当轮 assistant 已在 messageJson，条目已终态 ⇒ 可见终态。 */
	@Test
	void cancelAfterSettleSeesTerminalState() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.EXECUTED, true, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.error(new StreamViolationException(
				StreamViolationException.CANCELLED, "取消")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.EXECUTED);
	}

	/** S0 路径③（超时）：ConfirmGate 置 TIMEOUT（终态）后轮收尾 ⇒ 可见终态。 */
	@Test
	void timeoutEntryIsVisibleToConvergeMemory() {
		seed(List.of(new UserMessage("你好"), assistantWithToolCalls("tc-1"), toolResponse("tc-1")),
				RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.TIMEOUT, false, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.just(chunk("你好"), terminal("stop")));

		assertThat(toolCallState(windowed, 1, "tc-1")).containsEntry("status", PendingToolCall.TIMEOUT);
	}

	/**
	 * 批G · S4：取消时**保留半截正文**（写进记忆并带 {@code stopped} 标记）。
	 *
	 * <p>
	 * 旧口径"半条消息会污染下一轮记忆"的代价是：停止后刷新，答案永久消失（实证 1b：历史只剩
	 * {@code USER}）。新口径 = 写半截 + 标记 —— 下一轮把"这是被用户停掉的不完整回答"当事实看，
	 * 刷新后用户也还能看到自己停在哪。
	 */
	@Test
	void cancelKeepsPartialTextInMemoryWithStoppedMarker() {
		seed(List.of(new UserMessage("你好")), RunSnapshot.RUNNING);

		List<Message> windowed = driveAndCapture(Flux.concat(
				Flux.just(chunk("半截正文")),
				Flux.error(new StreamViolationException(StreamViolationException.CANCELLED, "取消"))));

		assertThat(windowed).anyMatch(message -> message instanceof AssistantMessage assistant
				&& assistant.getText().contains("半截正文")
				&& Boolean.TRUE.equals(assistant.getMetadata().get(ResilientChatService.STOPPED_KEY)));
		// 取消没产出正文、也没有本轮工具段时仍不写空气泡（旧口径保留，判据收窄到"无工具段"）
		assertThat(windowed).noneMatch(message -> message instanceof AssistantMessage assistant
				&& assistant.getText().isBlank()
				&& !assistant.hasToolCalls()
				&& Boolean.TRUE.equals(assistant.getMetadata().get(ResilientChatService.STOPPED_KEY)));
	}

	/**
	 * L-75 收口修（真机复跑暴露的竞态）：取消收尾**先收敛条目、再写记忆**。
	 *
	 * <p>若条目在 convergeMemory 时仍是 PENDING（取消标志先到、闸门还没把条目置 CANCELLED），
	 * 段级状态会经快照终态兜底成 `CANCELLED`，但 `decision` 取自**条目态** ⇒ 刷新后卡面
	 * 读成「已超时」（真机 P-12 实测：`ro-badge` 显示 `! 已超时`）。
	 */
	@Test
	void cancelDuringSuspendSettlesEntriesBeforeMemorySoCancelDecisionSurvives() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setModelId(this.runtime.modelId());
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("发布 P12"))));
		snapshot.setCreatedAtMs(2L);
		snapshot.setTurnStartedAtMs(1L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setInFlightToolCalls(List.of(pending("tc-1", PendingToolCall.PENDING, false,
				PendingToolCall.KIND_CONFIRM)));
		this.store.save(snapshot);
		// 关键前置：条目仍是 PENDING（闸门的 cancel 还没来得及跑）
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.PENDING, false, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.error(new StreamViolationException(
				StreamViolationException.CANCELLED, "取消")));

		assertThat(toolCallState(windowed, windowed.size() - 2, "tc-1"))
			.containsEntry("status", PendingToolCall.CANCELLED)
			.containsEntry("decision", "cancel");
	}

	/**
	 * L-75（真机 E2E 批② SRP 域 P-12 转正）：**纯卡轮被停止后助手消息必须落库**。
	 *
	 * <p>缺陷形态：本轮既无正文也无工具执行结果（只有一张待决门卡）时，取消终局只按"半截正文"
	 * 决定要不要写 assistant —— 空正文 ⇒ 什么都不写 ⇒ 记忆里只剩 USER，刷新后门卡整条消失，
	 * 只剩用户气泡（与「被停的卡显示已取消且不消失」的既有口径冲突）。
	 *
	 * <p>修法口径：挂起那一轮的 {@code assistant(tool_calls)} 由快照的 in-flight 条目重建
	 * （与续跑 {@code rebuildAssistant} 同源），并补一条配对 {@code role:tool}（结局=取消）——
	 * 缺了配对，下一轮请求会因"tool_calls 没有对应 tool 响应"被上游拒。消息仍带
	 * {@code stopped} 标记（批G S4 口径不变）。
	 */
	@Test
	void cancelDuringSuspendPersistsCancelledCardForPureCardRound() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setModelId(this.runtime.modelId());
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("发布 P12"))));
		snapshot.setCreatedAtMs(2L);
		snapshot.setTurnStartedAtMs(1L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		// 生产形态：挂起时 saveSuspended 写下 in-flight 副本；取消时 ConfirmGate 已把条目置 CANCELLED
		snapshot.setInFlightToolCalls(List.of(pending("tc-1", PendingToolCall.CANCELLED, false,
				PendingToolCall.KIND_CONFIRM)));
		this.store.save(snapshot);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.CANCELLED, false, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.error(new StreamViolationException(
				StreamViolationException.CANCELLED, "取消")));

		// ① 助手消息落库（不再是"只剩 USER"），且带 stopped 标记与那一张卡
		AssistantMessage assistant = windowed.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filter(AssistantMessage::hasToolCalls)
			.findFirst()
			.orElseThrow(() -> new AssertionError("纯卡轮停止后必须留下带 toolCalls 的 assistant 消息"));
		assertThat(assistant.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly("tc-1");
		assertThat(assistant.getMetadata()).containsEntry(ResilientChatService.STOPPED_KEY, true);
		// ② 段级真态随载荷透出：已取消 + 决策=cancel（前端据此渲染「已取消」而不是「已超时」）
		assertThat(toolCallState(windowed, windowed.indexOf(assistant), "tc-1"))
			.containsEntry("status", PendingToolCall.CANCELLED)
			.containsEntry("decision", "cancel")
			.containsEntry("kind", PendingToolCall.KIND_CONFIRM);
		// ③ tool 响应配对齐全（悬空 tool_calls 会让下一轮被上游 400）
		assertThat(windowed).anySatisfy(message -> assertThat(message)
			.isInstanceOfSatisfying(ToolResponseMessage.class, responses ->
				assertThat(responses.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
					.containsExactly("tc-1")));
	}

	/** S0 路径①（取消挂起等待中）：当轮 assistant 尚未进 messageJson ⇒ 无消息则无状态需求，不产悬空段。 */
	@Test
	void cancelDuringSuspendLeavesNoDanglingToolState() {
		seed(List.of(new UserMessage("你好")), RunSnapshot.RUNNING);
		this.store.seedPending(RUN_ID, pending("tc-1", PendingToolCall.PENDING, false, PendingToolCall.KIND_CONFIRM));

		List<Message> windowed = driveAndCapture(Flux.error(new StreamViolationException(
				StreamViolationException.CANCELLED, "取消")));

		assertThat(windowed).noneMatch(message -> message instanceof AssistantMessage assistant
				&& assistant.getMetadata().containsKey(ResilientChatService.TOOL_CALL_STATES_KEY));
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private void seed(List<Message> history, String snapshotStatus) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setModelId(this.runtime.modelId());
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setMessageJson(this.codec.serializeAll(history));
		snapshot.setCreatedAtMs(2L);
		snapshot.setTurnStartedAtMs(1L);
		snapshot.setStatus(snapshotStatus);
		this.store.save(snapshot);
	}

	private List<Message> driveAndCapture(Flux<ChatResponse> stream) {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(stream);
		SseChatEmitter out = this.registry.of(RUN_ID);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")), out);
		ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.chatMemory).add(eq(SESSION_ID), captor.capture());
		return captor.getValue();
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> toolCallState(List<Message> windowed, int assistantIndex, String toolCallId) {
		Message message = windowed.get(assistantIndex);
		assertThat(message).isInstanceOf(AssistantMessage.class);
		AssistantMessage assistant = (AssistantMessage) message;
		Map<String, Object> states = (Map<String, Object>) assistant.getMetadata()
			.get(ResilientChatService.TOOL_CALL_STATES_KEY);
		assertThat(states).as("assistant 应携带 toolCallStates").isNotNull();
		return (Map<String, Object>) states.get(toolCallId);
	}

	private static AssistantMessage assistantWithToolCalls(String toolCallId) {
		return AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall(toolCallId, "function", "start_publish", "{}")))
			.build();
	}

	private static ToolResponseMessage toolResponse(String toolCallId) {
		return ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse(toolCallId, "start_publish", "OK")))
			.build();
	}

	private static PendingToolCall pending(String toolCallId, String status, boolean executed, String kind) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("start_publish");
		pending.setStatus(status);
		pending.setExecuted(executed);
		pending.setKind(kind);
		return pending;
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal(String finishReason) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason(finishReason).build())));
	}

}
