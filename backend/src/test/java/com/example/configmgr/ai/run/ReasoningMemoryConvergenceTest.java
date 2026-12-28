package com.example.configmgr.ai.run;

import com.example.configmgr.ai.conformance.FrameContract;
import com.example.configmgr.ai.conformance.FrameWire;
import com.example.configmgr.ai.conformance.InMemoryRunStore;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.AiProviderRegistry;
import com.example.configmgr.ai.config.ProviderRuntime;
import com.example.configmgr.ai.gate.HostLaunchFinalFact;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * <b>L-98</b>：思考全文的<b>写入面</b> —— 落定（{@link ResilientChatService} 的 finish）与
 * 取消半截（cancelTerminal）两条路径，都必须把本轮的 reasoning 全文随 assistant 消息写进
 * 快照与对话记忆（metadata 键 {@value ResilientChatService#REASONING_METADATA_KEY}）。
 *
 * <p>
 * 为什么两条路径都要写：记忆是下一轮请求的唯一历史来源。只写正文不写思考 ⇒ 下一轮
 * {@code ReasoningAwareOpenAiChatModel} 拿不到 {@code reasoning_content}（DeepSeek 带 tools 直接 400）；
 * 取消路径漏写 ⇒ 用户停一次之后，那条历史在后续每一轮都是"缺思考"的。
 *
 * <p>
 * 体积口径：<b>不做人造截断</b>，思考全文随会话记忆走（Redis 会话 TTL 24h 兜底）。
 */
class ReasoningMemoryConvergenceTest {

	private static final String RUN_ID = "run-reasoning-memory";

	private static final String SESSION_ID = "s-reasoning-memory";

	private static final long TENANT_ID = 1L;

	private static final long USER_ID = 101L;

	private RequestContextUtils.SafeCloseable identityScope;

	private final InMemoryRunStore store = new InMemoryRunStore();

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final MessageJsonCodec codec = new MessageJsonCodec();

	private final RunRegistry registry = TestRunRegistryFactory.create(this.store, null);

	private final AiProperties properties = new AiProperties();

	private final ChatModel chatModel = mock(ChatModel.class);

	private final AiProviderRegistry providerRegistry = mock(AiProviderRegistry.class);

	private final ProviderRuntime runtime = new ProviderRuntime(null, "test-provider", "test-model",
			"http://localhost", "/chat/completions", "test|runtime", null, null, this.chatModel,
			mock(ChatClient.class));

	private final ChatMemory chatMemory = mock(ChatMemory.class);

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private final ToolRegistry toolRegistry = mock(ToolRegistry.class);

	private final ContextBuilder contextBuilder = mock(ContextBuilder.class);

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final ToolActivityBeacon beacon = mock(ToolActivityBeacon.class);

	private ScheduledExecutorService watchdogExecutor;

	private ResilientChatService service;

	@BeforeEach
	void setUp() {
		// 运行期键/进程内注册表一律按身份拼键：整条用例在本轮身份作用域内跑（与生产驱动线程一致）。
		this.identityScope = RequestContextUtils.useContext(TENANT_ID, USER_ID);
		when(this.providerRegistry.current()).thenReturn(this.runtime);
		when(this.providerRegistry.tryCurrent()).thenReturn(java.util.Optional.of(this.runtime));
		// 续跑按快照冻结的 provider/model 精确绑定：target + forFrozenRequest 两条读口。
		AiConfigService.ChatTarget target = new AiConfigService.ChatTarget(
				new AiConfigService.ResolvedProvider(1L, "test-provider", "http://localhost", "/chat/completions",
						"test-model", "k", "fp", false),
				"test-model");
		when(this.providerRegistry.target(any(), anyString())).thenReturn(java.util.Optional.of(target));
		when(this.providerRegistry.forFrozenRequest(any(), anyString(), any(), any(), anyBoolean(), any()))
			.thenReturn(this.runtime);
		this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			Thread thread = new Thread(runnable, "l98-reasoning-watchdog");
			thread.setDaemon(true);
			return thread;
		});
		this.service = new ResilientChatService(this.providerRegistry, this.chatMemory, this.codec, this.store,
				this.registry, this.toolRegistry, this.contextBuilder, this.sessionService, this.properties,
				this.cancellations, this.beacon, this.watchdogExecutor);
		// 终态 transcript 写点已进入生产路径：注入永远接受的替身，否则终帧会被转录写失败拒绝，
		// 连带跳过记忆收敛（本类断言的是记忆/快照里的思考，不是 transcript 的持久化实现）。
		when(this.transcript.readPage(anyString(), anyLong(), anyLong(), any(), any()))
			.thenReturn(ConversationTranscriptStore.ReadPage.EMPTY);
		when(this.transcript.isAppended(anyString(), anyLong(), anyLong(), anyList(), anyLong())).thenReturn(true);
		when(this.transcript.isRemoved(anyString(), anyLong(), anyLong(), any(), anyLong())).thenReturn(true);
		ReflectionTestUtils.setField(this.service, "transcript", this.transcript);
		when(this.cancellations.cancelState(RUN_ID)).thenReturn(com.example.configmgr.ai.run.CancellationRegistry.CancelState.NOT_CANCELLED);
		when(this.cancellations.onCancel(anyString(), any(Runnable.class))).thenReturn(() -> {
		});
		when(this.toolRegistry.forContext(any(AiContext.class))).thenReturn(List.of());
		RunSnapshot snapshot = this.store.seedRun(RUN_ID, SESSION_ID);
		// 归属显式铺：写出器/续跑/记忆写回一律按记录身份定键（0/0 记录会被判身份不可确认）。
		snapshot.setTenantId(TENANT_ID);
		snapshot.setUserId(USER_ID);
		// 首笔快照必须冻结模型身份：续跑只按快照的 provider/model 精确绑定。
		snapshot.setModelId("test-model");
		// 按轮记忆写回要求本轮起点：0 会被当成"无归属"而跳过写回。
		snapshot.setCreatedAtMs(1_000L);
		snapshot.setContext(AiContext.empty().toMap());
		this.store.save(snapshot);
	}

	@AfterEach
	void tearDown() {
		this.watchdogExecutor.shutdownNow();
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	// ── ① 落定路径 ────────────────────────────────────────────────────────────

	@Test
	void finishWritesTheWholeReasoningIntoMemoryAndSnapshot() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(reasoning("先想一步。"), reasoning("再想一步。"),
				chunk("答案是 2"), terminal("stop")));

		FrameWire wire = runTurn();

		assertThat(wire.frames()).as("默认关闭思考展示，但仍保留正文与记忆")
			.noneMatch(frame -> "reasoning".equals(frame.get("kind")));
		AssistantMessage assistant = lastMemoryAssistant();
		assertThat(assistant.getText()).isEqualTo("答案是 2");
		assertThat(assistant.getMetadata()).as("思考全文（两片拼接，不截断）随 assistant 消息进记忆")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "先想一步。再想一步。");
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
		assertThat(lastSnapshotAssistant().getMetadata()).as("快照与记忆同源")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "先想一步。再想一步。");
	}

	@Test
	void finishKeepsLongReasoningUntruncated() {
		String longReasoning = "长思考。".repeat(2000);
		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning(longReasoning), chunk("好"), terminal("stop")));

		runTurn();

		assertThat(lastMemoryAssistant().getMetadata())
			.as("体积口径：不做人造截断（" + longReasoning.length() + " 字全文保留）")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, longReasoning);
	}

	@Test
	void finishWithoutReasoningDoesNotFabricateTheKey() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("直接回答"), terminal("stop")));

		runTurn();

		assertThat(lastMemoryAssistant().getMetadata()).doesNotContainKey(ResilientChatService.REASONING_METADATA_KEY);
	}

	// ── ② 取消半截路径 ────────────────────────────────────────────────────────

	@Test
	void cancelTerminalWritesThePartialReasoningAndKeepsTheStoppedMark() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.concat(Flux.just(reasoning("想了第一步，"), chunk("半截")),
				Flux.error(new StreamViolationException(StreamViolationException.CANCELLED, "本轮对话已被取消"))));

		FrameWire wire = runTurn();

		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.CANCELLED);
		AssistantMessage assistant = lastMemoryAssistant();
		assertThat(assistant.getText()).isEqualTo("半截");
		assertThat(assistant.getMetadata()).as("取消半截：stopped 与思考全文并存")
			.containsEntry(ResilientChatService.STOPPED_KEY, true)
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "想了第一步，");
		assertThat(assistant.getMetadata()).as("取消不是截断：不得误标 truncated").doesNotContainKey(
				ResilientChatService.TRUNCATED_KEY);
		Map<String, Object> done = doneFrame(wire);
		assertThat(done).containsEntry("cancelled", true);
		assertThat(done).as("取消终帧不得出现 truncated（缺键 = 未截断）")
			.doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
	}

	// ── ②′ 模型输出截断（finish_reason=length）：实时 + 持久两面同判据 ─────────

	@Test
	void finishWithLengthMarksTruncatedInMemorySnapshotAndDoneFrame() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(reasoning("先想"), chunk("半截回答"),
				terminal("length")));

		FrameWire wire = runTurn();

		AssistantMessage assistant = lastMemoryAssistant();
		assertThat(assistant.getText()).as("正文不被截断改写").isEqualTo("半截回答");
		assertThat(assistant.getMetadata()).as("length 截断是持久事实：最终 assistant metadata")
			.containsEntry(ResilientChatService.TRUNCATED_KEY, true)
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "先想");
		assertThat(lastSnapshotAssistant().getMetadata()).as("快照与记忆同源").containsEntry(
				ResilientChatService.TRUNCATED_KEY, true);
		assertThat(doneFrame(wire)).containsEntry("truncated", true);
		assertThat(this.store.get(RUN_ID).getStatus()).isEqualTo(RunSnapshot.DONE);
	}

	@Test
	void finishWithStopDoesNotMarkTruncated() {
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("完整回答"), terminal("stop")));

		FrameWire wire = runTurn();

		assertThat(lastMemoryAssistant().getMetadata()).doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
		assertThat(lastSnapshotAssistant().getMetadata()).doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
		assertThat(doneFrame(wire)).as("正常 stop 不是截断").doesNotContainKey(ResilientChatService.TRUNCATED_KEY);
	}

	// ── ③ 记忆整体覆盖写路径（convergeMemory）不许吃掉元数据 ──────────────────

	@Test
	void convergeMemoryKeepsPreviousRoundsReasoningWhileAppendingTheNewOne() {
		RunSnapshot seeded = this.store.get(RUN_ID);
		// 续跑快照 = 完整历史，含本轮用户消息：终态投影按"最后一个真实 user"划出本轮边界，
		// 上一轮的 assistant 不属于本轮 transcript（本轮 emitter 里没有它的段落）。
		seeded.setMessageJson(this.codec.serializeAll(List.of(new UserMessage("上一轮的问题"),
				AssistantMessage.builder()
					.content("上一轮的回答")
					.properties(Map.of(ResilientChatService.REASONING_METADATA_KEY, "上一轮的思考"))
					.build(),
				new UserMessage("1+1 为什么等于 2？"))));
		this.store.save(seeded);

		when(this.chatModel.stream(any(Prompt.class)))
			.thenReturn(Flux.just(reasoning("这一轮的思考"), chunk("这一轮的回答"), terminal("stop")));

		runTurn();

		List<Message> written = memoryWrite();
		assertThat(written).hasSize(4);
		assertThat(written.get(1).getMetadata()).as("历史轮次的思考不因整体覆盖写而丢失")
			.containsEntry(ResilientChatService.REASONING_METADATA_KEY, "上一轮的思考");
		assertThat(written.get(3).getMetadata()).containsEntry(ResilientChatService.REASONING_METADATA_KEY,
				"这一轮的思考");
	}

	// ── Task 2：长期记忆只投影宿主工具对并保留业务事实 ─────────────────────

	@Test
	void hostStartExportPairIsOmittedFromMemoryAndProjectedAsBusinessFacts() {
		String hostId = "host-start-export-" + RUN_ID + "-77";
		PendingToolCall pending = exportPending(hostId);
		List<Message> history = new ArrayList<>();
		history.add(new UserMessage("导出配置"));
		history.add(assistantWithToolCalls(List.of(
				new AssistantMessage.ToolCall(hostId, "function", "start_export", "{\"taskId\":\"77\"}"))));
		history.add(toolResponses(new ToolResponseMessage.ToolResponse(hostId, "start_export",
				"导出作业已创建（作业 #88）。")));

		List<Message> written = convergeStoredHistory(history, AiContext.of("export", "EXPORT", "SELECT_DEFS",
				77L, null), pending);

		String facts = factText(written);
		assertThat(facts).as("宿主导出工具对省略后保留最终事实 target 的实际业务字段")
			.contains("内部记忆业务事实（非用户输入）", "导出作业：", "taskId=77", "jobId=88",
					"defCodes=[CFG_A, CFG_B]", "configSummary=CFG_A（配置甲）、CFG_B（配置乙）",
					"conditions=", "conditionSummary=计税单元：0021")
			.doesNotContain("files", "serverFiles");
		assertThat(written).as("内存窗口不得再有宿主工具调用或响应")
			.noneMatch(message -> message instanceof AssistantMessage assistant
					&& assistant.getToolCalls().stream().anyMatch(call -> hostId.equals(call.id())))
			.noneMatch(message -> message instanceof ToolResponseMessage response
					&& response.getResponses().stream().anyMatch(item -> hostId.equals(item.id())));
		assertNoOrphanToolResponses(written);
		assertThat(String.join("\n", this.store.get(RUN_ID).getMessageJson()))
			.as("快照仍保留宿主工具对原文").contains(hostId, "导出作业已创建（作业 #88）。");
		PendingToolCall stored = this.store.pending(RUN_ID, hostId);
		assertThat(stored.getStatus()).isEqualTo(PendingToolCall.EXECUTED);
		assertThat(stored.effectiveOutcome()).isEqualTo(ToolOutcome.OK);
		assertThat(stored.getPreflight()).containsKey(HostLaunchFinalFact.PREFLIGHT_KEY);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<TranscriptEntry>> entries = ArgumentCaptor.forClass(List.class);
		verify(this.transcript, atLeastOnce()).isAppended(eq(SESSION_ID), eq(TENANT_ID), eq(USER_ID),
				entries.capture(), anyLong());
		List<TranscriptEntry> transcriptEntries = entries.getAllValues().stream().flatMap(List::stream).toList();
		assertThat(transcriptEntries).as("Transcript 仍包含宿主 assistant 工具调用")
			.anyMatch(entry -> "assistant".equals(entry.kind())
					&& entry.toolCalls().stream().anyMatch(call -> hostId.equals(call.id())));
		assertThat(transcriptEntries).as("Transcript 仍包含宿主工具结果条目")
			.anyMatch(entry -> "tool".equals(entry.kind()) && hostId.equals(entry.toolCallId()));
	}

	@Test
	void precheckSelectionAndNativeStartReviewFactsKeepTheirOwnFields() {
		String precheckId = "host-start-precheck-" + RUN_ID + "-77";
		String selectionId = "host-def-form-" + RUN_ID + "-77";
		String reviewId = "call-start-review-" + RUN_ID + "-77";
		PendingToolCall precheck = precheckPending(precheckId);
		PendingToolCall selection = frontendPending(selectionId, "{\"defCodes\":[\"CFG_A\",\"CFG_B\"]}");
		PendingToolCall review = nativeStartReviewPending(reviewId,
				"{\"taskId\":\"77\",\"reviewerId\":\"501\",\"reviewerName\":\"审核员甲\","
						+ "\"reviewStatus\":\"PENDING_REVIEW\",\"currentStep\":\"REVIEW\",\"reviewPrecheckJobId\":\"88\"}");
		List<Message> history = new ArrayList<>();
		history.add(new UserMessage("导入并复核"));
		history.add(assistantWithToolCalls(List.of(
				new AssistantMessage.ToolCall(precheckId, "function", "start_precheck", "{\"taskId\":\"77\"}"),
				new AssistantMessage.ToolCall(selectionId, "function", AiToolNames.GENERATIVE_FORM, "{}"),
				new AssistantMessage.ToolCall(reviewId, "function", AiToolNames.START_REVIEW,
						"{\"reviewerId\":\"501\"}"))));
		history.add(toolResponses(
				new ToolResponseMessage.ToolResponse(precheckId, "start_precheck", "预检作业已创建（作业 #89）。"),
				new ToolResponseMessage.ToolResponse(selectionId, AiToolNames.GENERATIVE_FORM,
						"{\"defCodes\":[\"CFG_A\",\"CFG_B\"]}"),
				new ToolResponseMessage.ToolResponse(reviewId, AiToolNames.START_REVIEW,
						"{\"taskId\":\"77\",\"reviewerId\":\"501\",\"reviewerName\":\"审核员甲\","
								+ "\"reviewStatus\":\"PENDING_REVIEW\",\"currentStep\":\"REVIEW\",\"reviewPrecheckJobId\":\"88\"}")));

		List<Message> written = convergeStoredHistory(history, AiContext.of("import", "IMPORT", "UPLOAD", 77L, null),
				precheck, selection, review);

		String facts = factText(written);
		String precheckLine = facts.lines().filter(line -> line.startsWith("- 预检作业：")).findFirst().orElseThrow();
		assertThat(precheckLine).contains("taskId=77", "jobId=89", "mode=ZIP", "defCodes=[CFG_A, CFG_B]",
						"configSummary=CFG_A（配置甲）、CFG_B（配置乙）", "files=", "serverFiles=", "fileName=a.xlsx",
						"fileName=b.xlsx")
			.doesNotContain("importMode", "conditions=", "conditionSummary=");
		assertThat(facts).as("选择事实取 submittedValues.defCodes").contains("- 配置选择：defCodes=[CFG_A, CFG_B]");
		String reviewLine = facts.lines().filter(line -> line.startsWith("- 复核：")).findFirst().orElseThrow();
		assertThat(reviewLine).contains("taskId=77", "reviewerId=501", "reviewerName=审核员甲",
						"reviewStatus=PENDING_REVIEW", "currentStep=REVIEW", "reviewPrecheckJobId=88")
			.doesNotContain("reviewerId=null", "reviewName", "host-review-assign-form-");
		assertThat(written).noneMatch(message -> message instanceof AssistantMessage assistant
				&& assistant.getToolCalls().stream().anyMatch(call -> precheckId.equals(call.id())
						|| selectionId.equals(call.id()) || reviewId.equals(call.id())));
		assertThat(written).noneMatch(message -> message instanceof ToolResponseMessage response
				&& response.getResponses().stream().anyMatch(item -> precheckId.equals(item.id())
						|| selectionId.equals(item.id()) || reviewId.equals(item.id())));
		assertNoOrphanToolResponses(written);
	}

	@Test
	void mixedHostAndOrdinaryToolPairsPreserveOrdinaryPairAndHostIssuedIsNotEnough() {
		String hostId = "host-start-export-" + RUN_ID + "-77";
		String ordinaryId = "call-model-check-job";
		PendingToolCall host = exportPending(hostId);
		PendingToolCall ordinary = ordinaryPending(ordinaryId, "check_job_status", true, "普通模型结果");
		List<Message> history = new ArrayList<>();
		history.add(new UserMessage("查进度并导出"));
		history.add(assistantWithToolCalls(List.of(
				new AssistantMessage.ToolCall(hostId, "function", "start_export", "{\"taskId\":\"77\"}"),
				new AssistantMessage.ToolCall(ordinaryId, "function", "check_job_status", "{\"jobId\":\"88\"}"))));
		history.add(toolResponses(
				new ToolResponseMessage.ToolResponse(hostId, "start_export", "导出作业已创建（作业 #88）。"),
				new ToolResponseMessage.ToolResponse(ordinaryId, "check_job_status", "普通模型结果")));

		List<Message> written = convergeStoredHistory(history, AiContext.of("export", "EXPORT", "SELECT_DEFS",
				77L, null), host, ordinary);

		AssistantMessage mixed = written.stream()
			.filter(AssistantMessage.class::isInstance)
			.map(AssistantMessage.class::cast)
			.filter(AssistantMessage::hasToolCalls)
			.findFirst()
			.orElseThrow(() -> new AssertionError("普通模型工具调用必须保留"));
		assertThat(mixed.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly(ordinaryId);
		@SuppressWarnings("unchecked")
		Map<String, Object> states = (Map<String, Object>) mixed.getMetadata()
			.get(ResilientChatService.TOOL_CALL_STATES_KEY);
		assertThat(states).containsOnlyKeys(ordinaryId);
		List<String> responseIds = written.stream()
			.filter(ToolResponseMessage.class::isInstance)
			.flatMap(message -> ((ToolResponseMessage) message).getResponses().stream())
			.map(ToolResponseMessage.ToolResponse::id)
			.toList();
		assertThat(responseIds).containsExactly(ordinaryId);
		assertThat(written).anySatisfy(message -> assertThat(message)
			.isInstanceOfSatisfying(ToolResponseMessage.class, response ->
					assertThat(response.getResponses()).singleElement()
						.satisfies(item -> assertThat(item.responseData()).isEqualTo("普通模型结果"))));
		assertThat(factText(written)).contains("导出作业：", "taskId=77", "jobId=88");
		assertNoOrphanToolResponses(written);
		assertThat(this.store.pending(RUN_ID, ordinaryId).isHostIssued())
			.as("普通模型 pending 即使被统一 hostIssued=true 也无宿主前缀，不得省略").isTrue();
	}

	@Test
	void ordinaryHostIssuedPendingWithoutHostPrefixIsPreserved() {
		String ordinaryId = "call-model-only";
		PendingToolCall ordinary = ordinaryPending(ordinaryId, "create_task", true, "普通结果");
		List<Message> history = new ArrayList<>();
		history.add(new UserMessage("普通工具调用"));
		history.add(assistantWithToolCalls(List.of(
				new AssistantMessage.ToolCall(ordinaryId, "function", "create_task", "{}"))));
		history.add(toolResponses(new ToolResponseMessage.ToolResponse(ordinaryId, "create_task", "普通结果")));

		List<Message> written = convergeStoredHistory(history, AiContext.empty(), ordinary);

		assertThat(written).anySatisfy(message -> assertThat(message)
			.isInstanceOfSatisfying(AssistantMessage.class, assistant ->
					assertThat(assistant.getToolCalls()).extracting(AssistantMessage.ToolCall::id)
						.containsExactly(ordinaryId)));
		assertThat(written).anySatisfy(message -> assertThat(message)
			.isInstanceOfSatisfying(ToolResponseMessage.class, response ->
					assertThat(response.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
						.containsExactly(ordinaryId)));
		assertThat(written).noneMatch(message -> message instanceof UserMessage user
				&& user.getText().startsWith("内部记忆业务事实"));
		assertNoOrphanToolResponses(written);
	}

	@Test
	void hostPairWithoutFinalFactDoesNotFabricateBusinessFields() {
		String hostId = "host-start-export-" + RUN_ID + "-77";
		PendingToolCall pending = exportPending(hostId);
		pending.setPreflight(Map.of());
		pending.setResultText("");
		List<Message> history = new ArrayList<>();
		history.add(new UserMessage("导出配置"));
		history.add(assistantWithToolCalls(List.of(
				new AssistantMessage.ToolCall(hostId, "function", "start_export", "{\"taskId\":\"77\"}"))));
		history.add(toolResponses(new ToolResponseMessage.ToolResponse(hostId, "start_export", "")));

		List<Message> written = convergeStoredHistory(history, AiContext.empty(), pending);

		assertThat(written).noneMatch(message -> message instanceof AssistantMessage assistant
				&& assistant.getToolCalls().stream().anyMatch(call -> hostId.equals(call.id())));
		assertThat(written).noneMatch(message -> message instanceof ToolResponseMessage response
				&& response.getResponses().stream().anyMatch(item -> hostId.equals(item.id())));
		assertThat(factText(written)).as("缺失 finalFact 时不得编造 target 字段")
			.doesNotContain("taskId=", "jobId=", "defCodes=", "configSummary=", "files=", "serverFiles=");
		assertNoOrphanToolResponses(written);
	}

	// ───────────────────────── 辅助 ─────────────────────────

	private List<Message> convergeStoredHistory(List<Message> history, AiContext context, PendingToolCall... pendings) {
		RunSnapshot seeded = this.store.get(RUN_ID);
		seeded.setMessageJson(this.codec.serializeAll(history));
		seeded.setContext(context == null ? AiContext.empty().toMap() : context.toMap());
		this.store.save(seeded);
		for (PendingToolCall pending : pendings) {
			this.store.seedPending(RUN_ID, pending);
		}
		when(this.chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("最终回答"), terminal("stop")));
		this.store.seedArchive(RUN_ID, FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		SseChatEmitter out = this.registry.of(RUN_ID);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), new ArrayList<>(history), out);
		return memoryWrite();
	}

	private static AssistantMessage assistantWithToolCalls(List<AssistantMessage.ToolCall> calls) {
		return AssistantMessage.builder().content("").toolCalls(calls).build();
	}

	private static ToolResponseMessage toolResponses(ToolResponseMessage.ToolResponse... responses) {
		return ToolResponseMessage.builder().responses(List.of(responses)).build();
	}

	private static String factText(List<Message> messages) {
		return messages.stream()
			.filter(UserMessage.class::isInstance)
			.map(Message::getText)
			.filter(text -> text != null && text.startsWith("内部记忆业务事实"))
			.findFirst()
			.orElse("");
	}

	private static void assertNoOrphanToolResponses(List<Message> messages) {
		Set<String> calls = new HashSet<>();
		Set<String> responses = new HashSet<>();
		for (Message message : messages) {
			if (message instanceof AssistantMessage assistant) {
				for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
					calls.add(call.id());
				}
			}
			if (message instanceof ToolResponseMessage response) {
				for (ToolResponseMessage.ToolResponse item : response.getResponses()) {
					responses.add(item.id());
				}
			}
		}
		assertThat(responses).as("不得存在无 assistant tool_call 的孤儿 tool response").isSubsetOf(calls);
	}

	private static PendingToolCall exportPending(String toolCallId) {
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("taskId", "77");
		target.put("jobId", "88");
		target.put("defCodes", List.of("CFG_A", "CFG_B"));
		target.put("configSummary", "CFG_A（配置甲）、CFG_B（配置乙）");
		target.put("conditions", Map.of("fields", List.of(Map.of("fieldCode", "taxCalcCommunityCode",
				"operator", "IN", "value", List.of("0021")))));
		target.put("conditionSummary", "计税单元：0021");
		HostLaunchFinalFact fact = new HostLaunchFinalFact(target, "导出作业已创建（作业 #88）。");
		PendingToolCall pending = hostPending(toolCallId, "start_export", PendingToolCall.KIND_CONFIRM,
				PendingToolCall.EXECUTED);
		pending.setResultText(fact.message());
		pending.setPreflight(Map.of(HostLaunchFinalFact.PREFLIGHT_KEY, fact.toMap()));
		return pending;
	}

	private static PendingToolCall precheckPending(String toolCallId) {
		Map<String, Object> target = new LinkedHashMap<>();
		target.put("taskId", "77");
		target.put("jobId", "89");
		target.put("mode", "ZIP");
		target.put("defCodes", List.of("CFG_A", "CFG_B"));
		target.put("configSummary", "CFG_A（配置甲）、CFG_B（配置乙）");
		target.put("files", List.of(Map.of("uploadFileId", "up-1", "fileName", "import.zip", "type", "zip",
				"coveredDefCodes", List.of("CFG_A", "CFG_B"))));
		target.put("serverFiles", List.of(
				Map.of("defCode", "CFG_A", "fileName", "a.xlsx", "fileType", "excel"),
				Map.of("defCode", "CFG_B", "fileName", "b.xlsx", "fileType", "excel")));
		HostLaunchFinalFact fact = new HostLaunchFinalFact(target, "预检作业已创建（作业 #89）。");
		PendingToolCall pending = hostPending(toolCallId, "start_precheck", PendingToolCall.KIND_CONFIRM,
				PendingToolCall.EXECUTED);
		pending.setResultText(fact.message());
		pending.setPreflight(Map.of(HostLaunchFinalFact.PREFLIGHT_KEY, fact.toMap()));
		return pending;
	}

	private static PendingToolCall frontendPending(String toolCallId, String resultText) {
		PendingToolCall pending = hostPending(toolCallId, AiToolNames.GENERATIVE_FORM, PendingToolCall.KIND_FRONTEND,
				PendingToolCall.FRONTEND_RESULT);
		pending.setResultText(resultText);
		return pending;
	}

	private static PendingToolCall nativeStartReviewPending(String toolCallId, String resultText) {
		PendingToolCall pending = ordinaryPending(toolCallId, AiToolNames.START_REVIEW, false, resultText);
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.APPROVED);
		pending.setArguments("{\"reviewerId\":\"501\"}");
		return pending;
	}

	private static PendingToolCall ordinaryPending(String toolCallId, String name, boolean hostIssued,
			String resultText) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setType("function");
		pending.setKind(PendingToolCall.KIND_BACKEND);
		pending.setStatus(PendingToolCall.EXECUTED);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setExecuted(true);
		pending.setHostIssued(hostIssued);
		pending.setTranscriptSegmentRequired(false);
		pending.setResultText(resultText);
		return pending;
	}

	private static PendingToolCall hostPending(String toolCallId, String name, String kind, String status) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName(name);
		pending.setType("function");
		pending.setKind(kind);
		pending.setStatus(status);
		pending.setOutcome(ToolOutcome.OK.wire());
		pending.setExecuted(true);
		pending.setHostIssued(true);
		pending.setTranscriptSegmentRequired(false);
		return pending;
	}

	private FrameWire runTurn() {
		this.store.seedArchive(RUN_ID, FrameContract.fixture("start", 1L, "runId", RUN_ID, "sessionId", SESSION_ID));
		SseChatEmitter out = this.registry.of(RUN_ID);
		FrameWire wire = FrameWire.attachTo(out);
		this.service.driveResumed(RUN_ID, SESSION_ID, AiContext.empty(), List.of(new UserMessage("1+1 为什么等于 2？")),
				out);
		wire.frames();
		return wire;
	}

	/** 终帧（done），断言本轮确实产出终态；缺帧直接失败。 */
	private static Map<String, Object> doneFrame(FrameWire wire) {
		return wire.frames().stream()
			.filter(frame -> "done".equals(frame.get("type")))
			.findFirst()
			.orElseThrow(() -> new AssertionError("本轮没有 done 终帧：" + wire.types()));
	}

	@SuppressWarnings("unchecked")
	private List<Message> memoryWrite() {
		ArgumentCaptor<List<Message>> captor = ArgumentCaptor.forClass(List.class);
		verify(this.chatMemory).add(eq(SESSION_ID), captor.capture());
		return captor.getValue();
	}

	private AssistantMessage lastMemoryAssistant() {
		List<Message> written = memoryWrite();
		Message last = written.get(written.size() - 1);
		assertThat(last).isInstanceOf(AssistantMessage.class);
		return (AssistantMessage) last;
	}

	private AssistantMessage lastSnapshotAssistant() {
		List<Message> snapshot = this.codec.deserializeAll(this.store.get(RUN_ID).getMessageJson());
		return (AssistantMessage) snapshot.get(snapshot.size() - 1);
	}

	private static ChatResponse reasoning(String text) {
		return new ChatResponse(List.of(new Generation(
				AssistantMessage.builder().content("").properties(Map.of("reasoningContent", text)).build())));
	}

	private static ChatResponse chunk(String text) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content(text).build())));
	}

	private static ChatResponse terminal(String finishReason) {
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").build(),
				ChatGenerationMetadata.builder().finishReason(finishReason).build())));
	}

}
