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
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 结果回灌的执行令牌规则：自动前端条目的结果必须重复条目当前令牌；HITL 表单不受约束。
 */
class FrontendToolResultClaimTokenTest {

	private static final String RUN_ID = "run-token-api";

	private final RunStore store = mock(RunStore.class);

	private final ConfirmGate gate = mock(ConfirmGate.class);

	private MockMvc mvc;

	private RequestContextUtils.SafeCloseable identityScope;

	@BeforeEach
	void setUp() {
		AiController controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class), this.gate, this.store,
				mock(RunRegistry.class), mock(CancellationRegistry.class), mock(RedisAvailability.class),
				mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
				mock(JobWatchdog.class));
		this.mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();
		this.identityScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void tearDown() {
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	@Test
	void autoEntryRejectsDifferentExecutionToken() {
		PendingToolCall pending = autoEntry("token-a", "tab-a");

		assertThat(ConfirmGate.isExecutionTokenMismatch(pending, "token-b", "tab-a")).isTrue();
		assertThat(ConfirmGate.isExecutionTokenMismatch(pending, null, null)).isTrue();
		assertThat(ConfirmGate.isExecutionTokenMismatch(pending, "token-a", "tab-b")).isTrue();
		assertThat(ConfirmGate.isExecutionTokenMismatch(pending, "token-a", "tab-a")).isFalse();
	}

	@Test
	void hitlEntryIgnoresExecutionTokenRule() {
		PendingToolCall pending = autoEntry(null, null);

		assertThat(ConfirmGate.isExecutionTokenMismatch(pending, null, null)).isFalse();
		assertThat(ConfirmGate.isExecutionTokenMismatch(pending, "any-tab-token", "tab-x")).isFalse();
	}

	@Test
	void tokenMismatchReturnsConflictWithoutExecuting() throws Exception {
		seedOwnedRun();
		when(this.store.instanceId()).thenReturn("test-instance");
		PendingToolCall pending = autoEntry("token-a", "tab-a");
		when(this.store.pendingLenient(RUN_ID, "call-nav")).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN_ID), eq("call-nav"), any(), any(), eq(false), any(), any(),
				eq("token-b"), eq("tab-a")))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.TOKEN_MISMATCH, pending, false, null));

		this.mvc
			.perform(post("/api/ai/frontend-tool-result").contentType("application/json")
				.content(resultBody("token-b", "tab-a")))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("EXECUTION_TOKEN_MISMATCH"))
			.andExpect(jsonPath("$.outcome").value("TOKEN_MISMATCH"))
			.andExpect(jsonPath("$.instanceId").isNotEmpty());
	}

	@Test
	void resultCarriesTokenAndClaimantToGate() throws Exception {
		seedOwnedRun();
		PendingToolCall pending = autoEntry("token-a", "tab-a");
		when(this.store.pendingLenient(RUN_ID, "call-nav")).thenReturn(pending);
		when(this.gate.submitFrontendResult(eq(RUN_ID), eq("call-nav"), any(), any(), eq(false), any(), any(),
				eq("token-a"), eq("tab-a")))
			.thenReturn(new ConfirmGate.Submission(ConfirmGate.Outcome.ACCEPTED, pending, false, null));

		this.mvc
			.perform(post("/api/ai/frontend-tool-result").contentType("application/json")
				.content(resultBody("token-a", "tab-a")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true));

		verify(this.gate).submitFrontendResult(eq(RUN_ID), eq("call-nav"), any(), any(), eq(false), any(), any(),
				eq("token-a"), eq("tab-a"));
	}

	private static PendingToolCall autoEntry(String executionToken, String claimantId) {
		PendingToolCall pending = new PendingToolCall();
		pending.setToolCallId("call-nav");
		pending.setName("navigate_to");
		pending.setKind(PendingToolCall.KIND_FRONTEND);
		pending.setStatus(PendingToolCall.PENDING);
		pending.setExecutionToken(executionToken);
		pending.setClaimantId(claimantId);
		return pending;
	}

	private static String resultBody(String token, String claimantId) {
		return "{\"runId\":\"" + RUN_ID + "\",\"toolCallId\":\"call-nav\",\"result\":\"{}\","
				+ "\"executionToken\":\"" + token + "\",\"claimantId\":\"" + claimantId + "\"}";
	}

	private void seedOwnedRun() {
		RunSnapshot owned = new RunSnapshot();
		owned.setRunId(RUN_ID);
		owned.setSessionId("session-token-api");
		owned.setTenantId(1L);
		owned.setUserId(101L);
		owned.setStatus(RunSnapshot.SUSPENDED);
		owned.setRunEpoch(5L);
		when(this.store.get(RUN_ID)).thenReturn(owned);
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}
}
