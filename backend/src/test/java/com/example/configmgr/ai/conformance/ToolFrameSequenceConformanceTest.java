package com.example.configmgr.ai.conformance;

import com.example.configmgr.ai.gate.GateCalls;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.SpToolCallingManagerTestFactory;
import com.example.configmgr.ai.gate.FakeStartImportTool;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ConflictException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 不变量 <b>③ 工具配对 / ⑥ 前端通道挂起→回灌→续跑</b> 的帧序一致性用例。
 *
 * <p>
 * 这一层跑的是<b>真实</b>的 {@link SpToolCallingManager}（官方循环里的工具扩展点）+ 真实的
 * {@link ConfirmGate} 状态机 + 真实的 {@link SseChatEmitter}，只把工具元数据（{@link ToolRegistry}）、
 * 外置状态（{@link InMemoryRunStore}）与取消标志做成替身；被测对象是<b>帧序本身</b>：
 * <ol>
 * <li>{@code tool_start} 必有配对结局帧（后端执行 {@code tool_result}、前端通道
 * {@code frontend_tool_result}），且每个工具调用<b>恰好一个</b>结局帧（多一个 = 重复执行）；</li>
 * <li>前端通道：{@code tool_start} → {@code frontend_tool_request} →（回灌）{@code frontend_tool_result}
 * 且 {@code executed=false}；回灌后<b>重放同一 toolCallId 不产生第二帧</b>（幂等，绝不二次执行）；</li>
 * <li>{@code suspended}（挂起态已外置的公告）必须先于 {@code tool_start}（硬规范①在帧序上的投影）。</li>
 * </ol>
 *
 * <p>
 * 前端回灌来自"另一条线程"（生产里是 HTTP 线程）—— 本类用一条决策线程 +
 * {@link FrameWire#awaitType} 把两个线程的帧序确定化，不靠 sleep 碰运气。
 *
 * <p>
 * 确认门的放行/拒绝、决策回执顺序与"不再超时"属于已删除的 latch 唤醒链，其新链覆盖在
 * {@code RecoveryCoordinatorRepairCTest} / {@code RecoveryCoordinatorExecuteTest} /
 * {@code LiveConfirmCardFactsTest}，本类不再复刻。
 */
class ToolFrameSequenceConformanceTest {

	private static final String SESSION_ID = "s-tool-frames";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "tool-frames");

	private static final String CALL_ID = "call-tool-frames-1";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
			this.beacon, List.of());

	private final SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate,
			this.toolRegistry, this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
			List.of());

	private final FakeStartImportTool fakeStartImport = new FakeStartImportTool();

	private ExecutorService decisionThread;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.decisionThread = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "conformance-decision");
			thread.setDaemon(true);
			return thread;
		});
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", 7L, null).toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		this.decisionThread.shutdownNow();
		this.identity.close();
	}

	// ── ③ 配对：防线③拦截（越 scope）也要有结局帧 ──────────────────────────

	@Test
	void outOfScopeToolIsPairedWithASingleResultFrameWithoutAnySideEffect() {
		stubConfirmTool("start_import");
		// 生产执行前守卫读的是 isContextMatched（matchesContext 只是委托别名），只打别名等于没拦
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(false);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		ToolExecutionResult result = this.manager.executeToolCalls(prompt("start_import", "{\"taskId\":7}"),
				response("start_import", "{\"taskId\":7}"));
		out.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "suspended", "tool_start", "tool_result",
				"done");
		FrameContract.assertConformant(frames);
		assertThat(FrameContract.oneOfType(frames, "tool_result"))
				.containsEntry("outcome", ToolOutcome.BLOCKED.wire())
				.containsEntry("code", SpToolCallingManager.SCOPE_VIOLATION_CODE)
				.containsEntry("retryable", false)
				.containsEntry("executed", false)
				.containsEntry("status", PendingToolCall.BLOCKED);
		assertThat(this.store.pending(RUN_ID, CALL_ID).getReason())
				.isEqualTo(SpToolCallingManager.SCOPE_VIOLATION_CODE);
		assertThat(this.store.pending(RUN_ID, CALL_ID).getOutcome()).isEqualTo(ToolOutcome.BLOCKED.wire());
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isNull();
		assertThat(this.store.ledger(RUN_ID)).isEmpty();
		assertThat(modelEnvelope(result).message()).startsWith(SpToolCallingManager.SCOPE_VIOLATION_CODE);
	}

	// ── ⑥ 前端通道：挂起 → 回灌 → 续跑 ─────────────────────────────────────

	@Test
	void frontendToolSuspendsBackfillsAndEmitsExactlyOneResultFrameWithoutBackendExecution() throws Exception {
		this.store.setDeepCopyPending(true);
		try {
		when(this.toolRegistry.channelOf("navigate_to")).thenReturn(ToolMeta.Channel.FRONTEND);
		String payload = "{\"ok\":true,\"page\":\"export\"}";
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		Future<ConfirmGate.Submission> backfill = this.decisionThread.submit(() -> {
			wire.awaitType("frontend_tool_request", 5000L);
			return GateCalls.submit(this.gate, RUN_ID, CALL_ID, payload, "conformance-test", false,
					ToolOutcome.OK.wire());
		});

		ToolExecutionResult result = this.manager.executeToolCalls(prompt("navigate_to", "{\"page\":\"export\"}"),
				response("navigate_to", "{\"page\":\"export\"}"));
		assertThat(backfill.get(10, TimeUnit.SECONDS).outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
		// 回灌帧由提交线程发出：等它**落档**再收尾（B1 起该帧只进归档 —— 决策后重连时差量补回；
		// 这里保留等待是为了让"终帧"在帧序里确定地排在最后）
		awaitArchived("frontend_tool_result", 5000L);
		out.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));
		int framesAfterTerminal = this.store.events(RUN_ID).size();

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "suspended", "tool_start",
				"frontend_tool_request", "frontend_tool_result", "done");
		FrameContract.assertConformant(frames);

		assertThat(FrameContract.oneOfType(frames, "frontend_tool_result")).containsEntry("executed", false)
				.containsEntry("status", PendingToolCall.FRONTEND_RESULT)
				.containsEntry("messageId", "tool-" + CALL_ID);
		assertThat(FrameContract.oneOfType(frames, "frontend_tool_request"))
				.containsEntry("toolCallId", CALL_ID)
				.containsEntry("name", "navigate_to")
				.containsEntry("args", "{\"page\":\"export\"}")
				.doesNotContainKey("callback");
		// 前端工具绝不由后端执行：不认领、不记台账、也不产 tool_result 帧
		assertThat(this.store.claimedBy(RUN_ID, CALL_ID)).isNull();
		assertThat(this.store.ledger(RUN_ID)).isEmpty();
		assertThat(FrameContract.ofType(frames, "tool_result")).isEmpty();
		// 回灌结果原样回填给模型的 message（续跑用的是同一份文本）；信封 outcome=ok
		ToolResultEnvelope envelope = modelEnvelope(result);
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.OK.wire());
		assertThat(envelope.target()).isEqualTo(Map.of("page", "export"));
		assertThat(envelope.message()).isEqualTo(payload);

		// 幂等：同一 toolCallId 再次回灌 → DUPLICATE，且不再出帧（不重复执行、不重复渲染）
		ConfirmGate.Submission duplicate = GateCalls.submit(this.gate, RUN_ID, CALL_ID, payload, "retry");
		assertThat(duplicate.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
		assertThat(this.store.events(RUN_ID)).as("重复回灌不再产生任何帧").hasSize(framesAfterTerminal);
		assertThat(this.store.pending(RUN_ID, CALL_ID).getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		}
		finally {
			this.store.setDeepCopyPending(false);
		}
	}

	// ── ③ 配对：并行工具调用（同一 assistant 消息里多个 tool_calls） ─────────

	/**
	 * 一次上游响应里的多个工具调用：每个 {@code tool_start} 各有<b>恰好一个</b>结局帧，
	 * 且 start/result 成对出现（不交叉）。这里走"台账复用"路径（跨进程已执行过 ⇒ 不重复执行），
	 * 因此不依赖官方执行器，也不会碰数据库。
	 */
	@Test
	void parallelToolCallsKeepExactlyOneOutcomeFrameEach() {
		when(this.toolRegistry.channelOf("list_tasks")).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf("list_tasks")).thenReturn(ToolMeta.RiskLevel.READ);
		this.store.seedLedger(RUN_ID, "call-a", "list_tasks", "任务 A 的结果");
		this.store.seedLedger(RUN_ID, "call-b", "list_tasks", "任务 B 的结果");
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		AssistantMessage assistant = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall("call-a", "function", "list_tasks", "{\"page\":0}"),
					new AssistantMessage.ToolCall("call-b", "function", "list_tasks", "{\"page\":1}")))
			.build();
		this.manager.executeToolCalls(prompt("list_tasks", "{}"), new ChatResponse(List.of(new Generation(assistant))));
		out.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "suspended", "tool_start", "tool_result",
				"tool_start", "tool_result", "done");
		FrameContract.assertConformant(frames);
		// 复用台账 ⇒ 不再执行（reused=true），且两个 id 各自一帧结果
		assertThat(FrameContract.ofType(frames, "tool_result")).allSatisfy(
				frame -> assertThat(frame).containsEntry("reused", true).containsEntry("executed", true));
		assertThat(FrameContract.ofType(frames, "tool_result")).extracting(frame -> frame.get("toolCallId"))
				.containsExactly("call-a", "call-b");
		assertThat(this.store.ledger(RUN_ID)).as("复用不写新台账").hasSize(2);
	}

	// ── 批策略：首错即停的 skipped 帧（无 tool_start，帧序仍合规） ─────────────

	/**
	 * <b>【P1-10 全链路】</b>W 类别确定性失败 ⇒ 本批剩余调用不再执行、补发 {@code SKIPPED} 结局帧。
	 *
	 * <p>关键在帧序：被跳过项<b>从未开始执行</b>，所以真实的帧流里它<b>只有 {@code tool_result}、
	 * 没有 {@code tool_start}</b>。这正是 {@link FrameContract#toolPairingContract} 对
	 * {@code outcome=skipped}/{@code status=SKIPPED} 显式豁免的场景 —— 若为了"配对"补发
	 * {@code tool_start}，等于向前端伪造一次并未发生的执行。
	 *
	 * <p>kill：删掉 FrameContract 的跳过项豁免 ⇒ 本用例的 {@code assertConformant} 变红；
	 * 若在 {@code skipAsUpstreamFailed} 里补发 {@code tool_start} ⇒ 下方"skipped 无 start"断言变红。
	 */
	@Test
	void firstDeterministicFailureSkipsTheRestAndSkippedFrameHasNoToolStart() {
		when(this.toolRegistry.categoryOf("fake_w_tool")).thenReturn(ToolMeta.Category.W);
		when(this.toolRegistry.channelOf("fake_w_tool")).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf("fake_w_tool")).thenReturn(ToolMeta.RiskLevel.WRITE);
		when(this.toolRegistry.categoryOf("start_export")).thenReturn(ToolMeta.Category.J);
		when(this.toolRegistry.channelOf("start_export")).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf("start_export")).thenReturn(ToolMeta.RiskLevel.DANGER);
		FakeBatchTools tools = new FakeBatchTools();
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);

		ToolExecutionResult result = this.manager.executeToolCalls(promptWithTools(tools),
				response(new AssistantMessage.ToolCall("call-w", "function", "fake_w_tool", "{\"type\":\"IMPORT\"}"),
						new AssistantMessage.ToolCall("call-j", "function", "start_export", "{\"taskId\":9}")));
		out.done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		List<Map<String, Object>> frames = clientView(wire);
		assertThat(FrameContract.types(frames)).containsExactly("start", "suspended", "tool_start", "tool_result",
				"tool_result", "done");
		// 全链路帧序合规：skipped 的 tool_result 没有 tool_start 是合法的
		FrameContract.assertConformant(frames);
		assertThat(FrameContract.ofType(frames, "tool_start")).extracting(frame -> frame.get("toolCallId"))
				.as("只有真正执行的上游工具发 tool_start；跳过项从未启动")
				.containsExactly("call-w");
		Map<String, Object> skipped = FrameContract.ofType(frames, "tool_result").stream()
			.filter(frame -> "call-j".equals(frame.get("toolCallId")))
			.findFirst()
			.orElseThrow();
		assertThat(skipped).containsEntry("outcome", ToolOutcome.SKIPPED.wire())
				.containsEntry("status", PendingToolCall.SKIPPED)
				.containsEntry("code", ToolOutcome.CODE_UPSTREAM_FAILED)
				.containsEntry("retryable", false)
				.containsEntry("executed", false)
				.containsEntry("messageId", "tool-call-j");
		assertThat(skipped.get("result")).asString()
				.isEqualTo("上一个步骤没有成功，这一步没有执行；AI 会用已有信息继续回答。");
		// 跳过项零执行：下游工具一次都没被调用
		assertThat(tools.skippedInvocations.get()).isZero();
		assertThat(tools.failedInvocations.get()).isEqualTo(1);
		// 模型侧两个 toolCallId 都各有回填，第二条是 skipped 信封
		assertThat(result.conversationHistory().stream()
			.filter(org.springframework.ai.chat.messages.ToolResponseMessage.class::isInstance)
			.map(org.springframework.ai.chat.messages.ToolResponseMessage.class::cast)
			.flatMap(message -> message.getResponses().stream())
			.map(response -> ToolResultEnvelope.fromJson(response.responseData()).outcome()))
			.containsExactly(ToolOutcome.FAILED.wire(), ToolOutcome.SKIPPED.wire());
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private Prompt promptWithTools(Object toolObject) {
		List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
			.toolObjects(toolObject)
			.build()
			.getToolCallbacks());
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(callbacks)
			.toolContext(Map.of("runId", RUN_ID, "sessionId", SESSION_ID))
			.build();
		return new Prompt(List.of(new UserMessage("请执行批量工具")), options);
	}

	private static ChatResponse response(AssistantMessage.ToolCall... calls) {
		AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(calls)).build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

	/** 批策略全链路用例的两个真实回调：W 类别确定性失败 + 本应被跳过的 J 类别。 */
	static class FakeBatchTools {

		final AtomicInteger failedInvocations = new AtomicInteger();

		final AtomicInteger skippedInvocations = new AtomicInteger();

		@Tool(name = "fake_w_tool", description = "受控替身：W 类写工具必失败（触发首错即停；不用 create_task，避免与 AR-03 的 DANGER 元数据混淆）")
		public String fakeWrite(@ToolParam(description = "占位参数") String type) {
			this.failedInvocations.incrementAndGet();
			throw new ConflictException("TASK_FINALIZED", "任务已终态，不能创建");
		}

		@Tool(name = "start_export", description = "受控替身：导出（本批应被跳过，永不执行）")
		public String startExport(@ToolParam(description = "任务ID") Long taskId) {
			this.skippedInvocations.incrementAndGet();
			return "不应被执行";
		}

	}

	private void stubConfirmTool(String name) {
		when(this.toolRegistry.channelOf(name)).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf(name)).thenReturn(ToolMeta.RiskLevel.DANGER);
	}

	/**
	 * <b>B1（2026-10-20 挂起即断）：客户端眼里的完整帧流</b> = 各条连接收到的帧 ∪ 归档帧，
	 * 按 {@code seq} 归并去重（同号以线上收到的原文为准）。
	 *
	 * <p>
	 * 为什么必须这样断言：确认卡/表单卡请求帧送达后服务端<b>主动收流</b>（裁决 1），
	 * 决策之后的帧（{@code confirm_decision} / {@code tool_result} / {@code done}）只进归档；
	 * 前端在决策成功后带 {@code ?lastSeq} 重连，拿到的正是"差量回放 + 续收"。
	 * 于是"客户端最终持有的那条流"= 首条连接 + 重连差量，本方法把归档补进来等价复刻这一视角
	 * （{@link #clientView(FrameWire...)} 也接受重连连接的帧线）。
	 *
	 * <p>
	 * 心跳（无业务 {@code seq}）不参与帧序契约，直接剔除（T7：心跳不占业务号、不入档）。
	 */
	private List<Map<String, Object>> clientView(FrameWire... wires) {
		Map<Long, Map<String, Object>> bySeq = new TreeMap<>();
		for (FrameWire wire : wires) {
			for (Map<String, Object> frame : wire.frames()) {
				if (frame.get("seq") instanceof Number number) {
					bySeq.putIfAbsent(number.longValue(), frame);
				}
			}
		}
		for (Map<String, Object> frame : FrameWire.normalize(this.store.events(RUN_ID))) {
			if (frame.get("seq") instanceof Number number) {
				bySeq.putIfAbsent(number.longValue(), frame);
			}
		}
		return new ArrayList<>(bySeq.values());
	}

	/** 等某类帧落档（B1：挂起收流后的帧只进归档，重连时差量补回）。 */
	private void awaitArchived(String type, long timeoutMillis) {
		long deadline = System.currentTimeMillis() + timeoutMillis;
		while (System.currentTimeMillis() < deadline) {
			if (this.store.archivedTypes(RUN_ID).contains(type)) {
				return;
			}
			try {
				Thread.sleep(20L);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		throw new IllegalStateException("等待落档超时：" + type + "（已归档 " + this.store.archivedTypes(RUN_ID) + "）");
	}

	private Prompt prompt(String tool, String args) {
		List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
			.toolObjects(this.fakeStartImport)
			.build()
			.getToolCallbacks());
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(callbacks)
			.toolContext(Map.of("runId", RUN_ID, "sessionId", SESSION_ID))
			.build();
		return new Prompt(List.of(new UserMessage("请执行 " + tool)), options);
	}

	private static ChatResponse response(String tool, String args) {
		AssistantMessage assistant = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", tool, args)))
			.build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

	private static String toolText(ToolExecutionResult result) {
		return result.conversationHistory()
			.stream()
			.filter(org.springframework.ai.chat.messages.ToolResponseMessage.class::isInstance)
			.map(org.springframework.ai.chat.messages.ToolResponseMessage.class::cast)
			.flatMap(message -> message.getResponses().stream())
			.map(org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse::responseData)
			.findFirst()
			.orElseThrow();
	}

	private static ToolResultEnvelope modelEnvelope(ToolExecutionResult result) {
		return ToolResultEnvelope.fromJson(toolText(result));
	}

}
