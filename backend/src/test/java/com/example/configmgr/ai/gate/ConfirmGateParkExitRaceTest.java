package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunParkedException;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * <b>park 退出窗口内的决策：必须有且只有一个驱动方</b>（主 CI run 40174289141 的 H-01 回归位）。
 *
 * <h2>被钉住的缺陷</h2>
 * 请求帧公布之后、park 退出之前，还要做一次租约释放（Redis 往返，实测窗口 1–3ms）。
 * 决策正好落在窗口里时，旧实现会把这轮判成"已由进程内唤醒"而静默跳过续跑；
 * 随后 park 线程退出 ⇒ 一轮既没有驱动方、也没有终帧，快照永久停在 SUSPENDED
 * （CI 里客户端在重挂流上无限阻塞）。
 *
 * <h2>本批口径</h2>
 * park 退出是一次<b>原子生命周期切换</b>（与决策写共用 {@code submitLock}）：
 * <ul>
 * <li>切换时本卡已决 ⇒ 直接返回既有决策，由当前驱动方唯一收尾并发一条结局帧；</li>
 * <li>切换时本卡未决 ⇒ 还租后正常 park（park 关闭也不恢复进程内等待循环），由决策侧唯一结算。</li>
 * </ul>
 * 两个方向各一条用例（窗口内 / park 关闭）。
 */
class ConfirmGateParkExitRaceTest {

	private static final String SESSION_ID = "s-park-exit-race";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "park-exit-race");

	private static final String CALL_ID = "call-form-race";

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final InMemoryRunStore store = new InMemoryRunStore(true);

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = new ToolActivityBeacon();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final AiProperties properties = new AiProperties();

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@org.junit.jupiter.api.BeforeEach
	void bindIdentity() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	/** 实际被派发的续跑次数（缺省 0）。 */
	private ConfirmGate gate;

	private final ClaimCoordinator claimCoordinator = mock(ClaimCoordinator.class);

	private SpToolCallingManager manager;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		this.properties.getPark().setEnabled(true);
		when(this.claimCoordinator.tryClaim(any())).thenReturn(Optional.of(
				new ClaimToken("gate-race", 1L, Instant.now().plusSeconds(300))));
		when(this.claimCoordinator.release(anyString(), any(ClaimToken.class))).thenReturn(true);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> (AutoCloseable) () -> {
		});
		when(this.toolRegistry.matchesContext(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf("generative_form")).thenReturn(ToolMeta.Channel.FRONTEND);
		when(this.toolRegistry.riskOf("generative_form")).thenReturn(ToolMeta.RiskLevel.WRITE);
		this.gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations, this.beacon,
				List.of(), Runnable::run, null, ToolExecutionExecutors.retryScheduler());
		this.gate.setClaimCoordinator(this.claimCoordinator);
		this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
				mock(MessageJsonCodec.class), this.beacon, this.cancellations,
				new ToolResultLimiter(this.properties), List.of(), null, null, null, null, this.properties,
				ToolExecutionExecutors.identityPropagating());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("test-model");
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	/**
	 * <b>核心用例（本次 CI 的形态）</b>：决策落在 park 退出窗口内 —— 闸门仍是"预登记、无人等待"。
	 * 无论修法选"等待线程接手"还是"补派续跑"，都必须<b>恰好一个驱动方</b>；旧实现是 0 个。
	 */
	@Test
	void aDecisionLandingInsideTheParkExitWindowStillGetsExactlyOneDriver() throws Exception {
		CountDownLatch enteredWindow = new CountDownLatch(1);
		CountDownLatch releasePark = new CountDownLatch(1);
		AtomicBoolean blocked = new AtomicBoolean(false);
		// 阻塞点落在 parkAwait 内的 cancelState：此时请求帧已发出、park 退出尚未完成，
		// 决策正好落在 park 退出窗口内。仅拦 parkAwait 内的调用，避免拦到执行前的取消检查。
		when(this.cancellations.cancelState(anyString())).thenAnswer(invocation -> {
			if (inParkAwait() && blocked.compareAndSet(false, true)) {
				enteredWindow.countDown();
				assertThat(releasePark.await(5, TimeUnit.SECONDS)).as("测试必须放开 park 线程").isTrue();
			}
			return CancellationRegistry.CancelState.NOT_CANCELLED;
		});
		FrameWire requestWire = FrameWire.attachTo(this.registry.of(RUN_ID));

		AtomicBoolean completed = new AtomicBoolean(false);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread parkThread = new Thread(() -> {
			try {
				this.manager.executeToolCalls(prompt(), response());
				completed.set(true);
			}
			catch (Throwable error) {
				failure.set(error);
			}
		}, "park-exit-race");
		parkThread.start();
		assertThat(enteredWindow.await(5, TimeUnit.SECONDS)).as("park 分支应到达窗口").isTrue();
		requestWire.awaitType("frontend_tool_request", 5000);

		// park 出口会 completeSubscriptions 关闭原订阅流；决策侧在关流之后发结局帧，
		// 因此用新订阅者（重连语义）接收决策帧，原 wire 保留请求帧断言。
		FrameWire decisionWire = FrameWire.attachTo(this.registry.of(RUN_ID));
		ConfirmGate.Submission decision = GateCalls.submit(this.gate, RUN_ID, CALL_ID,
				"{\"keyword\":\"E2E\"}", "park-exit-race");
		assertThat(decision.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);

		releasePark.countDown();
		parkThread.join(5000);
		assertThat(parkThread.isAlive()).isFalse();

		assertThat(completed.get())
			.as("窗口内已决 ⇒ park 退出直接返回决策，本轮唯一驱动方继续收尾")
			.isTrue();
		assertThat(failure.get()).isNull();
		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(this.store.get(RUN_ID).getInFlightToolCalls()).as("落定时清空 in-flight").isEmpty();
		assertThat(requestWire.types()).as("请求帧已发出").contains("frontend_tool_request")
			.doesNotContain("frontend_tool_result");
		decisionWire.awaitType("frontend_tool_result", 5000);
		assertThat(countFrames(decisionWire, "frontend_tool_result"))
			.as("结局帧恰一条（接手驱动只结算一次）")
			.isEqualTo(1L);
	}

	/** park 关闭也不恢复进程内等待循环：仍按 park 出口返回，再由决策侧唯一发帧收口。 */
	@Test
	void withoutParkStillParksAndTheDecisionSettlesWithOneFrame() throws Exception {
		this.properties.getPark().setEnabled(false);
		FrameWire requestWire = FrameWire.attachTo(this.registry.of(RUN_ID));
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread parkThread = new Thread(() -> {
			try {
				this.manager.executeToolCalls(prompt(), response());
			}
			catch (Throwable error) {
				failure.set(error);
			}
		}, "no-park-still-parks");
		parkThread.start();
		requestWire.awaitType("frontend_tool_request", 5000);
		parkThread.join(5000);
		assertThat(parkThread.isAlive()).isFalse();
		assertThat(failure.get()).isInstanceOf(RunParkedException.class);
		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.PENDING);
		assertThat(requestWire.types()).as("请求帧已发出").contains("frontend_tool_request")
			.doesNotContain("frontend_tool_result");

		// park 出口已关闭原订阅流；决策帧由 park 完成后的新订阅者接收（重连语义）。
		FrameWire decisionWire = FrameWire.attachTo(this.registry.of(RUN_ID));
		ConfirmGate.Submission decision = GateCalls.submit(this.gate, RUN_ID, CALL_ID,
				"{\"keyword\":\"E2E\"}", "non-park");
		assertThat(decision.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		decisionWire.awaitType("frontend_tool_result", 5000);
		assertThat(countFrames(decisionWire, "frontend_tool_result"))
			.as("决策侧只结算一次并只发一条结局帧")
			.isEqualTo(1L);
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private static boolean inParkAwait() {
		for (StackTraceElement element : Thread.currentThread().getStackTrace()) {
			if ("parkAwait".equals(element.getMethodName())) {
				return true;
			}
		}
		return false;
	}

	private static long countFrames(FrameWire wire, String type) {
		return wire.types().stream().filter(type::equals).count();
	}

	private static Prompt prompt() {
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(List.of())
			.toolContext(Map.of("runId", RUN_ID))
			.build();
		return new Prompt(List.of(new UserMessage("出一张筛选表单")), options);
	}

	private static ChatResponse response() {
		AssistantMessage assistant = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", "generative_form",
					"{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
							+ "\"type\":\"multi_select\",\"required\":true,\"options\":[{\"value\":\"A\"}]}]}}")))
			.build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

}
