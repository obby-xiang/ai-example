package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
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

import java.util.List;
import java.util.Map;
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
 * <li>切换时本卡已决 ⇒ 等待线程仍在，直接接手驱动（不 park，不派发续跑）；</li>
 * <li>切换时本卡未决 ⇒ 还租后正常 park，由死卡兜底派发续跑。</li>
 * </ul>
 * 两个方向各一条用例（窗口内 / park 关闭对照）。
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

	private SpToolCallingManager manager;

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		this.properties.getPark().setEnabled(true);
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
		// 阻塞点必须落在 {@code await} 内部：闸门已登记（await:558）之后、park 分支（await:601）之前。
		// 这里用取消监听注册（await:561）—— 它只在这条等待路径上被调用一次，且已在
		// {@code reserveRequestSlot} 之后（否则决策会被"已决"分支提前消费，复现不出窗口）。
		// 不能用 {@code cancelState}：{@code SpToolCallingManager#checkCancelled} 在执行工具前也会调它，
		// 阻塞就会发生在 reserveRequestSlot 之前，park 分支根本不会被走到（假 RED）。
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> {
			if (blocked.compareAndSet(false, true)) {
				enteredWindow.countDown();
				assertThat(releasePark.await(5, TimeUnit.SECONDS)).as("测试必须放开 park 线程").isTrue();
			}
			return (AutoCloseable) () -> {
			};
		});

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

		ConfirmGate.Submission decision = GateCalls.submit(this.gate, RUN_ID, CALL_ID,
				"{\"keyword\":\"E2E\"}", "park-exit-race");
		assertThat(decision.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		assertThat(decision.woke()).as("决策命中了这个没人等待的闸门（H-01 的形态）").isTrue();

		releasePark.countDown();
		parkThread.join(5000);
		assertThat(parkThread.isAlive()).isFalse();

		assertThat(completed.get())
			.as("唯一驱动方是窗口内接手驱动的等待线程（旧实现 0 个 ⇒ 悬轮 / CI 取消）")
			.isTrue();
		assertThat(failure.get()).isNull();
		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		assertThat(this.store.get(RUN_ID).getInFlightToolCalls()).as("落定时清空 in-flight").isEmpty();
		assertThat(countFrames("frontend_tool_result"))
			.as("结局帧恰一条（接手驱动只结算一次）")
			.isEqualTo(1L);
	}

	/** 对照：park 关闭时行为不变 —— 等待线程被真实唤醒并继续驱动，不派发续跑。 */
	@Test
	void withoutParkTheWaitingThreadKeepsDrivingAndNoResumeIsDispatched() throws Exception {
		this.properties.getPark().setEnabled(false);
		CountDownLatch enteredLoop = new CountDownLatch(1);
		CountDownLatch releaseLoop = new CountDownLatch(1);
		AtomicBoolean blocked = new AtomicBoolean(false);
		// 与窗口用例同一个阻塞点（await 内、闸门登记之后），保证这里走的是"真的进入等待再被唤醒"。
		when(this.cancellations.onCancel(anyString(), any())).thenAnswer(invocation -> {
			if (blocked.compareAndSet(false, true)) {
				enteredLoop.countDown();
				assertThat(releaseLoop.await(5, TimeUnit.SECONDS)).as("测试必须放开等待线程").isTrue();
			}
			return (AutoCloseable) () -> {
			};
		});

		AtomicBoolean completed = new AtomicBoolean(false);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread waitThread = new Thread(() -> {
			try {
				this.manager.executeToolCalls(prompt(), response());
				completed.set(true);
			}
			catch (Throwable error) {
				failure.set(error);
			}
		}, "waiting-thread");
		waitThread.start();
		assertThat(enteredLoop.await(5, TimeUnit.SECONDS)).as("非 park 路径应进入等待循环").isTrue();

		ConfirmGate.Submission decision = GateCalls.submit(this.gate, RUN_ID, CALL_ID,
				"{\"keyword\":\"E2E\"}", "non-park");
		releaseLoop.countDown();
		waitThread.join(5000);
		assertThat(waitThread.isAlive()).isFalse();

		assertThat(decision.woke()).as("真实等待方 ⇒ 唤醒命中").isTrue();
		assertThat(completed.get()).as("等待线程继续驱动（非 park 语义不变）").isTrue();
		assertThat(failure.get()).isNull();
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private long countFrames(String type) {
		return this.store.archivedTypes(RUN_ID).stream().filter(type::equals).count();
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
