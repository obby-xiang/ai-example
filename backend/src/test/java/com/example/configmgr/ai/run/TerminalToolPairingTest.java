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
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TerminalToolPairingTest {

	private static final String RUN_ID = "run-tool-pairing";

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
	void failureHistoryFillsMissingResponseBeforeAppendingFailureAssistant() {
		ResilientChatService service = service();
		List<Message> history = List.of(new UserMessage("导出这个定义"), assistantWithCalls(CALL_A, CALL_B),
				responsesRow(CALL_B));
		RunSnapshot snapshot = snapshot(history,
				pending(CALL_A), pending(CALL_B));

		List<Message> result = service.failureHistory(snapshot, "半截正文", "", "AI_UPSTREAM_TIMEOUT", "上游超时");

		assertThat(result).hasSize(history.size() + 2);
		assertThat(result.get(result.size() - 2)).as("先补 response").isInstanceOf(ToolResponseMessage.class);
		assertThat(responseIds(result.get(result.size() - 2))).containsExactly(CALL_A);
		Message failed = result.getLast();
		assertThat(failed).isInstanceOf(AssistantMessage.class);
		assertThat(((AssistantMessage) failed).getText()).isEqualTo("半截正文");
		assertThat(((AssistantMessage) failed).getMetadata()).containsEntry(TranscriptEntries.ERROR_CODE_KEY,
				"AI_UPSTREAM_TIMEOUT");
		assertThat(countResponseOccurrences(result, CALL_B)).as("已有响应不得重复").isEqualTo(1);
		assertThat(countResponseOccurrences(result, CALL_A)).isEqualTo(1);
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
		List<Message> history = List.of(new UserMessage("导出这个定义"), parked);
		RunSnapshot snapshot = snapshot(history, pending(CALL_A));

		List<Message> result = service.failureHistory(snapshot, "", "", "AI_UPSTREAM_TIMEOUT", "上游超时");

		assertThat(result).as("无新正文：原地更新既有 assistant，不追加新 assistant").hasSize(3);
		assertThat(countAssistantMessages(result)).isEqualTo(1);
		Message updated = result.get(1);
		assertThat(updated).isInstanceOf(AssistantMessage.class);
		assertThat(((AssistantMessage) updated).getText()).isEqualTo("已有正文");
		assertThat(((AssistantMessage) updated).getMetadata()).containsEntry(TranscriptEntries.ERROR_CODE_KEY,
				"AI_UPSTREAM_TIMEOUT");
		assertThat(callIds(updated)).containsExactly(CALL_A);
		assertThat(result.get(2)).as("补的 response 紧跟在被更新的 assistant 之后").isInstanceOf(ToolResponseMessage.class);
		assertThat(responseIds(result.get(2))).containsExactly(CALL_A);
		assertThat(countResponseOccurrences(result, CALL_A)).isEqualTo(1);
	}

	@Test
	void failureHistoryCarriesStructuredJobStatusForSettledCheckJobStatus() throws Exception {
		ResilientChatService service = service();
		PendingToolCall check = pending(CALL_A);
		check.setName("check_job_status");
		check.setArguments("{\"jobId\":41}");
		check.setStatus(PendingToolCall.EXECUTED);
		check.setExecuted(true);
		check.setOutcome(ToolOutcome.OK.wire());
		check.setResultText("作业 #41 [EXPORT] 状态:RUNNING 进度:1/4 错误:0");
		com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readerForUpdating(check)
			.readValue("{\"jobStatus\":\"FAILED\"}");
		List<Message> history = List.of(new UserMessage("查询作业进度"), assistantWithCalls(CALL_A));
		RunSnapshot snapshot = snapshot(history, check);

		List<Message> result = service.failureHistory(snapshot, "", "", "AI_UPSTREAM_TIMEOUT", "上游超时");

		ToolResponseMessage paired = result.stream()
			.filter(ToolResponseMessage.class::isInstance)
			.map(ToolResponseMessage.class::cast)
			.findFirst()
			.orElseThrow(() -> new AssertionError("历史缺少工具响应配对"));
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(paired.getResponses().getFirst().responseData());
		assertThat(envelope.message()).isEqualTo("作业 #41 [EXPORT] 状态:RUNNING 进度:1/4 错误:0");
		assertThat(envelope.target()).containsEntry("jobId", "41").containsEntry("jobStatus", "FAILED");
	}

	@Test
	void failureHistoryCarriesSettledStartLaunchFinalFactWithoutLosingTarget() {
		ResilientChatService service = service();
		String message = "经用户确认，导出作业已创建（作业 #501），启动返回时状态：RUNNING。";
		PendingToolCall launch = pending(CALL_A);
		launch.setName("start_export");
		launch.setArguments("{\"taskId\":\"7\"}");
		launch.setStatus(PendingToolCall.EXECUTED);
		launch.setExecuted(true);
		launch.setOutcome(ToolOutcome.OK.wire());
		launch.setResultText(message);
		launch.setCreatedTaskId(7L);
		launch.setCreatedJobId(501L);
		launch.setJobStatus("RUNNING");
		Map<String, Object> target = new java.util.LinkedHashMap<>();
		target.put("taskId", "7");
		target.put("jobId", "501");
		target.put("defCodes", List.of("MERP_HTAX_SS_140"));
		target.put("configSummary", "MERP_HTAX_SS_140（配置甲）");
		target.put("conditions", Map.of("fields", List.of()));
		target.put("conditionSummary", "不筛选（全部数据）");
		launch.setPreflight(Map.of("finalFact", Map.of("target", target, "message", message)));
		when(this.store.pending(RUN_ID, CALL_A)).thenReturn(launch);
		List<Message> history = List.of(new UserMessage("请启动导出"), assistantWithCalls(CALL_A));
		RunSnapshot snapshot = snapshot(history, launch);

		List<Message> result = service.failureHistory(snapshot, "", "", "AI_UPSTREAM_TIMEOUT", "上游超时");

		ToolResponseMessage paired = result.stream()
				.filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast)
				.findFirst()
				.orElseThrow(() -> new AssertionError("历史缺少工具响应配对"));
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(paired.getResponses().getFirst().responseData());
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.OK.wire());
		assertThat(envelope.message()).isEqualTo(message);
		assertThat(envelope.target()).containsEntry("taskId", "7")
				.containsEntry("jobId", "501")
				.containsEntry("conditionSummary", "不筛选（全部数据）")
				.containsEntry("status", "RUNNING");
	}

	@Test
	void cancelledRoundPreservesSettledUnknownHostLaunchWithoutJobId() {
		ResilientChatService service = service();
		PendingToolCall unknown = pending(CALL_A);
		unknown.setName("start_export");
		unknown.setArguments("{\"taskId\":\"7\"}");
		unknown.setStatus(PendingToolCall.EXECUTED);
		unknown.setExecuted(true);
		unknown.setOutcome(ToolOutcome.UNKNOWN.wire());
		unknown.setCode(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		unknown.setResultText("导出启动未返回可识别的作业，是否已创建尚不确定。");
		when(this.store.pending(RUN_ID, CALL_A)).thenReturn(unknown);
		List<Message> history = List.of(new UserMessage("请启动导出"), assistantWithCalls(CALL_A));
		RunSnapshot snapshot = snapshot(history, unknown);

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "", "");

		ToolResponseMessage responses = out.stream()
				.filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast)
				.findFirst()
				.orElseThrow(() -> new AssertionError("历史缺少工具响应配对"));
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(responses.getResponses().getFirst().responseData());
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.UNKNOWN.wire());
		assertThat(envelope.code()).isEqualTo(ToolOutcome.CODE_TOOL_RESULT_MISSING);
		assertThat(envelope.message()).isEqualTo("导出启动未返回可识别的作业，是否已创建尚不确定。");
		assertThat(envelope.target()).containsEntry("taskId", "7").doesNotContainKey("jobId");
	}

	@Test
	void cancelledRoundStillUsesCancelledFamilyForUnsettledHostLaunch() {
		ResilientChatService service = service();
		PendingToolCall approved = pending(CALL_A);
		approved.setName("start_export");
		approved.setArguments("{\"taskId\":\"7\"}");
		approved.setStatus(PendingToolCall.APPROVED);
		List<Message> history = List.of(new UserMessage("请启动导出"), assistantWithCalls(CALL_A));
		RunSnapshot snapshot = snapshot(history, approved);

		List<Message> out = cancelled(service, new ArrayList<>(history), snapshot, "", "");

		ToolResponseMessage responses = out.stream()
				.filter(ToolResponseMessage.class::isInstance)
				.map(ToolResponseMessage.class::cast)
				.findFirst()
				.orElseThrow(() -> new AssertionError("历史缺少工具响应配对"));
		ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(responses.getResponses().getFirst().responseData());
		assertThat(envelope.outcome()).isEqualTo(ToolOutcome.CANCELLED.wire());
		assertThat(envelope.code()).isEqualTo(ToolOutcome.CODE_RUN_CANCELLED);
	}

	private ResilientChatService service() {
		return new ResilientChatService(mock(AiProviderRegistry.class), mock(ChatMemory.class), this.codec, this.store,
				mock(RunRegistry.class), mock(ToolRegistry.class), mock(ContextBuilder.class),
				mock(AiSessionService.class), mock(AiProperties.class), mock(CancellationRegistry.class),
				mock(ToolActivityBeacon.class), mock(ScheduledExecutorService.class));
	}

	private RunSnapshot snapshot(List<Message> history, PendingToolCall... inFlight) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setMessageJson(this.codec.serializeAll(history));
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
