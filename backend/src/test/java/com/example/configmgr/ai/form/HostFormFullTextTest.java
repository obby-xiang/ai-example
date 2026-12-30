package com.example.configmgr.ai.form;

import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CorrectionPrefixes;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.mockito.InOrder;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HostFormFullTextTest {

	private static final String RUN_ID = "run-host-full-text";

	@Test
	void formArgumentsAndParseJsonKeepExactJsonShapeAndWhitespaceSemantics() {
		RunStore store = mock(RunStore.class);
		TestHostForm form = new TestHostForm(store, mock(RunRegistry.class), mock(ConfirmGate.class),
				new MessageJsonCodec());
		Map<String, Object> option = new LinkedHashMap<>();
		option.put("value", "A");
		option.put("label", "配置项 A");
		Map<String, Object> field = new LinkedHashMap<>();
		field.put("key", "defCodes");
		field.put("label", "配置项");
		field.put("type", "multi_select");
		field.put("required", true);
		field.put("options", List.of(option));
		Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("purpose", "SELECT_DEFINITIONS");
		schema.put("title", "选择配置项");
		schema.put("fields", List.of(field));

		Optional<String> arguments = form.arguments(schema);

		assertThat(arguments).isPresent();
		assertThat(arguments.get()).isEqualTo("{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\",\"title\":\"选择配置项\","
				+ "\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\",\"type\":\"multi_select\","
				+ "\"required\":true,\"options\":[{\"value\":\"A\",\"label\":\"配置项 A\"}]}]}}");
		JsonNode parsed = form.parsed(arguments.get());
		assertThat(parsed).isNotNull();
		assertThat(parsed.path("form").path("purpose").asText()).isEqualTo("SELECT_DEFINITIONS");
		assertThat(parsed.path("form").path("fields").get(0).path("options").get(0).path("label").asText())
				.isEqualTo("配置项 A");
		JsonNode whitespace = form.parsed("{\"form\":{\"title\":\" 保留 \"}}");
		assertThat(whitespace).isNotNull();
		assertThat(whitespace.path("form").path("title").asText()).isEqualTo(" 保留 ");
		assertThat(form.parsed("   ")).isNull();
		assertThat(form.parsed("{bad")).isNull();
	}

	@Test
	void secondHostParkUsesCurrentFullTextAndKeepsToolPairs() {
		RunStore store = mock(RunStore.class);
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setContext(AiContext.of("export", "EXPORT", null, null,
				Map.of("exportCorrectionPrefix", "P")).toMap());
		when(store.get(RUN_ID)).thenReturn(snapshot);
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.transcriptFullText()).thenReturn("P+A", "P+A+B");
		RunRegistry registry = mock(RunRegistry.class);
		when(registry.of(RUN_ID)).thenReturn(emitter);
		MessageJsonCodec codec = new MessageJsonCodec();
		List<Message> history = List.of(
				AssistantMessage.builder().content("A")
					.toolCalls(List.of(new AssistantMessage.ToolCall("create-1", "function", AiToolNames.CREATE_TASK, "{}")))
					.build(),
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("create-1", AiToolNames.CREATE_TASK, "waiting")))
					.build());
		snapshot.setMessageJson(codec.serializeAll(history));
		doAnswer(invocation -> {
			CorrectionPrefixes.recordParkedFullText(snapshot, invocation.getArgument(2));
			snapshot.setMessageJson(codec.serializeAll(invocation.getArgument(4)));
			return null;
		}).when(store).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), eq(codec), any());
		TestHostForm form = new TestHostForm(store, registry, mock(ConfirmGate.class), codec);

		assertThat(form.park(history, pending("call-1"))).isTrue();
		assertThat(form.park(history, pending("call-2"))).isTrue();

		assertThat(CorrectionPrefixes.parkedFullText(snapshot)).isEqualTo("P+A+B");
		List<Message> persisted = codec.deserializeAll(snapshot.getMessageJson());
		AssistantMessage assistant = (AssistantMessage) persisted.get(0);
		ToolResponseMessage response = (ToolResponseMessage) persisted.get(1);
		assertThat(assistant.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly("create-1");
		assertThat(response.getResponses()).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("create-1");
	}

	/** 快照里的 assistantMetadata 为 null（或没有快照）时仍能正常挂起，并写入 toolCallStates。 */
	@Test
	void nullAssistantMetadataStillWritesToolCallStates() {
		RunStore store = mock(RunStore.class);
		RunSnapshot snapshot = new RunSnapshot();
		when(store.get(RUN_ID)).thenReturn(snapshot);
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.transcriptFullText()).thenReturn("正文");
		RunRegistry registry = mock(RunRegistry.class);
		when(registry.of(RUN_ID)).thenReturn(emitter);
		MessageJsonCodec codec = new MessageJsonCodec();
		List<List<Message>> persisted = new ArrayList<>();
		doAnswer(invocation -> {
			persisted.add(invocation.getArgument(4));
			return null;
		}).when(store).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), eq(codec), any());
		TestHostForm form = new TestHostForm(store, registry, mock(ConfirmGate.class), codec);

		assertThat(form.park(List.of(new UserMessage("问")), pending("call-1"))).isTrue();

		AssistantMessage assistant = (AssistantMessage) persisted.get(0).get(1);
		assertThat(assistant.getMetadata()).containsKey("toolCallStates");
	}

	@Test
	void parkFlushesReasoningTailBeforeFullTextAndSave() {
		RunStore store = mock(RunStore.class);
		RunSnapshot snapshot = new RunSnapshot();
		when(store.get(RUN_ID)).thenReturn(snapshot);
		SseChatEmitter emitter = mock(SseChatEmitter.class);
		when(emitter.transcriptFullText()).thenReturn("正文");
		RunRegistry registry = mock(RunRegistry.class);
		when(registry.of(RUN_ID)).thenReturn(emitter);
		MessageJsonCodec codec = new MessageJsonCodec();
		doAnswer(invocation -> null).when(store).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(),
				eq(codec), any());
		TestHostForm form = new TestHostForm(store, registry, mock(ConfirmGate.class), codec);

		assertThat(form.park(List.of(new UserMessage("问")), pending("call-1"))).isTrue();

		InOrder order = inOrder(emitter, store);
		order.verify(emitter).flushReasoningTail();
		order.verify(emitter).transcriptFullText();
		order.verify(store).saveSuspended(eq(RUN_ID), any(), any(), anyList(), anyList(), eq(codec), any());
	}

	@Test
	void strictReadFailureDoesNotReissue() {
		RunStore failingStore = mock(RunStore.class);
		when(failingStore.pendings(RUN_ID)).thenThrow(new AiStateUnavailableException("redis down"));
		TestHostForm failingForm = new TestHostForm(failingStore, mock(RunRegistry.class), mock(ConfirmGate.class),
				new MessageJsonCodec());

		assertThat(failingForm.issued(RUN_ID, "call-1")).isTrue();
		verify(failingStore, never()).pendingsLenient(RUN_ID);

		RunStore emptyStore = mock(RunStore.class);
		when(emptyStore.pendings(RUN_ID)).thenReturn(List.of());
		TestHostForm emptyForm = new TestHostForm(emptyStore, mock(RunRegistry.class), mock(ConfirmGate.class),
				new MessageJsonCodec());

		assertThat(emptyForm.issued(RUN_ID, "call-1")).isFalse();
	}

	private static PendingToolCall pending(String id) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(id);
		pending.setName(AiToolNames.GENERATIVE_FORM);
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setArguments("{}");
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	private static final class TestHostForm extends HostForm {

		private TestHostForm(RunStore store, RunRegistry registry, ConfirmGate gate, MessageJsonCodec codec) {
			super(store, registry, gate, codec, new com.example.configmgr.ai.config.AiProperties());
		}

		private boolean park(List<Message> history, PendingToolCall pending) {
			this.properties.getPark().setEnabled(true);
			return shouldParkAll(RUN_ID, history, List.of(pending));
		}

		private boolean issued(String runId, String toolCallId) {
			return hasIssued(runId, toolCallId);
		}

		private Optional<String> arguments(Map<String, Object> form) {
			return formArguments(form);
		}

		private JsonNode parsed(String json) {
			return parseJson(json);
		}
	}
}
