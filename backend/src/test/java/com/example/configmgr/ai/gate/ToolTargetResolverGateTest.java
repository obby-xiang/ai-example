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
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * F2 的<b>门级</b>用例（B23L1 批③b）：目标资源不成立 ⇒ {@code blocked/TARGET_INVALID}，
 * 且判据落在帧流 / 台账 / 认领 / 待决条目上（不断言"方法被调用过"）。
 *
 * <h2>实例面维度（M8 / DC-11 口径）</h2>
 * 单实例的<b>门内接线</b>面：校验发生在 {@code executeOnce} 的最前面（先于资源锁与认领），
 * 因此结论与实例数无关；跨实例那一面只影响"谁先拿到资源锁/认领"，不影响本类判据。
 *
 * <h2>覆盖</h2>
 * F1 目标不成立 → 阻断且不占认领、不记台账、批次照常；F3 与上下文不一致 → 阻断；
 * F7 重放优先：台账命中时即使目标已失效，也回原结果（不再校验、不再执行）；
 * 另加"非作业发起工具（无 taskId）不校验"的对照（不用 create_task：AR-03 起它是 DANGER 确认门工具）。
 */
class ToolTargetResolverGateTest {

	private static final String RUN_ID = "run-target";

	private static final String SESSION_ID = "s-target";

	private static final String CALL_ID = "call-target-1";

	private static final long TASK_ID = 7L;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final com.example.configmgr.export.filter.ExportFilterDraftStore draftStore =
			mock(com.example.configmgr.export.filter.ExportFilterDraftStore.class);

	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
			this.beacon, List.of());

	private final TaskRepository tasks = mock(TaskRepository.class);

	private final ToolTargetResolver resolver = new ToolTargetResolver(this.tasks);

	private final SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, this.registry, this.gate,
			this.toolRegistry, this.codec, this.beacon, this.cancellations, new ToolResultLimiter(this.properties),
			List.of(), null, null, this.resolver, null);

	private final FakeExportTool exportTool = new FakeExportTool();

	private final FakeStatusTool statusTool = new FakeStatusTool();

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		when(this.cancellations.cancelState(anyString())).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf(anyString())).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf(anyString())).thenReturn(ToolMeta.RiskLevel.READ);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, null).toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	// ── F1：目标不存在 ⇒ 阻断，不占认领、不记台账、不停批 ───────────────────

	@Test
	void invalidTargetIsBlockedWithoutClaimOrLedgerAndBatchContinues() {
		// 目标门场景走宿主已批准条目的真实执行前复核路径（模型直调 start_export 已退役）。
		FrameWire wire = attach();
		when(this.tasks.findById(TASK_ID)).thenReturn(Optional.empty());
		this.manager.setExportFilterDraftStore(this.draftStore);
		when(this.draftStore.readConfirmed(eq(RUN_ID), anyString()))
			.thenReturn(new com.example.configmgr.export.filter.ExportFilterDraftStore.Draft(List.of(), 2L));
		String hostCallId = com.example.configmgr.ai.form.ExportStartForm.toolCallId(RUN_ID, TASK_ID);
		PendingToolCall approved = approvedPending("start_export", "{\"taskId\":7}");
		approved.setToolCallId(hostCallId);
		approved.setHostIssued(true);
		this.store.putPending(RUN_ID, approved);

		String text = this.manager.resolvePending(RUN_ID, prompt(RUN_ID), approved);

		Map<String, Object> blocked = FrameContract.oneOfType(wire.frames(), "tool_result");
		assertThat(blocked).containsEntry("outcome", ToolOutcome.BLOCKED.wire())
			.containsEntry("code", ToolOutcome.CODE_TARGET_INVALID)
			.containsEntry("retryable", false)
			.containsEntry("status", PendingToolCall.BLOCKED)
			.containsEntry("executed", false);
		assertThat(text).contains("目标资源不存在或不在当前任务内，本次未执行")
			.contains("任务 #7 不存在");

		// 副作用为零：没有执行、没有认领、没有台账
		assertThat(this.exportTool.invocations.get()).isZero();
		assertThat(this.store.claimedBy(RUN_ID, hostCallId)).isNull();
		assertThat(this.store.ledger(RUN_ID)).isEmpty();
		assertThat(this.store.ledgerFor(RUN_ID, hostCallId)).isNull();

		PendingToolCall stored = this.store.pending(RUN_ID, hostCallId);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
		assertThat(stored.getCode()).isEqualTo(ToolOutcome.CODE_TARGET_INVALID);
		assertThat(stored.isExecuted()).isFalse();

		// 通用 blocked 不停批：只走仍活跃的模型工具路径（越 scope 被防线③阻断，同批第二个调用照常执行）。
		String batchRunId = "run-target-batch";
		RunSnapshot batchSnapshot = this.store.seedRun(batchRunId, SESSION_ID);
		batchSnapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", TASK_ID, null).toMap());
		this.store.save(batchSnapshot);
		FrameWire batchWire = attach(batchRunId);
		when(this.toolRegistry.isContextMatched(eq("list_tasks"), any(AiContext.class))).thenReturn(false);

		ToolExecutionResult result = this.manager.executeToolCalls(prompt(batchRunId),
				response(new AssistantMessage.ToolCall("call-batch-1", "function", "list_tasks",
						"{\"page\":0}"),
						new AssistantMessage.ToolCall("call-batch-2", "function", "check_job_status",
								"{\"jobId\":1}")));
		this.registry.of(batchRunId).done(Map.of(), "deepseek-flash", Map.of("cancelled", false));

		List<Map<String, Object>> frames = batchWire.frames();
		assertThat(FrameContract.types(frames)).containsExactly("start", "suspended", "tool_start", "tool_result",
				"tool_start", "tool_result", "done");
		assertThat(FrameContract.types(frames)).doesNotContain("error");
		FrameContract.assertConformant(frames);

		Map<String, Object> blockedScope = FrameContract.ofType(frames, "tool_result").get(0);
		assertThat(blockedScope).containsEntry("outcome", ToolOutcome.BLOCKED.wire())
			.containsEntry("code", ToolOutcome.CODE_SCOPE_NOT_DISCLOSED)
			.containsEntry("retryable", false)
			.containsEntry("status", PendingToolCall.BLOCKED)
			.containsEntry("executed", false);
		assertThat(this.store.claimedBy(batchRunId, "call-batch-1")).isNull();
		assertThat(this.store.ledger(batchRunId)).hasSize(1);
		assertThat(this.store.ledgerFor(batchRunId, "call-batch-1")).as("被阻断的那次不记台账").isNull();
		assertThat(this.store.pending(batchRunId, "call-batch-1").getStatus())
			.isEqualTo(PendingToolCall.BLOCKED);

		// 同批第二个调用照常（通用 blocked 不触发首错即停）
		assertThat(FrameContract.ofType(frames, "tool_result").get(1)).containsEntry("outcome",
				ToolOutcome.OK.wire());
		assertThat(this.statusTool.invocations.get()).isEqualTo(1);
		assertThat(this.exportTool.listTaskInvocations.get()).isZero();
		assertThat(this.exportTool.invocations.get()).isZero();

		// 模型侧信封：blocked / SCOPE_NOT_DISCLOSED / 不可重试
		ToolResultEnvelope envelope = envelopeOf(result, 0);
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.BLOCKED.wire());
		assertThat(envelope.code()).isEqualTo(ToolOutcome.CODE_SCOPE_NOT_DISCLOSED);
		assertThat(envelope.retryable()).isFalse();
	}

	// ── F3：与上下文任务不一致 ⇒ 阻断 ──────────────────────────────────────

	@Test
	void taskIdOutsideContextIsBlocked() {
		FrameWire wire = attach();
		when(this.tasks.findById(9L)).thenReturn(Optional.of(task(9L, Task.TaskType.IMPORT)));
		this.manager.setExportFilterDraftStore(this.draftStore);
		when(this.draftStore.readConfirmed(eq(RUN_ID), anyString()))
			.thenReturn(new com.example.configmgr.export.filter.ExportFilterDraftStore.Draft(List.of(), 2L));
		String hostCallId = com.example.configmgr.ai.form.ExportStartForm.toolCallId(RUN_ID, 9L);
		PendingToolCall approved = approvedPending("start_export", "{\"taskId\":9}");
		approved.setToolCallId(hostCallId);
		approved.setHostIssued(true);
		this.store.putPending(RUN_ID, approved);

		String text = this.manager.resolvePending(RUN_ID, prompt(RUN_ID), approved);

		Map<String, Object> frame = FrameContract.oneOfType(wire.frames(), "tool_result");
		assertThat(frame).containsEntry("outcome", ToolOutcome.BLOCKED.wire())
			.containsEntry("code", ToolOutcome.CODE_TARGET_INVALID)
			.containsEntry("retryable", false)
			.containsEntry("status", PendingToolCall.BLOCKED)
			.containsEntry("executed", false);
		assertThat(text).contains("目标资源不存在或不在当前任务内，本次未执行")
			.contains("与当前工作区任务 #7 不一致");
		assertThat(this.exportTool.invocations.get()).isZero();
		assertThat(this.store.claimedBy(RUN_ID, hostCallId)).isNull();
		assertThat(this.store.ledger(RUN_ID)).isEmpty();
		assertThat(this.store.ledgerFor(RUN_ID, hostCallId)).isNull();
		PendingToolCall stored = this.store.pending(RUN_ID, hostCallId);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
		assertThat(stored.getCode()).isEqualTo(ToolOutcome.CODE_TARGET_INVALID);
		assertThat(stored.isExecuted()).isFalse();
	}

	// ── F7：重放优先（台账命中时目标失效也回原结果） ────────────────────────

	@Test
	void ledgerReplayWinsOverTargetValidation() {
		seedLedger("call-target-1", "原结果：导出作业已启动（作业 #4221）");
		FrameWire wire = attach();
		// 目标此处已失效（任务被删），但台账命中 ⇒ 不得再校验、不得再执行
		when(this.tasks.findById(TASK_ID)).thenReturn(Optional.empty());

		this.manager.executeToolCalls(prompt(RUN_ID), response("start_export", "{\"taskId\":7}"));
		finish();

		Map<String, Object> frame = FrameContract.oneOfType(wire.frames(), "tool_result");
		assertThat(frame).containsEntry("outcome", ToolOutcome.OK.wire())
			.containsEntry("reused", true)
			.containsEntry("executed", true);
		assertThat(String.valueOf(frame.get("result"))).isEqualTo("原结果：导出作业已启动（作业 #4221）");
		assertThat(this.exportTool.invocations.get()).isZero();
		assertThat(this.store.ledger(RUN_ID)).hasSize(1);
	}

	// ── F2-b：确认卡**批准后**的执行前复核（approve → TARGET_INVALID 仍存在） ──────

	/**
	 * 批准不是执行授权：卡是"目标还在时"挂起的，批准前目标被删（E2E 里就是用例自己删 fixture），
	 * 续跑结算（{@link SpToolCallingManager#resolvePending}，ResumeService 的唯一入口）必须再过一次
	 * F2 ⇒ {@code blocked/TARGET_INVALID}，且不认领、不记台账、不执行。
	 *
	 * <p>与 F1 的分工：F1 走的是**开卡前**的批次路径（预检 TARGET_CONSISTENT 先拦）；本条走的是
	 * "卡已批准、执行前"的那一段 —— 预检在挂起时是过的，只有 F2 能挡住目标消失。两条路径都必须在册，
	 * 否则"批准后目标没了"会变成一次静默执行。
	 */
	@Test
	void approvedCardWithVanishedTargetIsBlockedWithoutClaimOrLedger() {
		FrameWire wire = attach();
		when(this.tasks.findById(TASK_ID)).thenReturn(Optional.empty());
		this.manager.setExportFilterDraftStore(this.draftStore);
		when(this.draftStore.readConfirmed(eq(RUN_ID), anyString()))
			.thenReturn(new com.example.configmgr.export.filter.ExportFilterDraftStore.Draft(List.of(), 2L));
		String hostCallId = com.example.configmgr.ai.form.ExportStartForm.toolCallId(RUN_ID, TASK_ID);
		PendingToolCall approved = approvedPending("start_export", "{\"taskId\":7}");
		approved.setToolCallId(hostCallId);
		approved.setHostIssued(true);
		this.store.putPending(RUN_ID, approved);

		String text = this.manager.resolvePending(RUN_ID, prompt(RUN_ID), approved);

		Map<String, Object> frame = FrameContract.oneOfType(wire.frames(), "tool_result");
		assertThat(frame).containsEntry("outcome", ToolOutcome.BLOCKED.wire())
			.containsEntry("code", ToolOutcome.CODE_TARGET_INVALID)
			.containsEntry("retryable", false)
			.containsEntry("status", PendingToolCall.BLOCKED)
			.containsEntry("executed", false);
		assertThat(text).contains("目标资源不存在或不在当前任务内，本次未执行").contains("任务 #7 不存在");

		// 安全判据：不执行、不占认领、不记台账
		assertThat(this.exportTool.invocations.get()).isZero();
		assertThat(this.store.claimedBy(RUN_ID, hostCallId)).isNull();
		assertThat(this.store.ledger(RUN_ID)).isEmpty();
		assertThat(this.store.ledgerFor(RUN_ID, hostCallId)).isNull();

		// 条目落成 blocked + 码（不是 failed/unknown：门根本没开）
		PendingToolCall stored = this.store.pending(RUN_ID, hostCallId);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
		assertThat(stored.getCode()).isEqualTo(ToolOutcome.CODE_TARGET_INVALID);
		assertThat(stored.isExecuted()).isFalse();
	}

	// ── 对照：非作业发起工具没有 taskId ⇒ 不校验、照常执行 ────────────────────

	@Test
	void nonJobToolWithoutTaskIdIsNotValidated() {
		FrameWire wire = attach();
		this.manager.executeToolCalls(prompt(RUN_ID), response("fake_read_tool", "{}"));
		finish();

		Map<String, Object> frame = FrameContract.oneOfType(wire.frames(), "tool_result");
		assertThat(frame).containsEntry("outcome", ToolOutcome.OK.wire()).containsEntry("executed", true);
		assertThat(this.exportTool.invocations.get()).isZero();
	}

	// ── 桩与辅助 ────────────────────────────────────────────────────────────

	private void seedLedger(String toolCallId, String resultText) {
		PendingToolCall seeded = new PendingToolCall();
		seeded.setToolCallId(toolCallId);
		seeded.setName("start_export");
		seeded.setKind(PendingToolCall.KIND_BACKEND);
		seeded.setStatus(PendingToolCall.EXECUTED);
		seeded.setOutcome(ToolOutcome.OK.wire());
		seeded.setExecuted(true);
		seeded.setExecutedBy("instance-prior");
		this.store.appendLedger(RUN_ID, seeded, resultText);
	}

	private FrameWire attach() {
		return attach(RUN_ID);
	}

	private FrameWire attach(String runId) {
		SseChatEmitter out = this.registry.of(runId);
		FrameWire wire = FrameWire.attachTo(out);
		out.start(SESSION_ID);
		return wire;
	}

	/**
	 * 造一张"已批准、尚未执行"的确认门条目：正是 ResumeService 在用户点「批准」之后读到的那份状态
	 * （{@code APPROVED} + {@code KIND_CONFIRM}）。写入待决表是必须的 —— 结算会读回同一条目。
	 */
	private PendingToolCall approvedPending(String toolName, String argumentsJson) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName(toolName);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setArguments(argumentsJson);
		this.store.putPending(RUN_ID, pending);
		return pending;
	}

	private void finish() {
		this.registry.of(RUN_ID).done(Map.of(), "deepseek-flash", Map.of("cancelled", false));
	}

	private Prompt prompt(String runId) {
		List<ToolCallback> callbacks = List.of(MethodToolCallbackProvider.builder()
			.toolObjects(this.exportTool, this.statusTool)
			.build()
			.getToolCallbacks());
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolCallbacks(callbacks)
			.toolContext(Map.of("runId", runId, "sessionId", SESSION_ID))
			.build();
		return new Prompt(List.of(new UserMessage("请发起导入")), options);
	}

	private static ChatResponse response(String tool, String args) {
		return response(new AssistantMessage.ToolCall(CALL_ID, "function", tool, args));
	}

	private static ChatResponse response(AssistantMessage.ToolCall... calls) {
		AssistantMessage assistant = AssistantMessage.builder().toolCalls(List.of(calls)).build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

	private static ToolResultEnvelope envelopeOf(ToolExecutionResult result, int index) {
		List<ToolResponseMessage.ToolResponse> responses = result.conversationHistory()
			.stream()
			.filter(ToolResponseMessage.class::isInstance)
			.map(ToolResponseMessage.class::cast)
			.flatMap(message -> message.getResponses().stream())
			.toList();
		return ToolResultEnvelope.fromJson(responses.get(index).responseData());
	}

	private static Task task(long id, Task.TaskType type) {
		Task task = new Task();
		task.setId(id);
		task.setType(type);
		task.setTitle("受控任务");
		task.setCurrentStep("IMPORT");
		task.setStatus(Task.TaskStatus.ACTIVE);
		return task;
	}

	/** 受控替身：真正的 {@code start_export}（只被 {@link #exportTool} 计数，不读写库）。 */
	static class FakeExportTool {

		final AtomicInteger invocations = new AtomicInteger();

		final AtomicInteger listTaskInvocations = new AtomicInteger();

		@Tool(name = "start_export", description = "受控替身：启动导出作业")
		public String startExport(@ToolParam(description = "任务ID") Long taskId) {
			this.invocations.incrementAndGet();
			return "导出作业已启动（作业 #4221）";
		}

		@Tool(name = "fake_read_tool", description = "受控替身：非作业发起工具（无 taskId）")
		public String fakeRead(@ToolParam(description = "占位参数") String value) {
			return "非作业工具已执行";
		}

		@Tool(name = "list_tasks", description = "受控替身：列出任务（纯读模型工具）")
		public String listTasks(@ToolParam(description = "页码") Integer page) {
			this.listTaskInvocations.incrementAndGet();
			return "没有进行中的任务";
		}

	}

	static class FakeStatusTool {

		final AtomicInteger invocations = new AtomicInteger();

		@Tool(name = "check_job_status", description = "受控替身：查作业状态")
		public String checkJobStatus(@ToolParam(description = "作业ID") Long jobId) {
			this.invocations.incrementAndGet();
			return "作业 #" + jobId + " 状态:RUNNING";
		}

	}

}
