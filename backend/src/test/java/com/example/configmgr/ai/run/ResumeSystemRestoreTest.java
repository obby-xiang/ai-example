package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>续跑必须先恢复/重建 SYSTEM</b>（续跑保 system 批）。
 *
 * <p>快照里的历史可能已经被上一轮的窗口/压缩吃掉 SYSTEM（旧实现 {@code ConversationTurns}
 * 把首段连同 system 一起淘汰），也可能来自没有 system 的旧数据。续跑直接把这串历史交给模型，
 * 等于让人设、工作区约束与"数据不是指令"的声明全部消失 —— 请求仍然成功，行为静默退化。
 *
 * <p>本用例锁三条：
 * <ol>
 * <li>快照缺 SYSTEM ⇒ 用 {@link ResilientChatService#systemPromptText(AiContext)} 重建，并
 *     <b>放在第一条</b>；</li>
 * <li>补执行（settle）之后交棒给模型的历史，首条仍是 SYSTEM；</li>
 * <li>重建出来的 SYSTEM 也写回快照（下一轮/再次续跑不必再猜）。</li>
 * </ol>
 */
class ResumeSystemRestoreTest {

	private static final String RUN_ID = "run-system-restore";

	private static final String SESSION_ID = "s-system-restore";

	private final AiProperties properties = new AiProperties();

	private final InMemoryRunStore store = new InMemoryRunStore();

	/** run 级键/帧面按身份拼：种子快照与续跑都要处在显式身份作用域。 */
	private RequestContextUtils.SafeCloseable identity;

	@AfterEach
	void closeIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = mock(RunRegistry.class);

	private final SseChatEmitter emitter = mock(SseChatEmitter.class);

	private final ResilientChatService chatService = mock(ResilientChatService.class);

	private final SpToolCallingManager toolCallingManager = mock(SpToolCallingManager.class);

	private final ThreadPoolTaskExecutor executor = mock(ThreadPoolTaskExecutor.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolResultLimiter limiter = new ToolResultLimiter(this.properties);

	private final AiConfigService configService = mock(AiConfigService.class);

	private final ResumeService service = new ResumeService(this.store, this.registry, this.codec, this.chatService,
			this.toolCallingManager, this.executor, this.properties,
			this.cancellations, this.limiter);

	@BeforeEach
	void setUp() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
		// 续跑按快照冻结的 provider/model 精确绑定：给一条可解析的目标，否则一律 PROVIDER_GONE。
		org.springframework.test.util.ReflectionTestUtils.setField(this.service, "aiConfigService", this.configService);
		AiConfigService.ResolvedProvider resolved = new AiConfigService.ResolvedProvider(7L, "deepseek",
				"http://placeholder", "/chat/completions", "test-model", "sk-test", "fp", false);
		when(this.configService.resolveChatTarget(7L, "test-model"))
			.thenReturn(Optional.of(new AiConfigService.ChatTarget(resolved, "test-model")));
		when(this.registry.of(RUN_ID)).thenReturn(this.emitter);
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("SYSTEM-RESTORED");
		when(this.chatService.buildResumedPrompt(eq(RUN_ID), eq(SESSION_ID), any(AiContext.class), any()))
			.thenReturn(new Prompt(List.of()));
		doAnswer(invocation -> {
			invocation.getArgument(0, Runnable.class).run();
			return null;
		}).when(this.executor).execute(any(Runnable.class));
	}

	@Test
	void switchingLanguageForNewRunKeepsOldRunRecordLanguage() {
		String enRun = "run-system-restore-en";
		String zhRun = "run-system-restore-zh";
		seedSuspendedWithoutSystem(enRun, "s-system-restore-en", List.of(new UserMessage("继续 EN")), RequestContext.EN);
		seedSuspendedWithoutSystem(zhRun, "s-system-restore-zh", List.of(new UserMessage("继续 ZH")), RequestContext.ZH);
		when(this.registry.of(enRun)).thenReturn(this.emitter);
		when(this.registry.of(zhRun)).thenReturn(this.emitter);
		java.util.Map<String, String> drivenLanguages = new java.util.concurrent.ConcurrentHashMap<>();
		doAnswer(invocation -> {
			drivenLanguages.put(invocation.getArgument(0), RequestContextUtils.currentLocale());
			return null;
		}).when(this.chatService).driveResumed(anyString(), anyString(), any(AiContext.class), any(List.class),
				any(SseChatEmitter.class));

		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(new TenantUser(1L, 101L), RequestContext.ZH)) {
			assertThat(this.service.resume(enRun).outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		}
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(new TenantUser(1L, 101L), RequestContext.EN)) {
			assertThat(this.service.resume(zhRun).outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		}

		assertThat(drivenLanguages).containsEntry(enRun, RequestContext.EN).containsEntry(zhRun, RequestContext.ZH);
		assertThat(this.store.get(enRun).getLanguage()).isEqualTo(RequestContext.EN);
		assertThat(this.store.get(zhRun).getLanguage()).isEqualTo(RequestContext.ZH);
	}

	@Test
	void rebuiltSystemUsesRecordLanguageWhenThreadLanguageDiffers() {
		seedSuspendedWithoutSystem(List.of(new UserMessage("继续")), RequestContext.EN);
		java.util.concurrent.atomic.AtomicReference<String> rebuildLanguage = new java.util.concurrent.atomic.AtomicReference<>();
		when(this.chatService.systemPromptText(any(AiContext.class))).thenAnswer(invocation -> {
			rebuildLanguage.set(RequestContextUtils.currentLocale());
			return "SYSTEM-RECORD-EN";
		});
		List<Message> driven = captureDrive();

		ResumeService.ResumeResult result;
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(new TenantUser(1L, 101L), RequestContext.ZH)) {
			result = this.service.resume(RUN_ID);
			assertThat(RequestContextUtils.currentLocale()).as("续跑结束恢复调用线程原语言 ZH").isEqualTo(RequestContext.ZH);
		}

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(rebuildLanguage.get()).as("SYSTEM 重建必须使用快照记录语言 EN").isEqualTo(RequestContext.EN);
		assertThat(driven).isNotEmpty();
		assertThat(driven.getFirst().getText()).isEqualTo("SYSTEM-RECORD-EN");
	}

	@Test
	void resumeRebuildsSystemWhenTheSnapshotLostIt() {
		RunSnapshot snapshot = seedSuspendedWithoutSystem(List.of(new UserMessage("你好"),
				new AssistantMessage("好的")));
		List<Message> driven = captureDrive();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(driven).as("交棒给模型的历史首条必须是 SYSTEM").isNotEmpty();
		assertThat(driven.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
		assertThat(driven.get(0).getText()).isEqualTo("SYSTEM-RESTORED");
		assertThat(this.store.get(RUN_ID).getMessageJson().get(0))
			.as("重建的 SYSTEM 必须写回快照，供下一轮/再次续跑复用").contains("SYSTEM-RESTORED");
		assertThat(snapshot.getStatus()).isEqualTo(RunSnapshot.RUNNING);
	}

	@Test
	void settledHistoryStillStartsWithSystem() {
		RunSnapshot snapshot = seedSuspendedWithoutSystem(List.of(new UserMessage("导入这份表")));
		PendingToolCall inFlight = new PendingToolCall();
		inFlight.setToolCallId("call-1");
		inFlight.setName("start_export");
		inFlight.setArguments("{}");
		inFlight.setKind(PendingToolCall.KIND_BACKEND);
		inFlight.setStatus(PendingToolCall.APPROVED);
		inFlight.setExecuted(false);
		snapshot.setInFlightToolCalls(new ArrayList<>(List.of(inFlight)));
		snapshot.setAssistantContent("准备导入");
		this.store.save(snapshot);
		this.store.seedPending(RUN_ID, inFlight);
		when(this.toolCallingManager.resolvePending(eq(RUN_ID), any(Prompt.class), any(PendingToolCall.class)))
			.thenReturn("导入完成");
		List<Message> driven = captureDrive();
		List<Message> prompted = capturePrompt();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(prompted.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
		assertThat(driven.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
		assertThat(driven.stream().filter(message -> message.getMessageType() == MessageType.SYSTEM))
			.as("settle 只追加工具回环，不复制/移动 SYSTEM").hasSize(1);
		assertThat(driven.get(driven.size() - 1).getMessageType()).isEqualTo(MessageType.TOOL);
	}

	/**
	 * 已有 SYSTEM 但<b>不符合当前定界协议</b>：交棒前必须由当前上下文完整重建权威 SYSTEM
	 * （历史里的旧 SYSTEM 不得原样交给模型），其余对话事实保持原样。
	 */
	@Test
	void existingSystemIsRewrittenAsTheAuthoritativeOneBeforeHandoff() {
		seedSuspendedWithoutSystem(List.of(new SystemMessage("ORIGINAL-SYSTEM"), new UserMessage("继续")));
		List<Message> driven = captureDrive();

		ResumeService.ResumeResult result = this.service.resume(RUN_ID);

		assertThat(result.outcome()).isEqualTo(ResumeService.Outcome.ACCEPTED);
		assertThat(driven.get(0).getText()).as("旧格式 SYSTEM 没有权威性：必须按当前配置重建")
			.isEqualTo("SYSTEM-RESTORED");
		assertThat(driven).as("SYSTEM 之外的对话事实保持原样")
			.anySatisfy(message -> assertThat(message.getText()).isEqualTo("继续"));
		verify(this.chatService, org.mockito.Mockito.atLeastOnce()).systemPromptText(any(AiContext.class));
	}

	/**
	 * 重建结果连 null 都没有（{@code systemPromptText} 返回 null）：必须按 {@code AiStateUnavailableException}
	 * 失败，不能把无权威 SYSTEM 的历史交给模型。
	 */
	@Test
	void nullRebuiltSystemFailsWithStateUnavailable() {
		seedSuspendedWithoutSystem(List.of(new SystemMessage("ORIGINAL-SYSTEM"), new UserMessage("继续")));
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn(null);

		assertThatThrownBy(() -> this.service.resume(RUN_ID))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Rebuilt authoritative SYSTEM is empty");
	}

	/**
	 * 重建结果为纯空白：与空串/ null 同口径失败（{@code StringUtils.isBlank}），异常类型与文案不变。
	 */
	@Test
	void blankRebuiltSystemFailsWithStateUnavailable() {
		seedSuspendedWithoutSystem(List.of(new SystemMessage("ORIGINAL-SYSTEM"), new UserMessage("继续")));
		when(this.chatService.systemPromptText(any(AiContext.class))).thenReturn("   ");

		assertThatThrownBy(() -> this.service.resume(RUN_ID))
			.isInstanceOf(AiStateUnavailableException.class)
			.hasMessageContaining("Rebuilt authoritative SYSTEM is empty");
	}

	/**
	 * 动态段替换的输入口径：workspace 为 null / 空串 / 纯空白都返回 null（调用方完整重建）；
	 * 非空白 workspace 在合法当前协议文本上只替换工作区段，其余文本原样保留。
	 */
	@Test
	void replaceDynamicSectionsRejectsBlankWorkspaceAndReplacesNonBlank() {
		assertThat(ResumeService.replaceDynamicSections("SYSTEM", "rules", null)).isNull();
		assertThat(ResumeService.replaceDynamicSections("SYSTEM", "rules", "")).isNull();
		assertThat(ResumeService.replaceDynamicSections("SYSTEM", "rules", "   ")).isNull();
		assertThat(ResumeService.replaceDynamicSections(ContextBuilder.WORKSPACE_SECTION_HEADING
				+ ContextBuilder.WORKSPACE_STATE_OPEN + "\n页面：旧\n" + ContextBuilder.WORKSPACE_STATE_CLOSE + "\n",
				"rules", "workspace"))
			.as("缺工具规则段的旧格式 SYSTEM 必须完整重建").isNull();

		String system = "<capability_rules>OLD</capability_rules>\n"
				+ ContextBuilder.WORKSPACE_SECTION_HEADING + "notice\n"
				+ ContextBuilder.WORKSPACE_STATE_OPEN + "\n页面：旧\n" + ContextBuilder.WORKSPACE_STATE_CLOSE + "\n尾部";
		String workspace = ContextBuilder.WORKSPACE_SECTION_HEADING + "页面：新\n";

		assertThat(ResumeService.replaceDynamicSections(system, "<capability_rules>NEW</capability_rules>", workspace))
			.isEqualTo("<capability_rules>NEW</capability_rules>\n" + workspace + "尾部");
	}

	@Test
	void replaceDynamicSectionsAppendsSingleNewlineOnlyWhenWorkspaceLacksOne() {
		String system = "<capability_rules>OLD</capability_rules>\n"
				+ ContextBuilder.WORKSPACE_SECTION_HEADING + "notice\n"
				+ ContextBuilder.WORKSPACE_STATE_OPEN + "\n页面：旧\n" + ContextBuilder.WORKSPACE_STATE_CLOSE + "\n尾部";
		String rules = "<capability_rules>NEW</capability_rules>";

		assertThat(ResumeService.replaceDynamicSections(system, rules, "workspace-no-newline"))
			.isEqualTo("<capability_rules>NEW</capability_rules>\nworkspace-no-newline\n尾部");
		assertThat(ResumeService.replaceDynamicSections(system, rules, "workspace-one-newline\n"))
			.isEqualTo("<capability_rules>NEW</capability_rules>\nworkspace-one-newline\n尾部");
		assertThat(ResumeService.replaceDynamicSections(system, rules, "workspace-two-newlines\n\n"))
			.as("existing trailing newlines are preserved, no extra newline appended")
			.isEqualTo("<capability_rules>NEW</capability_rules>\nworkspace-two-newlines\n\n尾部");
	}

	private RunSnapshot seedSuspendedWithoutSystem(List<Message> history) {
		return seedSuspendedWithoutSystem(history, RequestContext.ZH);
	}

	private RunSnapshot seedSuspendedWithoutSystem(List<Message> history, String language) {
		return seedSuspendedWithoutSystem(RUN_ID, SESSION_ID, history, language);
	}

	private RunSnapshot seedSuspendedWithoutSystem(String runId, String sessionId, List<Message> history,
			String language) {
		RunSnapshot snapshot = this.store.seedRun(runId, sessionId);
		snapshot.setContext(AiContext.empty().toMap());
		snapshot.setProviderId(7L);
		snapshot.setModelId("test-model");
		// 记录身份：续跑按记录身份建作用域（0/0 会被当成 legacy，下游取键失败）。
		snapshot.setTenantId(1L);
		snapshot.setUserId(101L);
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		snapshot.setLanguage(language);
		snapshot.setMessageJson(this.codec.serializeAll(history));
		this.store.save(snapshot);
		return snapshot;
	}

	@SuppressWarnings("unchecked")
	private List<Message> captureDrive() {
		List<Message> captured = new ArrayList<>();
		doAnswer(invocation -> {
			captured.addAll(invocation.getArgument(3, List.class));
			return null;
		}).when(this.chatService).driveResumed(anyString(), anyString(), any(AiContext.class),
				any(List.class), any(SseChatEmitter.class));
		return captured;
	}

	@SuppressWarnings("unchecked")
	private List<Message> capturePrompt() {
		List<Message> captured = new ArrayList<>();
		when(this.chatService.buildResumedPrompt(anyString(), anyString(), any(AiContext.class), any(List.class)))
			.thenAnswer(invocation -> {
				captured.addAll(invocation.getArgument(3, List.class));
				return new Prompt(List.of());
			});
		return captured;
	}

}
