package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DC-15 用例⑥：{@code POST /api/ai/frontend-tool-result} 的 <b>HTTP 契约</b>。
 *
 * <p>回灌被安全闸拒绝时，前端拿到的是可编程处理的响应：
 * <b>400</b> + 机器可读码（如 {@code FORM_RESULT_REJECTED}）+ 逐条原因 + "挂起仍在等待"的明确状态
 * —— 而不是一个含糊的 500 或静默忽略。取消（{@code cancelled:true}）在同一端点上报，老客户端
 * 不带该字段时行为不变。
 *
 * <p>用 standalone MockMvc + 桩 {@link ConfirmGate}：本用例只锁"结局码 → HTTP 状态/体"的映射，
 * 闸门本身的判定在 {@code GenerativeFormGateTest} 里用真实实现验证（那里不需要 Redis）。
 */
class AiControllerFrontendResultTest {

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final RunStore runStore = mock(RunStore.class);

	private final ObjectMapper objectMapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller()).build();

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		when(this.runStore.get("r-1")).thenReturn(snapshot("r-1", RequestContext.ZH));
		when(this.runStore.get("r-2")).thenReturn(snapshot("r-2", RequestContext.ZH));
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
			this.identity = null;
		}
	}

	@Test
	void rejectedResubmissionIs400WithCodeAndReasons() throws Exception {
		PendingToolCall pending = pending(PendingToolCall.PENDING);
		FrontendToolGuard.Verdict verdict = FrontendToolGuard.Verdict.reject(GenerativeFormRules.RESULT_REJECTED,
				"回灌的表单结果未通过类型复核，本次回灌被拒（挂起仍在等待，可修正后重试）",
				List.of("字段 keyword 期望 text（字符串），实际是数字"));
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.gate.submitFrontendResult("r-1", "c-1", "{\"keyword\":7}", "frontend-form", false, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.REJECTED, pending, false, verdict));

		mockMvc.perform(post("/api/ai/frontend-tool-result")
			.contentType(MediaType.APPLICATION_JSON)
			.content(body("r-1", "c-1", "{\"keyword\":7}", "frontend-form", false)))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value(GenerativeFormRules.RESULT_REJECTED))
			.andExpect(jsonPath("$.accepted").value(false))
			.andExpect(jsonPath("$.duplicate").value(false))
			.andExpect(jsonPath("$.status").value(PendingToolCall.PENDING))
			.andExpect(jsonPath("$.name").value("generative_form"))
			.andExpect(jsonPath("$.reasons[0]").value(containsString("keyword")))
			.andExpect(jsonPath("$.retryable").exists())
			.andExpect(jsonPath("$.note").doesNotExist());
	}

	@Test
	void cancellationIsForwardedAndReportedAsTerminalState() throws Exception {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_CANCELLED);
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.gate.submitFrontendResult("r-1", "c-1", null, "frontend-form", true, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result")
			.contentType(MediaType.APPLICATION_JSON)
			.content(body("r-1", "c-1", null, "frontend-form", true)))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true))
			.andExpect(jsonPath("$.cancelled").value(true))
			.andExpect(jsonPath("$.status").value(PendingToolCall.FRONTEND_CANCELLED))
			.andExpect(jsonPath("$.resumeOutcome").value("NOT_APPLICABLE"))
			.andExpect(jsonPath("$.wokeInProcessGate").doesNotExist())
			.andExpect(jsonPath("$.storedBy").doesNotExist())
			.andExpect(jsonPath("$.note").doesNotExist());
	}

	@Test
	void unknownAndDuplicateSubmissionsKeepThe409Semantics() throws Exception {
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.gate.submitFrontendResult("r-1", "c-1", "{\"keyword\":\"CNY\"}", null, false, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.DUPLICATE,
					pending(PendingToolCall.FRONTEND_RESULT), false, null));
		when(this.gate.submitFrontendResult("r-2", "c-2", "{\"keyword\":\"CNY\"}", null, false, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.NOT_FOUND, null, false, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(body("r-1", "c-1", "{\"keyword\":\"CNY\"}", null, false)))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("DUPLICATE_TOOL_CALL_ID"));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(body("r-2", "c-2", "{\"keyword\":\"CNY\"}", null, false)))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("UNKNOWN_TOOL_CALL"));
	}

	@Test
	void outcomeIsForwardedToTheGate() throws Exception {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.gate.submitFrontendResult("r-1", "c-1", "{\"error\":\"下载被拦截\"}", "frontend", false, "failed", null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result")
			.contentType(MediaType.APPLICATION_JSON)
			.content(body("r-1", "c-1", "{\"error\":\"下载被拦截\"}", "frontend", false, "failed")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		verify(this.gate).submitFrontendResult("r-1", "c-1", "{\"error\":\"下载被拦截\"}", "frontend", false,
				"failed", null);
	}

	/**
	 * 防护批③ B2-T11：<b>普通文本</b>回灌超限<b>截断 + 标记</b>，不是 400。
	 *
	 * <p>理由：前端工具结果是机器数据（表格摘要本来就长），拒绝回灌会让这一轮永久挂起；
	 * 而用户输入超限仍是 400（截断会让模型基于半句话下结论）—— 两个方向刻意不同。
	 *
	 * <p>结构化结果（JSON 对象/数组）是例外：完整 JSON 不可截断，
	 * 故超限走 400 {@code FRONTEND_RESULT_TOO_LARGE}（见 {@code FrontendResultTooLargeTest}）。
	 */
	@Test
	void overlongResultIsTruncatedAndMarkedInsteadOfRejected() throws Exception {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.gate.submitFrontendResult(anyString(), anyString(), anyString(), any(), anyBoolean(), any(), org.mockito.ArgumentMatchers.isNull()))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));
		String huge = "行内容".repeat(3000);

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(body("r-1", "c-1", huge, "frontend", false)))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true))
			.andExpect(jsonPath("$.truncated").value(true))
			.andExpect(jsonPath("$.strategy").value("head"))
			.andExpect(jsonPath("$.originalChars").value(huge.length()))
			.andExpect(jsonPath("$.returnedChars").isNumber())
			.andExpect(jsonPath("$.noticeCode")
				.value(com.example.configmgr.ai.tool.TruncationContract.NOTICE_CODE_FRAME_TRUNCATED));

		org.mockito.ArgumentCaptor<String> captor = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(this.gate).submitFrontendResult(anyString(), anyString(), captor.capture(), any(), anyBoolean(),
				any(), org.mockito.ArgumentMatchers.isNull());
		int budget = new AiProperties().getResultBudget().getCallback().getMaxChars();
		assertThat(captor.getValue()).as("G5：标记计入回调上限（不再是 上限 + 标记）")
			.hasSizeLessThanOrEqualTo(budget)
			.contains("结果过长已截断")
			.contains("strategy=head");
	}

	@Test
	void nullResultReportsZeroOriginalChars() throws Exception {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.gate.submitFrontendResult("r-1", "c-1", null, "frontend", false, null, null))
				.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(body("r-1", "c-1", null, "frontend", false)))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.truncated").value(false))
			.andExpect(jsonPath("$.originalChars").doesNotExist());

		verify(this.gate).submitFrontendResult("r-1", "c-1", null, "frontend", false, null, null);
	}

	@Test
	void shortResultIsPassedThroughUntruncated() throws Exception {
		PendingToolCall pending = pending(PendingToolCall.FRONTEND_RESULT);
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.gate.submitFrontendResult("r-1", "c-1", "{\"ok\":true}", "frontend", false, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content(body("r-1", "c-1", "{\"ok\":true}", "frontend", false)))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.truncated").value(false));

		verify(this.gate).submitFrontendResult("r-1", "c-1", "{\"ok\":true}", "frontend", false, null, null);
	}

	@Test
	void missingIdsAreStillABadRequest() throws Exception {
		mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content("{}"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));
	}

	@Test
	void runScopedFrontendResultErrorsUseSnapshotLanguageAndFallbackToRequestLanguage() {
		AiController controller = localizedController();
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.runStore.get("r-snapshot-zh")).thenReturn(snapshot("r-snapshot-zh", RequestContext.ZH));
		when(this.gate.submitFrontendResult("r-snapshot-zh", "c-1", "{\"ok\":true}", "frontend", false, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.NOT_FOUND, null, false, null));
		when(this.gate.submitFrontendResult("r-request-en", "c-1", "{\"ok\":true}", "frontend", false, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.NOT_FOUND, null, false, null));

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ResponseEntity<?> withSnapshot = controller.frontendToolResult(
				new FrontendToolResultRequest("r-snapshot-zh", "c-1", "{\"ok\":true}", "frontend", false, null, null, null));
			Map<String, Object> snapshotBody = (Map<String, Object>) withSnapshot.getBody();
			assertThat(withSnapshot.getStatusCode().value()).isEqualTo(409);
			assertThat(snapshotBody).containsEntry("code", ErrorCodes.UNKNOWN_TOOL_CALL);
			assertThat(String.valueOf(snapshotBody.get("message")))
				.as("run 级错误使用快照语言 ZH，不随请求语言 EN 改变")
				.contains("这轮对话已失效")
				.doesNotContain("no longer valid");

			ResponseEntity<?> withoutSnapshot = controller.frontendToolResult(
				new FrontendToolResultRequest("r-request-en", "c-1", "{\"ok\":true}", "frontend", false, null, null, null));
			Map<String, Object> requestBody = (Map<String, Object>) withoutSnapshot.getBody();
			assertThat(withoutSnapshot.getStatusCode().value()).isEqualTo(409);
			assertThat(requestBody).containsEntry("code", ErrorCodes.UNKNOWN_TOOL_CALL);
			assertThat(String.valueOf(requestBody.get("message")))
				.as("快照不存在才使用请求语言 EN")
				.contains("no longer valid");
		}
	}

	@Test
	void confirmRunScopedErrorsUseSnapshotLanguageAndFallbackToRequestLanguage() {
		AiController controller = localizedController();
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.runStore.get("r-confirm-zh")).thenReturn(snapshot("r-confirm-zh", RequestContext.ZH));
		PendingToolCall wrongKind = pending(PendingToolCall.PENDING);
		wrongKind.setKind(PendingToolCall.KIND_FRONTEND);
		when(this.runStore.pendingLenient("r-confirm-zh", "c-1")).thenReturn(wrongKind);
		when(this.runStore.pendingLenient("r-confirm-en", "c-1")).thenReturn(wrongKind);

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ResponseEntity<?> withSnapshot = controller.confirm(
				new ConfirmRequest("r-confirm-zh", "c-1", true, null, null, null));
			Map<String, Object> snapshotBody = (Map<String, Object>) withSnapshot.getBody();
			assertThat(withSnapshot.getStatusCode().value()).isEqualTo(409);
			assertThat(snapshotBody).containsEntry("code", ErrorCodes.TOOL_KIND_MISMATCH);
			assertThat(String.valueOf(snapshotBody.get("message")))
				.as("confirm 的 run 级错误使用快照语言 ZH")
				.contains("该工具调用不属于本入口")
				.doesNotContain("belongs to the other entry point");

			ResponseEntity<?> withoutSnapshot = controller.confirm(
				new ConfirmRequest("r-confirm-en", "c-1", true, null, null, null));
			Map<String, Object> requestBody = (Map<String, Object>) withoutSnapshot.getBody();
			assertThat(withoutSnapshot.getStatusCode().value()).isEqualTo(409);
			assertThat(requestBody).containsEntry("code", ErrorCodes.TOOL_KIND_MISMATCH);
			assertThat(String.valueOf(requestBody.get("message")))
				.as("confirm 快照不存在才使用请求语言 EN")
				.contains("belongs to the other entry point");
		}
	}

	private AiController localizedController() {
		AiController built = controller();
		ReflectionTestUtils.setField(built, "errorBodyFactory", factory());
		ReflectionTestUtils.setField(built, "inputSanitizer", new InputSanitizer());
		return built;
	}

	private static ErrorBodyFactory factory() {
		ResourceBundleMessageSource source = new ResourceBundleMessageSource();
		source.setBasename("messages");
		source.setDefaultEncoding(StandardCharsets.UTF_8.name());
		source.setFallbackToSystemLocale(false);
		var beans = new org.springframework.beans.factory.support.DefaultListableBeanFactory();
		beans.registerSingleton(org.springframework.context.MessageSource.class.getName(), source);
		return new ErrorBodyFactory(beans.getBeanProvider(org.springframework.context.MessageSource.class));
	}

	private static RunSnapshot snapshot(String runId, String language) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId("1001");
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setLanguage(language);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		return snapshot;
	}

	private String body(String runId, String toolCallId, String result, String source, boolean cancelled)
			throws Exception {
		return body(runId, toolCallId, result, source, cancelled, null);
	}

	private String body(String runId, String toolCallId, String result, String source, boolean cancelled,
			String outcome) throws Exception {
		return this.objectMapper.writeValueAsString(
				new FrontendToolResultRequest(runId, toolCallId, result, source, cancelled, outcome, null, null));
	}

	private static PendingToolCall pending(String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("generative_form");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(status);
		return pending;
	}

	/** 只装配被测端点用得到的依赖（其余为桩：本用例不发模型请求、不读 Redis）。 */
	private AiController controller() {
		return new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(SessionGate.class), this.gate, this.runStore,
				mock(RunRegistry.class), mock(CancellationRegistry.class), mock(RedisAvailability.class),
				mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
