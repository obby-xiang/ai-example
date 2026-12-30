package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ErrorBodyFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.MessageSource;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T2b-D#2：{@code GET /api/ai/runs/current?sessionId=} 的 HTTP 契约。
 *
 * <p>三分支语义（红队 D1）：已超时 → 条目 {@code entryStatus=TIMEOUT}；他端已提交 →
 * {@code entryStatus=FRONTEND_RESULT}；进程已死 → 索引键 TTL 过期缺失 → 明确空态。
 * {@code awaitingExternal} 按 {@code ResumeService} 的 unresolvedExternal 口径
 * （PENDING 且非 BACKEND）计算 —— 快照 SUSPENDED 但条目全决的中间态必须为 false。
 */
class AiControllerRunsCurrentTest {

	private final RunStore runStore = mock(RunStore.class);

	/** 事件日志末号唯一来源（RunStore 不再持有事件面）。 */
	private final com.example.configmgr.ai.run.FrameStore frameStore =
			mock(com.example.configmgr.ai.run.FrameStore.class);

	private final AiController controller = controller();

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller).build();

	@Test
	void missingSessionIdIsBadRequest() throws Exception {
		mockMvc.perform(get("/api/ai/runs/current"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "  "))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));
	}

	@Test
	void missingIndexReturnsExplicitEmptyState() throws Exception {
		when(this.runStore.sessionCurrentRunId("1001")).thenReturn(null);

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.found").value(false))
			.andExpect(jsonPath("$.data.runId").doesNotExist())
			.andExpect(jsonPath("$.data.snapshotStatus").doesNotExist())
			.andExpect(jsonPath("$.data.pendingEntries").isEmpty())
			.andExpect(jsonPath("$.data.unresolvedExternal").isEmpty())
			.andExpect(jsonPath("$.data.awaitingExternal").value(false))
			// archiveMaxSeq 是 Java long → 线上十进制字符串；数字断言会被 MockMvc 重映射而假绿
			.andExpect(jsonPath("$.data.archiveMaxSeq").isString())
			.andExpect(jsonPath("$.data.archiveMaxSeq").value("0"));
	}

	@Test
	void staleIndexWithMissingSnapshotReturnsEmptyState() throws Exception {
		// 索引残留边界：索引在但快照已消失，同样落明确空态
		when(this.runStore.sessionCurrentRunId("1001")).thenReturn("r-1");
		when(this.runStore.get("r-1")).thenReturn(null);

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.found").value(false));
	}

	@Test
	void suspendedWithPendingFrontendEntryIsAwaitingExternal() throws Exception {
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(pending("c-1", PendingToolCall.PENDING,
				PendingToolCall.KIND_FRONTEND)));
		this.runStore.get("r-1").setContext(com.example.configmgr.ai.tool.AiContext.of(
				"export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of()).toMap());
		when(this.frameStore.lastSeqIfKnown("r-1")).thenReturn(java.util.OptionalLong.of(42L));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.found").value(true))
			.andExpect(jsonPath("$.data.runId").value("r-1"))
			.andExpect(jsonPath("$.data.snapshotStatus").value(RunSnapshot.SUSPENDED))
			.andExpect(jsonPath("$.data.context.taskId").value("42"))
			.andExpect(jsonPath("$.data.context.step").value("EXPORT"))
			.andExpect(jsonPath("$.data.pendingEntries[0].toolCallId").value("c-1"))
			.andExpect(jsonPath("$.data.pendingEntries[0].entryStatus").value(PendingToolCall.PENDING))
			.andExpect(jsonPath("$.data.pendingEntries[0].kind").value(PendingToolCall.KIND_FRONTEND))
			.andExpect(jsonPath("$.data.pendingEntries[0].name").value("generative_form"))
			.andExpect(jsonPath("$.data.pendingEntries[0].arguments").value("{}"))
			.andExpect(jsonPath("$.data.unresolvedExternal[0]").value("c-1"))
			.andExpect(jsonPath("$.data.awaitingExternal").value(true))
			.andExpect(jsonPath("$.data.archiveMaxSeq").isString())
			.andExpect(jsonPath("$.data.archiveMaxSeq").value("42"));
	}

	@Test
	void pendingEntryArgumentsProjectRootNumericTaskIdToString() throws Exception {
		PendingToolCall export = pending("c-export", PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM);
		export.setName("start_export");
		export.setArguments("{\"taskId\":123,\"free\":1.2300}");
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(export));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].arguments")
				.value("{\"taskId\":\"123\",\"free\":1.2300}"));
	}

	@Test
	void timedOutEntryIsReportedAsTimeout() throws Exception {
		// 分支一：已超时 —— 等待循环把条目置 TIMEOUT， awaitingExternal 必须翻成 false
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(pending("c-1", PendingToolCall.TIMEOUT,
				PendingToolCall.KIND_CONFIRM)));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].entryStatus").value(PendingToolCall.TIMEOUT))
			.andExpect(jsonPath("$.data.unresolvedExternal").isEmpty())
			.andExpect(jsonPath("$.data.awaitingExternal").value(false));
	}

	@Test
	void decidedEntryDisambiguatesSuspendedSnapshot() throws Exception {
		// 分支二 + 红队 D1：快照仍 SUSPENDED 但条目已被他端提交（FRONTEND_RESULT）——
		// 中间态不得误判为"仍在等待外部输入"
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(pending("c-1", PendingToolCall.FRONTEND_RESULT,
				PendingToolCall.KIND_FRONTEND)));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].entryStatus").value(PendingToolCall.FRONTEND_RESULT))
			.andExpect(jsonPath("$.data.awaitingExternal").value(false));
	}

	@Test
	void backendPendingEntryDoesNotCountAsUnresolvedExternal() throws Exception {
		// unresolvedExternal 口径（对齐 ResumeService）：BACKEND 条目即便 PENDING 也不计入
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(pending("c-1", PendingToolCall.PENDING,
				PendingToolCall.KIND_BACKEND)));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].entryStatus").value(PendingToolCall.PENDING))
			.andExpect(jsonPath("$.data.unresolvedExternal").isEmpty())
			.andExpect(jsonPath("$.data.awaitingExternal").value(false));
	}

	@Test
	void pendingEntryOmitsRemovedIrreversibleKey() throws Exception {
		PendingToolCall export = pending("c-1", PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM);
		export.setName("start_export");
		PendingToolCall create = pending("c-2", PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM);
		create.setName("create_task");
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(export, create));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].name").value("start_export"))
			.andExpect(jsonPath("$.data.pendingEntries[0].irreversible").doesNotExist())
			.andExpect(jsonPath("$.data.pendingEntries[1].name").value("create_task"))
			.andExpect(jsonPath("$.data.pendingEntries[1].irreversible").doesNotExist());
	}

	@Test
	void pendingEntryCarriesPreflightReportForRefreshRestore() throws Exception {
		// MAJOR-1（收口）：刷新恢复走的是本端点；预检报告必须随条目下发，
		// 否则卡面能批准但看不到"批准的是哪一版预检"（实时 SSE 有、刷新路径没有）。
		PendingToolCall call = pending("c-1", PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM);
		call.setPreflight(Map.of("target", Map.of("taskId", 7L, "title", "订单配置导入"), "checks",
				List.of(Map.of("name", "任务存在", "pass", true, "detail", "")),
				"impact", "将发布 1 个配置定义 · 影响 12,480 行数据", "reportHash", "3a9f2b1c"));
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(call));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].preflight.reportHash").value("3a9f2b1c"))
			.andExpect(jsonPath("$.data.pendingEntries[0].preflight.impact")
				.value("将发布 1 个配置定义 · 影响 12,480 行数据"))
			.andExpect(jsonPath("$.data.pendingEntries[0].preflight.checks[0].name").value("任务存在"))
			// preflight.target.taskId 在线上是字符串（long → string），钉类型与字面值
			.andExpect(jsonPath("$.data.pendingEntries[0].preflight.target.taskId").isString())
			.andExpect(jsonPath("$.data.pendingEntries[0].preflight.target.taskId").value("7"))
			.andExpect(jsonPath("$.data.awaitingExternal").value(true));
	}

	@Test
	void pendingEntryWithoutPreflightReportsAnEmptyObjectInsteadOfInventingFacts() throws Exception {
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(pending("c-1", PendingToolCall.PENDING,
				PendingToolCall.KIND_FRONTEND)));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			// 形状固定：没有预检时给空对象（不省略键、也不编造 reportHash/impact/checks）
			.andExpect(jsonPath("$.data.pendingEntries[0].preflight").isMap())
			.andExpect(jsonPath("$.data.pendingEntries[0].preflight").isEmpty());
	}

	@Test
	void pendingEntryCarriesRequestEmittedFlagForRefreshRestore() throws Exception {
		// L0（2026-10-21 裁决 A）：刷新恢复只为"请求帧已发"的条目建卡 —— 该位必须随本端点透出。
		PendingToolCall call = pending("c-1", PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM);
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(call));

		// 未发射（旧实例 / 还没轮到的卡）：req=false；reqAtMs 为 null 时被全局 NON_NULL 省略，
		// 实际形状是"缺键"而非"键在值空"——未知只能表现为缺键，绝不折算成 0。
		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].req").value(false))
			.andExpect(jsonPath("$.data.pendingEntries[0].reqAtMs").doesNotExist());

		// 发射后：req=true + 置位时刻
		call.setReq(Boolean.TRUE);
		call.setReqAtMs(1_790_000_000_000L);
		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].req").value(true))
			.andExpect(jsonPath("$.data.pendingEntries[0].reqAtMs").isString())
			.andExpect(jsonPath("$.data.pendingEntries[0].reqAtMs").value("1790000000000"));
	}

	@Test
	void pendingEntriesCarryTheRealThreeValuedKind() throws Exception {
		// L0（2026-10-21 裁决 B）：kind 是**三值原文** —— 未执行的后端条目同样是 PENDING，
		// 前端按 kind 过滤（旧前端把它整批画成前端挂起卡），本端点不得做二值折叠。
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED,
				List.of(pending("c-confirm", PendingToolCall.PENDING, PendingToolCall.KIND_CONFIRM),
						pending("c-front", PendingToolCall.PENDING, PendingToolCall.KIND_FRONTEND),
						pending("c-back", PendingToolCall.PENDING, PendingToolCall.KIND_BACKEND)));

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.pendingEntries[0].kind").value(PendingToolCall.KIND_CONFIRM))
			.andExpect(jsonPath("$.data.pendingEntries[1].kind").value(PendingToolCall.KIND_FRONTEND))
			.andExpect(jsonPath("$.data.pendingEntries[2].kind").value(PendingToolCall.KIND_BACKEND))
			// BACKEND 条目不计入 unresolvedExternal（既有口径不变）
			.andExpect(jsonPath("$.data.unresolvedExternal.length()").value(2));
	}

	private void seedIndex(String sessionId, String runId, String status, List<PendingToolCall> pendings) {
		seedIndex(sessionId, runId, status, pendings, null);
	}

	private void seedIndex(String sessionId, String runId, String status, List<PendingToolCall> pendings,
			String language) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(runId);
		snapshot.setSessionId(sessionId);
		snapshot.setStatus(status);
		snapshot.setLanguage(language);
		when(this.runStore.sessionCurrentRunId(sessionId)).thenReturn(runId);
		when(this.runStore.get(runId)).thenReturn(snapshot);
		when(this.runStore.pendings(runId)).thenReturn(pendings);
		when(this.runStore.pendingsLenient(runId)).thenReturn(pendings);
		when(this.frameStore.lastSeqIfKnown(runId)).thenReturn(java.util.OptionalLong.of(0L));
	}

	/**
	 * AR-10（批次3 补齐）：24h <b>只可见化</b> —— 卡面剩余时间只能来自后端对
	 * {@code ai:run:<runId>} 的只读 {@code PTTL} 推导，前端不得用 24h 常量另算一套。
	 *
	 * <p>本用例锁两件事：① 已知剩余寿命 ⇒ 两个 additive 键（剩余毫秒 + 到期时刻）按十进制字符串随载荷下发；
	 * ② 读不到（键刚过期 / 读失败 / 无 TTL）⇒ 值为 null 被全局 NON_NULL 省略为缺键（"未知"，不是 0）。
	 */
	@Test
	void snapshotTtlRemainingIsExposedWithoutTouchingTheTtl() throws Exception {
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(pending("c-1", PendingToolCall.PENDING,
				PendingToolCall.KIND_CONFIRM)));
		when(this.runStore.runKeyTtlRemainingMs("r-1")).thenReturn(3_600_000L);

		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.found").value(true))
			// snapshotRemainingMs/snapshotExpiresAt 都是 Long（线上十进制字符串）
			.andExpect(jsonPath("$.data.snapshotRemainingMs").isString())
			.andExpect(jsonPath("$.data.snapshotRemainingMs").value("3600000"))
			.andExpect(jsonPath("$.data.snapshotExpiresAt").isString());

		// 未知寿命：两键为 null，被全局 NON_NULL 省略 ⇒ 缺键 —— 前端据此"不显示时间"，
		// 绝不折算成 0（0 = 引导用户以为已到期）
		when(this.runStore.runKeyTtlRemainingMs("r-1")).thenReturn(null);
		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.snapshotRemainingMs").doesNotExist())
			.andExpect(jsonPath("$.data.snapshotExpiresAt").doesNotExist());

		// 空态分支同样缺键（未知不伪装成 0）
		when(this.runStore.sessionCurrentRunId("1002")).thenReturn(null);
		mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1002"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.snapshotRemainingMs").doesNotExist())
			.andExpect(jsonPath("$.data.snapshotExpiresAt").doesNotExist());
	}

	/**
	 * M-3：{@code archiveMaxSeq} 的 <b>FrameStore 生产分支</b>（此前只测了 frameStore=null 的回落分支）。
	 * 事件日志迁移后新写只进 Stream，末号必须问 FrameStore；回落值 42 必须被 77 覆盖。
	 */
	@Test
	void archiveMaxSeqPrefersTheFrameStoreWhenInjected() throws Exception {
		AiController controller = controller();
		com.example.configmgr.ai.run.FrameStore frameStore = mock(com.example.configmgr.ai.run.FrameStore.class);
		when(frameStore.lastSeqIfKnown("r-1")).thenReturn(java.util.OptionalLong.of(77L));
		org.springframework.test.util.ReflectionTestUtils.setField(controller, "frameStore", frameStore);
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of());
		when(this.frameStore.lastSeqIfKnown("r-1")).thenReturn(java.util.OptionalLong.of(42L));

		mvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.archiveMaxSeq").isString())
			.andExpect(jsonPath("$.data.archiveMaxSeq").value("77"));
	}

	/** I-1：末号读失败不得回 0（前端会当全量回放锚点）；端点必须 503 + degraded。 */
	@Test
	void archiveMaxSeqUnknownReturns503InsteadOfZero() throws Exception {
		AiController controller = controller();
		com.example.configmgr.ai.run.FrameStore frameStore = mock(com.example.configmgr.ai.run.FrameStore.class);
		when(frameStore.lastSeqIfKnown("r-1")).thenReturn(java.util.OptionalLong.empty());
		org.springframework.test.util.ReflectionTestUtils.setField(controller, "frameStore", frameStore);
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of());

		mvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"))
			.andExpect(jsonPath("$.message").value("AI 服务暂不可用，请稍后重试。"))
			.andExpect(jsonPath("$.degraded").value(true));
	}

	@Test
	void archiveTailFailureUsesEnglishRecordLanguageAgainstChineseRequest() throws Exception {
		assertArchiveTailFailureMessage(RequestContext.EN, RequestContext.ZH,
				"The AI service is temporarily unavailable. Please try again later.");
	}

	@Test
	void archiveTailFailureUsesChineseRecordLanguageAgainstEnglishRequest() throws Exception {
		assertArchiveTailFailureMessage(RequestContext.ZH, RequestContext.EN, "AI 服务暂不可用，请稍后重试。");
	}

	private void assertArchiveTailFailureMessage(String recordLanguage, String requestLanguage, String expectedMessage)
			throws Exception {
		org.springframework.test.util.ReflectionTestUtils.setField(this.controller, "errorBodyFactory", errorBodyFactory());
		seedIndex("1001", "r-1", RunSnapshot.SUSPENDED, List.of(), recordLanguage);
		when(this.frameStore.lastSeqIfKnown("r-1")).thenReturn(java.util.OptionalLong.empty());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), requestLanguage)) {
			this.mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001"))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"))
				.andExpect(jsonPath("$.message").value(expectedMessage))
				.andExpect(jsonPath("$.degraded").value(true));
		}
	}

	private static PendingToolCall pending(String toolCallId, String status, String kind) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId(toolCallId);
		pending.setName("generative_form");
		pending.setKind(kind);
		pending.setArguments("{}");
		pending.setStatus(status);
		return pending;
	}

	/** 只装配被测端点用得到的依赖（其余为桩：本用例不发模型请求、不读 Redis）。 */
	private AiController controller() {
		AiController built = new AiController(mock(AiAvailability.class), provider(), provider(), provider(), mock(ChatMemory.class),
				mock(SessionGate.class), mock(ConfirmGate.class), this.runStore,
				mock(RunRegistry.class), mock(CancellationRegistry.class), mock(RedisAvailability.class),
				mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		org.springframework.test.util.ReflectionTestUtils.setField(built, "frameStore", this.frameStore);
		return built;
	}

	private static ErrorBodyFactory errorBodyFactory() {
		ResourceBundleMessageSource source = new ResourceBundleMessageSource();
		source.setBasename("messages");
		source.setDefaultEncoding(StandardCharsets.UTF_8.name());
		source.setFallbackToSystemLocale(false);
		DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
		beans.registerSingleton(MessageSource.class.getName(), source);
		return new ErrorBodyFactory(beans.getBeanProvider(MessageSource.class));
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
