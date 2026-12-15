package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.fact.MessageFact;
import com.example.configmgr.ai.fact.PartFact;
import com.example.configmgr.ai.fact.TurnFact;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SuccessSnapshotToolPairingTest {

	private static final String RUN_ID = "run-success-tool-pairing";

	private static final String SESSION_ID = "session-success-tool-pairing";

	private final MessageJsonCodec codec = new MessageJsonCodec();

	@Test
	void successConvergencePreservesToolPairsAndFinalSegment() throws Exception {
		AssistantMessage form = assistant("gf-1", AiToolNames.GENERATIVE_FORM, "前缀");
		AssistantMessage create = assistant("create-1", AiToolNames.CREATE_TASK, "后缀");
		List<Message> original = List.of(new UserMessage("创建导出任务"), form,
				toolResponse("gf-1", AiToolNames.GENERATIVE_FORM, "rejected"), create,
				toolResponse("create-1", AiToolNames.CREATE_TASK, "waiting"));
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setCreatedAtMs(1L);
		snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
				Map.of(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前缀后缀")).toMap());
		RunStore store = mock(RunStore.class);
		when(store.get(RUN_ID)).thenReturn(snapshot);
		when(store.isWritePermitted(RUN_ID, "terminal snapshot/memory")).thenReturn(true);
		when(store.isWritePermitted(RUN_ID, "memory convergence")).thenReturn(true);
		// 轻装配替身显式建立健康写门：组合写门允许后，终态提交才可能成功并回写状态。
		when(store.isWritePermitted(eq(RUN_ID), nullable(ClaimToken.class), anyString())).thenReturn(true);
		when(store.isStatusSavedUnlessCancelled(any(RunSnapshot.class))).thenReturn(true);
		when(store.pendingsLenient(RUN_ID)).thenReturn(List.of(
				pending("gf-1", AiToolNames.GENERATIVE_FORM, ErrorCodes.FORM_SLOTS_ALREADY_KNOWN),
				pending("create-1", AiToolNames.CREATE_TASK, null)));
		when(store.ledger(RUN_ID)).thenReturn(List.of());
		ResilientChatService service = com.example.configmgr.ai.run.TestChatServices.create(mock(AiProviderRegistry.class), mock(ChatMemory.class),
				this.codec, store, mock(RunRegistry.class), mock(ToolRegistry.class), mock(ContextBuilder.class),
				mock(AiSessionService.class), new AiProperties(), mock(CancellationRegistry.class),
				mock(ToolActivityBeacon.class), null);
		TestChatServices.seedHistory(service, SESSION_ID, original);
		SpToolCallingManager.TurnTextCapture capture = new SpToolCallingManager.TurnTextCapture();
		capture.reset("终");
		java.lang.reflect.Constructor<?> constructor = Class.forName("com.example.configmgr.ai.run.ResilientChatService$Accumulator")
				.getDeclaredConstructor(String.class, SpToolCallingManager.TurnTextCapture.class);
		constructor.setAccessible(true);
		Object accumulator = constructor.newInstance(RUN_ID, capture);

		Object persistence = ReflectionTestUtils.invokeMethod(service, "persistSuccessSnapshot", RUN_ID, SESSION_ID,
				accumulator, 1, null, null, null, "", false, "终", "", "终", snapshot);
		@SuppressWarnings("unchecked")
		List<Message> history = (List<Message>) ReflectionTestUtils.invokeMethod(persistence, "history");
		ReflectionTestUtils.invokeMethod(service, "convergeMemory", RUN_ID, SESSION_ID, history);

		List<Message> messages = history.stream()
				.filter(message -> message.getMessageType() != MessageType.SYSTEM).toList();
		assertThat(messages).hasSize(6);
		List<String> projectedCallIds = messages.stream().filter(AssistantMessage.class::isInstance)
				.map(AssistantMessage.class::cast).flatMap(message -> message.getToolCalls().stream())
				.map(AssistantMessage.ToolCall::id).toList();
		List<String> projectedResponseIds = messages.stream().filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast).flatMap(message -> message.getResponses().stream())
				.map(ToolResponseMessage.ToolResponse::id).toList();
		assertThat(projectedCallIds).hasSize(2).containsExactlyElementsOf(projectedResponseIds);
		assertThat(((AssistantMessage) messages.get(5)).getText()).isEqualTo("终");

		List<TurnFact> turns = TestChatServices.factsOf(service).turns(SESSION_ID);
		assertThat(turns).as("seed 历史 + 本轮成功收敛").hasSize(2);
		TurnFact success = turns.getLast();
		assertThat(success.messages()).extracting(MessageFact::role)
				.as("assistant(tool_call) 与对应 tool_result 必须相邻").containsExactly(
						"user", "assistant", "tool", "assistant", "tool", "assistant");
		assertThat(partIds(success, "tool_call")).containsExactly(RUN_ID + ":m2:tool:1", RUN_ID + ":m3:tool:1");
		assertThat(partIds(success, "tool_result")).containsExactly(RUN_ID + ":m2:tool:1", RUN_ID + ":m3:tool:1");
		assertThat(partTexts(success)).contains("创建导出任务", "前缀", "后缀", "终");
	}

	private static List<String> partIds(TurnFact turn, String kind) {
		return turn.messages().stream()
				.flatMap(message -> message.parts().stream())
				.filter(part -> kind.equals(part.kind()))
				.map(PartFact::partId)
				.toList();
	}

	private static List<String> partTexts(TurnFact turn) {
		return turn.messages().stream()
				.flatMap(message -> message.parts().stream())
				.filter(part -> "text".equals(part.kind()))
				.map(PartFact::payload)
				.toList();
	}

	private static AssistantMessage assistant(String id, String name, String text) {
		return AssistantMessage.builder().content(text)
				.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, "{}")))
				.build();
	}

	private static ToolResponseMessage toolResponse(String id, String name, String text) {
		return ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse(id, name, text)))
				.build();
	}

	private static PendingToolCall pending(String id, String name, String code) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setName(name);
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setCode(code);
		pending.setStatus(PendingToolCall.REJECTED_ARGUMENTS);
		return pending;
	}

}
