package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M8：续跑重建的 {@code role:tool} 模型文本必须与首轮<b>同形</b>（统一信封 JSON）。
 *
 * <p>首轮由 {@code SpToolCallingManager} 用
 * {@code ToolResultEnvelope.of(outcome, code, message, arguments).toModelJson(limiter, toolName)} 回填；
 * 续跑（{@code ResumeService}）若只回填 {@code resultText} 原文，模型会看到两种历史形态 ——
 * 同一轮里前半段是信封、后半段是纯文本，工具结果口径随之漂移。
 *
 * <p>本用例不驱动模型：{@link ResilientChatService} 与 {@link SpToolCallingManager#resolvePending}
 * 都是桩，断言对象是 {@code ResumeService} 重建进 {@code messageJson} 与 {@code driveResumed}
 * 入参里的那条 TOOL 消息。
 */
class ResumeEnvelopeShapeTest {

	private static final String RUN_ID = "run-resume-envelope";

	private static final String SESSION_ID = "s-resume-envelope";

	private static final String CALL_ID = "call-resume-1";

	private static final String ARGS = "{\"type\":\"EXPORT\",\"openWizard\":false}";

	private static final String MESSAGE = "导入作业已启动（作业 #4242）";

	private static final String CHECK_JOB_STATUS_TEXT = "作业 #41 [EXPORT] 状态:RUNNING 进度:1/4 错误:0";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

	private final AiProperties properties = new AiProperties();

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final ResumeService service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
			this.toolCallingManager, this.executor, this.properties, this.cancellations, this.limiter);

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@org.junit.jupiter.api.BeforeEach
	void bindIdentity() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
	}

	@org.junit.jupiter.api.AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void resumedToolMessageUsesSameEnvelopeShapeAsFirstRound() {
		seedSuspendedRun();
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn(MESSAGE);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.chatService.systemPromptText(any(AiContext.class)))
			.thenReturn("SYSTEM");
		// 执行器就地执行：让 driveResumed 的入参可被断言（生产上它是异步的，内容不变）
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(result.body()).containsEntry("resumed", true)
			.containsEntry("promptRoles", List.of("SYSTEM", "USER", "ASSISTANT", "TOOL"));

		RunSnapshot snapshot = this.store.get(RUN_ID);
		ToolResponseMessage toolMessage = toolMessage(this.codec.deserializeAll(snapshot.getMessageJson()));
		String modelText = toolMessage.getResponses().get(0).responseData();

		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(modelText);
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.OK.wire());
		assertThat(envelope.code()).isNull();
		assertThat(envelope.message()).isEqualTo(MESSAGE);
		assertThat(envelope.target()).isEqualTo(Map.of("taskId", "7", "jobId", "4242", "openWizard", false));

		// 交出去的续跑历史里也必须是同一份信封（不只是落盘的快照）
		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<Message>> history = ArgumentCaptor.forClass(List.class);
		verify(this.chatService).driveResumed(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), history.capture(),
				eq(this.emitter));
		assertThat(toolMessage(history.getValue()).getResponses().get(0).responseData()).isEqualTo(modelText);
	}

	@Test
	void resumedCheckJobStatusEnvelopeCarriesPersistedStructuredJobStatusNotDisplayText() throws Exception {
		PendingToolCall inFlight = checkJobEntry();
		PendingToolCall stored = checkJobEntry();
		seedSuspendedRun(inFlight, stored);
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn(CHECK_JOB_STATUS_TEXT);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		ToolResponseMessage toolMessage = toolMessage(this.codec.deserializeAll(snapshot.getMessageJson()));
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolMessage.getResponses().get(0).responseData());
		assertThat(envelope.message()).isEqualTo(CHECK_JOB_STATUS_TEXT);
		assertThat(envelope.target()).containsEntry("jobId", "41").containsEntry("jobStatus", "FAILED");
	}

	@Test
	void resumedStartLaunchEnvelopeReadsFinalFactTargetAndStatus() {
		String message = "经用户确认，导出作业已创建（作业 #501），启动返回时状态：RUNNING。";
		PendingToolCall inFlight = startLaunchEntry(message);
		PendingToolCall stored = startLaunchEntry(message);
		seedSuspendedRun(inFlight, stored);
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn(message);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		RunSnapshot snapshot = this.store.get(RUN_ID);
		ToolResponseMessage toolMessage = toolMessage(this.codec.deserializeAll(snapshot.getMessageJson()));
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolMessage.getResponses().get(0).responseData());
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.OK.wire());
		assertThat(envelope.message()).isEqualTo(message);
		assertThat(envelope.target()).containsEntry("taskId", "7")
				.containsEntry("jobId", "501")
				.containsEntry("conditionSummary", "不筛选（全部数据）")
				.containsEntry("status", "RUNNING");
	}

	@Test
	void resumedStartLaunchEnvelopeWithMalformedFinalFactBecomesUnknown() {
		String message = "看似成功的旧结果";
		PendingToolCall inFlight = startLaunchEntry(message);
		PendingToolCall stored = startLaunchEntry(message);
		stored.setPreflight(Map.of("finalFact", Map.of("target", Map.of("taskId", "7"), "message", "不一致")));
		seedSuspendedRun(inFlight, stored);
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn(message);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM");
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));

		this.service.resume(RUN_ID);

		RunSnapshot snapshot = this.store.get(RUN_ID);
		ToolResponseMessage toolMessage = toolMessage(this.codec.deserializeAll(snapshot.getMessageJson()));
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolMessage.getResponses().get(0).responseData());
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.UNKNOWN.wire());
		assertThat(envelope.target()).containsEntry("jobId", "501").containsEntry("status", "RUNNING")
				.doesNotContainKey("conditionSummary");
	}

	private PendingToolCall startLaunchEntry(String message) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("start_export");
		pending.setType("function");
		pending.setArguments("{\"taskId\":\"7\"}");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText(message);
		pending.setExecuted(true);
		pending.setExecutedBy("instance-old");
		pending.setCreatedTaskId(7L);
		pending.setCreatedJobId(501L);
		pending.setJobStatus("RUNNING");
		Map<String, Object> target = new java.util.LinkedHashMap<>();
		target.put("taskId", "7");
		target.put("jobId", "501");
		target.put("defCodes", List.of("MERP_HTAX_SS_140"));
		target.put("configSummary", "MERP_HTAX_SS_140");
		target.put("conditions", Map.of("fields", List.of()));
		target.put("conditionSummary", "不筛选（全部数据）");
		pending.setPreflight(Map.of("reportHash", "approved-hash",
				"finalFact", Map.of("target", target, "message", message)));
		return pending;
	}

	private void seedSuspendedRun(PendingToolCall inFlight, PendingToolCall stored) {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("deepseek-flash");
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", 7L, null).toMap());
		snapshot.setMessageJson(this.codec.serializeAll(List.of(
				new org.springframework.ai.chat.messages.SystemMessage("system"), new UserMessage("查询作业进度"))));
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(inFlight)));
		this.store.save(snapshot);
		this.store.seedPending(RUN_ID, stored);
	}

	private PendingToolCall checkJobEntry() throws Exception {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("check_job_status");
		pending.setType("function");
		pending.setArguments("{\"jobId\":41}");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText(CHECK_JOB_STATUS_TEXT);
		pending.setExecuted(true);
		pending.setExecutedBy("instance-old");
		this.mapper.readerForUpdating(pending).readValue("{\"jobStatus\":\"FAILED\"}");
		return pending;
	}

	private void seedSuspendedRun() {
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setModelId("deepseek-flash");
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setContext(AiContext.of("export", "EXPORT", "EXPORT", 7L, null).toMap());
		snapshot.setMessageJson(this.codec.serializeAll(List.of(
				new org.springframework.ai.chat.messages.SystemMessage("system"), new UserMessage("请启动导出"))));
		PendingToolCall inFlight = entry();
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(inFlight)));
		this.store.save(snapshot);
		this.store.seedPending(RUN_ID, entry());
	}

	private static PendingToolCall entry() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("create_task");
		pending.setType("function");
		pending.setArguments(ARGS);
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setResultText(MESSAGE);
		pending.setExecuted(true);
		pending.setExecutedBy("instance-old");
		pending.setCreatedTaskId(7L);
		pending.setCreatedJobId(4242L);
		return pending;
	}

	private static ToolResponseMessage toolMessage(List<Message> history) {
		return history.stream()
			.filter(ToolResponseMessage.class::isInstance)
			.map(ToolResponseMessage.class::cast)
			.findFirst()
			.orElseThrow(() -> new AssertionError("续跑历史里没有 role:tool 消息：" + history));
	}

}
