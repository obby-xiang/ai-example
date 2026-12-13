package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TerminalToolPairingTest {

	private static final String RUN_ID = "run-tool-pairing";

	private static final String SESSION_ID = "session-tool-pairing";

	private static final String CALL_A = "call-a";

	private static final String CALL_B = "call-b";

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = mock(RunStore.class);

	@Test
	void cancelledRoundFillsResponseForCallAlreadyInHistoryWithoutExtraCall() {
		ResilientChatService service = service();
		List<Message> history = List.of(new UserMessage("导出这个定义"), assistantWithCalls(CALL_A));
		RunSnapshot snapshot = snapshot(history, pending(CALL_A));

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "", "");

		assertThat(out).as("call 已在历史、response 缺失：只补 response，不造 air 气泡").hasSize(1);
		assertThat(out.getFirst()).isInstanceOf(ToolResponseMessage.class);
		assertThat(responseIds(out.getFirst())).containsExactly(CALL_A);
		assertThat(countCallOccurrences(history, out, CALL_A)).as("不得重复造 assistant 调用").isEqualTo(1);
	}

	@Test
	void cancelledRoundAppendsResponseImmediatelyAfterNewCallAssistant() {
		ResilientChatService service = service();
		List<Message> history = List.of(new UserMessage("导出这个定义"));
		RunSnapshot snapshot = snapshot(history, pending(CALL_A));

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "", "");

		assertThat(out).hasSize(2);
		assertThat(out.getFirst()).isInstanceOf(AssistantMessage.class);
		assertThat(callIds(out.getFirst())).containsExactly(CALL_A);
		assertThat(out.get(1)).isInstanceOf(ToolResponseMessage.class);
		assertThat(responseIds(out.get(1))).containsExactly(CALL_A);
	}

	@Test
	void cancelledRoundSkipsWhenCallAndResponseBothExist() {
		ResilientChatService service = service();
		List<Message> history = List.of(new UserMessage("导出这个定义"), assistantWithCalls(CALL_A),
				responsesRow(CALL_A));
		RunSnapshot snapshot = snapshot(history, pending(CALL_A));

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "", "");

		assertThat(out).as("调用与响应都已落历史：不重复追加任何消息").isEmpty();
	}

	@Test
	void cancelledRoundPutsResponseBeforeStoppedAssistantWhenOnlyResponseIsFilled() {
		ResilientChatService service = service();
		List<Message> history = List.of(new UserMessage("导出这个定义"), assistantWithCalls(CALL_A));
		RunSnapshot snapshot = snapshot(history, pending(CALL_A));

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "半截正文", "想一下");

		assertThat(out).hasSize(2);
		assertThat(out.getFirst()).as("已有调用的响应必须紧跟在它的 assistant 之后").isInstanceOf(ToolResponseMessage.class);
		assertThat(responseIds(out.getFirst())).containsExactly(CALL_A);
		assertThat(out.get(1)).isInstanceOf(AssistantMessage.class);
		assertThat(((AssistantMessage) out.get(1)).getText()).isEqualTo("半截正文");
		assertThat(((AssistantMessage) out.get(1)).hasToolCalls()).isFalse();
	}

	@Test
	void cancelledRoundPairsMixedExistingAndNewCallsWithoutDanglingPair() {
		ResilientChatService service = service();
		List<Message> history = List.of(new UserMessage("导出这个定义"), assistantWithCalls(CALL_A));
		RunSnapshot snapshot = snapshot(history, pending(CALL_A), pending(CALL_B));

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "收尾正文", "");

		List<Message> combined = new ArrayList<>(history);
		combined.addAll(out);
		assertThat(out).hasSize(3);
		assertEveryToolCallIsPairedImmediately(combined);
		assertThat(countCallOccurrences(history, out, CALL_A)).isEqualTo(1);
		assertThat(countCallOccurrences(history, out, CALL_B)).isEqualTo(1);
		assertThat(countResponseOccurrences(combined, CALL_A)).isEqualTo(1);
		assertThat(countResponseOccurrences(combined, CALL_B)).isEqualTo(1);
	}

	@Test
	void failureHistoryDoesNotFabricateMissingResponseBeforeFailureAssistant() {
		ResilientChatService service = service();
		List<Message> history = List.of(new UserMessage("导出这个定义"), assistantWithCalls(CALL_A, CALL_B),
				responsesRow(CALL_B));
		RunSnapshot snapshot = snapshot(history,
				pending(CALL_A), pending(CALL_B));
		TestChatServices.seedHistory(service, SESSION_ID, history);

		List<Message> result = service.failureHistory(snapshot, "半截正文", "", "AI_UPSTREAM_TIMEOUT", "上游超时");

		List<Message> conversation = withoutSystem(result);
		assertThat(conversation).as("B1 投影丢弃无响应的 call-a：失败终态不伪造它的响应，只追加失败 assistant")
				.hasSize(history.size() + 1);
		Message failed = conversation.getLast();
		assertThat(failed).isInstanceOf(AssistantMessage.class);
		assertThat(((AssistantMessage) failed).getText()).isEqualTo("半截正文");
		assertThat(((AssistantMessage) failed).hasToolCalls()).isFalse();
		assertThat(((AssistantMessage) failed).getMetadata()).containsEntry(TranscriptEntries.ERROR_CODE_KEY,
				"AI_UPSTREAM_TIMEOUT");
		assertThat(countResponseOccurrences(result, CALL_B)).as("已有响应不得重复").isEqualTo(1);
		assertThat(countResponseOccurrences(result, CALL_A)).as("历史里缺失的响应不得被伪造").isZero();
		assertEveryToolCallIsPairedImmediately(conversation);
	}

	@Test
	void cancelledRoundPreservesSettledOutcomeAndUsesCancelledOnlyForUnsettledPending() {
		ResilientChatService service = service();
		PendingToolCall settled = pending(CALL_A);
		settled.setStatus(PendingToolCall.EXECUTED);
		settled.setExecuted(true);
		settled.setOutcome(ToolOutcome.FAILED.wire());
		settled.setCode(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
		settled.setResultText("执行失败：目标定义不存在");
		when(this.store.pending(RUN_ID, CALL_A)).thenReturn(settled);
		List<Message> history = List.of(new UserMessage("导出这个定义"), assistantWithCalls(CALL_A, CALL_B));
		RunSnapshot snapshot = snapshot(history, pending(CALL_A), pending(CALL_B));

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "", "");

		List<ToolResponseMessage.ToolResponse> responses = allResponses(out);
		assertThat(responses).hasSize(2);
		ToolResultEnvelope settledEnvelope = ToolResultEnvelope.fromJson(responses.getFirst().responseData());
		assertThat(settledEnvelope.outcome()).as("已结算的真实失败结局不得被改写成取消")
				.isEqualTo(ToolOutcome.FAILED.wire());
		assertThat(settledEnvelope.code()).isEqualTo(ToolOutcome.CODE_TOOL_EXECUTION_FAILED);
		ToolResultEnvelope pendingEnvelope = ToolResultEnvelope.fromJson(responses.get(1).responseData());
		assertThat(pendingEnvelope.outcome()).as("未结算且未执行的 pending 用取消家族表示未继续执行")
				.isEqualTo(ToolOutcome.CANCELLED.wire());
		assertThat(pendingEnvelope.code()).isEqualTo(ToolOutcome.CODE_RUN_CANCELLED);
	}

	@Test
	void failureHistoryUpdatesExistingAssistantInPlaceWithoutNewSegment() {
		ResilientChatService service = service();
		AssistantMessage parked = AssistantMessage.builder().content("已有正文")
				.toolCalls(List.of(new AssistantMessage.ToolCall(CALL_A, "function", "list_task_defs", "{}"))).build();
		List<Message> history = List.of(new UserMessage("导出这个定义"), parked, responsesRow(CALL_A));
		RunSnapshot snapshot = snapshot(history, pending(CALL_A));
		TestChatServices.seedHistory(service, SESSION_ID, history);

		List<Message> result = service.failureHistory(snapshot, "", "", "AI_UPSTREAM_TIMEOUT", "上游超时");

		assertThat(result).as("无新正文：原地更新既有 assistant，不追加新 assistant").hasSize(history.size() + 1);
		assertThat(countAssistantMessages(result)).isEqualTo(1);
		Message updated = result.get(2);
		assertThat(updated).isInstanceOf(AssistantMessage.class);
		assertThat(((AssistantMessage) updated).getText()).isEqualTo("已有正文");
		assertThat(((AssistantMessage) updated).getMetadata()).containsEntry(TranscriptEntries.ERROR_CODE_KEY,
				"AI_UPSTREAM_TIMEOUT");
		assertThat(callIds(updated)).containsExactly(CALL_A);
		assertThat(result.get(3)).as("既有 response 紧跟在被更新的 assistant 之后").isInstanceOf(ToolResponseMessage.class);
		assertThat(responseIds(result.get(3))).containsExactly(CALL_A);
		assertThat(countResponseOccurrences(result, CALL_A)).isEqualTo(1);
	}

	private ResilientChatService service() {
		return com.example.configmgr.ai.run.TestChatServices.create(mock(AiProviderRegistry.class), mock(ChatMemory.class), this.codec, this.store,
				mock(RunRegistry.class), mock(ToolRegistry.class), mock(ContextBuilder.class),
				mock(AiSessionService.class), mock(AiProperties.class), mock(CancellationRegistry.class),
				mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));
	}

	private RunSnapshot snapshot(List<Message> history, PendingToolCall... inFlight) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(inFlight)));
		return snapshot;
	}

	private static PendingToolCall pending(String toolCallId) {
		PendingToolCall item = new PendingToolCall();
		item.setToolCallId(toolCallId);
		item.setName("list_task_defs");
		item.setArguments("{}");
		return item;
	}

	private static AssistantMessage assistantWithCalls(String... toolCallIds) {
		List<AssistantMessage.ToolCall> calls = new ArrayList<>(toolCallIds.length);
		for (String id : toolCallIds) {
			calls.add(new AssistantMessage.ToolCall(id, "function", "list_task_defs", "{}"));
		}
		return AssistantMessage.builder().content("").toolCalls(calls).build();
	}

	private static ToolResponseMessage responsesRow(String... toolCallIds) {
		List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(toolCallIds.length);
		for (String id : toolCallIds) {
			responses.add(new ToolResponseMessage.ToolResponse(id, "list_task_defs", "{\"outcome\":\"ok\"}"));
		}
		return ToolResponseMessage.builder().responses(responses).build();
	}

	@SuppressWarnings("unchecked")
	private static List<Message> cancelled(ResilientChatService service, List<Message> history, RunSnapshot snapshot,
			String partial, String reasoning) {
		return ReflectionTestUtils.invokeMethod(service, "cancelledRoundMessages",
				new Object[] { history, snapshot, partial, reasoning, true });
	}

	private static List<String> responseIds(Message message) {
		return ((ToolResponseMessage) message).getResponses().stream()
				.map(ToolResponseMessage.ToolResponse::id).toList();
	}

	private static List<Message> withoutSystem(List<Message> messages) {
		return messages.stream()
				.filter(message -> message.getMessageType() != MessageType.SYSTEM)
				.toList();
	}

	private static List<ToolResponseMessage.ToolResponse> allResponses(List<Message> messages) {
		List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
		for (Message message : messages) {
			if (message instanceof ToolResponseMessage toolResponse) {
				responses.addAll(toolResponse.getResponses());
			}
		}
		return responses;
	}

	private static int countAssistantMessages(List<Message> messages) {
		int count = 0;
		for (Message message : messages) {
			if (message instanceof AssistantMessage) {
				count++;
			}
		}
		return count;
	}

	private static List<String> callIds(Message message) {
		return ((AssistantMessage) message).getToolCalls().stream().map(AssistantMessage.ToolCall::id).toList();
	}

	private static int countCallOccurrences(List<Message> history, List<Message> out, String toolCallId) {
		List<Message> combined = new ArrayList<>(history);
		combined.addAll(out);
		int count = 0;
		for (Message message : combined) {
			if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()
					&& callIds(assistant).contains(toolCallId)) {
				count++;
			}
		}
		return count;
	}

	private static int countResponseOccurrences(List<Message> messages, String toolCallId) {
		int count = 0;
		for (Message message : messages) {
			if (message instanceof ToolResponseMessage) {
				count += (int) responseIds(message).stream().filter(toolCallId::equals).count();
			}
		}
		return count;
	}

	private static void assertEveryToolCallIsPairedImmediately(List<Message> messages) {
		for (int i = 0; i < messages.size(); i++) {
			if (!(messages.get(i) instanceof AssistantMessage assistant) || !assistant.hasToolCalls()) {
				continue;
			}
			assertThat(messages.get(i + 1)).as("assistant(tool_calls) 之后必须紧跟工具响应")
					.isInstanceOf(ToolResponseMessage.class);
			assertThat(responseIds(messages.get(i + 1))).containsAll(callIds(assistant));
		}
	}
}
