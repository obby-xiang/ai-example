package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.TestRunRegistryFactory;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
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
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 快照缺失时的三条硬口径（DANGER 不得直执行 / 报告指纹 / kind 缺失）：
 *
 * <ol>
 * <li><b>可恢复</b>：本轮权威执行信封（{@link ToolExecutionEnvelope}）由本实例创建 ⇒ 恢复快照，
 *     照常预检 → {@code suspended}/pending → {@code confirm_request}，批准后才执行；round/步数/预算原值
 *     不被清零；</li>
 * <li><b>不可恢复</b>：没有信封 ⇒ 危险/前端工具拒绝（{@code blocked}/TOOL_KIND_MISMATCH，零执行），
 *     READ+BACKEND 仍放行；</li>
 * <li><b>执行前复核</b>：确认门条目的 {@code reportHash} 与当前预检不一致 ⇒ 不执行、要求重新确认；
 *     {@code kind=null} ⇒ 既不批准也不执行。</li>
 * </ol>
 */
class SpToolCallingManagerRecoveryTest {

	private static final String SESSION_ID = "s-recovery";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "recovery");

	private static final String CALL_ID = "call-recovery-1";

	private static final String STALE_CALL_ID = "call-recovery-stale";

	private static final String UNKNOWN_CALL_ID = "call-recovery-unknown";

	private static final String UNKNOWN_APPROVED_CALL_ID = "call-recovery-unknown-approved";

	private static final String REPORT_HASH = "3a9f2b1c";

	/** 固定创建时刻（原快照的事实；恢复后必须仍是它，不能是当前钟）。 */
	private static final long CREATED_AT_MS = 1_750_000_000_000L;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

	private final ToolActivityBeacon beacon = new ToolActivityBeacon();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
			this.beacon, List.of());

	private final ToolPreflightService preflight = mock(ToolPreflightService.class);

	private final SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate,
			this.toolRegistry, this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
			List.of(), this.preflight);

	private final FakeStartImportTool startImport = new FakeStartImportTool();

	private final FakeReadTool readTool = new FakeReadTool();

	private ExecutorService decisionThread;

	@BeforeEach
	void setUp() {
		this.decisionThread = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "recovery-decision");
			thread.setDaemon(true);
			return thread;
		});
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.matchesContext(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf("start_import")).thenReturn(ToolMeta.RiskLevel.DANGER);
		when(this.toolRegistry.riskOf("read_tasks_probe")).thenReturn(ToolMeta.RiskLevel.READ);
		when(this.toolRegistry.categoryOf("start_import")).thenReturn(ToolMeta.Category.J);
		when(this.toolRegistry.categoryOf("read_tasks_probe")).thenReturn(ToolMeta.Category.R);
		when(this.preflight.inspect(eq("start_import"), anyString(), any(AiContext.class))).thenReturn(passingReport());
		when(this.preflight.inspect(eq("start_import"), anyString(), any(AiContext.class),
				any(ToolPreflightService.ExportStepPolicy.class))).thenReturn(passingReport());
	}

	@AfterEach
	void tearDown() {
		this.decisionThread.shutdownNow();
	}

	// ── ② 没有可信信封：危险工具拒绝，READ+BACKEND 放行 ───────────────────────

	@Test
	void missingSnapshotWithoutEnvelopeRejectsDangerButPassesReadBackend() {
		assertThat(this.store.get(RUN_ID)).isNull();

		AssistantMessage.ToolCall danger = toolCall(CALL_ID, "start_import", "{\"taskId\":7}");
		AssistantMessage.ToolCall read = toolCall("call-recovery-read", "read_tasks_probe", "{\"filter\":\"\"}");
		ToolExecutionResult result = this.manager.executeToolCalls(promptWithTools(List.of("runId", "sessionId")),
				response(danger, read));

		assertThat(this.startImport.invocations.get()).as("危险工具不得直执行").isZero();
		assertThat(this.readTool.invocations.get()).as("READ+BACKEND 可放行").isEqualTo(1);
		assertThat(this.store.get(RUN_ID)).as("不因该路径凭空造快照").isNull();

		List<org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse> responses = toolResponses(result);
		assertThat(responses).hasSize(2);
		assertThat(responses.get(0).id()).isEqualTo(CALL_ID);
		assertThat(responses.get(0).responseData()).contains(ToolOutcome.CODE_TOOL_KIND_MISMATCH)
			.contains("未执行");
		assertThat(responses.get(1).id()).isEqualTo("call-recovery-read");
		assertThat(responses.get(1).responseData()).contains("没有进行中的任务");

		AssistantMessage assistant = result.conversationHistory()
			.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.findFirst()
			.orElseThrow();
		assertThat(assistant.getToolCalls()).as("历史保留完整 assistant(tool_calls)").hasSize(2);
	}

	// ── ③ 执行前复核：报告指纹不一致 / kind 缺失 ──────────────────────────────

	@Test
	void staleApprovedReportIsNotExecutedAndKindNullCannotBeApprovedOrExecuted() {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			seedSnapshot();

			PendingToolCall stale = pending(STALE_CALL_ID, PendingToolCall.KIND_CONFIRM, PendingToolCall.APPROVED);
			Map<String, Object> cardReport = new LinkedHashMap<>();
			cardReport.put("reportHash", "old-report-hash");
			stale.setPreflight(cardReport);
			this.store.putPending(RUN_ID, stale);

			String staleText = this.manager.resolvePending(RUN_ID, promptWithTools(List.of("runId")), stale);

			assertThat(this.startImport.invocations.get()).as("报告指纹不一致绝不执行").isZero();
			assertThat(staleText).contains(ErrorCodes.PRECHECK_STALE).contains("未执行");
			PendingToolCall afterStale = this.store.pending(RUN_ID, STALE_CALL_ID);
			assertThat(afterStale.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
			assertThat(afterStale.getCode()).isEqualTo(ErrorCodes.PRECHECK_STALE);
			assertThat(afterStale.isExecuted()).isFalse();

			// kind=null + 历史 APPROVED：续跑也不执行
			PendingToolCall unknownApproved = pending(UNKNOWN_APPROVED_CALL_ID, null, PendingToolCall.APPROVED);
			this.store.putPending(RUN_ID, unknownApproved);
			String unknownText = this.manager.resolvePending(RUN_ID, promptWithTools(List.of("runId")),
					unknownApproved);
			assertThat(unknownText).contains(ToolOutcome.CODE_TOOL_KIND_MISMATCH).contains("kind=null");
			assertThat(this.store.pending(RUN_ID, UNKNOWN_APPROVED_CALL_ID).getStatus())
				.isEqualTo(PendingToolCall.BLOCKED);
			assertThat(this.startImport.invocations.get()).as("kind 缺失绝不执行").isZero();
		}
	}

	@Test
	void fullAggregatedToolReasoningIsNotOverwrittenByPartialCapture() {
		String fullReasoning = "r".repeat(76);
		String partialReasoning = fullReasoning.substring(0, 54);
		AssistantMessage aggregated = AssistantMessage.builder().content("")
				.properties(Map.of("reasoningContent", fullReasoning))
				.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "list_tasks", "{}")))
				.build();

		AssistantMessage result = ReflectionTestUtils.invokeMethod(SpToolCallingManager.class,
				"assistantWithTurnContent", aggregated, "", partialReasoning, false);

		assertThat(result.getMetadata()).containsEntry("reasoningContent", fullReasoning);

		String equalLengthDifferentReasoning = "s".repeat(76);
		AssistantMessage equalLength = ReflectionTestUtils.invokeMethod(SpToolCallingManager.class,
				"assistantWithTurnContent", aggregated, "", equalLengthDifferentReasoning, false);

		assertThat(equalLength.getMetadata()).containsEntry("reasoningContent", fullReasoning);
	}

	@Test
	void longerTurnReasoningReplacesShorterAggregatedReasoning() {
		String aggregatedReasoning = "a".repeat(76);
		String longerReasoning = "b".repeat(90);
		AssistantMessage aggregated = AssistantMessage.builder().content("")
				.properties(Map.of("reasoningContent", aggregatedReasoning))
				.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "list_tasks", "{}")))
				.build();

		AssistantMessage result = ReflectionTestUtils.invokeMethod(SpToolCallingManager.class,
				"assistantWithTurnContent", aggregated, "", longerReasoning, false);

		assertThat(result.getMetadata()).containsEntry("reasoningContent", longerReasoning);
	}

	@Test
	void latestToolAssistantWithoutReasoningInheritsEarlierNonBlankReasoning() {
		AssistantMessage earlier = AssistantMessage.builder().content("early answer")
				.properties(Map.of("reasoningContent", "early-proof")).build();
		AssistantMessage recent = AssistantMessage.builder().content("")
				.properties(Map.of())
				.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "read_tasks_probe", "{}")))
				.build();
		Prompt prompt = new Prompt(List.of(earlier, recent));

		String reasoning = ReflectionTestUtils.invokeMethod(SpToolCallingManager.class, "reasoningBeforeToolCall", prompt);
		AssistantMessage restored = ReflectionTestUtils.invokeMethod(SpToolCallingManager.class,
				"assistantWithTurnContent", recent, "", reasoning, true);

		assertThat(reasoning).isEqualTo("early-proof");
		assertThat(restored.getMetadata()).containsEntry("reasoningContent", "early-proof");
		AssistantMessage withReasoning = AssistantMessage.builder().content("")
				.properties(Map.of("reasoningContent", "stale-proof"))
				.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "read_tasks_probe", "{}")))
				.build();
		assertThat(withReasoning.getMetadata()).containsEntry("reasoningContent", "stale-proof");
		AssistantMessage suppressed = ReflectionTestUtils.invokeMethod(SpToolCallingManager.class,
				"assistantWithTurnContent", withReasoning, "", "", true);
		assertThat(suppressed.getMetadata()).doesNotContainKey("reasoningContent");
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private RunSnapshot seedSnapshot() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		// 恢复/续跑按快照记录身份打开作用域；快照缺身份 ⇒ 下游 fail-closed。
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedBy(this.store.instanceId());
		snapshot.setCreatedAtMs(CREATED_AT_MS);
		snapshot.setContext(AiContext.of("import", "IMPORT", "IMPORT", 7L, null).toMap());
		snapshot.setRound(2);
		snapshot.setToolSteps(3);
		this.store.save(snapshot);
		return snapshot;
	}

	private FrameWire attach() {
		com.example.configmgr.ai.run.SseChatEmitter out = this.registry.of(RUN_ID);
		// 刻意不发 start：本用例要求"快照缺失 → 恢复抬号 → 后续所有帧 > seqFloor"，
		// 恢复前发帧会先把 RunStoreFrameStore 的号锚固化成 1（见用例内注释）。
		return FrameWire.attachTo(out);
	}

	/**
	 * 客户端眼里的完整帧流 = 连接收到的帧 ∪ 归档帧（按 seq 归并去重）。确认卡请求送达后服务端
	 * 主动收流，批准之后的 {@code confirm_decision}/{@code tool_result} 只进归档（重挂时补发）。
	 */
	private List<Map<String, Object>> clientView(FrameWire wire) {
		java.util.Map<Long, Map<String, Object>> bySeq = new java.util.TreeMap<>();
		for (Map<String, Object> frame : wire.frames()) {
			if (frame.get("seq") instanceof Number number) {
				bySeq.putIfAbsent(number.longValue(), frame);
			}
		}
		for (Map<String, Object> frame : FrameWire.normalize(this.store.events(RUN_ID))) {
			if (frame.get("seq") instanceof Number number) {
				bySeq.putIfAbsent(number.longValue(), frame);
			}
		}
		return new ArrayList<>(bySeq.values());
	}



	/** 只有键、没有信封的 toolContext（不可恢复路径）。 */
	private Prompt promptWithTools(List<String> contextKeys) {
		List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
			.toolObjects(this.startImport, this.readTool)
			.build()
			.getToolCallbacks());
		Map<String, Object> toolContext = new LinkedHashMap<>();
		for (String key : contextKeys) {
			toolContext.put(key, "sessionId".equals(key) ? SESSION_ID : RUN_ID);
		}
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(callbacks)
			.toolContext(toolContext)
			.build();
		return new Prompt(List.of(new UserMessage("请执行工具")), options);
	}

	private static AssistantMessage.ToolCall toolCall(String id, String name, String arguments) {
		return new AssistantMessage.ToolCall(id, "function", name, arguments);
	}

	private static ChatResponse response(AssistantMessage.ToolCall... calls) {
		AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(calls)).build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

	private static PendingToolCall pending(String callId, String kind, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(callId);
		pending.setName("start_import");
		pending.setType("function");
		pending.setArguments("{\"taskId\":7}");
		pending.setKind(kind);
		pending.setStatus(status);
		return pending;
	}

	private static List<org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse> toolResponses(
			ToolExecutionResult result) {
		List<org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse> out = new ArrayList<>();
		for (org.springframework.ai.chat.messages.Message message : result.conversationHistory()) {
			if (message instanceof org.springframework.ai.chat.messages.ToolResponseMessage toolMessage) {
				out.addAll(toolMessage.getResponses());
			}
		}
		return out;
	}

	private static ToolPreflightService.PreflightReport passingReport() {
		return new ToolPreflightService.PreflightReport(true, Map.of("taskId", 7L, "title", "订单配置导入"),
				List.of(new ToolPreflightService.PreflightReport.Check("TASK_EXISTS", "任务存在", true, "", Map.of())),
				"将发布 1 个配置定义 · 影响 12,480 行数据", null, null, null, REPORT_HASH);
	}

	/** 纯读替身：证明不可恢复路径下 READ+BACKEND 仍可执行。 */
	static class FakeReadTool {

		final AtomicInteger invocations = new AtomicInteger();

		@Tool(name = "read_tasks_probe", description = "受控替身：列出任务（纯读）")
		public String listTasks(@org.springframework.ai.tool.annotation.ToolParam(description = "筛选") String filter) {
			this.invocations.incrementAndGet();
			return "没有进行中的任务";
		}

	}

}
