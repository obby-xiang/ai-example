package org.springframework.ai.openai;

import com.example.configmgr.ai.memory.ReasoningOrigin;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.retry.support.RetryTemplate;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Task 2 推理回放契约：回放只由同源（ReasoningOrigin）与实际非空白 reasoningContent 决定；
 * 空白/缺失/任意 thinking extraBody 都不会触发本地失败，也不会改写 extraBody。
 */
class ReasoningReplayContractTest {

	private static final String REASONING = "同源非空白思考正文";

	@Test
	void blankOrAbsentReasoningWithToolsNeverThrowsForAnyExtraBody() {
		List<Map<String, Object>> extraBodies = extraBodyVariants();
		for (Map<String, Object> extraBody : extraBodies) {
			for (Map<String, Object> metadataVariant : blankMetadataVariants()) {
				OpenAiApi api = mock(OpenAiApi.class);
				ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
				when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
				List<Message> history = List.of(new UserMessage("开始"),
						AssistantMessage.builder().content("旧答案").properties(metadataVariant).build(),
						new UserMessage("继续"));

				Throwable error = catchThrowable(() -> modelWithCurrentProvider(api, 7L, extraBody)
					.stream(new Prompt(history, optionsWithTools("model-a", extraBody)))
					.collectList()
					.block());

				assertThat(error).as("空白/缺失 reasoning 不得触发本地失败 extraBody=%s metadata=%s", extraBody,
						metadataVariant).isNull();
				verify(api).chatCompletionStream(captor.capture(), any());
				assertThat(onlyAssistant(captor.getValue()).reasoningContent())
					.as("空白/缺失 reasoning 不得被回放或伪造").isNull();
			}
		}
	}

	@Test
	void nonblankSameOriginReasoningIsReplayedWithMissingExtraBody() {
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));

		modelWithCurrentProvider(api, 7L, null)
			.stream(new Prompt(List.of(new UserMessage("继续"), sameOriginAssistant("model-a")),
					optionsWithTools("model-a", null)))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent()).isEqualTo(REASONING);
	}

	@Test
	void nonblankSameOriginReasoningIsReplayedForAnyThinkingValueAndExtraBodyStaysOpaque() {
		for (Map<String, Object> extraBody : extraBodyVariants()) {
			OpenAiApi api = mock(OpenAiApi.class);
			ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
			when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));

			modelWithCurrentProvider(api, 7L, extraBody)
				.stream(new Prompt(List.of(new UserMessage("继续"), sameOriginAssistant("model-a")),
						optionsWithTools("model-a", extraBody)))
				.collectList()
				.block();

			verify(api).chatCompletionStream(captor.capture(), any());
			assertThat(onlyAssistant(captor.getValue()).reasoningContent())
				.as("thinking 值不得影响同源非空白 reasoning 回放 extraBody=%s", extraBody).isEqualTo(REASONING);
			if (extraBody == null) {
				assertThat(captor.getValue().extraBody()).as("缺少 extraBody 时不得凭空注入 thinking")
					.satisfiesAnyOf(value -> assertThat(value).isNull(),
							value -> assertThat(value).doesNotContainKey("thinking"));
			} else {
				assertThat(captor.getValue().extraBody()).as("requestExtraBody 必须保持不透明原值")
					.containsEntry("thinking", extraBody.get("thinking"));
			}
		}
	}

	@Test
	void crossOriginOrModelReasoningIsNeverReplayedForAnyExtraBody() {
		for (Map<String, Object> extraBody : extraBodyVariants()) {
			OpenAiApi api = mock(OpenAiApi.class);
			ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
			when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
			List<Message> history = List.of(new UserMessage("继续"), sameOriginAssistant("model-a"),
					ToolResponseMessage.builder()
						.responses(List.of(new ToolResponseMessage.ToolResponse("call-x", "t", "ok")))
						.build());

			Throwable error = catchThrowable(() -> modelWithCurrentProvider(api, 8L, extraBody)
				.stream(new Prompt(history, optionsWithTools("model-b", extraBody)))
				.collectList()
				.block());

			assertThat(error).as("跨源不回放且不因缺失/空白失败 extraBody=%s", extraBody).isNull();
			verify(api).chatCompletionStream(captor.capture(), any());
			assertThat(onlyAssistant(captor.getValue()).reasoningContent()).as("跨 provider/model 不得回放").isNull();
		}
	}

	private static List<Map<String, Object>> extraBodyVariants() {
		List<Map<String, Object>> variants = new ArrayList<>();
		variants.add(null);
		variants.add(Map.of("thinking", Map.of("type", "disabled")));
		variants.add(Map.of("thinking", Map.of("type", "enabled")));
		variants.add(Map.of("thinking", Map.of("type", "arbitrary-provider-mode")));
		variants.add(Map.of("thinking", "opaque-string"));
		variants.add(Map.of("thinking", Map.of("budget_tokens", 1024)));
		return variants;
	}

	private static List<Map<String, Object>> blankMetadataVariants() {
		List<Map<String, Object>> variants = new ArrayList<>();
		variants.add(originMetadata(Map.of("reasoningContent", "")));
		variants.add(originMetadata(Map.of("reasoningContent", "   ")));
		Map<String, Object> nullValue = new LinkedHashMap<>();
		nullValue.put("reasoningContent", null);
		variants.add(originMetadata(nullValue));
		variants.add(originMetadata(Map.of()));
		return variants;
	}

	private static Map<String, Object> originMetadata(Map<String, Object> extras) {
		Map<String, Object> metadata = new LinkedHashMap<>(extras);
		metadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		metadata.put(ReasoningOrigin.KEY_MODEL_ID, "model-a");
		return metadata;
	}

	private static AssistantMessage sameOriginAssistant(String modelId) {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", REASONING);
		metadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		metadata.put(ReasoningOrigin.KEY_MODEL_ID, modelId);
		return AssistantMessage.builder()
			.content("旧答案")
			.properties(metadata)
			.build();
	}

	private static OpenAiChatOptions optionsWithTools(String modelId, Map<String, Object> extraBody) {
		OpenAiChatOptions.Builder builder = OpenAiChatOptions.builder()
			.model(modelId)
			.toolCallbacks(List.of(toolCallback()));
		if (extraBody != null) {
			builder.extraBody(extraBody);
		}
		return builder.build();
	}

	private static ReasoningAwareOpenAiChatModel modelWithCurrentProvider(OpenAiApi api, Long providerId,
			Map<String, Object> extraBody) {
		OpenAiChatOptions.Builder builder = OpenAiChatOptions.builder()
			.model(providerId == 7L ? "model-a" : "model-b")
			.toolCallbacks(List.of(toolCallback()));
		if (extraBody != null) {
			builder.extraBody(extraBody);
		}
		return new ReasoningAwareOpenAiChatModel(api, builder.build(), toolManager(),
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, providerId);
	}

	private static ToolCallingManager toolManager() {
		ToolCallingManager manager = mock(ToolCallingManager.class);
		when(manager.resolveToolDefinitions(any())).thenReturn(List.of(toolCallback().getToolDefinition()));
		return manager;
	}

	private static ChatCompletionMessage onlyAssistant(ChatCompletionRequest request) {
		return request.messages()
			.stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.findFirst()
			.orElseThrow(() -> new AssertionError("请求体里没有 assistant 消息"));
	}

	private static ToolCallback toolCallback() {
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return ToolDefinition.builder().name("t").description("d").inputSchema("{}").build();
			}

			@Override
			public String call(String toolInput) {
				return "ok";
			}
		};
	}

	private static ChatCompletionChunk doneChunk() {
		OpenAiApi.ChatCompletionMessage delta = new OpenAiApi.ChatCompletionMessage("好",
				OpenAiApi.ChatCompletionMessage.Role.ASSISTANT, null, null, null, null, null, null, null);
		OpenAiApi.ChatCompletionChunk.ChunkChoice choice = new OpenAiApi.ChatCompletionChunk.ChunkChoice(
				OpenAiApi.ChatCompletionFinishReason.STOP, 0, delta, null);
		return new ChatCompletionChunk("cmpl-1", List.of(choice), 1750000000L, "model-a", null, null,
				"chat.completion.chunk", null);
	}
}
