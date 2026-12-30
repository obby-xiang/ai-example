package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiProperties;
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
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ErrorCodes;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 跨任务未执行结算的静默分类：{@code TASK_CONTEXT_MISMATCH} 对任意工具名都属于
 * "系统内部拒绝、不发用户帧"，非 park 的确认门兜底帧同样不得发出。
 */
class SpToolCallingManagerContextMismatchSilenceTest {

	private static final String RUN_ID = "run-context-mismatch-silence";

	private static final String SESSION_ID = "s-context-mismatch-silence";

	private static final String CALL_ID = "call-context-mismatch";

	private static final String TOOL_NAME = "context_probe_tool";

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final AiProperties properties = new AiProperties();

	private SpToolCallingManager manager;

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		SpToolCallingManagerTestFactory.stubRegisteredCallbacks(this.toolRegistry);
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.cancellations.cancelState(anyString()))
			.thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.toolRegistry.isContextMatched(anyString(), any(AiContext.class))).thenReturn(true);
		when(this.toolRegistry.channelOf(TOOL_NAME)).thenReturn(ToolMeta.Channel.BACKEND);
		when(this.toolRegistry.riskOf(TOOL_NAME)).thenReturn(ToolMeta.RiskLevel.DANGER);
		when(this.toolRegistry.categoryOf(TOOL_NAME)).thenReturn(ToolMeta.Category.W);
		this.manager = new SpToolCallingManager(this.store, this.registry, this.gate, this.toolRegistry,
			new MessageJsonCodec(), mock(ToolActivityBeacon.class), this.cancellations,
			new ToolResultLimiter(this.properties), List.of(), null, null, null, null, this.properties, null);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setContext(AiContext.of("tasks", null, null, null, null).toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void taskContextMismatchIsSilentForAnyToolNameWhileExistingFormRulesStayScoped() {
		assertThat(isSystemRejected(pending("download_export_files", ErrorCodes.TASK_CONTEXT_MISMATCH))).isTrue();
		assertThat(isSystemRejected(pending("generative_form", ErrorCodes.TASK_CONTEXT_MISMATCH))).isTrue();
		assertThat(isSystemRejected(pending("navigate_to", ErrorCodes.TASK_CONTEXT_MISMATCH))).isTrue();
		assertThat(isSystemRejected(pending("generative_form", ErrorCodes.FORM_SLOTS_ALREADY_KNOWN))).isTrue();
		assertThat(isSystemRejected(pending("download_export_files", ErrorCodes.FORM_SLOTS_ALREADY_KNOWN))).isFalse();
		assertThat(isSystemRejected(pending("download_export_files", "SOME_OTHER_REJECTION"))).isFalse();
	}

	@Test
	void nonParkConfirmFallbackDoesNotEmitToolResultForTaskContextMismatch() {
		String reason = "TASK_CONTEXT_MISMATCH：本次调用未执行 —— 当前页面上下文属于任务 #7，该调用挂起于任务 #42。结果已结算，无需重试，也不要调用任何工具、切换或导航任务、新建会话；本轮直接结束并向用户说明本次操作未执行。";
		when(this.gate.awaitDecision(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
			PendingToolCall pending = invocation.getArgument(1);
			pending.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
			pending.setOutcome(ToolOutcome.REJECTED.wire());
			pending.setCode(ErrorCodes.TASK_CONTEXT_MISMATCH);
			pending.setReason(ErrorCodes.TASK_CONTEXT_MISMATCH);
			pending.setResultText(reason);
			pending.setTranscriptSegmentRequired(false);
			pending.setExecuted(false);
			pending.setResolvedAtMs(System.currentTimeMillis());
			return pending;
		});

		ToolExecutionResult result = this.manager.executeToolCalls(prompt(), response());

		assertThat(responses(result)).singleElement().satisfies(response -> {
			assertThat(response.responseData()).contains(ErrorCodes.TASK_CONTEXT_MISMATCH);
			assertThat(response.responseData()).contains(reason);
		});
		verify(this.emitter, never()).toolResult(any(PendingToolCall.class), anyBoolean(), anyString());
		verify(this.emitter, never()).frontendToolResult(any(PendingToolCall.class), anyString());
		assertThat(this.store.ledgerCounts(RUN_ID)).isEmpty();
	}

	@Test
	void otherConfirmFallbackStillEmitsVisibleToolResult() {
		when(this.gate.awaitDecision(eq(RUN_ID), any(PendingToolCall.class))).thenAnswer(invocation -> {
			PendingToolCall pending = invocation.getArgument(1);
			pending.setStatus(PendingToolCall.TIMEOUT);
			pending.setOutcome(ToolOutcome.TIMEOUT.wire());
			pending.setCode(ToolOutcome.CODE_CONFIRM_TIMEOUT);
			pending.setResultText("确认超时，本次未执行。");
			return pending;
		});

		this.manager.executeToolCalls(prompt(), response());

		verify(this.emitter, times(1)).toolResult(any(PendingToolCall.class), eq(false), eq("确认超时，本次未执行。"));
	}

	private Boolean isSystemRejected(PendingToolCall pending) {
		return ReflectionTestUtils.invokeMethod(this.manager, "isSystemRejectedWithoutUserFrames", pending);
	}

	private static PendingToolCall pending(String name, String code) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(CALL_ID);
		pending.setName(name);
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
		pending.setOutcome(ToolOutcome.REJECTED.wire());
		pending.setCode(code);
		pending.setTranscriptSegmentRequired(false);
		return pending;
	}

	private static Prompt prompt() {
		ToolCallingChatOptions options = ToolCallingChatOptions.builder()
			.toolContext(Map.of("runId", RUN_ID))
			.build();
		return new Prompt(List.of(new UserMessage("hi")), options);
	}

	private static ChatResponse response() {
		AssistantMessage assistant = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function", TOOL_NAME, "{}")))
			.build();
		return new ChatResponse(List.of(new Generation(assistant)));
	}

	private static List<org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse> responses(
		ToolExecutionResult result) {
		List<org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse> out = new ArrayList<>();
		for (var message : result.conversationHistory()) {
			if (message instanceof org.springframework.ai.chat.messages.ToolResponseMessage toolMessage) {
				out.addAll(toolMessage.getResponses());
			}
		}
		return out;
	}

}
