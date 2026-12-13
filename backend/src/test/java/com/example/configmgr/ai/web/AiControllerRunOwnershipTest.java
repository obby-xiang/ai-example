package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.FrameStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.GlobalExceptionHandler;
import com.example.configmgr.job.service.JobWatchdog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * <b>只带 runId 的接口必须核对归属</b>（租户任务2 核心组；设计稿「ID 与归属约束」）。
 *
 * <h2>被钉住的缺陷</h2>
 * {@code /events/{runId}}、{@code /cancel/{runId}}、{@code /pending/{runId}} 这些接口只有一个
 * runId：如果"键里有这条记录"就算数，那么只要猜到/拿到别人的 runId 就能读事件、看待决条目、
 * 甚至取消别人的轮次。runId 不是跨租户唯一性证明（设计稿明说），必须把快照读出来核对
 * {@code tenantId/userId}。
 *
 * <h2>本组口径</h2>
 * 快照存在但归属 ≠ 当前身份 ⇒ 一律按<b>不存在</b>回答（不回显"这一轮在别人手里"）：
 * 事件 404、待决 404、取消不把别人的快照当成自己的（{@code runExists=false}）。
 * 快照未建时，只有当前身份的 {@code sessionGate.currentRunIdStrict(conversationId) == runId}
 * 才能证明"这一轮正在准备"；归档、裸 UUID 等其他证据都不再算数。
 */
class AiControllerRunOwnershipTest {

	private static final String SESSION_ID = "s-ownership";

	private static final String RUN_ID = TestRunIds.of(SESSION_ID, "ownership");

	private static final String MALFORMED_RUN_ID = "run-ownership";

	private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

	private final RunStore store = mock(RunStore.class);

	private final CancellationRegistry cancellations = mock(CancellationRegistry.class);

	private final SessionGate sessionGate = mock(SessionGate.class);

	private final FrameStore frameStore = mock(FrameStore.class);

	private AiController controller;

	private MockMvc mvc;

	private RequestContextUtils.SafeCloseable tenantScope;

	@BeforeEach
	void setUp() {
		this.controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), this.sessionGate,
				mock(ConfirmGate.class), this.store, mock(RunRegistry.class), this.cancellations,
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class), new AiProperties(),
				mock(Environment.class), mock(JobWatchdog.class));
		// 未知/他人轮的 404 判定要读归档末号：生产由 Spring 注入，轻装配必须补非空帧面。
		when(this.frameStore.lastSeqIfKnown(anyString())).thenReturn(OptionalLong.of(0L));
		ReflectionTestUtils.setField(this.controller, "frameStore", this.frameStore);
		when(this.cancellations.cancel(anyString(), anyString()))
			.thenReturn(new CancellationRegistry.CancelResult(true, false, RUN_ID));
		when(this.cancellations.status(anyString())).thenReturn(java.util.Map.of());
		when(this.store.instanceId()).thenReturn("test-instance");
		this.mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller)
			.setControllerAdvice(new GlobalExceptionHandler(new ErrorBodyFactory(provider())))
			.build();
		this.tenantScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void tearDown() {
		if (this.tenantScope != null) {
			this.tenantScope.close();
		}
	}

	@Test
	void eventsEndpointTreatsAnotherIdentitiesRunAsUnknown() throws Exception {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(2L, 202L));

		this.mvc.perform(get("/api/ai/events/{runId}", RUN_ID).accept(MediaType.TEXT_EVENT_STREAM))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));
	}

	@Test
	void pendingEndpointTreatsAnotherIdentitiesRunAsUnknown() throws Exception {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(2L, 202L));

		this.mvc.perform(get("/api/ai/pending/{runId}", RUN_ID))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));

		verify(this.store, never()).pendingsLenient(anyString());
	}

	@Test
	void malformedRunIdReturnsNotFound() throws Exception {
		when(this.frameStore.lastSeqIfKnown(MALFORMED_RUN_ID)).thenReturn(OptionalLong.of(1L));

		this.mvc.perform(get("/api/ai/events/{runId}", MALFORMED_RUN_ID).accept(MediaType.TEXT_EVENT_STREAM))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));
		this.mvc.perform(post("/api/ai/cancel/{runId}", MALFORMED_RUN_ID))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));
		this.mvc.perform(get("/api/ai/pending/{runId}", MALFORMED_RUN_ID))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));

		verify(this.cancellations, never()).cancel(anyString(), anyString());
		verify(this.store, never()).pendingsLenient(anyString());
	}

	@Test
	void preparingRunUsesSessionGateOwnership() {
		when(this.sessionGate.currentRunIdStrict(SESSION_ID)).thenReturn(RUN_ID);

		ResponseEntity<?> response = this.controller.cancel(RUN_ID);

		assertThat(response.getStatusCode().value()).as("准备窗口的归属证明来自会话门，不是归档").isEqualTo(200);
		assertThat(response.getBody()).isInstanceOf(Map.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> body = (Map<String, Object>) response.getBody();
		assertThat(body).containsEntry("cancelled", true).containsEntry("runExists", false);
		verify(this.cancellations).cancel(eq(RUN_ID), eq("test-instance"));
	}

	@Test
	void preparingRunRejectsWhenSessionGateMissing() {
		when(this.frameStore.lastSeqIfKnown(RUN_ID)).thenReturn(OptionalLong.of(1L));
		when(this.sessionGate.currentRunIdStrict(SESSION_ID)).thenReturn(null);

		ResponseEntity<?> cancel = this.controller.cancel(RUN_ID);

		assertThat(cancel.getStatusCode().value()).as("归档有帧但会话门没有这一轮 ⇒ 无归属").isEqualTo(404);
		verify(this.cancellations, never()).cancel(anyString(), anyString());

		ResponseEntity<?> events = this.controller.events(RUN_ID, null);

		assertThat(events.getStatusCode().value()).isEqualTo(404);
		assertThat(events.getBody()).isInstanceOf(Map.class);
		@SuppressWarnings("unchecked")
		Map<String, Object> body = (Map<String, Object>) events.getBody();
		assertThat(body).containsEntry("code", ErrorCodes.UNKNOWN_RUN);
	}

	@Test
	void pendingRequiresOwnedSnapshotOrPreparingProof() throws Exception {
		when(this.store.pendingsLenient(RUN_ID)).thenReturn(List.of(pending()));

		// 1) 快照不存在且会话门没有这一轮 ⇒ 404，不得读取待决条目
		when(this.sessionGate.currentRunIdStrict(SESSION_ID)).thenReturn(null);
		this.mvc.perform(get("/api/ai/pending/{runId}", RUN_ID))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));
		verify(this.store, never()).pendingsLenient(anyString());

		// 2) 快照存在且归属当前身份 ⇒ 正常返回
		when(this.store.get(RUN_ID)).thenReturn(snapshot(1L, 101L));
		this.mvc.perform(get("/api/ai/pending/{runId}", RUN_ID))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data[0].toolCallId").value("call-ownership"));

		// 3) 快照未建但会话门证明这一轮正在准备 ⇒ 允许
		when(this.store.get(RUN_ID)).thenReturn(null);
		when(this.sessionGate.currentRunIdStrict(SESSION_ID)).thenReturn(RUN_ID);
		this.mvc.perform(get("/api/ai/pending/{runId}", RUN_ID))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data[0].toolCallId").value("call-ownership"));
	}

	@Test
	void cancelEndpointDoesNotAdoptAnotherIdentitiesSnapshot() throws Exception {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(2L, 202L));

		// 归属不明 ⇒ 按不存在回答，且<b>不得留下任何取消副作用</b>（取消会中断别人的执行）。
		this.mvc.perform(post("/api/ai/cancel/{runId}", RUN_ID))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN))
			.andExpect(jsonPath("$.cancelled").value(false));
		verify(this.cancellations, never()).cancel(anyString(), anyString());
	}

	@Test
	void cancelStatusEndpointHidesAnotherIdentitiesRun() throws Exception {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(2L, 202L));

		// GET 只回显键形/旗标，属跨身份状态探测面：无归属一律 404，不回显任何字段。
		this.mvc.perform(get("/api/ai/cancel/{runId}", RUN_ID))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));
		verify(this.cancellations, never()).status(anyString());
	}

	@Test
	void theSameIdentityStillSeesItsOwnRun() throws Exception {
		when(this.store.get(RUN_ID)).thenReturn(snapshot(1L, 101L));

		this.mvc.perform(post("/api/ai/cancel/{runId}", RUN_ID))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.runExists").value(true))
			.andExpect(jsonPath("$.statusBeforeCancel").value(RunSnapshot.RUNNING));
	}

	private static RunSnapshot snapshot(long tenantId, long userId) {
		RunSnapshot snapshot = new RunSnapshot();
		snapshot.setRunId(RUN_ID);
		snapshot.setSessionId(SESSION_ID);
		snapshot.setTenantId(tenantId);
		snapshot.setUserId(userId);
		snapshot.setStatus(RunSnapshot.RUNNING);
		return snapshot;
	}

	private static PendingToolCall pending() {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-ownership");
		pending.setName("start_publish");
		pending.setType("function");
		pending.setArguments("{}");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setStatus(PendingToolCall.PENDING);
		return pending;
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
