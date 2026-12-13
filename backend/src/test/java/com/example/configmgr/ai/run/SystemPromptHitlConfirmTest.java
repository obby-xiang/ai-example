package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * E4 用例：写类/作业类动作必须走<b>确认卡</b>，不得把确认挪到正文文字里。
 *
 * <p>
 * 取证分两层：{@code chat()} 传给 {@code ChatClient.system(..)} 的主提示（规则 6/10/13），以及按
 * 当前披露工具渲染的 {@link PromptRulePacks}（创建/导航/表单/启动/下载）。
 *
 * <ol>
 * <li>确认卡权威：{@code start_export}/{@code create_task} 由各自确认卡承接，禁止绕过 DANGER；</li>
 * <li>自动接续但不重复授权：完整导出沿最新披露继续，已创建的任务不重建、不重复批准；</li>
 * <li>下载意图隔离：启动成功不等于下载授权，只有用户明确提出下载意图才调用 download_export_files；</li>
 * <li>失败即停：页面级/只读调用失败不自动重试，真实失败如实说明。</li>
 * </ol>
 */
class SystemPromptHitlConfirmTest {

	private static final String SESSION_ID = "s-hitl-confirm";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "hitl-confirm");

	private static final long TASK_ID = 11L;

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

	private RequestContextUtils.SafeCloseable identity;

	private ResilientChatService service;

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		Task task = new Task();
		task.setId(TASK_ID);
		task.setType(Task.TaskType.EXPORT);
		task.setTitle("导出配置");
		task.setCurrentStep("SELECT_DEFS");
		task.setStatus(Task.TaskStatus.ACTIVE);
		task.setItems(List.of());
		when(this.taskService.findById(TASK_ID)).thenReturn(task);

		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "hitl-confirm-watchdog");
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
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void systemPromptRequiresToolDrivenConfirmCardForWriteActions() {
		String systemText = runTurnAndCaptureSystemText();

		assertThat(systemText).as("写类/作业类动作必须走各自确认卡，禁止绕过 DANGER")
			.contains("需要确认的动作必须走各自确认卡")
			.contains("禁止绕过 DANGER")
			.contains("只有确认卡待决时才提示用户批准");
		assertThat(systemText).as("确认卡待决前不得提前收尾，也不得要求用户另发一轮")
			.contains("SUSPENDED 不得提前 DONE")
			.contains("不得要求用户再发一轮");
	}

	@Test
	void textQuestionsRemainLimitedToMissingOrUncertainInformation() {
		String systemText = runTurnAndCaptureSystemText();

		assertThat(systemText).as("文字补充只用于真实缺失、冲突或无法确认，而不是把动作确认挪到正文")
			.contains("信息缺失、冲突或无法确认时")
			.contains("明确说明已知、未知与不确定性")
			.contains("禁止编造事实");
	}

	@Test
	void systemPromptPinsExportContinuationFlatSelectionAndDownloadIntent() {
		String systemText = runTurnAndCaptureSystemText();
		String toolRules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.NAVIGATE_TO,
				AiToolNames.GENERATIVE_FORM, AiToolNames.START_EXPORT, AiToolNames.DOWNLOAD_EXPORT_FILES));

		assertThat(systemText).as("完整导出沿当前披露自动接续，不要求用户另发一轮")
			.contains("继续按披露推进并等待宿主确认卡")
			.contains("不得要求用户另发一轮")
			.contains("不得代替用户确认")
			.contains("宿主筛选确认卡批准前不得真实执行");
		assertThat(toolRules).as("配置选择由宿主选择卡完成，模型不得代选")
			.contains("首次/未初始化选择仍由宿主选择卡负责")
			.contains("不使用 generative_form 代选");
		assertThat(toolRules).as("启动导出与下载旧结果严格分离")
			.contains("只有用户明确提出下载既有导出文件意图时才调用 download_export_files")
			.contains("查看导出文件不等于下载")
			.contains("任务或作业完成状态本身不是授权");
		assertThat(toolRules).as("高危动作由确认卡承接，用户批准后才执行；模型不再直调 start_export")
			.contains("创建仍走确认卡")
			.doesNotContain("start_export");
		assertThat(ToolPreflightService.NOT_APPROVED_NOT_EXECUTED).as("未批准与已批准但未执行必须可区分")
			.isEqualTo("未批准·未执行");
		assertThat(ToolPreflightService.APPROVED_NOT_EXECUTED).isEqualTo("已批准·未执行")
			.isNotEqualTo(ToolPreflightService.NOT_APPROVED_NOT_EXECUTED);
	}

	@Test
	void systemPromptPinsCreateThenNavigateInSameTurnWithoutReapproval() {
		String systemText = runTurnAndCaptureSystemText();
		String toolRules = PromptRulePacks.render(Set.of(AiToolNames.CREATE_TASK, AiToolNames.NAVIGATE_TO,
				AiToolNames.START_EXPORT));

		assertThat(systemText).as("只有确认卡待决时才提示批准；已有有效裁决的同一动作不重复确认")
			.contains("只有确认卡待决时才提示用户批准")
			.contains("不得对已有有效裁决的同一动作重复确认");
		assertThat(toolRules).as("已创建的任务不得重建或重复批准")
			.contains("已创建的任务不得重建或重复批准")
			.contains("每轮最多一次");
		assertThat(toolRules).as("拿到真实 taskId 后同一轮继续导航，且不得与创建并批")
			.contains("完整执行时继续单独调用 navigate_to 打开对应向导")
			.contains("禁止与 create_task 并批")
			.contains("导航前不得勾选或推进");
		assertThat(toolRules).as("批内只做一步，下一批按最新披露继续")
			.contains("navigate_to 只负责打开目标页面或向导")
			.contains("不与同批其他动作混用")
			.contains("完整执行时按最新披露和权威步骤继续")
			.contains("不要求用户重复原始意图");
		assertThat(systemText).as("披露不等于授权：启动仍由宿主确认卡承接，页面级失败即停")
			.contains("宿主筛选确认卡批准前不得真实执行")
			.contains("页面级或只读调用失败即停");
	}

	// ── 装配与取证 ──────────────────────────────────────────────────────────

	private String runTurnAndCaptureSystemText() {
		AiChatRequest request = new AiChatRequest(SESSION_ID, "请帮我导出",
				new AiChatRequest.Context("export", "EXPORT", "SELECT_DEFS", TASK_ID, Map.of()), null,
				null, null, null, null, null);
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.chat(RUN_ID, request, out);
		FrameContract.assertConformant(wire.frames());

		ArgumentCaptor<String> systemText = ArgumentCaptor.forClass(String.class);
		verify(this.requestSpec).system(systemText.capture());
		return systemText.getValue();
	}

	/** {@code chat()} 走 ChatClient 的流式链：逐层返回同一个 spec，末端接回 {@code streamSpec}。 */
	private void stubFluentChain() {
		when(this.chatClient.prompt()).thenReturn(this.requestSpec);
		when(this.requestSpec.system(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.user(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.advisors(any(java.util.function.Consumer.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolContext(any(java.util.Map.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolCallbacks(any(java.util.List.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.stream()).thenReturn(this.streamSpec);
		when(this.streamSpec.chatResponse()).thenAnswer(invocation -> reactor.core.publisher.Flux.just(chunk("好了"),
				terminal()));
	}

	private ProviderRuntime runtime(String modelId) {
		return new ProviderRuntime(7L, "deepseek", modelId, "http://placeholder", "/chat/completions",
				"7|fp|u|p", org.springframework.ai.openai.OpenAiChatOptions.builder().model(modelId).build(), null,
				this.chatModel, this.chatClient);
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
