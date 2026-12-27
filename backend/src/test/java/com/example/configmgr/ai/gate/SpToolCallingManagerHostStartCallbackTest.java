package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.form.ExportStartForm;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.ExportJobInputStore;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 宿主筛选启动卡在 claimed execution 叶的直接执行契约。
 *
 * <p>{@code start_export} 已退出模型工具注册；只有服务端存储的
 * {@code host-start-export-<run>-<task>} 且 {@code KIND_CONFIRM + APPROVED} 的条目，才能经续跑
 * 结算直接调用 {@link ExportLaunchService}。非宿主条目、未批准/拒绝/取消条目一律不创建作业。
 *
 * <p>TIMEOUT 对账只接受精确归属：台账命中确定结局，或本次 launch 在作业行创建时回填的
 * {@code createdJobId} 能按 id 查到同一任务/类型的 Job。时间上新鲜的候选 Job、多个候选、
 * 跨实例时间边界、单次空查询，以及排队未开始/外层已开始但未完成，均保持 {@code UNKNOWN}；
 * 仅既有 executor-saturated 分支在提交前拒绝时按未执行。
 */
class SpToolCallingManagerHostStartCallbackTest {

	private static final String RUN_ID = "run-host-start";

	private static final String SESSION_ID = "session-host-start";

	private static final long TASK_ID = 7L;

	private static final long JOB_ID = 501L;

	private static final String ARGS = "{\"taskId\":\"7\","
			+ "\"items\":[{\"defCode\":\"MERP_HTAX_SS_140\",\"conditions\":{}}],"
			+ "\"revision\":\"2\",\"fingerprint\":\"sha256:abc\"}";

	private final TestRunStore store = new TestRunStore();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);

	private final ToolPreflightService preflight = mock(ToolPreflightService.class);

	private final ExportLaunchService launchService = mock(ExportLaunchService.class);

	private final ExportJobInputStore inputStore = mock(ExportJobInputStore.class);

	private final JobService jobService = mock(JobService.class);

	private final SpToolCallingManager manager = manager(Duration.ZERO, null);

	private final SpToolCallingManager boundedManager = manager(Duration.ofMillis(200), null);

	private RequestContextUtils.SafeCloseable identity;

	private SpToolCallingManager manager(Duration execTimeout, ExecutorService toolTimeoutExecutor) {
		AiProperties properties = new AiProperties();
		properties.getTool().setExecTimeout(execTimeout);
		SpToolCallingManager created = new SpToolCallingManager(this.store, this.registry, this.gate,
				this.toolRegistry, new MessageJsonCodec(), new ToolActivityBeacon(), this.cancellations,
				new ToolResultLimiter(properties), List.of(), this.preflight, null, null, null, properties,
				toolTimeoutExecutor);
		created.setExportFilterDraftStore(this.draftStore);
		created.setExportLaunchService(this.launchService);
		created.setJobService(this.jobService);
		created.setExportJobInputStore(this.inputStore);
		return created;
	}

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setContext(AiContext.of("export", "EXPORT", "SELECT_DEFS", TASK_ID, "ACTIVE", Map.of()).toMap());
		this.store.save(snapshot);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		when(this.toolRegistry.riskOf(AiToolNames.START_EXPORT)).thenReturn(ToolMeta.RiskLevel.READ);
		when(this.draftStore.readConfirmed(eq(RUN_ID), anyString()))
			.thenReturn(new ExportFilterDraftStore.Draft(
					List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of())), 2L));
		when(this.launchService.launch(any(ExportJobInput.class), any()))
			.thenAnswer(invocation -> {
				Job job = job(LocalDateTime.now());
				invocation.getArgument(1, LongConsumer.class).accept(job.getId());
				return launched(invocation.getArgument(0), job);
			});
		when(this.preflight.normalizeExportLaunchItems(any(ExportJobInput.class)))
			.thenAnswer(invocation -> new LaunchNormalization(
					invocation.getArgument(0, ExportJobInput.class).items(), false));
		when(this.inputStore.readFrozen(1L, 101L, JOB_ID))
			.thenReturn(new ExportJobInputStore.Frozen(new ExportJobInput(TASK_ID,
					List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of())), 2L, "sha256:x"), false));
	}

	@AfterEach
	void tearDown() {
		this.identity.close();
	}

	@Test
	void hostApprovedStartExportCreatesJobThroughClaimedExecution() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("作业 #" + JOB_ID);
		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
		PendingToolCall settled = settled(pending);
		assertThat(settled.isExecuted()).as("宿主批准后确实执行了导出启动").isTrue();
		assertThat(settled.getCreatedJobId()).as("真实 Job.id 必须写入结算条目与结构化事实").isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		HostLaunchFinalFact fact = HostLaunchFinalFact.fromMap(settled.getPreflight().get("finalFact"));
		assertThat(fact.message()).isEqualTo(settled.getResultText())
				.contains("启动返回时状态：RUNNING");
		assertThat(fact.target()).containsEntry("taskId", String.valueOf(TASK_ID))
				.containsEntry("jobId", String.valueOf(JOB_ID))
				.containsEntry("conditionSummary", "不筛选（全部数据）");
		Map<String, Object> ledger = this.store.idemFor(RUN_ID, pending.getToolCallId());
		assertThat(ledger).as("执行成功必须落台账").isNotNull()
				.containsEntry("finalFact", settled.getPreflight().get("finalFact"))
				.containsEntry("jobStatus", "RUNNING");
	}

	@Test
	void approvedExportExecutionRechecksStoredReportWithoutOverwritingItFirst() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		pending.setPreflight(Map.of("reportHash", "approved-hash"));
		this.store.putPending(RUN_ID, pending);
		ToolPreflightService.PreflightReport changed = new ToolPreflightService.PreflightReport(true, Map.of(),
				List.of(), "changed", null, "", null, "changed-hash");
		when(this.preflight.inspect(eq(AiToolNames.START_EXPORT), anyString(), any(AiContext.class), any(), any(), anyBoolean()))
				.thenReturn(changed);
		doAnswer(invocation -> {
			PendingToolCall target = invocation.getArgument(0);
			ExportFilterDraftStore.Draft draft = invocation.getArgument(2);
			target.setArguments(ToolPreflightService.confirmedExportArguments(target.getArguments(), draft));
			ToolPreflightService.PreflightReport report = this.preflight.inspect(target.getName(),
					target.getArguments(), invocation.getArgument(1), invocation.getArgument(3), null, false);
			target.setPreflight(report.asMap());
			return null;
		}).when(this.preflight).refreshConfirmedExport(any(PendingToolCall.class), any(), any(), any());

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("PRECHECK_STALE");
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		assertThat(settled(pending).effectiveCode()).isEqualTo("PRECHECK_STALE");
		verify(this.preflight, times(1)).inspect(eq(AiToolNames.START_EXPORT), anyString(), any(), any(), any(), anyBoolean());
	}

	@Test
	void modelInitiatedStartExportIsNotExecuted() {
		PendingToolCall pending = pending("call-model-1", PendingToolCall.KIND_BACKEND, PendingToolCall.PENDING);
		this.store.putPending(RUN_ID, pending);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains(SpToolCallingManager.NON_HOST_START_EXPORT_TEXT);
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		PendingToolCall settled = settled(pending);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_SCOPE_NOT_DISCLOSED);
		assertThat(settled.isExecuted()).isFalse();
	}

	@Test
	void forgedHostIdentityIsNotExecuted() {
		PendingToolCall pending = pending("host-start-export-other-run-7",
				PendingToolCall.KIND_CONFIRM, PendingToolCall.APPROVED);
		pending.setHostIssued(true);
		this.store.putPending(RUN_ID, pending);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains(SpToolCallingManager.NON_HOST_START_EXPORT_TEXT);
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		assertThat(settled(pending).isExecuted()).isFalse();
	}

	@ParameterizedTest
	@ValueSource(strings = { PendingToolCall.PENDING, PendingToolCall.REJECTED, PendingToolCall.CANCELLED })
	void nonApprovedHostStartNeverLaunches(String status) {
		PendingToolCall pending = hostPending(status);

		this.manager.resolvePending(RUN_ID, prompt(), pending);

		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
	}

	@Test
	void storedPendingWithForgedApprovedCopyIsNotExecuted() {
		PendingToolCall stored = hostPending(PendingToolCall.PENDING);
		PendingToolCall forged = pending(stored.getToolCallId(), PendingToolCall.KIND_CONFIRM,
				PendingToolCall.APPROVED);
		forged.setHostIssued(true);

		String text = this.manager.resolvePending(RUN_ID, prompt(), forged);

		assertThat(text).contains(SpToolCallingManager.NON_HOST_START_EXPORT_TEXT);
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		PendingToolCall settled = settled(forged);
		assertThat(settled.getStatus()).as("存储条目未被伪造批准覆盖").isEqualTo(PendingToolCall.BLOCKED);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_SCOPE_NOT_DISCLOSED);
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getCreatedJobId()).as("不得创建作业").isNull();
		assertThat(this.store.idemFor(RUN_ID, forged.getToolCallId())).as("不得写执行台账").isNull();
	}

	@Test
	void ledgerHitDoesNotLaunchAgainAndPreservesFinalFact() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		PendingToolCall recorded = pending(pending.getToolCallId(), PendingToolCall.KIND_CONFIRM,
				PendingToolCall.APPROVED);
		String message = "经用户确认，导出作业已创建（作业 #900），启动返回时状态：RUNNING。";
		recorded.setOutcome(ToolOutcome.OK.wire());
		recorded.setCreatedJobId(900L);
		recorded.setJobStatus("RUNNING");
		recorded.setExecutedBy("instance-a");
		Map<String, Object> target = exportTarget(String.valueOf(TASK_ID), "900");
		recorded.setPreflight(Map.of("finalFact", Map.of("target", target, "message", message)));
		this.store.appendLedger(RUN_ID, recorded, message);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).isEqualTo(message);
		assertThat(text).contains("#900");
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		PendingToolCall settled = settled(pending);
		assertThat(settled.getCreatedJobId()).isEqualTo(900L);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		assertThat(settled.getPreflight()).containsEntry("finalFact", recorded.getPreflight().get("finalFact"));
		assertThat(this.store.pending(RUN_ID, pending.getToolCallId()).getJobStatus()).isEqualTo("RUNNING");
	}

	@Test
	void ledgerOkStartLaunchWithoutFinalFactSettlesUnknown() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		PendingToolCall recorded = pending(pending.getToolCallId(), PendingToolCall.KIND_CONFIRM,
				PendingToolCall.APPROVED);
		recorded.setOutcome(ToolOutcome.OK.wire());
		recorded.setCreatedJobId(900L);
		recorded.setExecutedBy("instance-a");
		this.store.appendLedger(RUN_ID, recorded, "导出作业已启动（作业 #900）");

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("最终事实").contains("结局未知");
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
	}

	/**
	 * 正常返回不可识别 Job 时没有 id/type/taskId 精确匹配，不得把 pending 里的候选 id
	 * 回填为成功事实。
	 */
	@Test
	void settlementClearsPendingCandidateJobIdWhenReturnedJobIsUnidentifiable() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		pending.setCreatedJobId(JOB_ID);
		PendingToolCall fresh = pending(pending.getToolCallId(), PendingToolCall.KIND_CONFIRM,
				PendingToolCall.APPROVED);
		fresh.setHostIssued(true);
		this.store.settlementCopy = fresh;
		when(this.launchService.launch(any(ExportJobInput.class), any()))
				.thenAnswer(invocation -> launched(invocation.getArgument(0), unidentifiedJob()));

		assertThat(fresh.getCreatedJobId()).as("fresh 副本初始无 id").isNull();
		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).isEqualTo(SpToolCallingManager.HOST_START_UNRECOGNIZABLE_TEXT);
		PendingToolCall settled = settled(pending);
		assertThat(settled).as("结算写回的是独立 fresh 副本").isSameAs(fresh);
		assertThat(settled.getCreatedJobId()).as("未完成真实 Job 对账，候选 id 必须清除").isNull();
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
		assertThat(pending.getCreatedJobId()).isNull();
		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
	}

	/**
	 * 不可识别 Job 时也不得保留 fresh 副本上的候选 id 或 finalFact。
	 */
	@Test
	void settlementClearsFreshCandidateJobIdWhenReturnedJobIsUnidentifiable() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		PendingToolCall fresh = pending(pending.getToolCallId(), PendingToolCall.KIND_CONFIRM,
				PendingToolCall.APPROVED);
		fresh.setHostIssued(true);
		fresh.setCreatedJobId(900L);
		this.store.settlementCopy = fresh;
		when(this.launchService.launch(any(ExportJobInput.class), any()))
				.thenAnswer(invocation -> launched(invocation.getArgument(0), unidentifiedJob()));

		this.manager.resolvePending(RUN_ID, prompt(), pending);

		PendingToolCall settled = settled(pending);
		assertThat(settled.getCreatedJobId()).as("候选 id 不得保留").isNull();
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
	}

	/**
	 * C07：{@code takeCreatedJobId()} 在结算里恰好调用一次——用计数 AtomicReference 替身构造真实的
	 * {@code JobExecutionScope}，直接调用产品的 {@code freshForSettlement}。
	 */
	@Test
	void freshSettlementTakesScopeCreatedJobIdExactlyOnce() throws Exception {
		PendingToolCall pending = pending("call-take-once", PendingToolCall.KIND_CONFIRM,
				PendingToolCall.APPROVED);
		pending.setHostIssued(true);
		this.store.putPending(RUN_ID, pending);
		java.util.concurrent.atomic.AtomicInteger takes = new java.util.concurrent.atomic.AtomicInteger();
		@SuppressWarnings("unchecked")
		java.util.concurrent.atomic.AtomicReference<Long> holder = mock(java.util.concurrent.atomic.AtomicReference.class);
		when(holder.getAndSet(any())).thenAnswer(invocation -> takes.getAndIncrement() == 0 ? 700L : null);
		Class<?> scopeType = Class.forName("com.example.configmgr.ai.gate.SpToolCallingManager$JobExecutionScope");
		java.lang.reflect.Constructor<?> scopeConstructor = scopeType
				.getDeclaredConstructor(Prompt.class, java.util.concurrent.atomic.AtomicReference.class,
						java.util.concurrent.atomic.AtomicReference.class);
		scopeConstructor.setAccessible(true);
		Object scope = scopeConstructor.newInstance(prompt(), holder,
				new java.util.concurrent.atomic.AtomicReference<Job.JobStatus>());
		Class<?> executionType = Class.forName("com.example.configmgr.ai.gate.SpToolCallingManager$ToolExecution");
		java.lang.reflect.Constructor<?> executionConstructor = executionType
				.getDeclaredConstructor(String.class, boolean.class, boolean.class, boolean.class);
		executionConstructor.setAccessible(true);
		Object execution = executionConstructor.newInstance("导出作业已启动", true, false, false);
		java.lang.reflect.Method freshMethod = SpToolCallingManager.class.getDeclaredMethod("freshForSettlement",
				String.class, Prompt.class, PendingToolCall.class, executionType, scopeType);
		freshMethod.setAccessible(true);

		PendingToolCall fresh = (PendingToolCall) freshMethod.invoke(this.manager, RUN_ID, prompt(), pending,
				execution, scope);

		assertThat(fresh.getCreatedJobId()).isEqualTo(700L);
		assertThat(takes.get()).as("takeCreatedJobId 恰好一次").isEqualTo(1);
	}

	@Test
	void hostApprovedStartExportMapsFailedJobToStableFailureWithoutFinalFact() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			job.setStatus(Job.JobStatus.FAILED);
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			return launched(invocation.getArgument(0), job);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		PendingToolCall settled = settled(pending);
		assertThat(text).contains("导出作业启动失败（作业 #" + JOB_ID + "），状态：FAILED。");
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("FAILED");
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId()))
				.containsEntry("outcome", ToolOutcome.FAILED.wire())
				.containsEntry("jobStatus", "FAILED")
				.doesNotContainKey("finalFact");
	}

	@Test
	void hostApprovedStartExportMapsCancelledJobToCancelledWithoutFinalFact() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			job.setStatus(Job.JobStatus.CANCELLED);
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			return launched(invocation.getArgument(0), job);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		PendingToolCall settled = settled(pending);
		assertThat(text).contains("导出作业已取消（作业 #" + JOB_ID + "），状态：CANCELLED。");
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.CANCELLED);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_RUN_CANCELLED);
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("CANCELLED");
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
		com.example.configmgr.ai.tool.ToolResultEnvelope projected = com.example.configmgr.ai.tool.ToolResultEnvelope
				.fromPending(settled, settled.getArguments(), settled.getResultText());
		assertThat(projected.outcome()).isEqualTo(ToolOutcome.CANCELLED.wire());
		assertThat(projected.target()).containsEntry("jobId", String.valueOf(JOB_ID))
				.containsEntry("status", "CANCELLED");
	}

	@Test
	void timeoutExactFailedJobMapsToFailureWithoutFinalFactAndKeepsJobId() {
		timeoutLaunch(true);
		Job failed = job(LocalDateTime.now());
		failed.setStatus(Job.JobStatus.FAILED);
		when(this.jobService.findById(JOB_ID)).thenReturn(failed);
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("导出作业启动失败（作业 #" + JOB_ID + "），状态：FAILED。");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.FAILED);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("FAILED");
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
	}

	@Test
	void cancelledBeforeClaimCreatesNoJobAndWritesNoClaim() {
		this.store.setDeepCopyPending(true);
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.CANCELLED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).isEqualTo(SpToolCallingManager.CANCELLED_BEFORE_CLAIM_TEXT);
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		assertThat(this.store.claimedBy(RUN_ID, pending.getToolCallId())).as("取消先于 claim：不得写认领").isNull();
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId())).as("取消先于 claim：不得写执行台账").isNull();
		PendingToolCall settled = settled(pending);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.CANCELLED);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.CANCELLED);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_RUN_CANCELLED);
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getCreatedJobId()).isNull();
	}

	@Test
	void jobLaunchSurvivesCancellationAfterClaim() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		AtomicReference<Job> launchedJob = new AtomicReference<>();
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			launchedJob.set(job);
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			return launched(invocation.getArgument(0), job);
		});

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("作业 #" + JOB_ID);
		PendingToolCall settled = settled(pending);
		assertThat(settled.isExecuted()).as("claim 先于取消：作业已真实创建，结算不得被伪造为未执行").isTrue();
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getStatus()).isNotEqualTo(PendingToolCall.CANCELLED);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		assertThat(this.store.claimedBy(RUN_ID, pending.getToolCallId())).isNotNull();
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId())).isNotNull()
			.containsEntry("createdJobId", String.valueOf(JOB_ID));

		// 作业在取消到达前真实完成：完成状态与 createdJobId 必须保留，不得被取消收尾改写成未启动
		Job completedJob = launchedJob.get();
		assertThat(completedJob).isNotNull();
		completedJob.setStatus(Job.JobStatus.COMPLETED);
		when(this.jobService.findById(JOB_ID)).thenReturn(completedJob);

		// 随后取消到达：快照记录本次取消事实（取消元数据与唯一归档终帧同源）
		RunSnapshot snapshot = this.store.get(RUN_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("m-claim-cancel");
		long now = System.currentTimeMillis();
		snapshot.setCreatedAtMs(now);
		snapshot.setTurnStartedAtMs(now - 1L);
		snapshot.setAttempts(1);
		snapshot.setParamsLocked(true);
		snapshot.setAssistantContent("已启动导出");
		snapshot.setMessageJson(new MessageJsonCodec().serializeAll(List.of(new UserMessage("请启动导出"))));
		this.store.save(snapshot);
		StoreFrameStore frameStore = new StoreFrameStore(this.store);
		RunRegistry frameRegistry = new RunRegistry(this.store, null, frameStore, null, null, null);
		ResilientChatService chat = new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class),
				new MessageJsonCodec(), this.store, frameRegistry, this.toolRegistry, mock(ContextBuilder.class),
				mock(AiSessionService.class), new AiProperties(), this.cancellations, new ToolActivityBeacon(),
				mock(ScheduledExecutorService.class));

		chat.cancelParked(RUN_ID);

		// 作业与已结算条目保留：真实完成状态不被取消改写/伪造未启动
		assertThat(this.jobService.findById(JOB_ID).getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
		assertThat(launchedJob.get().getStatus()).isEqualTo(Job.JobStatus.COMPLETED);
		PendingToolCall afterCancel = settled(pending);
		assertThat(afterCancel.isExecuted()).isTrue();
		assertThat(afterCancel.getStatus()).isNotEqualTo(PendingToolCall.CANCELLED);
		assertThat(afterCancel.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(afterCancel.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId())).isNotNull()
			.containsEntry("createdJobId", String.valueOf(JOB_ID));

		RunSnapshot cancelled = this.store.get(RUN_ID);
		assertThat(cancelled.getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		assertThat(cancelled.isCancelled()).isTrue();
		assertThat(cancelled.getUserStopped()).isTrue();
		assertThat(cancelled.getAttempts()).isEqualTo(1);
		assertThat(cancelled.getUpstreamEvents()).isZero();
		assertThat(cancelled.getPartialChars()).isEqualTo("已启动导出".length());
		assertThat(cancelled.getParamsLocked()).as("冻结参数锁标记保留到快照").isTrue();

		List<Map<String, Object>> terminal = this.store.events(RUN_ID).stream()
			.filter(frame -> "done".equals(frame.get("type")) || "error".equals(frame.get("type"))).toList();
		assertThat(terminal).as("取消收尾只归档一条终帧").hasSize(1);
		Map<String, Object> done = terminal.getFirst();
		assertThat(done).containsEntry("type", "done").containsEntry("cancelled", true)
			.containsEntry("userStopped", true).containsEntry("paramsLocked", true);
		assertThat(((Number) done.get("attempts")).longValue()).isEqualTo(1L);
		assertThat(((Number) done.get("upstreamEvents")).longValue()).isZero();
		assertThat(((Number) done.get("partialChars")).longValue()).isEqualTo((long) "已启动导出".length());
	}

	@Test
	void timeoutReconciledToExactCreatedJobKeepsJobIdAndResult() {
		timeoutLaunch(true);
		when(this.jobService.findById(JOB_ID)).thenReturn(job(LocalDateTime.now()));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("作业 #" + JOB_ID).contains("对账时状态：RUNNING");
		PendingToolCall settled = settled(pending);
		assertThat(settled.isExecuted()).as("精确归属的 Job 才保留执行结果").isTrue();
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		HostLaunchFinalFact fact = HostLaunchFinalFact.fromMap(settled.getPreflight().get("finalFact"));
		assertThat(fact.message()).isEqualTo(text);
		assertThat(fact.target()).containsEntry("taskId", String.valueOf(TASK_ID))
				.containsEntry("jobId", String.valueOf(JOB_ID))
				.containsEntry("conditionSummary", "不筛选（全部数据）");
		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
	}

	@Test
	void timeoutExactJobWithUnreadableFrozenInputStaysUnknown() {
		timeoutLaunch(true);
		when(this.jobService.findById(JOB_ID)).thenReturn(job(LocalDateTime.now()));
		when(this.inputStore.readFrozen(1L, 101L, JOB_ID)).thenThrow(new IllegalStateException("frozen store down"));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getCreatedJobId()).as("精确匹配的 UNKNOWN 作业保留真实 jobId").isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
	}

	@Test
	void timeoutExactJobWithMismatchedFrozenInputStaysUnknown() {
		timeoutLaunch(true);
		when(this.jobService.findById(JOB_ID)).thenReturn(job(LocalDateTime.now()));
		when(this.inputStore.readFrozen(1L, 101L, JOB_ID))
				.thenReturn(new ExportJobInputStore.Frozen(new ExportJobInput(TASK_ID,
						List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of())), 9L, "sha256:x"), false));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
	}

	@Test
	void timeoutWithEmptyJobLookupStaysUnknownEvenWhenJobAppearsLater() {
		timeoutLaunch(true);
		when(this.jobService.findById(JOB_ID)).thenReturn(null);
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		assertThat(text).doesNotContain("本次未创建导出作业");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).as("单次空查询不得写成未执行").isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.isExecuted()).isFalse();
		assertThat(settled.getCreatedJobId()).as("未完成真实 Job 对账，候选 jobId 必须清除").isNull();
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");

		// 迟到的真实 Job 出现：已结算的 UNKNOWN 不得被回写成成功。
		when(this.jobService.findById(JOB_ID)).thenReturn(job(LocalDateTime.now()));
		assertThat(settled(pending).effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled(pending).isExecuted()).isFalse();
	}

	@Test
	void timeoutWithUnreadableExactJobStaysUnknown() {
		timeoutLaunch(true);
		when(this.jobService.findById(JOB_ID)).thenThrow(new IllegalStateException("job table unavailable"));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.isExecuted()).isFalse();
	}

	@Test
	void timeoutWithUnreadableLedgerStaysUnknown() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			store.failLedgerRead = true;
			sleepThroughTimeout();
			return launched(invocation.getArgument(0), job(LocalDateTime.now()));
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		assertThat(text).doesNotContain("已对账", "本次未创建导出作业");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).as("台账不可读不得写成成功或未执行").isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.isExecuted()).isFalse();
	}

	@Test
	void timeoutLedgerHitRestoresCreatedJobIdAndFinalFact() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		String message = "经用户确认，导出作业已创建（作业 #900），启动返回时状态：RUNNING。";
		Map<String, Object> target = exportTarget(String.valueOf(TASK_ID), "900");
		Map<String, Object> finalFact = Map.of("target", target, "message", message);
		Map<String, Object> ledgerRow = new LinkedHashMap<>();
		ledgerRow.put("toolCallId", pending.getToolCallId());
		ledgerRow.put("name", AiToolNames.START_EXPORT);
		ledgerRow.put("kind", PendingToolCall.KIND_CONFIRM);
		ledgerRow.put("outcome", ToolOutcome.OK.wire());
		ledgerRow.put("code", null);
		ledgerRow.put("resultText", message);
		ledgerRow.put(PendingToolCall.CREATED_JOB_ID, "900");
		ledgerRow.put(PendingToolCall.JOB_STATUS, "RUNNING");
		ledgerRow.put("finalFact", finalFact);
		ledgerRow.put("executedBy", "instance-a");
		this.store.deferLedger(ledgerRow);
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			// 另一实例在本次 launch 期间落账：执行前读不到，对账读可见。
			store.revealDeferredLedger();
			sleepThroughTimeout();
			return launched(invocation.getArgument(0), job(LocalDateTime.now()));
		});

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).isEqualTo(message);
		PendingToolCall settled = settled(pending);
		assertThat(settled.getCreatedJobId()).as("台账命中的 createdJobId 必须恢复").isEqualTo(900L);
		assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getPreflight()).containsEntry("finalFact", finalFact);
		ArgumentCaptor<PendingToolCall> frames = ArgumentCaptor.forClass(PendingToolCall.class);
		verify(this.emitter).toolResult(frames.capture(), eq(false), anyString());
		assertThat(frames.getValue().getCreatedJobId()).as("target.jobId 来源同样保留").isEqualTo(900L);
		assertThat(frames.getValue().getPreflight()).containsEntry("finalFact", finalFact);
	}

	@Test
	void timeoutWithUnrelatedFreshJobStaysUnknown() {
		timeoutLaunch(false);
		when(this.jobService.findByTaskId(TASK_ID))
			.thenReturn(List.of(job(777L, LocalDateTime.now())));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.getCreatedJobId()).as("无关新 Job 不得被认作本次启动").isNull();
		verify(this.jobService).findByTaskId(TASK_ID);
	}

	@Test
	void timeoutWithMultipleFreshCandidatesStaysUnknown() {
		timeoutLaunch(false);
		when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of(
				job(777L, LocalDateTime.now()), job(778L, LocalDateTime.now().plusSeconds(1))));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.getCreatedJobId()).isNull();
		verify(this.jobService).findByTaskId(TASK_ID);
	}

	@Test
	void timeoutWithCrossInstanceBoundaryJobStaysUnknown() {
		timeoutLaunch(false);
		// 别的实例的时间边界候选：createdAt 刚过本次 claim 时刻，但没有本次 launch 的精确 id。
		when(this.jobService.findByTaskId(TASK_ID)).thenReturn(List.of(
				job(779L, LocalDateTime.now().minusNanos(1_000))));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("结局未知");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.isExecuted()).isFalse();
		verify(this.jobService).findByTaskId(TASK_ID);
	}

	@Test
	void timeoutWhileLaunchTaskQueuedStaysUnknown() throws Exception {
		ExecutorService blockedExecutor = Executors.newSingleThreadExecutor();
		CountDownLatch blockerStarted = new CountDownLatch(1);
		CountDownLatch releaseBlocker = new CountDownLatch(1);
		try {
			blockedExecutor.submit(() -> {
				blockerStarted.countDown();
				releaseBlocker.await();
				return null;
			});
			assertThat(blockerStarted.await(5, TimeUnit.SECONDS)).isTrue();
			SpToolCallingManager blockedManager = manager(Duration.ofMillis(50), blockedExecutor);
			PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

			String text = blockedManager.resolvePending(RUN_ID, prompt(), pending);

			assertThat(text).contains("结局未知");
			assertThat(text).doesNotContain("启动调用未开始", "本次未创建导出作业");
			PendingToolCall settled = settled(pending);
			assertThat(settled.getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
			assertThat(settled.effectiveOutcome()).as("排队未开始也不能证明未执行").isEqualTo(ToolOutcome.UNKNOWN);
			assertThat(settled.isExecuted()).isFalse();
			verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		} finally {
			releaseBlocker.countDown();
			blockedExecutor.shutdownNow();
		}
	}

	@Test
	void timeoutAfterLaunchWrapperStartedButBeforeResultStaysUnknown() {
		CountDownLatch launchEntered = new CountDownLatch(1);
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			launchEntered.countDown();
			sleepThroughTimeout();
			return launched(invocation.getArgument(0), job(LocalDateTime.now()));
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.boundedManager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(launchEntered.getCount()).as("外层包装已开始").isZero();
		assertThat(text).contains("结局未知");
		assertThat(text).doesNotContain("启动调用未开始", "本次未创建导出作业");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).as("外层已开始、内层未完成同样只能是 UNKNOWN")
			.isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.TIMEOUT);
	}

	@Test
	void launchReturningNullJobStaysUnknown() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenReturn(null);
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("未返回可识别的作业");
		assertThat(text).doesNotContain("超时", "未执行", "已启动");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).as("同步不可识别结果使用既有 EXECUTED 状态").isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getCreatedJobId()).isNull();
	}

	@Test
	void launchReturningNullJobIdStaysUnknown() {
		Job noId = job(LocalDateTime.now());
		noId.setId(null);
		when(this.launchService.launch(any(ExportJobInput.class), any()))
				.thenAnswer(invocation -> launched(invocation.getArgument(0), noId));
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("未返回可识别的作业");
		assertThat(text).doesNotContain("超时", "未执行", "已启动");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
	}

	@Test
	void hostApprovedStartExportJobTypeMismatchIsNonTimeoutUnknownAndClearsCandidateId() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			job.setJobType(Job.JobType.IMPORT);
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			return launched(invocation.getArgument(0), job);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("不匹配").contains("结局未知")
				.doesNotContain("超时", "TOOL_TIMEOUT", "TIMEOUT");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getCreatedJobId()).isNull();
		assertThat(settled.getJobStatus()).isNull();
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId()))
				.containsEntry("outcome", ToolOutcome.UNKNOWN.wire())
				.doesNotContainKey("createdJobId")
				.doesNotContainKey("jobStatus");
	}

	@Test
	void hostApprovedStartExportTaskIdMismatchIsNonTimeoutUnknownAndClearsCandidateId() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			job.setTaskId(99L);
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			return launched(invocation.getArgument(0), job);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("不匹配").contains("结局未知").doesNotContain("超时", "TOOL_TIMEOUT");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getCreatedJobId()).isNull();
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId()))
				.containsEntry("outcome", ToolOutcome.UNKNOWN.wire())
				.doesNotContainKey("createdJobId");
	}

	@Test
	void hostApprovedStartExportFrozenInputMismatchIsNonTimeoutUnknownAndClearsCandidateId() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			ExportJobInput wrongTask = new ExportJobInput(99L, invocation.getArgument(0, ExportJobInput.class).items(),
					2L, "sha256:abc");
			return new LaunchResult(job, wrongTask, false);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("不匹配").contains("结局未知").doesNotContain("超时", "TOOL_TIMEOUT");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getCreatedJobId()).isNull();
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
	}

	@Test
	void hostApprovedStartExportMissingFrozenInputIsNonTimeoutUnknownAndClearsCandidateId() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			return new LaunchResult(job, null, false);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("不匹配").contains("结局未知").doesNotContain("超时", "TOOL_TIMEOUT");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getCreatedJobId()).isNull();
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
	}

	@Test
	void hostApprovedStartExportUnreadableJobStatusIsNonTimeoutUnknownAndKeepsRealJobId() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			job.setStatus(null);
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			return launched(invocation.getArgument(0), job);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("状态不可读").contains("结局未知")
				.doesNotContain("超时", "TOOL_TIMEOUT", "TIMEOUT");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isNull();
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId()))
				.containsEntry("outcome", ToolOutcome.UNKNOWN.wire())
				.containsEntry("createdJobId", String.valueOf(JOB_ID));
	}

	@Test
	void hostApprovedStartExportMalformedFrozenInputFactoryFailureIsNonTimeoutUnknownAndKeepsJobId() {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			Job job = job(LocalDateTime.now());
			invocation.getArgument(1, LongConsumer.class).accept(job.getId());
			ExportJobInput malformed = new ExportJobInput(TASK_ID, List.of(new ExportJobInput.Item(
					"MERP_HTAX_SS_140", Map.of("unexpected", "shape"))), 2L, "sha256:abc");
			return new LaunchResult(job, malformed, false);
		});
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("最终事实", "结局未知")
				.doesNotContain("超时", "TOOL_TIMEOUT", "TIMEOUT");
		PendingToolCall settled = settled(pending);
		assertThat(settled.effectiveOutcome()).isEqualTo(ToolOutcome.UNKNOWN);
		assertThat(settled.effectiveCode()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(settled.isExecuted()).isTrue();
		assertThat(settled.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(settled.getJobStatus()).isEqualTo("RUNNING");
		assertThat(settled.getPreflight()).doesNotContainKey("finalFact");
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId()))
				.containsEntry("outcome", ToolOutcome.UNKNOWN.wire())
				.containsEntry("createdJobId", String.valueOf(JOB_ID))
				.containsEntry("jobStatus", "RUNNING");
	}

	@Test
	void exportClaimUnavailableKeepsApprovedUnclaimedAndRecoversToSingleJob() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		this.store.exportClaimFailure = new com.example.configmgr.common.AiStateUnavailableException("redis down");

		org.assertj.core.api.Assertions.assertThatThrownBy(
						() -> this.manager.resolvePending(RUN_ID, prompt(), pending))
				.isInstanceOfSatisfying(com.example.configmgr.ai.run.StreamViolationException.class, ex -> {
					assertThat(ex.getCode())
							.isEqualTo(com.example.configmgr.ai.run.StreamViolationException.STATE_UNAVAILABLE);
					assertThat(ex.getCause()).isInstanceOf(com.example.configmgr.common.AiStateUnavailableException.class);
				});
		PendingToolCall afterFailure = settled(pending);
		assertThat(afterFailure.getStatus()).isEqualTo(PendingToolCall.APPROVED);
		assertThat(afterFailure.isExecuted()).isFalse();
		assertThat(afterFailure.getCreatedJobId()).isNull();
		assertThat(afterFailure.getResolvedAtMs()).isZero();
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId())).isNull();
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());

		String text = this.manager.resolvePending(RUN_ID, prompt(), settled(pending));

		assertThat(text).contains("作业 #" + JOB_ID);
		verify(this.launchService, times(1)).launch(any(ExportJobInput.class), any());
		assertThat(this.store.claimAttempts.get()).isEqualTo(2);
		PendingToolCall executed = settled(pending);
		assertThat(executed.isExecuted()).isTrue();
		assertThat(executed.getCreatedJobId()).isEqualTo(JOB_ID);
		assertThat(executed.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
	}

	@Test
	void staleExportClaimSettlesBlockedWithoutClaimOrJob() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		this.store.exportClaimResult = new RunStore.ClaimResult(RunStore.ClaimOutcome.STALE, 0L, 0L);

		String text = this.manager.resolvePending(RUN_ID, prompt(), pending);

		assertThat(text).contains("PRECHECK_STALE");
		PendingToolCall settled = settled(pending);
		assertThat(settled.getStatus()).isEqualTo(PendingToolCall.BLOCKED);
		assertThat(settled.effectiveCode()).isEqualTo(com.example.configmgr.common.ErrorCodes.PRECHECK_STALE);
		assertThat(settled.isExecuted()).isFalse();
		assertThat(this.store.claimAttempts.get()).isEqualTo(1);
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId())).isNull();
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
		verify(this.preflight, never()).inspect(eq(AiToolNames.START_EXPORT), anyString(), any(),
				any(), any(), anyBoolean());
	}

	@Test
	void missingConfirmedDraftFailsUnavailableWithoutSettleClaimOrJob() {
		PendingToolCall pending = hostPending(PendingToolCall.APPROVED);
		when(this.draftStore.readConfirmed(eq(RUN_ID), anyString())).thenReturn(null);

		org.assertj.core.api.Assertions.assertThatThrownBy(
						() -> this.manager.resolvePending(RUN_ID, prompt(), pending))
				.isInstanceOfSatisfying(com.example.configmgr.ai.run.StreamViolationException.class,
						ex -> assertThat(ex.getCode())
								.isEqualTo(com.example.configmgr.ai.run.StreamViolationException.STATE_UNAVAILABLE));
		PendingToolCall afterFailure = settled(pending);
		assertThat(afterFailure.getStatus()).isEqualTo(PendingToolCall.APPROVED);
		assertThat(afterFailure.isExecuted()).isFalse();
		assertThat(afterFailure.getCreatedJobId()).isNull();
		assertThat(this.store.claimAttempts.get()).isZero();
		assertThat(this.store.idemFor(RUN_ID, pending.getToolCallId())).isNull();
		verify(this.launchService, never()).launch(any(ExportJobInput.class), any());
	}

	private void timeoutLaunch(boolean notifyCreatedJob) {
		when(this.launchService.launch(any(ExportJobInput.class), any())).thenAnswer(invocation -> {
			if (notifyCreatedJob) {
				invocation.getArgument(1, LongConsumer.class).accept(JOB_ID);
			}
			sleepThroughTimeout();
			return launched(invocation.getArgument(0), job(LocalDateTime.now()));
		});
	}

	private static void sleepThroughTimeout() {
		try {
			Thread.sleep(800L);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private static Map<String, Object> exportTarget(String taskId, String jobId) {
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("taskId", taskId);
		target.put("jobId", jobId);
		target.put("defCodes", List.of("MERP_HTAX_SS_140"));
		target.put("configSummary", "MERP_HTAX_SS_140（配置甲）");
		target.put("conditions", Map.of("fields", List.of()));
		target.put("conditionSummary", "不筛选（全部数据）");
		return target;
	}

	private static LaunchResult launched(ExportJobInput input, Job job) {
		return new LaunchResult(job, input, false);
	}

	private static Job job(LocalDateTime createdAt) {
		return job(JOB_ID, createdAt);
	}

	private static Job job(long id, LocalDateTime createdAt) {
		Job job = new Job();
		job.setId(id);
		job.setTaskId(TASK_ID);
		job.setJobType(Job.JobType.EXPORT);
		job.setStatus(Job.JobStatus.RUNNING);
		job.setCreatedAt(createdAt);
		return job;
	}

	/** 同步返回但无 id 的作业行：launch 未记录 createdJobId，结算只得走回退路径。 */
	private static Job unidentifiedJob() {
		Job job = new Job();
		job.setTaskId(TASK_ID);
		job.setJobType(Job.JobType.EXPORT);
		job.setStatus(Job.JobStatus.RUNNING);
		return job;
	}

	/** 内存归档替身：把 TestRunStore 的事件表适配成 FrameStore（取消终帧真实归档可读）。 */
	private static final class StoreFrameStore implements FrameStore {

		private final InMemoryRunStore store;

		private final AtomicLong localSeq = new AtomicLong();

		private StoreFrameStore(InMemoryRunStore store) {
			this.store = store;
		}

		@Override
		public long nextSeq(String runId) {
			long local = this.localSeq.incrementAndGet();
			long persisted = Math.max(this.store.lastIssuedSeq(runId), this.store.lastEventSeq(runId));
			long next = Math.max(local, persisted + 1L);
			this.store.recordIssuedSeq(runId, next);
			return next;
		}

		@Override
		public void append(String runId, Map<String, Object> frame) {
			this.store.appendEvent(runId, frame);
		}

		@Override
		public AppendResult appendAndAllocateSeq(String runId, Map<String, Object> frame, PayloadFactory payloadFactory,
				long expectedEpoch) {
			long seq = nextSeq(runId);
			if (seq <= 0L) {
				return AppendResult.skipped();
			}
			frame.put("seq", seq);
			byte[] payload = payloadFactory == null ? null : payloadFactory.payload(frame);
			if (payloadFactory != null && payload == null) {
				return AppendResult.skipped();
			}
			append(runId, frame);
			return new AppendResult(seq, payload);
		}

		@Override
		public List<Map<String, Object>> readFrom(String runId, long afterSeq, int limit) {
			List<Map<String, Object>> out = new ArrayList<>();
			for (Map<String, Object> frame : this.store.events(runId)) {
				long seqNo = frame.get("seq") instanceof Number number ? number.longValue() : 0L;
				if (seqNo > afterSeq && (limit <= 0 || out.size() < limit)) {
					out.add(frame);
				}
			}
			return out;
		}

		@Override
		public ReadResult readFromWithStatus(String runId, long afterSeq, int limit) {
			return new ReadResult(readFrom(runId, afterSeq, limit), false, false, 0L, 0L);
		}

		@Override
		public ReadResult replayMeta(String runId, long afterSeq) {
			return new ReadResult(List.of(), false, false, 0L, 0L);
		}

		@Override
		public OptionalLong lastSeqIfKnown(String runId) {
			return OptionalLong.of(lastSeq(runId));
		}

		@Override
		public List<RawFrame> readRawFrom(String runId, long afterSeq, int limit) {
			return List.of();
		}

		@Override
		public RawReadResult readRawFromWithStatus(String runId, long afterSeq, int limit) {
			return new RawReadResult(List.of(), false);
		}

		@Override
		public RawEntryPage readRawAfterEntry(String runId, String afterEntryId, int limit) {
			return null;
		}

		@Override
		public long lastSeq(String runId) {
			return this.store.lastEventSeq(runId);
		}

		@Override
		public void forget(String runId) {
		}
	}

	private PendingToolCall hostPending(String status) {
		PendingToolCall pending = pending(ExportStartForm.toolCallId(RUN_ID, TASK_ID),
				PendingToolCall.KIND_CONFIRM, status);
		pending.setHostIssued(true);
		this.store.putPending(RUN_ID, pending);
		return pending;
	}

	private static PendingToolCall pending(String toolCallId, String kind, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(AiToolNames.START_EXPORT);
		pending.setType("function");
		pending.setArguments(ARGS);
		pending.setKind(kind);
		pending.setStatus(status);
		return pending;
	}

	private PendingToolCall settled(PendingToolCall pending) {
		return this.store.pending(RUN_ID, pending.getToolCallId());
	}

	private static Prompt prompt() {
		Map<String, Object> toolContext = new LinkedHashMap<>();
		toolContext.put("runId", RUN_ID);
		toolContext.put("sessionId", SESSION_ID);
		return new Prompt(List.of(new UserMessage("继续启动导出")),
				ToolCallingChatOptions.builder().toolContext(toolContext).build());
	}

	/**
	 * 测试替身：补上进程内 {@code completeExecution}，并提供"台账读异常"与
	 * "在 launch 线程写台账"的窄口（真实 RunStore 的这两条路径走 Redis）。
	 */
	private static final class TestRunStore extends InMemoryRunStore {

		private final java.util.concurrent.atomic.AtomicInteger claimAttempts =
				new java.util.concurrent.atomic.AtomicInteger();

		private volatile boolean failLedgerRead;

		private volatile Map<String, Object> deferredLedger;

		private volatile boolean revealDeferredLedger;

		/** 结算读回的 fresh 副本（null = 与 pending 同实例）。 */
		private volatile PendingToolCall settlementCopy;

		private volatile RunStore.ClaimResult exportClaimResult;

		private volatile RuntimeException exportClaimFailure;

		@Override
		public PendingToolCall pendingLenient(String runId, String toolCallId) {
			PendingToolCall copy = this.settlementCopy;
			if (copy != null && copy.getToolCallId().equals(toolCallId)) {
				return copy;
			}
			return super.pendingLenient(runId, toolCallId);
		}

		@Override
		public RunStore.ClaimResult tryClaimExecution(String runId, String toolCallId, String executedBy) {
			this.claimAttempts.incrementAndGet();
			return super.tryClaimExecution(runId, toolCallId, executedBy);
		}

		@Override
		public RunStore.ClaimResult tryClaimExportExecution(String runId, String toolCallId, String executedBy,
				String confirmedKey, String latestKey) {
			RuntimeException failure = this.exportClaimFailure;
			if (failure != null) {
				this.exportClaimFailure = null;
				this.claimAttempts.incrementAndGet();
				throw failure;
			}
			RunStore.ClaimResult override = this.exportClaimResult;
			if (override != null) {
				this.claimAttempts.incrementAndGet();
				return override;
			}
			return super.tryClaimExportExecution(runId, toolCallId, executedBy, confirmedKey, latestKey);
		}

		@Override
		public void completeExecution(String runId, PendingToolCall pending, long claimedEpoch, String claimedBy) {
			putPending(runId, pending);
		}

		@Override
		public Map<String, Object> idemFor(String runId, String toolCallId) {
			if (this.failLedgerRead) {
				throw new IllegalStateException("ledger unavailable");
			}
			Map<String, Object> deferred = visibleDeferredLedger(toolCallId);
			return deferred != null ? deferred : super.idemFor(runId, toolCallId);
		}

		@Override
		public Map<String, Object> ledgerFor(String runId, String toolCallId) {
			if (this.failLedgerRead) {
				throw new IllegalStateException("ledger unavailable");
			}
			Map<String, Object> deferred = visibleDeferredLedger(toolCallId);
			return deferred != null ? deferred : super.ledgerFor(runId, toolCallId);
		}

		private Map<String, Object> visibleDeferredLedger(String toolCallId) {
			if (!this.revealDeferredLedger || this.deferredLedger == null || toolCallId == null) {
				return null;
			}
			return toolCallId.equals(this.deferredLedger.get("toolCallId")) ? this.deferredLedger : null;
		}

		private void deferLedger(Map<String, Object> row) {
			this.deferredLedger = row;
			this.revealDeferredLedger = false;
		}

		private void revealDeferredLedger() {
			this.revealDeferredLedger = true;
		}

	}

}
