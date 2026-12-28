package org.springframework.ai.openai;

import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.memory.ReasoningOrigin;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionChunk;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.retry.support.RetryTemplate;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>L-98 多轮回填链路</b>：记忆里落下的 {@code reasoningContent} 必须真的能回到下一轮请求体。
 *
 * <p>
 * 链路 = {@code ResilientChatService} 写 metadata → {@link MessageJsonCodec} 存 Redis →
 * 下一轮 {@code MessageChatMemoryAdvisor} 读回 → {@link ReasoningAwareOpenAiChatModel#createRequest}
 * 回填 {@code ChatCompletionMessage} 的第 9 组件 {@code reasoning_content}
 * （DeepSeek 带 tools 时不回填会 400）。
 *
 * <p>
 * 本用例取代"补丁类是死代码"的现状：先经<b>真实序列化器</b>往返（模拟 Redis 存取），
 * 再让<b>真实补丁模型</b>发出请求，断言抓到的请求体里带全文。
 *
 * <p>
 * 放在 {@code org.springframework.ai.openai} 包下：{@code createRequest} 是包私有的覆写点，
 * 同包才能在不反射的前提下打到"补丁类真的被走到"这一层。
 */
class ReasoningReplayRequestTest {

	private static final String REASONING = "先把问题拆开：1+1=2 是皮亚诺公理的自然推论。";

	@Test
	void memoryBackedReasoningIsReplayedIntoTheNextUpstreamRequest() {
		MessageJsonCodec codec = new MessageJsonCodec();
		// 模拟 Redis 里存下的历史：assistant 消息带 reasoningContent 元数据
		List<Message> history = codec.deserializeAll(codec.serializeAll(List.of(
				new UserMessage("1+1 为什么等于 2？"),
				AssistantMessage.builder()
					.content("答案是 2")
					.properties(Map.of("reasoningContent", REASONING,
						ReasoningOrigin.KEY_PROVIDER_ID, "7", ReasoningOrigin.KEY_MODEL_ID, "model-a"))
					.build())));

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").build(), mock(ToolCallingManager.class),
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		List<ChatCompletionMessage> sent = captor.getValue().messages();
		ChatCompletionMessage assistant = sent.stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.findFirst()
			.orElseThrow(() -> new AssertionError("请求体里没有 assistant 消息"));
		assertThat(assistant.reasoningContent())
			.as("下一轮请求必须回填 reasoning_content（否则 DeepSeek 带 tools 会 400）")
			.isEqualTo(REASONING);
		assertThat(assistant.content()).isEqualTo("答案是 2");
	}

	@Test
	void assistantWithoutReasoningKeepsTheFieldNull() {
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("deepseek-flash").build(), mock(ToolCallingManager.class),
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP);

		model.stream(new Prompt(List.of(new UserMessage("你好"),
				AssistantMessage.builder().content("你好，有什么可以帮你？").build()),
				OpenAiChatOptions.builder().model("deepseek-flash").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		ChatCompletionMessage assistant = captor.getValue()
			.messages()
			.stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.findFirst()
			.orElseThrow();
		assertThat(assistant.reasoningContent()).as("没有思考文本就不写该字段（不伪造空串）").isNull();
	}

	// ── 跨供应方推理元数据隔离（本批） ────────────────────────────────────────

	/**
	 * A → A：同供应方、同 run —— 推理与<b>未知</b> metadata 全保真（存储不动），
	 * 且协议层只回放 {@code reasoningContent}（其余元数据从不进请求体，故隔离面恰好等于协议面）。
	 */
	@Test
	void sameProviderKeepsReasoningAndStoresUnknownMetadataVerbatim() throws Exception {
		AssistantMessage stored = storedAssistantWithRichMetadata(7L, "model-a");
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = modelWithDeclaredReasoning(api, 7L);

		model.stream(new Prompt(List.of(new UserMessage("继续"), stored),
				OpenAiChatOptions.builder().model("model-a").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		ChatCompletionMessage sent = onlyAssistant(captor.getValue());
		assertThat(sent.reasoningContent()).as("同供应方必须回放（否则带 tools 的上游会 400）").isEqualTo(REASONING);
		assertThat(sent.content()).isEqualTo("答案正文");
		// 协议层只带 reasoningContent：其余推理/未知元数据不在请求体里（不是"清洗"，是从不发送）
		String requestJson = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(captor.getValue());
		assertThat(requestJson).doesNotContain("encryptedContent").doesNotContain("signature")
			.doesNotContain(ReasoningOrigin.KEY_PROVIDER_ID);
		// 存储面原样保留（隔离只作用于模型输入）
		assertThat(stored.getMetadata()).containsEntry("reasoningContent", REASONING)
			.containsEntry("encryptedContent", "gAAA-opaque==")
			.containsEntry("signature", "sig-1");
		assertThat(providerIdOf(stored.getMetadata())).isEqualTo(7L);
	}

	@Test
	void sameProviderNonblankReasoningReplaysWithoutCapabilityDeclaration() {
		AssistantMessage stored = storedAssistantWithRichMetadata(7L, "model-a");
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = modelWithCurrentProvider(api, 7L);

		model.stream(new Prompt(List.of(new UserMessage("继续"), stored),
				OpenAiChatOptions.builder().model("model-a").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("同源且实际存在非空白 reasoningContent 时必须回放，不再依赖能力声明").isEqualTo(REASONING);
	}

	/**
	 * A → B：A 的 {@code reasoningContent} 不得进入 B 的请求；正文 / toolCalls / toolResponses 配对原样，
	 * 存储里的私有元数据一个字都不删。
	 */
	@Test
	void crossProviderDropsOnlyTheInjectedReasoningButKeepsTheMessageShape() throws Exception {
		MessageJsonCodec codec = new MessageJsonCodec();
		AssistantMessage toolCall = AssistantMessage.builder()
			.content("")
			.properties(richMetadata(7L, "model-a"))
			.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "start_export",
					"{\"taskId\":9}")))
			.build();
		List<Message> history = codec.deserializeAll(codec.serializeAll(List.of(
				new UserMessage("启动导出"),
				toolCall,
				ToolResponseMessage.builder()
					.responses(List.of(new ToolResponseMessage.ToolResponse("call-1", "start_export", "已启动")))
					.build())));
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		// 当前的 B 供应方 = providerId 8
		ReasoningAwareOpenAiChatModel model = modelWithCurrentProvider(api, 8L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-b").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		ChatCompletionMessage sent = onlyAssistant(captor.getValue());
		assertThat(sent.reasoningContent()).as("A 的私有推理字段不得进入 B 的请求").isNull();
		assertThat(sent.toolCalls()).as("toolCalls 原样（id/name/args）").hasSize(1);
		assertThat(sent.toolCalls().get(0).id()).isEqualTo("call-1");
		assertThat(sent.toolCalls().get(0).function().name()).isEqualTo("start_export");
		assertThat(sent.toolCalls().get(0).function().arguments()).isEqualTo("{\"taskId\":9}");
		ChatCompletionMessage tool = captor.getValue()
			.messages()
			.stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.TOOL)
			.findFirst()
			.orElseThrow(() -> new AssertionError("请求体里没有 role:tool"));
		assertThat(tool.toolCallId()).as("toolCallId 配对不变").isEqualTo("call-1");
		assertThat(tool.content()).isEqualTo("已启动");
		// 存储不删字：历史里的 metadata 仍在（含 A 的私有键）
		AssistantMessage reloaded = (AssistantMessage) history.get(1);
		assertThat(reloaded.getMetadata()).containsEntry("reasoningContent", REASONING)
			.containsEntry("encryptedContent", "gAAA-opaque==");
		assertThat(providerIdOf(reloaded.getMetadata())).isEqualTo(7L);
	}

	/** 无 origin 的旧数据同样失败关闭，不能借显式能力声明绕过同源要求。 */
	@Test
	void legacyMessageWithoutOriginDoesNotReplay() {
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = modelWithCurrentProvider(api, 7L);

		model.stream(new Prompt(List.of(new UserMessage("继续"),
				AssistantMessage.builder().content("旧答案")
					.properties(Map.of("reasoningContent", REASONING))
					.build()),
				OpenAiChatOptions.builder().model("model-a").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent()).isNull();
	}

	/** 同一 provider 也不能跨 model 回放；显式开启只针对当前 model。 */
	@Test
	void sameProviderDifferentModelDoesNotReplay() {
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = modelWithDeclaredReasoning(api, 7L);

		model.stream(new Prompt(List.of(new UserMessage("继续"),
				AssistantMessage.builder().content("旧答案").properties(richMetadata(7L, "model-a")).build()),
				OpenAiChatOptions.builder().model("model-a2").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent()).isNull();
	}

	/** env 合成行（无 providerId）→ DB 供应方：视为切换（null vs 非 null），不回放。 */
	@Test
	void envOriginToDbProviderIsTreatedAsASwitch() {
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = modelWithCurrentProvider(api, 7L);

		model.stream(new Prompt(List.of(new UserMessage("继续"),
				AssistantMessage.builder().content("旧答案").properties(richMetadata(null, "env-model")).build()),
				OpenAiChatOptions.builder().model("model-a").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("来源是 env 合成行、当前是 DB 供应方 ⇒ 不能当作同源").isNull();
	}

	/**
	 * 当前供应方未知（未接线）+ 消息<b>有</b>来源标记 ⇒ <b>不回放</b>（fail-closed）。
	 *
	 * <p>不知道"现在是谁"，就不该把别人的推理发出去；而无标记的旧数据仍走兼容策略（见上一例），
	 * 两者不冲突。生产装配恒带 providerId，本分支只在未接线的构造/单测里出现。
	 */
	@Test
	void stampedMessageIsNotReplayedWhenTheCurrentProviderIsUnknown() {
		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		// 旧 5 参构造 = 未接线（currentProviderId = null）
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").build(), mock(ToolCallingManager.class),
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP);

		model.stream(new Prompt(List.of(new UserMessage("继续"),
				AssistantMessage.builder().content("旧答案").properties(richMetadata(7L, "model-a")).build()),
				OpenAiChatOptions.builder().model("model-a").build()))
			.collectList()
			.block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("有来源标记但当前供应方未知 ⇒ fail-closed").isNull();
	}

	@Test
	void standardRequestMatchesParentForMediaToolsAndExtraBody() throws Exception {
		assertRequestParity(false);
	}

	@Test
	void streamingRequestMatchesParentForMediaToolsAndExtraBody() throws Exception {
		assertRequestParity(true);
	}

	private static void assertRequestParity(boolean stream) throws Exception {
		OpenAiApi api = mock(OpenAiApi.class);
		ToolCallingManager manager = mock(ToolCallingManager.class);
		when(manager.resolveToolDefinitions(any())).thenReturn(List.of(ToolDefinition.builder()
			.name("sample_tool")
			.description("sample")
			.inputSchema("{\"type\":\"object\"}")
			.build()));
		OpenAiChatOptions options = OpenAiChatOptions.builder()
			.model("model-a")
			.streamUsage(true)
			.extraBody(Map.of("vendor", Map.of("enabled", true)))
			.build();
		Media image = new Media(MimeTypeUtils.IMAGE_PNG, new ByteArrayResource(new byte[] { 1, 2, 3 }));
		Media audio = new Media(MimeTypeUtils.parseMimeType("audio/mp3"), new ByteArrayResource(new byte[] { 4, 5 }));
		Prompt prompt = new Prompt(List.of(
				UserMessage.builder().text("inspect").media(image).build(),
				AssistantMessage.builder().content("answer").media(List.of(audio)).build()), options);
		OpenAiChatModel parent = new OpenAiChatModel(api, options, manager,
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP);
		ReasoningAwareOpenAiChatModel customized = new ReasoningAwareOpenAiChatModel(api, options, manager,
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP);

		ChatCompletionRequest expected = parent.createRequest(prompt, stream);
		ChatCompletionRequest actual = customized.createRequest(prompt, stream);

		assertThat(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(actual))
			.isEqualTo(com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(expected));
	}

	// ── 辅助 ────────────────────────────────────────────────────────────────

	private static ReasoningAwareOpenAiChatModel modelWithCurrentProvider(OpenAiApi api, Long providerId) {
		return new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").build(), mock(ToolCallingManager.class),
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, providerId);
	}

	private static ReasoningAwareOpenAiChatModel modelWithDeclaredReasoning(OpenAiApi api, Long providerId) {
		return new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").build(), mock(ToolCallingManager.class),
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, providerId);
	}

	private static ChatCompletionMessage onlyAssistant(ChatCompletionRequest request) {
		return request.messages()
			.stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.findFirst()
			.orElseThrow(() -> new AssertionError("请求体里没有 assistant 消息：" + request.messages()));
	}

	private static AssistantMessage storedAssistantWithRichMetadata(Long providerId, String modelId) {
		return AssistantMessage.builder()
			.content("答案正文")
			.properties(richMetadata(providerId, modelId))
			.build();
	}

	/** 推理 + 未知/嵌套元数据（模拟任意供应商的私有字段）。 */
	private static Map<String, Object> richMetadata(Long providerId, String modelId) {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", REASONING);
		metadata.put("encryptedContent", "gAAA-opaque==");
		metadata.put("signature", "sig-1");
		metadata.put("thinking", Map.of("trace", List.of("t1", "t2")));
		metadata.put("vendorUnknown", List.of(Map.of("k", "v")));
		if (providerId != null) {
			metadata.put(ReasoningOrigin.KEY_PROVIDER_ID, String.valueOf(providerId));
		}
		if (modelId != null) {
			metadata.put(ReasoningOrigin.KEY_MODEL_ID, modelId);
		}
		return metadata;
	}

	private static long providerIdOf(Map<String, Object> metadata) {
		Object value = metadata.get(ReasoningOrigin.KEY_PROVIDER_ID);
		if (value instanceof Number number) {
			return number.longValue();
		}
		return value instanceof String text ? Long.parseLong(text) : -1L;
	}

	@Test
	void consecutiveToolSubTurnsReplayTheirOwnReasoningInOrder() {
		String reasoningA = "子回合A的思考";
		String reasoningB = "子回合B的思考";
		List<Message> history = List.of(
				new UserMessage("开始"),
				toolAssistant("call-a", reasoningA),
				ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-a", "t", "ok-a"))).build(),
				toolAssistant("call-b", reasoningB),
				ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-b", "t", "ok-b"))).build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		List<String> reasoning = captor.getValue().messages().stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.map(ChatCompletionMessage::reasoningContent)
			.toList();
		assertThat(reasoning).as("A、B 各自回传自己的 reasoning，不能被同 turn 前值覆盖成 A,A")
			.containsExactly(reasoningA, reasoningB);
	}

	@Test
	void modelAndHostToolAssistantsReplaySameReasoningWithoutLeakingOpaqueMetadata() throws Exception {
		String reasoning = "需要先调用 start_review，再由宿主打开预检准备卡。";
		Map<String, Object> modelMetadata = new LinkedHashMap<>();
		modelMetadata.put("reasoningContent", reasoning);
		modelMetadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		modelMetadata.put(ReasoningOrigin.KEY_MODEL_ID, "model-a");
		modelMetadata.put("vendorOpaqueField", Map.of("nested", List.of("x", "y")));
		AssistantMessage modelAssistant = AssistantMessage.builder()
			.content("先确认复核人，再提交复核。")
			.properties(modelMetadata)
			.toolCalls(List.of(new AssistantMessage.ToolCall("call-review-1", "function", "start_review",
					"{\"reviewerId\":\"102\"}")))
			.build();
		Map<String, Object> hostMetadata = new LinkedHashMap<>();
		hostMetadata.put("reasoningContent", reasoning);
		hostMetadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		hostMetadata.put(ReasoningOrigin.KEY_MODEL_ID, "model-a");
		hostMetadata.put("toolCallStates", Map.of("host-precheck-1", Map.of("status", "PENDING",
				"transcriptReasoningVisible", false)));
		AssistantMessage hostAssistant = AssistantMessage.builder()
			.content("")
			.properties(hostMetadata)
			.toolCalls(List.of(new AssistantMessage.ToolCall("host-precheck-1", "function", "start_precheck",
					"{\"taskId\":\"77\"}")))
			.build();
		List<Message> history = List.of(
				new UserMessage("开始"),
				modelAssistant,
				ToolResponseMessage.builder().responses(List.of(
						new ToolResponseMessage.ToolResponse("call-review-1", "start_review", "ok-1"))).build(),
				hostAssistant,
				ToolResponseMessage.builder().responses(List.of(
						new ToolResponseMessage.ToolResponse("host-precheck-1", "start_precheck", "ok-2"))).build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		List<ChatCompletionMessage> assistants = captor.getValue().messages().stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.toList();
		assertThat(assistants).as("模型与宿主两条工具 assistant 都保留在请求中").hasSize(2);
		assertThat(assistants.get(0).content()).isEqualTo("先确认复核人，再提交复核。");
		assertThat(assistants.get(0).reasoningContent()).isEqualTo(reasoning);
		assertThat(assistants.get(1).content()).as("宿主合成 assistant 正文为空").isEqualTo("");
		assertThat(assistants.get(1).reasoningContent()).as("宿主工具 assistant 同源回放 reasoning_content")
			.isEqualTo(reasoning);
		assertThat(assistants.get(1).toolCalls()).extracting(OpenAiApi.ChatCompletionMessage.ToolCall::id)
			.containsExactly("host-precheck-1");
		assertThat(captor.getValue().messages().stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.TOOL)
			.map(ChatCompletionMessage::toolCallId).toList())
			.as("两组 tool call 与 tool response 配对完整")
			.containsExactly("call-review-1", "host-precheck-1");
		String requestJson = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
			.writeValueAsString(captor.getValue());
		assertThat(requestJson).doesNotContain("vendorOpaqueField").doesNotContain("toolCallStates");
	}

	@Test
	void blankReasoningOnSecondToolSubTurnIsOmittedWithoutFailure() {
		List<Message> history = List.of(
				new UserMessage("开始"),
				toolAssistant("call-c", "子回合C的思考"),
				ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-c", "t", "ok-c"))).build(),
				toolAssistant("call-d", ""),
				ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-d", "t", "ok-d"))).build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		List<String> reasoning = captor.getValue().messages().stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.map(ChatCompletionMessage::reasoningContent)
			.toList();
		assertThat(reasoning).as("空白 reasoning 只省略自身，不本地失败也不影响其它子回合")
			.containsExactly("子回合C的思考", null);
	}

	@Test
	void plainAssistantWithoutReasoningKeyIsAllowedWithTools() {
		List<Message> history = List.of(new UserMessage("开始"),
				AssistantMessage.builder().content("旧答案")
						.properties(Map.of(ReasoningOrigin.KEY_PROVIDER_ID, "7",
								ReasoningOrigin.KEY_MODEL_ID, "model-a"))
						.build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("键不存在表示没产生过 reasoning，普通历史必须放行").isNull();
	}

	@Test
	void hostInjectedToolAssistantWithoutReasoningKeyIsAllowedWithTools() {
		AssistantMessage hostAssistant = AssistantMessage.builder().content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall("host-nav-1", "function", "t", "{}")))
				.properties(Map.of(ReasoningOrigin.KEY_PROVIDER_ID, "7",
						ReasoningOrigin.KEY_MODEL_ID, "model-a"))
				.build();
		List<Message> history = List.of(new UserMessage("开始"), hostAssistant,
				ToolResponseMessage.builder().responses(List.of(
						new ToolResponseMessage.ToolResponse("host-nav-1", "t", "ok"))).build(),
				new UserMessage("继续"));

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("宿主注入 assistant 没有 reasoning 键，必须放行").isNull();
	}

	@Test
	void emptyReasoningKeyWithToolsIsOmittedWithoutFailure() {
		List<Message> history = List.of(new UserMessage("开始"),
				AssistantMessage.builder().content("旧答案")
						.properties(Map.of("reasoningContent", "",
								ReasoningOrigin.KEY_PROVIDER_ID, "7",
								ReasoningOrigin.KEY_MODEL_ID, "model-a"))
						.build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("空字符串直接省略，不触发本地失败").isNull();
	}

	@Test
	void blankReasoningKeyWithToolsIsOmittedWithoutFailure() {
		List<Message> history = List.of(new UserMessage("开始"),
				AssistantMessage.builder().content("旧答案")
						.properties(Map.of("reasoningContent", "   ",
								ReasoningOrigin.KEY_PROVIDER_ID, "7",
								ReasoningOrigin.KEY_MODEL_ID, "model-a"))
						.build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("纯空白直接省略，不触发本地失败").isNull();
	}

	@Test
	void nullReasoningKeyWithToolsIsOmittedWithoutFailure() {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", null);
		metadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		metadata.put(ReasoningOrigin.KEY_MODEL_ID, "model-a");
		List<Message> history = List.of(new UserMessage("开始"),
				AssistantMessage.builder().content("旧答案").properties(metadata).build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("null 值直接省略，不触发本地失败").isNull();
	}

	@Test
	void thinkingDisabledWithToolsDoesNotAlterBlankReasoningOmission() {
		Map<String, Object> disabledThinking = Map.of("thinking", Map.of("type", "disabled"));
		List<Message> history = List.of(
				new UserMessage("开始"),
				toolAssistant("call-f", ""),
				ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-f", "t", "ok-f"))).build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").toolCallbacks(List.of(toolCallback()))
					.extraBody(disabledThinking).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(captor.getValue().extraBody()).as("目标级 thinking 关闭必须在实际请求体里生效")
			.containsEntry("thinking", Map.of("type", "disabled"));
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("thinking extraBody 保持不透明，空白 reasoning 仍省略且不失败").isNull();
	}

	@Test
	void crossOriginAssistantWithToolsIsOmittedWithoutFailure() {
		List<Message> history = List.of(
				new UserMessage("开始"),
				toolAssistant("call-g", "跨源A的思考"),
				ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-g", "t", "ok-g"))).build(),
				toolAssistant("call-h", ""),
				ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("call-h", "t", "ok-h"))).build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-b").toolCallbacks(List.of(toolCallback())).build(),
				toolManager(), RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 8L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-b")
			.toolCallbacks(List.of(toolCallback())).build())).collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		List<String> reasoning = captor.getValue().messages().stream()
			.filter(message -> message.role() == ChatCompletionMessage.Role.ASSISTANT)
			.map(ChatCompletionMessage::reasoningContent)
			.toList();
		assertThat(reasoning).as("跨源历史维持省略策略，不因缺失升级为本地失败")
			.hasSize(2).containsOnlyNulls();
	}

	@Test
	void emptyToolsSkipsGuard() {
		List<Message> history = List.of(new UserMessage("你好"),
				AssistantMessage.builder().content("旧答案")
					.properties(Map.of(ReasoningOrigin.KEY_PROVIDER_ID, "7", ReasoningOrigin.KEY_MODEL_ID, "model-a"))
					.build());

		OpenAiApi api = mock(OpenAiApi.class);
		ArgumentCaptor<ChatCompletionRequest> captor = ArgumentCaptor.forClass(ChatCompletionRequest.class);
		when(api.chatCompletionStream(captor.capture(), any())).thenReturn(Flux.just(doneChunk()));
		ReasoningAwareOpenAiChatModel model = new ReasoningAwareOpenAiChatModel(api,
				OpenAiChatOptions.builder().model("model-a").build(), mock(ToolCallingManager.class),
				RetryTemplate.defaultInstance(), ObservationRegistry.NOOP, 7L);

		model.stream(new Prompt(history, OpenAiChatOptions.builder().model("model-a").build()))
			.collectList().block();

		verify(api).chatCompletionStream(captor.capture(), any());
		assertThat(onlyAssistant(captor.getValue()).reasoningContent())
			.as("无 tools 时仍按同源与非空白实际内容回放；该历史没有内容故省略").isNull();
	}

	private static ToolCallingManager toolManager() {
		ToolCallingManager manager = mock(ToolCallingManager.class);
		when(manager.resolveToolDefinitions(any())).thenReturn(List.of(toolCallback().getToolDefinition()));
		return manager;
	}

	private static AssistantMessage toolAssistant(String callId, String reasoning) {
		Map<String, Object> metadata = new LinkedHashMap<>();
		metadata.put("reasoningContent", reasoning);
		metadata.put(ReasoningOrigin.KEY_PROVIDER_ID, "7");
		metadata.put(ReasoningOrigin.KEY_MODEL_ID, "model-a");
		return AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall(callId, "function", "t", "{}")))
			.properties(metadata)
			.build();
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
		return new ChatCompletionChunk("cmpl-1", List.of(choice), 1750000000L, "deepseek-flash", null, null,
				"chat.completion.chunk", null);
	}

}
