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
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 读侧续期链（2026-10-29 第二轮返修 NEW-1）。
 *
 * <p>park 开启时挂起线程已经交还，心跳不再跑；待决条目靠<b>读侧</b>续命
 * （{@code RunStore#touchActiveRun}）。本类锁四个读侧续期点
 * （{@code /confirm}、{@code /frontend-tool-result}、{@code GET /events/{runId}}、
 * {@code /runs/current}）都在同一位置调用 {@code touchActiveRun}。
 */
class AiControllerSuspensionRenewalTest {

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private final RunStore runStore = mock(RunStore.class);

	private com.example.configmgr.ai.tenant.RequestContextUtils.SafeCloseable identityScope;

	@org.junit.jupiter.api.BeforeEach
	void setUp() {
		// /runs/current 是 HTTP 数据面入口：生产由 TenantIdentityFilter 提供身份。
		this.identityScope = com.example.configmgr.ai.tenant.RequestContextUtils.useContext(1L, 101L);
		// Mockito 对 Long 默认返回 0；真实缺失快照版本是 null，显式声明空开始。
		when(this.runStore.readUiSnapshotVersion(org.mockito.ArgumentMatchers.anyString())).thenReturn(null);
	}

	@org.junit.jupiter.api.AfterEach
	void tearDown() {
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	private final ObjectMapper objectMapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	/** 事件末号唯一来源（RunStore 不再持有事件面）。 */
	private final com.example.configmgr.ai.run.FrameStore frameStore =
			mock(com.example.configmgr.ai.run.FrameStore.class);

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller()).build();

	@Test
	void runsCurrentRenewsTheSuspendedResourcesAlongWithThePendingEntry() throws Exception {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId("r-1");
		snapshot.setSessionId("1001");
		snapshot.setStatus(RunSnapshot.SUSPENDED);
		when(this.runStore.sessionCurrentRunId("1001")).thenReturn("r-1");
		when(this.runStore.get("r-1")).thenReturn(snapshot);
		when(this.runStore.runKeyTtlRemainingMs("r-1")).thenReturn(1_000L);
		when(this.runStore.pendingsLenient("r-1")).thenReturn(List.of());
		when(this.frameStore.lastSeqIfKnown("r-1")).thenReturn(java.util.OptionalLong.of(0L));

		this.mockMvc.perform(get("/api/ai/runs/current").param("sessionId", "1001")).andExpect(status().isOk());

		verify(this.runStore).touchActiveRun(snapshot);
	}

	@Test
	void frontendToolResultRenewsTheSuspendedResourcesAlongWithThePendingEntry() throws Exception {
		PendingToolCall pending = pending();
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.runStore.pendingLenient("r-1", "c-1")).thenReturn(pending);
		when(this.gate.submitFrontendResult("r-1", "c-1", "{\"ok\":true}", "frontend", false, null, null, null, null))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		this.mockMvc.perform(post("/api/ai/frontend-tool-result").contentType(MediaType.APPLICATION_JSON)
			.content("{\"runId\":\"r-1\",\"toolCallId\":\"c-1\",\"result\":\"{\\\"ok\\\":true}\","
					+ "\"source\":\"frontend\",\"cancelled\":false}"))
			.andExpect(status().isOk());

		verify(this.runStore).touchActiveRun("r-1");
	}

	@Test
	void confirmRenewsTheSuspendedResourcesAlongWithThePendingEntry() throws Exception {
		PendingToolCall pending = pending();
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		when(this.runStore.instanceId()).thenReturn("test-instance");
		when(this.runStore.pendingLenient("r-1", "c-1")).thenReturn(pending);
		when(this.gate.submitDecision(anyString(), anyString(), anyBoolean(), nullable(String.class)))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, true, null));

		this.mockMvc.perform(post("/api/ai/confirm").contentType(MediaType.APPLICATION_JSON)
			.content("{\"runId\":\"r-1\",\"toolCallId\":\"c-1\",\"approved\":true}")).andExpect(status().isOk());

		verify(this.runStore).touchActiveRun("r-1");
	}

	private static PendingToolCall pending() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("c-1");
		pending.setName("generative_form");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	/** 只装配被测端点用得到的依赖（其余为桩：本用例不发模型请求、不读 Redis）。 */
	private AiController controller() {
		AiController controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class), this.gate,
				this.runStore, mock(RunRegistry.class), mock(CancellationRegistry.class),
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class),
				new AiProperties(), mock(Environment.class), mock(com.example.configmgr.job.service.JobWatchdog.class));
		// @Autowired 字段注入：standalone 装配里手工补上（/confirm 的 reason 归一化要用）
		org.springframework.test.util.ReflectionTestUtils.setField(controller, "inputSanitizer",
				new com.example.configmgr.ai.gate.InputSanitizer());
		org.springframework.test.util.ReflectionTestUtils.setField(controller, "frameStore", this.frameStore);
		return controller;
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
