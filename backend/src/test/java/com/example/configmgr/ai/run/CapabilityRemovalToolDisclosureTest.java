package com.example.configmgr.ai.run;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.kb.KbPromptSection;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.ai.run.RunRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doReturn;

/**
 * Task 2 工具披露契约：没有能力列/能力位为 false 的运行时，首轮、续跑与恢复仍无条件披露工具
 * schema、KB 与 capability rules；ResumeService 重建/重写 SYSTEM 使用同一套工具规则；
 * 运行日志不得再出现纯问答降级提示。
 */
class CapabilityRemovalToolDisclosureTest {

	private static final String RUN_ID = "run-capability-removal-tools";

	private static final String SESSION_ID = "s-capability-removal-tools";

	private static final String KB_SENTINEL = "KB-RULES-T3B-SENTINEL";

	private final InMemoryRunStore store = new InMemoryRunStore();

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

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private final KbPromptSection kbPromptSection = mock(KbPromptSection.class);

	private final com.example.configmgr.ai.history.ConversationTranscriptStore transcript = mock(
			com.example.configmgr.ai.history.ConversationTranscriptStore.class);

	private ScheduledExecutorService watchdogExecutor;

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identity;

	private ResilientChatService service;

	private ListAppender<ILoggingEvent> logs;

	private Level previousLogLevel;

	private Logger serviceLogger;

	@BeforeEach
	void setUp() {
		this.identity = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "capability-removal-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		ReflectionTestUtils.setField(this.service, "kbPromptSection", this.kbPromptSection);
		ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
		when(this.transcript.isAppended(anyString(), org.mockito.ArgumentMatchers.anyLong(),
				org.mockito.ArgumentMatchers.anyLong(), anyList(), org.mockito.ArgumentMatchers.anyLong()))
				.thenReturn(true);
		when(this.transcript.readPage(anyString(), org.mockito.ArgumentMatchers.anyLong(),
				org.mockito.ArgumentMatchers.anyLong(), any(), org.mockito.ArgumentMatchers.anyInt()))
				.thenReturn(com.example.configmgr.ai.history.ConversationTranscriptStore.ReadPage.EMPTY);
		when(this.kbPromptSection.render()).thenReturn(KB_SENTINEL);
		when(this.contextBuilder.buildContextMessage(any())).thenReturn(workspaceSection());
		when(this.toolRegistry.forContext(any())).thenReturn(List.of(toolCallback("create_task")));
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(any(), any())).thenReturn(() -> {
		});
		when(this.chatMemory.get(SESSION_ID)).thenReturn(List.of());
		when(this.sessionService.hasExistingSession(SESSION_ID)).thenReturn(true);
		when(this.providerRegistry.isUserParamsAllowed()).thenReturn(true);
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setProviderId(7L);
		snapshot.setModelId("plain-model");
		this.store.save(snapshot);
		this.serviceLogger = (Logger) LoggerFactory.getLogger(ResilientChatService.class);
		this.previousLogLevel = this.serviceLogger.getLevel();
		this.serviceLogger.setLevel(Level.DEBUG);
		this.logs = new ListAppender<>();
		this.logs.start();
		this.serviceLogger.addAppender(this.logs);
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		if (this.serviceLogger != null) {
			this.serviceLogger.detachAppender(this.logs);
			this.serviceLogger.setLevel(this.previousLogLevel);
		}
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void firstTurnDisclosesToolsRulesAndKbWithoutCapabilityAndNeverLogsPlainQaDegradation() {
		stubFluentChain();
		when(this.providerRegistry.target(7L, "plain-model"))
			.thenReturn(Optional.of(new AiConfigService.ChatTarget(
					new AiConfigService.ResolvedProvider(7L, "deepseek", "http://placeholder",
							"/chat/completions", "plain-model", "sk-test-0123456789", "fp", false),
					"plain-model")));
		when(this.providerRegistry.forRequest(any(), eq("plain-model"), any())).thenReturn(runtime("plain-model"));
		when(this.streamSpec.chatResponse()).thenAnswer(invocation -> reactor.core.publisher.Flux.just(chunk("好了"),
				terminal()));

		List<Map<String, Object>> frames = runChat(new AiChatRequest(SESSION_ID, "你好", null, "plain-model", 7L, null,
				null, null, null));

		org.mockito.ArgumentCaptor<List<ToolCallback>> toolCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
		verify(this.requestSpec).toolCallbacks(toolCaptor.capture());
		assertThat(toolCaptor.getValue()).extracting(callback -> callback.getToolDefinition().name())
			.as("首轮必须无条件把披露工具交给模型").contains("create_task");
		org.mockito.ArgumentCaptor<String> systemCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(this.requestSpec).system(systemCaptor.capture());
		assertThat(systemCaptor.getValue()).as("首轮 SYSTEM 必须包含工具规则与 KB 段")
			.contains("<capability_rules>", "create_task", KB_SENTINEL);
		assertThat(FrameContract.ofType(frames, "error")).as("意外错误帧：%s logs=%s", frames, logMessages()).isEmpty();
		assertThat(FrameContract.oneOfType(frames, "done")).as("正常 done 收尾").isNotNull();
		assertThat(logMessages()).as("不得记录纯问答降级日志")
			.noneMatch(message -> message.contains("degrading to plain QA")
					|| message.contains("does not support tool calls"));
	}

	@Test
	void resumedPromptAlwaysCarriesToolsAndToolContext() {
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime("plain-model")));
		OpenAiChatOptions defaultOptions = OpenAiChatOptions.builder().model("plain-model").build();
		ChatModel modelWithOptions = mock(ChatModel.class);
		when(modelWithOptions.getDefaultOptions()).thenReturn(defaultOptions);
		ProviderRuntime resumedRuntime = new ProviderRuntime(7L, "deepseek", "plain-model", "http://placeholder",
				"/chat/completions", "7|fp|u|p", defaultOptions, null, modelWithOptions, this.chatClient);
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(resumedRuntime));

		Prompt prompt = this.service.buildResumedPrompt(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new org.springframework.ai.chat.messages.UserMessage("继续")));

		OpenAiChatOptions options = (OpenAiChatOptions) prompt.getOptions();
		assertThat(options.getToolCallbacks()).as("续跑/恢复提示必须无条件携带工具 schema")
			.extracting(callback -> callback.getToolDefinition().name()).contains("create_task");
		assertThat(options.getInternalToolExecutionEnabled()).isTrue();
		assertThat(options.getToolContext()).containsKey("runId").containsKey("sessionId");
	}

	@Test
	void recoveredSystemReconstructionAndRewriteAlwaysIncludeKbAndCapabilityRules() {
		ResumeService resumeService = new ResumeService(this.store, mock(RunRegistry.class), this.codec, this.service,
				mock(SpToolCallingManager.class), mock(ThreadPoolTaskExecutor.class), this.properties,
				mock(CancellationRegistry.class), new ToolResultLimiter(this.properties));

		SystemMessage rebuilt = ReflectionTestUtils.invokeMethod(resumeService, "rebuildSystemMessage", RUN_ID,
				SESSION_ID, AiContext.empty(), null);

		assertThat(rebuilt).isNotNull();
		assertThat(rebuilt.getText()).as("恢复重建 SYSTEM 必须包含 KB 段与工具规则")
			.contains(KB_SENTINEL, "<capability_rules>", "create_task");

		String oldSystem = "CORE\n" + KB_SENTINEL + "\n<capability_rules>OLD-RULES</capability_rules>\n"
				+ ContextBuilder.WORKSPACE_SECTION_HEADING
				+ ContextBuilder.WORKSPACE_STATE_OPEN + "\n页面：旧\n" + ContextBuilder.WORKSPACE_STATE_CLOSE + "\n";
		List<Message> history = new ArrayList<>();
		history.add(new SystemMessage(oldSystem));
		history.add(new org.springframework.ai.chat.messages.UserMessage("继续"));

		List<Message> rewritten = ReflectionTestUtils.invokeMethod(resumeService, "rewriteAuthoritativeSystem",
				history, AiContext.empty(), RUN_ID);

		assertThat(rewritten).isNotNull();
		String rewrittenSystem = rewritten.getFirst().getText();
		assertThat(rewrittenSystem).as("恢复重写 SYSTEM 必须保留 KB、刷新为当前完整工具规则与工作区")
			.contains(KB_SENTINEL, "<capability_rules>", "create_task", "页面：测试")
			.doesNotContain("OLD-RULES");
	}

	// ── 装配与辅助 ──────────────────────────────────────────────────────────

	private void stubFluentChain() {
		when(this.chatClient.prompt()).thenReturn(this.requestSpec);
		when(this.requestSpec.system(anyString())).thenReturn(this.requestSpec);
		when(this.requestSpec.user(anyString())).thenReturn(this.requestSpec);
		when(this.requestSpec.advisors(any(java.util.function.Consumer.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolContext(any(java.util.Map.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolCallbacks(any(java.util.List.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.stream()).thenReturn(this.streamSpec);
	}

	private ProviderRuntime runtime(String modelId) {
		return new ProviderRuntime(7L, "deepseek", modelId, "http://placeholder", "/chat/completions", "7|fp|u|p",
				OpenAiChatOptions.builder().model(modelId).build(), null, this.chatModel, this.chatClient);
	}

	private List<Map<String, Object>> runChat(AiChatRequest request) {
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.chat(RUN_ID, request, out);
		FrameContract.assertConformant(wire.frames());
		return wire.frames();
	}

	private List<String> logMessages() {
		return this.logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
	}

	private static String workspaceSection() {
		return ContextBuilder.WORKSPACE_SECTION_HEADING
				+ ContextBuilder.WORKSPACE_STATE_OPEN + "\n页面：测试\n" + ContextBuilder.WORKSPACE_STATE_CLOSE + "\n";
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal() {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason("stop").build())));
	}

	private static ToolCallback toolCallback(String name) {
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return ToolDefinition.builder().name(name).description("d").inputSchema("{\"type\":\"object\"}")
					.build();
			}

			@Override
			public String call(String toolInput) {
				return "ok";
			}
		};
	}
}
