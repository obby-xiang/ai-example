package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>W-21 Fix A</b>：挂起工具轮（{@code saveSuspended} 已落库、请求帧已公布）不得被当成"可普通重试的空轮"。
 *
 * <h2>现场（run 40247120358 · runId {@code 5df1ce3c…}）</h2>
 * <ol>
 * <li>模型发 {@code navigate_to}；{@code SpToolCallingManager} 调 {@code saveSuspended}：快照 SUSPENDED +
 *     in-flight + 请求帧公布（此刻 {@code messageJson} 仍是 {@code [SYSTEM, USER]}）；</li>
 * <li>工具执行前的取消检查读到 UNKNOWN（上一轮打断 Redis GET 留下的进程级 5s 退避）⇒
 *     {@code AI_REDIS_UNAVAILABLE}；{@code emitted=false / sideEffect=false} ⇒ 重试判据放行；</li>
 * <li>重试从 memory 重建请求（user 被 advisor 复制、assistant(tool_calls)/TOOL 都不在），桩按幂等闸
 *     不再给工具 ⇒ {@code finish} 写 DONE 并清空 in-flight —— 挂起轮被抹掉；</li>
 * <li>{@code /history} 与 {@code historyRoles} 都只剩 {@code [USER, ASSISTANT]}（W-21 死在 TOOL 段缺失）。</li>
 * </ol>
 *
 * <p>本用例把"失败那一刻的状态"确定化：attempt 1 的模型流在返回错误前先把
 * SUSPENDED + in-flight + messageJson + pending 写好（等价于 {@code saveSuspended} 已完成），
 * 然后抛 {@code STATE_UNAVAILABLE}。旧代码会发第 2 次上游请求并收尾成 DONE（红）；修复后只调 1 次，
 * 快照保持 SUSPENDED、in-flight/pending 原样、无终帧、记忆不被覆写（绿）。
 * 另附回归：真正 RUNNING 的普通失败仍照旧重试（不把合法重试一起关掉）。
 */
class RetryWithSuspendedToolRoundTest {

	private static final String RUN_ID = "run-retry-suspended-tool";

	private static final String SESSION_ID = "s-retry-suspended-tool";

	private static final String CALL_ID = "call-stub-205";

	private final FaultInjectingRunStore store = new FaultInjectingRunStore();

	private final ObjectMapper mapper = AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "prov", "ci-stub", "http://localhost",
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

	private final AtomicInteger streams = new AtomicInteger();

	private List<String> suspendedMessageJson;

	private enum ParkedReadFault {
		THROW, NULL, BAD_JSON
	}

	private static final class FaultInjectingRunStore extends InMemoryRunStore {

		private volatile ParkedReadFault fault;

		private boolean faultPending = true;

		private final AtomicInteger armedReads = new AtomicInteger();

		private volatile java.util.function.Consumer<RunSnapshot> terminalRefusal;

		private volatile java.util.function.Consumer<RunSnapshot> saveRefusal;

		private volatile RuntimeException saveFailure;

		private volatile String saveFailureStatus;

		private volatile String postRefusalRead;

		private volatile boolean copyReads;

		void copyReads() {
			this.copyReads = true;
		}

		void refuseTerminalWith(java.util.function.Consumer<RunSnapshot> refusal) {
			this.terminalRefusal = refusal;
		}

		void refuseSaveWith(java.util.function.Consumer<RunSnapshot> refusal) {
			this.saveRefusal = refusal;
		}

		void failSaveForStatusOnce(String status, RuntimeException failure) {
			this.saveFailureStatus = status;
			this.saveFailure = failure;
		}

		void failReadsAfterRefusal(String mode) {
			this.postRefusalRead = mode;
		}

		void arm(ParkedReadFault next) {
			this.fault = next;
			this.faultPending = true;
			this.armedReads.set(0);
		}

		void disarm() {
			this.fault = null;
		}

		int armedReads() {
			return this.armedReads.get();
		}

		@Override
		public void save(RunSnapshot snapshot) {
			RuntimeException failure = this.saveFailure;
			if (failure != null && java.util.Objects.equals(this.saveFailureStatus, snapshot.getStatus())) {
				this.saveFailure = null;
				this.saveFailureStatus = null;
				throw failure;
			}
			java.util.function.Consumer<RunSnapshot> refusal = this.saveRefusal;
			if (refusal != null) {
				this.saveRefusal = null;
				refusal.accept(snapshot);
				return;
			}
			super.save(snapshot);
		}

		@Override
		public boolean isTerminalSavedUnlessCancelled(RunSnapshot snapshot) {
			java.util.function.Consumer<RunSnapshot> refusal = this.terminalRefusal;
			if (refusal != null) {
				this.terminalRefusal = null;
				refusal.accept(snapshot);
				return false;
			}
			return super.isTerminalSavedUnlessCancelled(snapshot);
		}

		@Override
		public RunSnapshot get(String runId) {
			if ("NULL".equals(this.postRefusalRead)) {
				return null;
			}
			if ("THROW".equals(this.postRefusalRead)) {
				throw new AiStateUnavailableException("post-refusal snapshot read failed");
			}
			ParkedReadFault current = this.fault;
			if (current == null) {
				return readResult(super.get(runId));
			}
			this.armedReads.incrementAndGet();
			boolean inject = this.faultPending;
			this.faultPending = false;
			if (!inject) {
				return readResult(super.get(runId));
			}
			if (current == ParkedReadFault.THROW) {
				throw new AiStateUnavailableException("parked-round snapshot read unavailable");
			}
			if (current == ParkedReadFault.NULL) {
				return null;
			}
			throw badSnapshotJson(runId);
		}

		private RunSnapshot readResult(RunSnapshot snapshot) {
			return this.copyReads ? copy(snapshot) : snapshot;
		}

		private static RunSnapshot copy(RunSnapshot snapshot) {
			if (snapshot == null) {
				return null;
			}
			try {
				return AiJsonUtils.OBJECT_MAPPER.readValue(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot),
						RunSnapshot.class);
			}
			catch (Exception ex) {
				throw new IllegalStateException("snapshot copy failed runId=" + snapshot.getRunId(), ex);
			}
		}

		private static IllegalStateException badSnapshotJson(String runId) {
			try {
				AiJsonUtils.OBJECT_MAPPER.readValue("{bad-json", RunSnapshot.class);
			}
			catch (Exception ex) {
				return new IllegalStateException("Failed to read run snapshot " + runId, ex);
			}
			return new IllegalStateException("Failed to read run snapshot " + runId);
		}
	}

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		when(this.providerRegistry.target(any(), eq("ci-stub"))).thenReturn(java.util.Optional.of(
				new AiConfigService.ChatTarget(new AiConfigService.ResolvedProvider(null, "prov", "http://localhost",
						"/chat/completions", "ci-stub", "", "fp", false), "ci-stub")));
		when(this.providerRegistry.forFrozenRequest(any(), eq("ci-stub"), any(), any(), anyBoolean(), any()))
			.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "w21-fix-a-watchdog");
			thread.setDaemon(true);
			return thread;
		});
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
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("ci-stub");
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void persistedParkedToolRoundIsNotRetriedAsAnEmptyRound() {
		PendingToolCall pending = pendingFrontendCall();
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() > 1) {
				// 旧行为：第 2 次尝试从 memory 重建（没有工具段），桩只会回纯文本 ⇒ finish 收尾成 DONE。
				return Flux.just(chunk("重试的纯文本"), terminal("stop"));
			}
			// 现场：saveSuspended 已完成（SUSPENDED + in-flight + messageJson + pending），随后取消检查读 UNKNOWN。
			RunSnapshot suspended = this.store.get(RUN_ID);
			suspended.setStatus(RunSnapshot.SUSPENDED);
			suspended.setInFlightToolCalls(List.of(pending));
			suspended.setAssistantContent("{\"toolCalls\":[{\"id\":\"" + CALL_ID + "\",\"name\":\"navigate_to\"}]}");
			suspended.setMessageJson(
					this.codec.serializeAll(List.of(new SystemMessage("系统提示"), new UserMessage("点一下「选择文件」"))));
			this.store.save(suspended);
			this.store.putPending(RUN_ID, pending);
			return Flux.error(new StreamViolationException(StreamViolationException.STATE_UNAVAILABLE,
					"取消状态未知（Redis 读失败），工具执行在事件边界终止（runId=" + RUN_ID + "）"));
		});

		FrameWire wire = runTurn();

		// 软断言：一次红跑就能看到全部被破坏的不变量（旧行为：2 次调用 / DONE / in-flight 清空 / 记忆被覆写）
		assertSoftly(softly -> {
			softly.assertThat(this.streams.get())
				.as("权威快照已是 SUSPENDED 的挂起工具轮：不得再发一次上游请求（旧行为：2 次）")
				.isEqualTo(1);
			RunSnapshot after = this.store.get(RUN_ID);
			softly.assertThat(after.getStatus()).as("快照必须保持 SUSPENDED（等 resume 物化）")
				.isEqualTo(RunSnapshot.SUSPENDED);
			softly.assertThat(after.getInFlightToolCalls()).as("in-flight 不得被清空").hasSize(1);
			softly.assertThat(after.getMessageJson()).as("挂起轮的消息面不得被改写成完轮").hasSize(2);
			softly.assertThat(after.getFinalText()).as("不得写成功终局正文").isNull();
			softly.assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).as("待决条目原样保留")
				.isEqualTo(PendingToolCall.PENDING);
			softly.assertThat(wire.types()).as("不重试 ⇒ 没有普通 finish 的 done，也没有失败 error")
				.doesNotContain("done", "error");
			softly.assertThat(memoryCalls()).as("不得把 user/答案写进记忆（旧行为会 clear+add）").isEmpty();
		});
	}

	/**
	 * Fix A 边界（复审 193）：{@code emittedAny} 为真（已吐正文/思考）时，旧判据把
	 * {@code parkedToolRound} 绑在 ordinary-retryable 上（{@code retryable=false} ⇒ 该布尔为 false），
	 * 已持久化的挂起轮于是走 {@code fail()} 被写成 FAILED、并发出 error 终帧。
	 * 不变量：<b>挂起轮一旦 saveSuspended 落库，就与"能不能普通重试"无关</b> —— 任何尝试失败都交还 resume。
	 */
	@Test
	void emittedParkedToolRoundFailureAlsoHandsBackInsteadOfFailing() {
		PendingToolCall pending = pendingFrontendCall();
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() > 1) {
				return Flux.just(chunk("重试的纯文本"), terminal("stop"));
			}
			RunSnapshot suspended = this.store.get(RUN_ID);
			suspended.setStatus(RunSnapshot.SUSPENDED);
			suspended.setInFlightToolCalls(List.of(pending));
			suspended.setAssistantContent("{\"toolCalls\":[{\"id\":\"" + CALL_ID + "\",\"name\":\"navigate_to\"}]}");
			suspended.setMessageJson(
					this.codec.serializeAll(List.of(new SystemMessage("系统提示"), new UserMessage("点一下「选择文件」"))));
			this.store.save(suspended);
			this.store.putPending(RUN_ID, pending);
			// 已产出正文后失败：emittedAny=true ⇒ 旧判据 retryable=false 且 parkedToolRound=false ⇒ fail()
			return Flux.concat(Flux.just(chunk("半截正文")),
					Flux.error(new StreamViolationException(StreamViolationException.STATE_UNAVAILABLE,
							"取消状态未知（Redis 读失败），工具执行在事件边界终止（runId=" + RUN_ID + "）")));
		});

		FrameWire wire = runTurn();

		assertSoftly(softly -> {
			softly.assertThat(this.streams.get()).as("不重试：只调 1 次上游").isEqualTo(1);
			RunSnapshot after = this.store.get(RUN_ID);
			softly.assertThat(after.getStatus()).as("挂起轮不得被 fail() 写成 FAILED")
				.isEqualTo(RunSnapshot.SUSPENDED);
			softly.assertThat(after.getInFlightToolCalls()).as("in-flight 不得被清空").hasSize(1);
			softly.assertThat(after.getFinalText()).as("不得写成功终局正文").isNull();
			softly.assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).as("待决条目原样保留")
				.isEqualTo(PendingToolCall.PENDING);
			softly.assertThat(terminalTypes(wire)).as("不发 done/error：交还 resume，而不是失败终态").isEmpty();
			softly.assertThat(wire.types()).as("已产出的半截正文帧仍在（不被失败终态抹掉）").contains("delta");
		});
	}

	/** 回归护栏：真正 RUNNING 的普通失败（无挂起轮）仍照旧重试 —— 修复不得把合法重试一起关掉。 */
	@Test
	void runningSnapshotStillRetriesOrdinaryFailures() {
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() == 1) {
				return Flux.error(new StreamViolationException(StreamViolationException.STATE_UNAVAILABLE,
						"取消状态未知（Redis 读失败）"));
			}
			return Flux.just(chunk("重试后的回答"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		assertThat(this.streams.get()).as("RUNNING 快照 + 可重试失败 ⇒ 仍走第 2 次尝试").isEqualTo(2);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(wire.types()).contains("done");
	}

	@ParameterizedTest
	@EnumSource(value = ParkedReadFault.class, names = {"THROW", "NULL", "BAD_JSON"})
	void unknownParkedReadOnRetryableErrorDoesNotRetryOrTerminalize(ParkedReadFault fault) {
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() == 1) {
				seedSuspendedPendingState();
				this.store.arm(fault);
				return Flux.error(new StreamViolationException(StreamViolationException.STATE_UNAVAILABLE,
						"取消状态未知（Redis 读失败）"));
			}
			this.store.disarm();
			return Flux.just(chunk("旧行为重试后的纯文本"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		assertUnknownDriveOutcome(wire);
	}

	@ParameterizedTest
	@EnumSource(value = ParkedReadFault.class, names = {"THROW", "NULL", "BAD_JSON"})
	void unknownParkedReadOnNonRetryableErrorDoesNotFailOrArchiveTerminal(ParkedReadFault fault) {
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() == 1) {
				seedSuspendedPendingState();
				this.store.arm(fault);
				return Flux.error(new StreamViolationException(StreamViolationException.STREAM_ERROR,
						"upstream rejected"));
			}
			this.store.disarm();
			return Flux.just(chunk("不应到达的第二次尝试"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		assertUnknownDriveOutcome(wire);
	}

	@ParameterizedTest
	@EnumSource(value = ParkedReadFault.class, names = {"THROW", "NULL", "BAD_JSON"})
	void unknownParkedReadAfterPartialBodyDoesNotFailOrArchiveTerminal(ParkedReadFault fault) {
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() == 1) {
				seedSuspendedPendingState();
				this.store.arm(fault);
				return Flux.concat(Flux.just(chunk("半截正文")),
						Flux.error(new StreamViolationException(StreamViolationException.STATE_UNAVAILABLE,
								"取消状态未知（Redis 读失败），工具执行在事件边界终止")));
			}
			this.store.disarm();
			return Flux.just(chunk("不应到达的第二次尝试"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		assertUnknownDriveOutcome(wire);
	}

	@Test
	void unknownEndingDoesNotBlockResumeFramesAndSingleDoneArchive() {
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() == 1) {
				seedSuspendedPendingState();
				this.store.arm(ParkedReadFault.THROW);
				return Flux.error(new StreamViolationException(StreamViolationException.STATE_UNAVAILABLE,
						"取消状态未知（Redis 读失败）"));
			}
			this.store.disarm();
			return Flux.just(chunk("恢复后的回答"), terminal("stop"));
		});

		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire first = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("点一下「选择文件」")), out);
		this.store.disarm();

		assertSoftly(softly -> {
			softly.assertThat(this.streams.get()).as("UNKNOWN 后不得在同一驱动二次上游").isEqualTo(1);
			softly.assertThat(FrameWire.normalize(first.frames())).anySatisfy(frame ->
					assertThat(frame).containsEntry("type", "error")
							.containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
							.containsEntry("unconfirmed", true));
			softly.assertThat(FrameWire.normalize(first.frames()))
				.noneMatch(frame -> "done".equals(frame.get("type")));
			softly.assertThat(this.store.archivedTypes(RUN_ID))
				.as("可恢复 UNKNOWN 不得归档 done/error")
				.doesNotContain("done", "error");
			softly.assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
		});

		RunSnapshot resumed = this.store.get(RUN_ID);
		resumed.setStatus(RunSnapshot.RUNNING);
		resumed.setInFlightToolCalls(new ArrayList<>());
		assertThat(this.store.isResumeRunningSavedUnlessCancelled(resumed))
			.as("合法 resume 必须通过显式续跑意图把 SUSPENDED+inFlight 转成 RUNNING").isTrue();
		FrameWire second = new FrameWire();
		out.attach(second.emitter());
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("点一下「选择文件」")), out);

		assertSoftly(softly -> {
			softly.assertThat(this.streams.get()).as("合法 resume 使用下一次上游").isEqualTo(2);
			softly.assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
			softly.assertThat(this.store.get(RUN_ID).getFinalText()).isEqualTo("恢复后的回答");
			List<String> archived = this.store.archivedTypes(RUN_ID);
			softly.assertThat(archived).contains("delta", "done");
			softly.assertThat(archived).as("归档只能有一个真实 DONE，且无合成 error").doesNotContain("error");
			softly.assertThat(archived.stream().filter("done"::equals).count()).isEqualTo(1);
		});

		FrameWire replayed = new FrameWire();
		SseChatEmitter.ReplayResult result = out.replayAndAttachWithStatus(replayed.emitter(), null, true);
		assertSoftly(softly -> {
			softly.assertThat(result.degraded()).isFalse();
			List<Map<String, Object>> received = FrameWire.normalize(replayed.frames());
			softly.assertThat(received).as("重挂不得回放可恢复 UNKNOWN 的合成 error")
				.noneMatch(frame -> "error".equals(frame.get("type")));
			softly.assertThat(received.stream().filter(frame -> "done".equals(frame.get("type"))).count())
				.isEqualTo(1);
		});
	}

	// ── Task 2: failLocked 拒写后按权威状态分流 ────────────────────────────

	@Test
	void failRefusalDispatchesToCancelledFinalize() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.CANCELLED);
			s.setCancelled(true);
			s.setInFlightToolCalls(new ArrayList<>());
			s.setError("AI_RUN_CANCELLED：本轮由用户取消");
		});

		FrameWire wire = runFailureDrive();

		assertSoftly(softly -> {
			softly.assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
			softly.assertThat(this.store.archivedTypes(RUN_ID)).contains("done").doesNotContain("error");
			softly.assertThat(FrameWire.normalize(wire.frames()))
				.noneMatch(frame -> "error".equals(frame.get("type")) && Boolean.TRUE.equals(frame.get("unconfirmed")));
		});
	}

	@Test
	void failRefusalDispatchesToDoneTerminalReconcile() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.DONE);
			s.setCancelled(false);
			s.setInFlightToolCalls(new ArrayList<>());
			s.setFinalText("已有成功终局");
			s.setError(null);
			s.setAttempts(1);
		});

		FrameWire wire = runFailureDrive();

		assertSoftly(softly -> {
			softly.assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
			softly.assertThat(this.store.archivedTypes(RUN_ID)).as("DONE 真实终局必须按归档对账补帧，不得发 unconfirmed error")
				.contains("done").doesNotContain("error");
			softly.assertThat(FrameWire.normalize(wire.frames()))
				.noneMatch(frame -> "error".equals(frame.get("type")) && Boolean.TRUE.equals(frame.get("unconfirmed")));
		});
	}

	@Test
	void failRefusalDispatchesToFailedTerminalReconcile() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.FAILED);
			s.setCancelled(false);
			s.setInFlightToolCalls(new ArrayList<>());
			s.setError("REAL_FAILED：真实失败");
		});

		FrameWire wire = runFailureDrive();

		assertSoftly(softly -> {
			softly.assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.FAILED);
			softly.assertThat(this.store.archivedTypes(RUN_ID)).as("FAILED 真实终局必须按归档对账补帧").contains("error");
			softly.assertThat(FrameWire.normalize(wire.frames()))
				.noneMatch(frame -> "error".equals(frame.get("type")) && Boolean.TRUE.equals(frame.get("unconfirmed")));
		});
	}

	@Test
	void failRefusalOnSuspendedRoundKeepsParkedAndEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.SUSPENDED);
			s.setCancelled(false);
			s.setInFlightToolCalls(List.of(pendingFrontendCall()));
			s.setError(null);
			s.setFinalText(null);
		});

		FrameWire wire = runFailureDrive();

		assertRecoverableFailureRefusal(wire, RunSnapshot.SUSPENDED, 1);
	}

	@Test
	void failRefusalOnRunningRoundDoesNotCancelAndEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> {
			s.setStatus(RunSnapshot.RUNNING);
			s.setCancelled(false);
			s.setInFlightToolCalls(new ArrayList<>());
			s.setError(null);
			s.setFinalText(null);
		});

		FrameWire wire = runFailureDrive();

		assertRecoverableFailureRefusal(wire, RunSnapshot.RUNNING, 0);
	}

	@Test
	void failRefusalOnNullAuthoritativeReadEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> this.store.failReadsAfterRefusal("NULL"));

		FrameWire wire = runFailureDrive();

		assertSoftly(softly -> {
			softly.assertThat(this.store.archivedTypes(RUN_ID)).as("权威读为 null 时不得取消或归档终帧")
				.doesNotContain("done", "error");
			softly.assertThat(FrameWire.normalize(wire.frames())).anySatisfy(frame -> assertThat(frame)
				.containsEntry("type", "error").containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
				.containsEntry("unconfirmed", true));
		});
	}

	@Test
	void failRefusalOnThrowingAuthoritativeReadEmitsRecoverableUnconfirmed() {
		this.store.refuseTerminalWith(s -> this.store.failReadsAfterRefusal("THROW"));

		FrameWire wire = runFailureDrive();

		assertSoftly(softly -> {
			softly.assertThat(this.store.archivedTypes(RUN_ID)).as("权威读异常时不得取消或归档终帧")
				.doesNotContain("done", "error");
			softly.assertThat(FrameWire.normalize(wire.frames())).anySatisfy(frame -> assertThat(frame)
				.containsEntry("type", "error").containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
				.containsEntry("unconfirmed", true));
		});
	}

	@Test
	void doneWriteRefusedBySuspendedGuardYieldsRecoverableUnconfirmed() {
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			seedSuspendedPendingState();
			return Flux.just(chunk("成功回答"), terminal("stop"));
		});

		FrameWire wire = runTurn();

		assertSoftly(softly -> {
			RunSnapshot after = this.store.get(RUN_ID);
			softly.assertThat(after.getStatus()).as("普通 DONE 不得覆盖 SUSPENDED+inFlight")
				.isEqualTo(RunSnapshot.SUSPENDED);
			softly.assertThat(after.getInFlightToolCalls()).hasSize(1);
			softly.assertThat(after.getFinalText()).isNull();
			softly.assertThat(this.store.archivedTypes(RUN_ID)).as("DONE 拒写不得归档 unconfirmed error/done")
				.doesNotContain("done", "error");
			softly.assertThat(FrameWire.normalize(wire.frames())).anySatisfy(frame -> assertThat(frame)
				.containsEntry("type", "error").containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
				.containsEntry("unconfirmed", true));
		});
	}

	@Test
	void doneWriteRefusedThenExplicitResumeCompletesSingleDoneArchive() {
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() == 1) {
				seedSuspendedPendingState();
				return Flux.just(chunk("被守卫拒绝的成功回答"), terminal("stop"));
			}
			return Flux.just(chunk("恢复后的回答"), terminal("stop"));
		});
		this.store.seedArchive(RUN_ID,
				FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire first = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("点一下「选择文件」")), out);

		assertSoftly(softly -> {
			softly.assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.SUSPENDED);
			softly.assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("done", "error");
			softly.assertThat(FrameWire.normalize(first.frames())).anySatisfy(frame -> assertThat(frame)
				.containsEntry("type", "error").containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
				.containsEntry("unconfirmed", true));
		});

		assertResumeCompletesSingleDoneArchive();
	}

	@Test
	void retryableSaveExceptionThenGuardRefusalYieldsRecoverableUnconfirmedAndResumeCompletesSingleDoneArchive() {
		this.store.copyReads();
		when(this.chatModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
			if (this.streams.incrementAndGet() == 1) {
				seedSuspendedPendingState();
				this.store.failSaveForStatusOnce(RunSnapshot.DONE,
						new DataAccessResourceFailureException("transient terminal save failure"));
				return Flux.just(chunk("先异常后被守卫拒绝的成功回答"), terminal("stop"));
			}
			return Flux.just(chunk("恢复后的回答"), terminal("stop"));
		});
		this.store.seedArchive(RUN_ID,
				FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire first = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("点一下「选择文件」")), out);

		assertSoftly(softly -> {
			RunSnapshot after = this.store.get(RUN_ID);
			softly.assertThat(after.getStatus()).as("先异常后明确拒写仍保持 SUSPENDED")
				.isEqualTo(RunSnapshot.SUSPENDED);
			softly.assertThat(after.getInFlightToolCalls()).hasSize(1);
			softly.assertThat(after.getFinalText()).isNull();
			softly.assertThat(this.store.archivedTypes(RUN_ID)).as("不得归档 done/error")
				.doesNotContain("done", "error");
			List<Map<String, Object>> live = FrameWire.normalize(first.frames());
			softly.assertThat(live).anySatisfy(frame -> assertThat(frame)
				.containsEntry("type", "error").containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
				.containsEntry("unconfirmed", true));
			softly.assertThat(live).noneMatch(frame -> "done".equals(frame.get("type")));
		});
		verify(this.transcript, never()).isAppended(anyString(), anyLong(), anyLong(), any(), anyLong());
		assertResumeCompletesSingleDoneArchive();
	}

	private void assertResumeCompletesSingleDoneArchive() {
		RunSnapshot resumed = this.store.get(RUN_ID);
		resumed.setStatus(RunSnapshot.RUNNING);
		resumed.setInFlightToolCalls(new ArrayList<>());
		assertThat(this.store.isResumeRunningSavedUnlessCancelled(resumed))
			.as("合法 resume 必须通过显式续跑意图写 RUNNING").isTrue();
		RunRegistry resumedRegistry = TestRunRegistryFactory.create(this.store, null);
		ResilientChatService resumedService = new ResilientChatService(this.providerRegistry, this.chatMemory,
				this.codec, this.store, resumedRegistry, this.toolRegistry, this.contextBuilder, this.sessionService,
				this.properties, this.cancellations, this.beacon, this.watchdogExecutor);
		ReflectionTestUtils.setField(resumedService, "transcript", this.transcript);
		SseChatEmitter resumedOut = resumedRegistry.of(RUN_ID);
		FrameWire second = FrameWire.attachTo(resumedOut);
		resumedService.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("点一下「选择文件」")), resumedOut);

		assertSoftly(softly -> {
			softly.assertThat(this.streams.get()).isEqualTo(2);
			softly.assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
			softly.assertThat(this.store.get(RUN_ID).getFinalText()).contains("恢复后的回答");
			List<String> archived = this.store.archivedTypes(RUN_ID);
			softly.assertThat(archived).contains("delta", "done").doesNotContain("error");
			softly.assertThat(archived.stream().filter("done"::equals).count())
				.as("唯一真实 DONE").isEqualTo(1);
		});
		FrameWire replayed = new FrameWire();
		SseChatEmitter.ReplayResult replay = resumedOut.replayAndAttachWithStatus(replayed.emitter(), null, true);
		assertSoftly(softly -> {
			softly.assertThat(replay.degraded()).isFalse();
			List<Map<String, Object>> received = FrameWire.normalize(replayed.frames());
			softly.assertThat(received).noneMatch(frame -> "error".equals(frame.get("type")));
			softly.assertThat(received.stream().filter(frame -> "done".equals(frame.get("type"))).count())
				.isEqualTo(1);
		});
	}

	private FrameWire runFailureDrive() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(
				Flux.error(new StreamViolationException(StreamViolationException.STREAM_ERROR, "upstream rejected")));
		return runTurn();
	}

	private void assertRecoverableFailureRefusal(FrameWire wire, String status, int inFlight) {
		assertSoftly(softly -> {
			RunSnapshot after = this.store.get(RUN_ID);
			softly.assertThat(after.getStatus()).as("拒写后不得改写成其他状态").isEqualTo(status);
			softly.assertThat(after.getInFlightToolCalls()).hasSize(inFlight);
			softly.assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("done", "error");
			List<Map<String, Object>> live = FrameWire.normalize(wire.frames());
			softly.assertThat(live).anySatisfy(frame -> assertThat(frame)
				.containsEntry("type", "error").containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
				.containsEntry("unconfirmed", true));
			softly.assertThat(live).noneMatch(frame -> "done".equals(frame.get("type")));
		});
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private void seedSuspendedPendingState() {
		PendingToolCall pending = pendingFrontendCall();
		RunSnapshot suspended = this.store.get(RUN_ID);
		suspended.setStatus(RunSnapshot.SUSPENDED);
		suspended.setInFlightToolCalls(List.of(pending));
		suspended.setAssistantContent("{\"toolCalls\":[{\"id\":\"" + CALL_ID + "\",\"name\":\"navigate_to\"}]}");
		suspended.setMessageJson(this.codec.serializeAll(
				List.of(new SystemMessage("系统提示"), new UserMessage("点一下「选择文件」"))));
		this.store.save(suspended);
		this.suspendedMessageJson = suspended.getMessageJson();
		this.store.putPending(RUN_ID, pending);
		this.store.markRequestEmitted(RUN_ID, CALL_ID, 12345L);
	}

	private void assertUnknownDriveOutcome(FrameWire wire) {
		this.store.disarm();
		assertSoftly(softly -> {
			softly.assertThat(this.streams.get()).as("读侧 UNKNOWN 不得二次上游").isEqualTo(1);
			softly.assertThat(this.store.armedReads()).as("同次判定只读取一次三态").isEqualTo(1);
			RunSnapshot after = this.store.get(RUN_ID);
			softly.assertThat(after.getStatus()).as("不得写 FAILED/CANCELLED/DONE").isEqualTo(RunSnapshot.SUSPENDED);
			softly.assertThat(after.getInFlightToolCalls()).hasSize(1);
			softly.assertThat(after.getMessageJson()).isEqualTo(this.suspendedMessageJson);
			softly.assertThat(after.getFinalText()).isNull();
			softly.assertThat(after.getError()).isNull();
			PendingToolCall pending = this.store.pending(RUN_ID, CALL_ID);
			softly.assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
			softly.assertThat(pending.getReq()).isTrue();
			softly.assertThat(pending.getReqAtMs()).isEqualTo(12345L);
			softly.assertThat(this.store.archivedTypes(RUN_ID)).doesNotContain("done", "error");
			List<Map<String, Object>> live = FrameWire.normalize(wire.frames());
			softly.assertThat(live).anySatisfy(frame -> assertThat(frame)
					.containsEntry("type", "error")
					.containsEntry("code", ErrorCodes.AI_REDIS_UNAVAILABLE)
					.containsEntry("unconfirmed", true));
			softly.assertThat(live).noneMatch(frame ->
					"done".equals(frame.get("type")) || "retry".equals(frame.get("type")));
		});
	}

	private FrameWire runTurn() {
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("点一下「选择文件」")),
				out);
		return wire;
	}

	private static List<String> terminalTypes(FrameWire wire) {
		return wire.types().stream().filter(type -> "done".equals(type) || "error".equals(type)).toList();
	}

	/** 记忆面实际收到的调用（软断言用：不依赖 verify 的硬失败）。 */
	private List<String> memoryCalls() {
		return mockingDetails(this.chatMemory).getInvocations()
			.stream()
			.map(invocation -> invocation.getMethod().getName())
			.toList();
	}

	private static PendingToolCall pendingFrontendCall() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("navigate_to");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setReq(Boolean.TRUE);
		pending.setAtMs(System.currentTimeMillis());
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
