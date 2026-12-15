package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolExecutionResult;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DC-15 用例③：<b>两道安全闸的接线</b>（无 Redis、无 Spring 容器，桩掉外置状态与帧出口）。
 *
 * <ol>
 * <li><b>下发前</b>（{@link SpToolCallingManager}）：schema 不合白名单 ⇒
 * <b>不挂起</b>（确认门/前端等待的入口一次都没被调用）、不下发前端，只把
 * {@code FORM_SCHEMA_REJECTED} + 原因清单回填模型，条目不留在 {@code PENDING}；
 * schema 合法但未初始化/错误上下文时由槽位规则拒绝（{@code FORM_SLOTS_ALREADY_KNOWN}，
 * 首次选择只由宿主下发）；已初始化导出选择步且选项与完整目录一致才允许增量重开；</li>
 * <li><b>回灌前</b>（{@link ConfirmGate}）：值不合 schema ⇒ {@code Outcome.REJECTED}、
 * <b>状态不变、不发帧、不唤醒</b>（可修正后重试）；值合规 ⇒ 既有回灌语义（{@code FRONTEND_RESULT}）；
 * 用户取消 ⇒ {@link PendingToolCall#FRONTEND_CANCELLED}（明确终态，不悬置）；
 * 已决条目再提交 ⇒ {@code DUPLICATE}（幂等，取消也不例外）；</li>
 * <li><b>既有前端工具不受影响</b>：没有声明复核器的工具（如 {@code navigate_to}）照旧接受任意文本结果。</li>
 * </ol>
 */
class GenerativeFormGateTest {

	private static final String RUN_ID = TestRunIds.of("run-form-gate", "form-gate");

	private static final String CALL_ID = "call-form-1";

	/** 合法选择表单（恰好一个 defCodes 多选）。 */
	private static final String VALID_ARGS = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
			+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\",\"required\":true,"
			+ "\"options\":[{\"value\":\"CURRENCY\",\"label\":\"币种\"},{\"value\":\"DOC_TYPE\",\"label\":\"单据类型\"}]}]}}";

	/** 合法回灌：defCodes + 覆盖表单 options 的全量展示快照。 */
	private static final String VALID_VALUES = "{\"defCodes\":[\"CURRENCY\"],\"definitionDisplaySnapshot\":["
			+ "{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":true},"
			+ "{\"code\":\"DOC_TYPE\",\"name\":\"单据类型\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false}]}";

	/** 非法 schema：{@code type:"html"} 越白名单。 */
	private static final String INVALID_ARGS = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"fields\":["
			+ "{\"key\":\"content\",\"label\":\"内容\",\"type\":\"html\",\"html\":\"<img onerror=alert(1)>\"}]}}";

	private final RunStore store = mock(RunStore.class);

	{
		// C2：生产读侧已改为 pendingLenient/pendingsLenient；Mockito 桩只需把非抛读口委托给原桩。
		when(this.store.pendingLenient(org.mockito.ArgumentMatchers.anyString(),
				org.mockito.ArgumentMatchers.anyString()))
			.thenAnswer(invocation -> this.store.pending((String) invocation.getArgument(0),
					(String) invocation.getArgument(1)));
		when(this.store.pendingsLenient(org.mockito.ArgumentMatchers.anyString()))
			.thenAnswer(invocation -> this.store.pendings((String) invocation.getArgument(0)));
	}


	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final ClaimCoordinator claimCoordinator = mock(ClaimCoordinator.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final MessageJsonCodec codec = mock(MessageJsonCodec.class);

	private final AiProperties properties = new AiProperties();

	private final GenerativeFormGuard guard = new GenerativeFormGuard(() -> List.of());

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	@org.junit.jupiter.api.AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	/** 前端通道的等待入口做成桩：本类关心的是"闸门放行与否"，不是挂起等待本身。 */
	private final ConfirmGate gateForSuspension = mock(ConfirmGate.class);

	private final SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(this.store, this.registry,
			this.gateForSuspension, this.toolRegistry, this.codec, this.beacon, this.cancellations,
			new ToolResultLimiter(this.properties), List.of(this.guard));

	/** 回灌闸门用真实实现（复核 + 取消 + 幂等三条分支都在里面）。 */
	private final ConfirmGate gate = new ConfirmGate(this.store, this.registry, this.properties, this.cancellations,
			this.beacon, List.of(this.guard));

	@BeforeEach
	void stubCommon() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		when(this.claimCoordinator.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(
				new ClaimToken("gate-test", 1L, Instant.now().plusSeconds(300))));
		when(this.claimCoordinator.release(anyString(), any(ClaimToken.class))).thenReturn(true);
		this.gate.setClaimCoordinator(this.claimCoordinator);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.store.get(RUN_ID)).thenReturn(snapshot());
		when(this.store.runKey(RUN_ID)).thenReturn("ai:run:" + RUN_ID);
		when(this.store.pendingKey(RUN_ID)).thenReturn("ai:pending:" + RUN_ID);
		when(this.store.instanceId()).thenReturn("test-instance");
		when(this.toolRegistry.matchesContext(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf("generative_form")).thenReturn(ToolMeta.Channel.FRONTEND);
		when(this.toolRegistry.channelOf("navigate_to")).thenReturn(ToolMeta.Channel.FRONTEND);
	}

	// ── ① 下发前的 schema 闸门 ──────────────────────────────────────────────

	@Nested
	class SuspensionGate {

		@Test
		void modelIssuedSelectionFormIsRejectedWithoutSuspension() {
			ToolExecutionResult result = GenerativeFormGateTest.this.manager.executeToolCalls(
					prompt(), response("generative_form", VALID_ARGS));

			ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(toolText(result));
			assertThat(envelope.outcome()).isEqualTo(ToolOutcome.REJECTED.wire());
			assertThat(envelope.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
			assertThat(envelope.message()).contains("宿主选择卡").contains("未向前端下发表单");

			// 选择卡只由宿主下发：一次都不等前端，模型调用也没有任何副作用认领
			verify(GenerativeFormGateTest.this.gateForSuspension, never()).awaitFrontendResult(anyString(),
					any(PendingToolCall.class));
			verify(GenerativeFormGateTest.this.store, never()).claimExecution(anyString(), anyString(), anyString());

			ArgumentCaptor<PendingToolCall> captor = ArgumentCaptor.forClass(PendingToolCall.class);
			verify(GenerativeFormGateTest.this.store).putPending(eq(RUN_ID), captor.capture());
			assertThat(captor.getValue().getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
			assertThat(captor.getValue().getReason()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
			verify(GenerativeFormGateTest.this.emitter, never()).toolStart(any(PendingToolCall.class));
			verify(GenerativeFormGateTest.this.emitter, never()).frontendToolResult(any(PendingToolCall.class),
					anyString());
		}

		@Test
		void invalidSchemaIsRejectedBeforeAnySuspension() {
			ToolExecutionResult result = GenerativeFormGateTest.this.manager.executeToolCalls(
					prompt(), response("generative_form", INVALID_ARGS));

			String modelText = toolText(result);
			ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(modelText);
			// ① 模型收到机器可读码 + 原因清单（不是"成功"、也不是空文本）
			assertThat(envelope.outcome()).isEqualTo(ToolOutcome.REJECTED.wire());
			assertThat(envelope.code()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
			assertThat(envelope.message()).startsWith(GenerativeFormRules.SCHEMA_REJECTED)
					.contains("未向前端下发表单").contains("type 必须是 multi_select").contains("1. ");

			// ② 一次都没挂起（前端从未被要求渲染这张非法表单），也没有任何副作用认领
			verify(GenerativeFormGateTest.this.gateForSuspension, never()).awaitFrontendResult(anyString(),
					any(PendingToolCall.class));
			verify(GenerativeFormGateTest.this.store, never()).claimExecution(anyString(), anyString(), anyString());

			// ③ 挂起条目不留在 PENDING（续跑不会把它当成"等人/等前端"），用户面也看不到任何卡片帧
			ArgumentCaptor<PendingToolCall> captor = ArgumentCaptor.forClass(PendingToolCall.class);
			verify(GenerativeFormGateTest.this.store).putPending(eq(RUN_ID), captor.capture());
			assertThat(captor.getValue().getStatus()).isEqualTo(PendingToolCall.REJECTED_ARGUMENTS);
			assertThat(captor.getValue().getReason()).isEqualTo(GenerativeFormRules.SCHEMA_REJECTED);
			assertThat(captor.getValue().isExecuted()).isFalse();
			// 浏览器实测修复：schema 系统拒绝只回执模型 —— 不发 tool_start / 结局帧（否则用户先看到一张
			// "已拒绝"的表单卡，模型改对后再落一张可用卡）。用户可见面零帧，模型回执不受影响。
			verify(GenerativeFormGateTest.this.emitter, never()).toolStart(any(PendingToolCall.class));
			verify(GenerativeFormGateTest.this.emitter, never()).frontendToolResult(any(PendingToolCall.class),
					anyString());
		}
	}

	// ── ② 回灌前的结果闸门 + 取消终态 + 幂等 ────────────────────────────────

	@Nested
	class SubmissionGate {

		@Test
		void validSubmissionIsAcceptedAndWakesTheLoop() {
			PendingToolCall pending = formPending();
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);
			String values = VALID_VALUES;

			ConfirmGate.Submission submission = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, values, "unit-test");

			assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
			assertThat(pending.getResultText()).isEqualTo(values);
			verify(GenerativeFormGateTest.this.store).putPending(eq(RUN_ID), eq(pending), any(ClaimToken.class));
			verify(GenerativeFormGateTest.this.emitter).frontendToolResult(pending, values);
		}

		@Test
		void declaredFrontendOutcomeDerivesOkAndIsPersisted() {
			PendingToolCall pending = formPending();
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);
			// 回灌内容本身合法（过得了结果复核）；outcome 是前端自报的"执行失败"
			String values = VALID_VALUES;

			ConfirmGate.Submission submission = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, values, "frontend-download", false, "failed");

			assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
			// 回灌自报 failed ⇒ 结局帧 outcome=failed；result 原文不变（模型读的仍是原文）
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
			assertThat(pending.getOutcome()).isEqualTo(ToolOutcome.FAILED.wire());
			assertThat(pending.getResultText()).isEqualTo(values);
			verify(GenerativeFormGateTest.this.emitter).frontendToolResult(pending, values);
		}

		@Test
		void absentFrontendOutcomeKeepsLegacyOkFallback() {
			PendingToolCall pending = formPending();
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);
			String values = VALID_VALUES;

			ConfirmGate.Submission submission = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, values, "unit-test", false, null);

			assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
			assertThat(pending.getOutcome()).isEqualTo(ToolOutcome.OK.wire());
			verify(GenerativeFormGateTest.this.emitter).frontendToolResult(pending, values);
		}

		@Test
		void invalidSubmissionIsRejectedAndKeepsTheGateOpen() {
			PendingToolCall pending = formPending();
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);

			ConfirmGate.Submission submission = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, "{\"keyword\":7}", "unit-test");

			assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.REJECTED);
			assertThat(submission.verdict()).isNotNull();
			assertThat(submission.verdict().code()).isEqualTo(GenerativeFormRules.RESULT_REJECTED);
			assertThat(submission.verdict().reasons()).anySatisfy(reason -> assertThat(reason).contains("keyword"));

			// 挂起未被消费：状态不变、不落库、不发帧（可修正后重试，或带 cancelled=true 放弃）
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.PENDING);
			verify(GenerativeFormGateTest.this.store, never())
				.putPending(eq(RUN_ID), any(PendingToolCall.class), any(ClaimToken.class));
			verify(GenerativeFormGateTest.this.emitter, never()).frontendToolResult(any(PendingToolCall.class),
					anyString());
		}

		@Test
		void dismissalEndsAtExplicitCancelledState() {
			PendingToolCall pending = formPending();
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);

			ConfirmGate.Submission submission = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, null, "frontend-form", true);

			assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
			assertThat(pending.getResultText()).startsWith("FRONTEND_CANCELLED").contains("未获得任何数据");
			assertThat(pending.isExecuted()).isFalse();
			verify(GenerativeFormGateTest.this.store).putPending(eq(RUN_ID), eq(pending), any(ClaimToken.class));
			// 结局帧与"前端超时"同形（outcome=failed），前端不必为新终态再解析一种帧
			verify(GenerativeFormGateTest.this.emitter).frontendToolResult(pending, pending.getResultText());
		}

		@Test
		void dismissalWinsOverResultReview() {
			// 取消是用户的兜底出口：一张填错一半的表单被关掉，也不该因"值不合规"被拒
			PendingToolCall pending = formPending();
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);

			ConfirmGate.Submission submission = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, "{不是 JSON", "frontend-form", true);

			assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.FRONTEND_CANCELLED);
		}

		@Test
		void repeatedSubmissionIsDuplicateEvenWhenCancelling() {
			PendingToolCall pending = formPending();
			pending.setStatus(PendingToolCall.FRONTEND_RESULT);
			pending.setResultText(VALID_VALUES);
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);

			String otherSelection = "{\"defCodes\":[\"DOC_TYPE\"],\"definitionDisplaySnapshot\":["
					+ "{\"code\":\"CURRENCY\",\"name\":\"币种\",\"level\":\"GLOBAL\",\"description\":\"\",\"selected\":false},"
					+ "{\"code\":\"DOC_TYPE\",\"name\":\"单据类型\",\"level\":\"GLOBAL\",\"description\":\"\","
					+ "\"selected\":true}]}";
			ConfirmGate.Submission again = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, otherSelection, "http-post");
			ConfirmGate.Submission cancelled = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, null, "frontend-form", true);

			assertThat(again.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
			assertThat(cancelled.outcome()).isEqualTo(ConfirmGate.Outcome.DUPLICATE);
			verify(GenerativeFormGateTest.this.store, never())
				.putPending(eq(RUN_ID), any(PendingToolCall.class), any(ClaimToken.class));
		}

		/** 既有前端工具（无复核器）语义不变：任意文本结果照收。 */
		@Test
		void frontendToolWithoutGuardStillTakesFreeTextResult() {
			PendingToolCall pending = new PendingToolCall();
			pending.setToolCallId(CALL_ID);
			pending.setName("navigate_to");
			pending.setKind(PendingToolCall.KIND_FRONTEND);
			pending.setArguments("{\"page\":\"export\"}");
			pending.setStatus(PendingToolCall.PENDING);
			when(GenerativeFormGateTest.this.store.pending(RUN_ID, CALL_ID)).thenReturn(pending);

			ConfirmGate.Submission submission = GateCalls.submit(GenerativeFormGateTest.this.gate, RUN_ID, CALL_ID, "{\"ok\":true,\"handled\":\"e2e\"}", "e2e-script");

			assertThat(submission.outcome()).isEqualTo(ConfirmGate.Outcome.ACCEPTED);
			assertThat(pending.getStatus()).isEqualTo(PendingToolCall.FRONTEND_RESULT);
		}
	}

	// ── 夹具 ────────────────────────────────────────────────────────────────

	private static PendingToolCall formPending() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName("generative_form");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setArguments(VALID_ARGS);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	private static RunSnapshot snapshot() {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setStatus(RunSnapshot.RUNNING);
		return snapshot;
	}

	/** 本轮的 prompt（工具调用来自上游响应，因此这里只需带上 runId 让挂起态可外置）。 */
	private Prompt prompt() {
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolContext(Map.of("runId", RUN_ID))
			.build();
		return new Prompt(List.of(new UserMessage("hi")), options);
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

}
