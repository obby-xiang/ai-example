package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiChatRequest;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>首笔快照的写入必须显式判定</b>（2026-10-29）。
 *
 * <h2>被钉住的缺陷</h2>
 * {@code RunStore.create(...)} 直接 {@code save(snapshot)} 然后无条件返回快照 —— 而写口是<b>可判定</b>的：
 * 取消优先守卫会拒写（当前快照已是取消态）、续跑权判据会拒写（丢租 / 设施不可确认 / fence 已被接管），
 * 两种情况都<b>静默返回 {@code false}</b>。于是调用方以为"这一轮已经建好"，继续跑模型、继续发
 * {@code done{...}} —— 而 Redis 里根本没有这一轮：刷新/重挂/续跑/取消全都没有持久面，
 * 用户却收到一条"成功"。
 *
 * <h2>本批口径</h2>
 * 首笔快照写失败（被拒写或抛错）⇒ {@code create} 抛 {@link AiStateUnavailableException}：
 * <ul>
 * <li>调用方不得继续驱动（首轮在 {@code store.create} 之后才取驱动所有权并调模型）；</li>
 * <li>环外出口按既有取消优先守卫写 FAILED 并发 {@code error} —— <b>不得</b>发成功终帧；</li>
 * <li>失败的那一轮不登记进 {@code ai:runs} 索引（索引只指向真实存在的轮）。</li>
 * </ul>
 */
class RunStoreFirstSnapshotWriteTest {

	private static final String RUN_ID = "run-first-snapshot";

	private static final String SESSION_ID = "s-first-snapshot";

	private final FakeLeaseRedis fake = new FakeLeaseRedis();

	private final AiProperties properties = new AiProperties();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunStore store = new RunStore(this.fake.redis, this.properties);

	@Test
	void createDropsCurrentRunCorrectionStateFromDirectlyReusedContext() {
		Map<String, Object> extra = new java.util.LinkedHashMap<>();
		extra.put("exportCorrectionUsed", true);
		extra.put(CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, "前驱export正文");
		extra.put(CorrectionPrefixes.PARKED_FULL_TEXT_KEY, "前驱parked正文");
		extra.put(CorrectionPrefixes.PENDING_SEGMENT_KEY, "前驱pending正文");
		extra.put("businessValue", "保留");
		AiContext reused = AiContext.of("tasks", "EXPORT", null, null, null, extra);
		List<Message> history = List.of(new UserMessage("新轮原话"),
				AssistantMessage.builder().content("历史正文").build());

		RunSnapshot snapshot = this.store.create("run-reused-context", SESSION_ID, reused, history, this.codec, 7L,
				"test-model", new RunSnapshot.FrozenParams(null, null, 4096, false), "client-reused", "新轮原话",
				1000L);

		assertThat(AiContext.fromMap(snapshot.getContext()).getExtra())
				.doesNotContainKeys("exportCorrectionUsed",
						CorrectionPrefixes.EXPORT_CORRECTION_PREFIX_KEY, CorrectionPrefixes.PARKED_FULL_TEXT_KEY,
						CorrectionPrefixes.PENDING_SEGMENT_KEY)
				.containsEntry("businessValue", "保留");
		assertThat(this.codec.deserializeAll(snapshot.getMessageJson())).hasSize(2);
		assertThat(this.codec.deserializeAll(snapshot.getMessageJson()).get(1).getText()).isEqualTo("历史正文");
	}

	@Test
	void createThrowsWhenTheFirstSnapshotWriteIsRefused() throws Exception {
		// 同一 runId 已有一条取消态（幂等重放/迟到创建）：取消优先守卫会拒写 RUNNING 首笔快照
		// 记录的归属必须与写者身份一致（生产快照恒带身份；0/0 记录严禁写进某个身份命名空间）
		RunSnapshot cancelled = new RunSnapshot();
		cancelled.setRunId(RUN_ID);
		cancelled.setSessionId(SESSION_ID);
		cancelled.setTenantId(1L);
		cancelled.setUserId(101L);
		cancelled.setStatus(RunSnapshot.CANCELLED);
		cancelled.setCancelled(true);
		cancelled.setMessageJson(this.codec.serializeAll(List.of()));
		this.store.save(withLanguage(cancelled, RequestContext.ZH));

		assertThatThrownBy(() -> this.store.create(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("问题")), this.codec, 7L, "test-model",
				new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "问题", 1000L))
			.as("首笔快照被拒写 ⇒ 必须失败，不得返回一个 Redis 里并不存在的快照")
			.isInstanceOf(AiStateUnavailableException.class);

		RunSnapshot persisted = this.store.get(RUN_ID);
		assertThat(persisted.getStatus()).as("取消态不得被这条静默失败的创建覆盖").isEqualTo(RunSnapshot.CANCELLED);
	}

	@Test
	void createDoesNotRegisterTheRunIndexWhenTheFirstWriteIsRefused() throws Exception {
		// 记录的归属必须与写者身份一致（生产快照恒带身份；0/0 记录严禁写进某个身份命名空间）
		RunSnapshot cancelled = new RunSnapshot();
		cancelled.setRunId(RUN_ID);
		cancelled.setSessionId(SESSION_ID);
		cancelled.setTenantId(1L);
		cancelled.setUserId(101L);
		cancelled.setStatus(RunSnapshot.CANCELLED);
		cancelled.setCancelled(true);
		cancelled.setMessageJson(this.codec.serializeAll(List.of()));
		this.store.save(withLanguage(cancelled, RequestContext.ZH));
		this.fake.setsByKey.clear();
		// 身份列表索引现在是 ZSET（ai:runs:<t>:<u>）：种子 save 会登记它，先清空，才测得到"失败创建不得补登记"。
		this.fake.zsetsByKey.clear();

		assertThatThrownBy(() -> this.store.create(RUN_ID, SESSION_ID, AiContext.empty(),
				List.of(new UserMessage("问题")), this.codec, 7L, "test-model",
				new RunSnapshot.FrozenParams(null, null, 4096, false), "client-test", "问题", 1000L))
			.isInstanceOf(AiStateUnavailableException.class);

		assertThat(this.store.runListPage(1L, 101L, 0, 64).runIds())
			.as("没有持久面的轮不得登记进 ai:runs 索引").doesNotContain(RUN_ID);
	}

	@Test
	void createCapturesRequestLanguageOnceAndPersistedWritesKeepIt() throws Exception {
		TenantUser owner = new TenantUser(1L, 101L);
		String enRunId = "run-first-language-en";
		String zhRunId = "run-first-language-zh";
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(owner, RequestContext.EN)) {
			this.store.create(enRunId, SESSION_ID, AiContext.empty(), List.of(new UserMessage("hello")),
					this.codec, 7L, "test-model", new RunSnapshot.FrozenParams(null, null, 4096, false),
					"client-en", "hello", 1000L);
		}
		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(owner, RequestContext.ZH)) {
			this.store.create(zhRunId, SESSION_ID, AiContext.empty(), List.of(new UserMessage("你好")),
					this.codec, 7L, "test-model", new RunSnapshot.FrozenParams(null, null, 4096, false),
					"client-zh", "你好", 1000L);
		}

		String enKey = RunStore.runScopedKey(RunStore.RUN_PREFIX, owner.tenantId(), owner.userId(), enRunId);
		String zhKey = RunStore.runScopedKey(RunStore.RUN_PREFIX, owner.tenantId(), owner.userId(), zhRunId);
		assertThat(this.mapper.readTree(this.fake.strings.get(enKey)).path("language").asText())
				.as("EN 首轮创建 JSON 记录 EN")
				.isEqualTo(RequestContext.EN);
		assertThat(this.mapper.readTree(this.fake.strings.get(zhKey)).path("language").asText())
				.as("ZH 首轮创建 JSON 记录 ZH")
				.isEqualTo(RequestContext.ZH);

		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(owner, RequestContext.ZH)) {
			RunSnapshot persisted = this.store.get(enRunId);
			assertThat(jsonOf(persisted).path("language").asText()).isEqualTo(RequestContext.EN);
			persisted.setFinalText("still-en");
			persisted.setRound(3);
			this.store.save(persisted);
		}
		JsonNode afterWriteBack = this.mapper.readTree(this.fake.strings.get(enKey));
		assertThat(afterWriteBack.path("language").asText()).as("全量写回保留 EN").isEqualTo(RequestContext.EN);
		assertThat(afterWriteBack.path("finalText").asText()).isEqualTo("still-en");
		assertThat(afterWriteBack.path("round").asInt()).isEqualTo(3);

		try (RequestContextUtils.SafeCloseable ignored =
				RequestContextUtils.useContext(owner, RequestContext.EN)) {
			RunSnapshot persistedZh = this.store.get(zhRunId);
			assertThat(jsonOf(persistedZh).path("language").asText())
					.as("切到 EN 请求头读取旧 ZH run 仍保持 ZH")
					.isEqualTo(RequestContext.ZH);
		}
	}

	@Test
	void saveRejectsMissingTenantUserOrLanguageBeforeSerialization() {
		RunSnapshot missingTenant = snapshotForWrite(null, 101L, RequestContext.ZH);
		RunSnapshot missingUser = snapshotForWrite(1L, null, RequestContext.ZH);
		RunSnapshot missingLanguage = snapshotForWrite(1L, 101L, null);
		RunSnapshot invalidLanguage = snapshotForWrite(1L, 101L, "zh-CN");
		for (RunSnapshot candidate : List.of(missingTenant, missingUser, missingLanguage, invalidLanguage)) {
			assertThatThrownBy(() -> this.store.save(candidate))
					.as("写口必须在序列化前拒绝不完整上下文 tenantId=" + candidate.getTenantId()
							+ " userId=" + candidate.getUserId() + " language=" + candidate.getLanguage())
					.isInstanceOf(IllegalStateException.class)
					.hasMessageContaining(RUN_ID);
		}
		assertThat(this.fake.strings).as("被拒快照不得写入 Redis").isEmpty();
	}

	private static RunSnapshot snapshotForWrite(Long tenantId, Long userId, String language) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(tenantId);
		snapshot.setUserId(userId);
		snapshot.setLanguage(language);
		snapshot.setStatus(RunSnapshot.RUNNING);
		return snapshot;
	}

	private static JsonNode jsonOf(Object value) throws Exception {
		return AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value));
	}

	private static RunSnapshot withLanguage(RunSnapshot snapshot, String language) throws Exception {
		ObjectNode node = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(
				AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		node.put("language", language);
		return AiJsonUtils.OBJECT_MAPPER.readValue(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(node),
				RunSnapshot.class);
	}

	// ── 相邻对照：首轮在"快照建不起来"时不得继续发成功终帧 ──────────────────

	private static final class FailingCreateStore extends InMemoryRunStore {

		@Override
		public RunSnapshot create(String runId, String sessionId, AiContext context, List<Message> history,
				MessageJsonCodec codec, Long providerId, String modelId, RunSnapshot.FrozenParams frozen,
				String clientRequestId, String requestText, long turnStartedAtMs) {
			throw new AiStateUnavailableException("模拟首笔快照写失败 runId=" + runId);
		}

		/** 首轮实际走的是带请求扩展体与冻结推理策略的写口。 */
		@Override
		public RunSnapshot createWithReasoningEffort(String runId, String sessionId, AiContext context,
				List<Message> history, MessageJsonCodec codec, Long providerId, String modelId,
				RunSnapshot.FrozenParams frozen, Map<String, Object> requestExtraBody, String clientRequestId,
				String requestText, long turnStartedAtMs, String reasoningEffort) {
			throw new AiStateUnavailableException("模拟首笔快照写失败 runId=" + runId);
		}

	}

	private FailingCreateStore chatStore;

	private RunRegistry chatRegistry;

	private ChatModel chatModel;

	private ChatClient chatClient;

	private ChatClient.ChatClientRequestSpec requestSpec;

	private ChatClient.StreamResponseSpec streamSpec;

	private AiProviderRegistry providerRegistry;

	private ResilientChatService service;

	private ScheduledExecutorService watchdogExecutor;

	/** 直调真实 RunStore 必须显式带身份（create 缺身份 fail-closed）。 */
	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable tenantScope;

	@BeforeEach
	void setUpChatHarness() {
		this.tenantScope = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		this.chatStore = new FailingCreateStore();
		this.chatRegistry = TestRunRegistryFactory.create(this.chatStore, null);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "first-snapshot-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.chatModel = mock(ChatModel.class);
		this.chatClient = mock(ChatClient.class);
		this.requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
		this.streamSpec = mock(ChatClient.StreamResponseSpec.class);
		this.providerRegistry = mock(AiProviderRegistry.class);
		ProviderRuntime runtime = new ProviderRuntime(null, "prov", "model", "http://localhost", "/chat/completions",
				"k", org.springframework.ai.openai.OpenAiChatOptions.builder().build(), null, this.chatModel,
				this.chatClient);
		when(this.providerRegistry.current()).thenReturn(runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(Optional.of(runtime));
		ChatMemory chatMemory = mock(ChatMemory.class);
		ToolRegistry toolRegistry = mock(ToolRegistry.class);
		AiSessionService sessionService = mock(AiSessionService.class);
		CancellationRegistry cancellations = mock(CancellationRegistry.class);
		ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);
		when(this.chatClient.prompt()).thenReturn(this.requestSpec);
		when(this.requestSpec.system(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.user(any(String.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.advisors(any(java.util.function.Consumer.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolContext(any(java.util.Map.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.toolCallbacks(any(java.util.List.class))).thenReturn(this.requestSpec);
		when(this.requestSpec.stream()).thenReturn(this.streamSpec);
		when(this.streamSpec.chatResponse()).thenReturn(Flux.just(new ChatResponse(List.of(
				new Generation(AssistantMessage.builder().content("不该出现的回答").build())))));
		when(toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		when(sessionService.hasExistingSession(SESSION_ID)).thenReturn(true);
		when(cancellations.cancelState(anyString())).thenReturn(CancellationRegistry.CancelState.NOT_CANCELLED);
		when(cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(chatMemory.get(SESSION_ID)).thenReturn(new ArrayList<>());
		this.service = new ResilientChatService(this.providerRegistry, chatMemory, this.codec, this.chatStore,
				this.chatRegistry, toolRegistry, mock(ContextBuilder.class), sessionService, this.properties,
				cancellations, beacon, this.watchdogExecutor);
	}

	@AfterEach
	void tearDown() {
		if (this.watchdogExecutor != null) {
			this.watchdogExecutor.shutdownNow();
		}
		if (this.tenantScope != null) {
			this.tenantScope.close();
		}
	}

	/**
	 * 首笔快照建不起来 ⇒ 这一轮不得继续推进，更不得发 {@code done}（"成功但没有持久面"）。
	 */
	@Test
	void firstTurnDoesNotEmitDoneWhenTheFirstSnapshotCannotBePersisted() {
		SseChatEmitter out = this.chatRegistry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);

		assertThatThrownBy(() -> this.service.chat(RUN_ID, new AiChatRequest(SESSION_ID, "你好", null, null, null, null, null, null, null),
				out)).as("首笔快照写失败必须上抛（由环外出口写 FAILED + error），不得静默继续")
			.isInstanceOf(AiStateUnavailableException.class);

		List<Map<String, Object>> frames = wire.frames();
		assertThat(frames).as("没有持久面就不得发成功终帧").noneMatch(frame -> "done".equals(frame.get("type")));
		verify(this.chatModel, never()).stream(any(Prompt.class));
		verify(this.chatClient, never()).prompt();
		assertThat(this.chatStore.get(RUN_ID)).as("这一轮在存储里根本不存在（这正是必须失败的原因）").isNull();
	}

}
