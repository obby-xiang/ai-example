package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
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

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 自动前端工具的两条 HTTP 契约：post-snapshot 请求<b>重发</b>（reissue）与执行权<b>认领</b>（claim）。
 *
 * <p>这里验的是入口/出口映射（状态码、outcome、令牌透传、必填校验）；"只有一个 WON"的
 * 服务端原子事实由 {@code UiSnapshotPendingRestoreTest} 用真实 Redis 验证。
 */
class FrontendToolReissueClaimTest {

	private static final String RUN_ID = "run-claim-api";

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
	void reissueStaleSnapshotVersionReturnsConflictWithoutTokens() throws Exception {
		seedOwnedRun();
		when(this.gate.reissueFrontendRequests(RUN_ID, 5L, 3L))
			.thenReturn(new ConfirmGate.FrontendReissue(false, "STALE", 5L, 3L, List.of(), List.of()));

		this.mvc
			.perform(post("/api/ai/runs/{runId}/frontend-tool-requests/reissue", RUN_ID)
				.contentType("application/json")
				.content("{\"runEpoch\":\"5\",\"snapshotVersion\":\"3\"}"))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.accepted").value(false))
			.andExpect(jsonPath("$.outcome").value("STALE"))
			.andExpect(jsonPath("$.reissued").isEmpty());
	}

	@Test
	void reissueReturnsOneExecutionTokenPerReissuedEntry() throws Exception {
		seedOwnedRun();
		when(this.gate.reissueFrontendRequests(RUN_ID, 5L, 3L))
			.thenReturn(new ConfirmGate.FrontendReissue(true, "REISSUED", 5L, 4L,
					List.of(Map.of("toolCallId", "call-nav", "name", "navigate_to", "executionToken", "tok-1")),
					List.of()));

		this.mvc
			.perform(post("/api/ai/runs/{runId}/frontend-tool-requests/reissue", RUN_ID)
				.contentType("application/json")
				.content("{\"runEpoch\":\"5\",\"snapshotVersion\":\"3\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true))
			.andExpect(jsonPath("$.outcome").value("REISSUED"))
			.andExpect(jsonPath("$.snapshotVersion").value("4"))
			.andExpect(jsonPath("$.reissued[0].executionToken").value("tok-1"));
	}

	@Test
	void reissueWithoutSnapshotVersionIsRejected() throws Exception {
		this.mvc
			.perform(post("/api/ai/runs/{runId}/frontend-tool-requests/reissue", RUN_ID)
				.contentType("application/json")
				.content("{\"runEpoch\":\"5\"}"))
			.andExpect(status().isBadRequest());
	}

	@Test
	void claimSecondTabLosesWhileFirstTabWins() throws Exception {
		seedOwnedRun();
		when(this.gate.claimFrontendTool(RUN_ID, 5L, "call-nav", "tab-a", "tok-1"))
			.thenReturn(new RunStore.FrontendClaim("WON", 5L, 0L, 5L));
		when(this.gate.claimFrontendTool(RUN_ID, 5L, "call-nav", "tab-a", "tok-2"))
			.thenReturn(new RunStore.FrontendClaim("LOST", 5L, 0L, 0L));

		this.mvc
			.perform(post("/api/ai/frontend-tool-claim").contentType("application/json")
				.content(claimBody("tab-a", "tok-1")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.outcome").value("WON"))
			.andExpect(jsonPath("$.won").value(true));

		this.mvc
			.perform(post("/api/ai/frontend-tool-claim").contentType("application/json")
				.content(claimBody("tab-a", "tok-2")))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.outcome").value("LOST"))
			.andExpect(jsonPath("$.won").value(false));
	}

	@Test
	void claimStaleEpochIsReportedAsStale() throws Exception {
		seedOwnedRun();
		when(this.gate.claimFrontendTool(anyString(), anyLong(), anyString(), anyString(), anyString()))
			.thenReturn(new RunStore.FrontendClaim("STALE", 4L, 5L, 0L));

		this.mvc
			.perform(post("/api/ai/frontend-tool-claim").contentType("application/json")
				.content("{\"runId\":\"" + RUN_ID
						+ "\",\"runEpoch\":\"4\",\"toolCallId\":\"call-nav\",\"executionToken\":\"tok-1\","
						+ "\"claimantId\":\"tab-a\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.outcome").value("STALE"))
			.andExpect(jsonPath("$.won").value(false));
	}

	@Test
	void claimWithoutClaimantOrTokenIsRejected() throws Exception {
		seedOwnedRun();
		this.mvc
			.perform(post("/api/ai/frontend-tool-claim").contentType("application/json")
				.content("{\"runId\":\"" + RUN_ID + "\",\"runEpoch\":\"5\",\"toolCallId\":\"call-nav\","
						+ "\"executionToken\":\"tok-1\"}"))
			.andExpect(status().isBadRequest());
		this.mvc
			.perform(post("/api/ai/frontend-tool-claim").contentType("application/json")
				.content("{\"runId\":\"" + RUN_ID + "\",\"runEpoch\":\"5\",\"toolCallId\":\"call-nav\","
						+ "\"claimantId\":\"tab-a\"}"))
			.andExpect(status().isBadRequest());
	}

	@Test
	void claimRejectsIllegalClaimantId() throws Exception {
		seedOwnedRun();
		String tooLong = "a".repeat(65);
		String withSpace = "tab a";

		this.mvc
			.perform(post("/api/ai/frontend-tool-claim").contentType("application/json")
				.content(claimBody(tooLong, "tok-1")))
			.andExpect(status().isBadRequest());
		this.mvc
			.perform(post("/api/ai/frontend-tool-claim").contentType("application/json")
				.content(claimBody(withSpace, "tok-1")))
			.andExpect(status().isBadRequest());
	}

	@Test
	void reissueRedisFailureReturns503InsteadOfNothingToReissue() throws Exception {
		seedOwnedRun();
		when(this.gate.reissueFrontendRequests(RUN_ID, 5L, 3L))
			.thenThrow(new com.example.configmgr.common.AiStateUnavailableException("redis down"));

		this.mvc
			.perform(post("/api/ai/runs/{runId}/frontend-tool-requests/reissue", RUN_ID)
				.contentType("application/json")
				.content("{\"runEpoch\":\"5\",\"snapshotVersion\":\"3\"}"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value(com.example.configmgr.common.ErrorCodes.AI_REDIS_UNAVAILABLE));
	}

	@Test
	void reissuePartialReturns200WithReissuedAndSkipped() throws Exception {
		seedOwnedRun();
		when(this.gate.reissueFrontendRequests(RUN_ID, 5L, 3L))
			.thenReturn(new ConfirmGate.FrontendReissue(true, "PARTIAL", 5L, 6L,
					List.of(Map.of("toolCallId", "call-a", "name", "navigate_to", "executionToken", "tok-a")),
					List.of(Map.of("toolCallId", "call-b", "outcome", "STALE"))));

		this.mvc
			.perform(post("/api/ai/runs/{runId}/frontend-tool-requests/reissue", RUN_ID)
				.contentType("application/json")
				.content("{\"runEpoch\":\"5\",\"snapshotVersion\":\"3\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.accepted").value(true))
			.andExpect(jsonPath("$.outcome").value("PARTIAL"))
			.andExpect(jsonPath("$.reissued[0].toolCallId").value("call-a"))
			.andExpect(jsonPath("$.skipped[0].toolCallId").value("call-b"));
	}

	private static String claimBody(String claimantId, String token) {
		return "{\"runId\":\"" + RUN_ID + "\",\"runEpoch\":\"5\",\"toolCallId\":\"call-nav\","
				+ "\"executionToken\":\"" + token + "\",\"claimantId\":\"" + claimantId + "\"}";
	}

	private void seedOwnedRun() {
		RunSnapshot owned = new RunSnapshot();
		owned.setRunId(RUN_ID);
		owned.setSessionId("session-claim-api");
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
