package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tenant.TenantContextExtension;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * D04/D05 用例：提示词的输出字符面口径。
 *
 * <p>
 * 固定 emoji 短指令、Markdown/Mermaid/代码块/必要 Unicode 的允许范围与“原文既有符号不清理”
 * 必须逐字写入系统提示词；旧 F2 的“第 19 条纯文本规则”已被现行 Markdown 规格取代，不再存在。
 *
 * <p>
 * 本用例从真实装配点取证（{@code chat()} 传给 {@code ChatModel.stream(Prompt)} 的稳定主提示），
 * 锁定固定短指令、第 12 条格式/Unicode 口径、既有符号保留以及旧纯文本规则不再出现。
 */
@ExtendWith(TenantContextExtension.class)
class SystemPromptPlainTextTest {

	private static final String EMOJI_SHORT_INSTRUCTION =
			"跟随用户语言，简洁专业，保留必要术语和原始标识；未明确要求时不新增emoji，原文既有符号不清理。";

	private static final String SESSION_ID = "s-plain-text";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "plain-text");

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final ChatClient chatClient = mock(ChatClient.class);

	private final ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);

	private final ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final TaskService taskService = mock(TaskService.class);

	/** 真实 ContextBuilder：系统提示的装配路径必须端到端成立（不是桩出来的）。 */
	private final ContextBuilder contextBuilder = new ContextBuilder(this.taskService);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	@BeforeEach
	void setUp() {
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "plain-text-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = com.example.configmgr.ai.run.TestChatServices.create(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		when(this.providerRegistry.current()).thenReturn(runtime("deepseek-flash"));
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(any(), any())).thenReturn(() -> {
		});
		when(this.chatMemory.get(SESSION_ID)).thenReturn(List.of());
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		when(this.sessionService.ensure(SESSION_ID)).thenReturn(true);
		stubFluentChain();

		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
	}

	@Test
	void emojiShortInstructionIsPinnedVerbatim() {
		String systemText = runTurnAndCaptureSystemText();

		assertThat(systemText).as("D04：固定 emoji 短指令必须逐字存在")
			.contains(EMOJI_SHORT_INSTRUCTION);
	}

	@Test
	void markdownRuleAllowsFormattingAndUnicode() {
		String systemText = runTurnAndCaptureSystemText();

		assertThat(systemText).as("现行第 12 条允许 Markdown / Mermaid / 代码块 / 必要 Unicode")
			.contains("12. 可正常使用 Markdown、Mermaid、代码块及必要 Unicode 字符")
			.contains("不把回答限制为英文、ASCII 或无格式纯文本")
			.contains("也不清理逐字引用、代码、日志或原始数据中的既有符号");
	}

	@Test
	void legacyPlainTextRuleIsRemovedButExistingSymbolsArePreserved() {
		String systemText = runTurnAndCaptureSystemText();

		assertThat(systemText).as("原文既有符号不清理")
			.contains("原文既有符号不清理")
			.contains("也不清理逐字引用、代码、日志或原始数据中的既有符号");
		assertThat(systemText).as("旧 F2 纯文本规则与旧编号不再出现")
			.doesNotContain("正文用纯文本表达")
			.doesNotContain("不使用 emoji、装饰性符号或生僻排版字符")
			.doesNotContain("生僻排版字符");
	}

	// ── 装配与取证 ──────────────────────────────────────────────────────────

	private String runTurnAndCaptureSystemText() {
		AiChatRequest request = new AiChatRequest(SESSION_ID, "你好",
				new AiChatRequest.Context("chat", null, null, null, Map.of()), null, null, null, null, null, null);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.chat(RUN_ID, request, out);
		FrameContract.assertConformant(wire.frames());

		ArgumentCaptor<org.springframework.ai.chat.prompt.Prompt> prompt =
				ArgumentCaptor.forClass(org.springframework.ai.chat.prompt.Prompt.class);
		verify(this.chatModel).stream(prompt.capture());
		return prompt.getValue().getInstructions().stream()
			.filter(SystemMessage.class::isInstance)
			.map(SystemMessage.class::cast)
			.map(SystemMessage::getText)
			.findFirst()
			.orElseThrow();
	}

	/** 当前 chat() 直接走 ChatModel.stream(Prompt)。 */
	private void stubFluentChain() {
		when(this.chatModel.stream(any(org.springframework.ai.chat.prompt.Prompt.class)))
			.thenAnswer(invocation -> reactor.core.publisher.Flux.just(chunk("好了"), terminal()));
	}

	private ProviderRuntime runtime(String modelId) {
		return new ProviderRuntime(7L, "deepseek", modelId, "http://placeholder", "/chat/completions",
				"7|fp|u|p", OpenAiChatOptions.builder().build(), null, this.chatModel, this.chatClient);
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal() {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason("stop").build())),
				ChatResponseMetadata.builder().build());
	}

}
