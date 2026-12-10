package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.UiRunSnapshot;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ErrorCodes;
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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/ai/runs/{runId}/ui-snapshot}：只返回完整权威快照；
 * 读数/损坏失败 503 {@code AI_SNAPSHOT_UNAVAILABLE}，身份隔离按不存在处理。
 */
class AiControllerUiSnapshotTest {

	private static final String RUN_ID = "run-api-snap";

	private final RunStore store = mock(RunStore.class);

	private MockMvc mvc;

	private RequestContextUtils.SafeCloseable identityScope;

	@BeforeEach
	void setUp() {
		AiController controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class),
				mock(ConfirmGate.class), this.store, mock(RunRegistry.class), mock(CancellationRegistry.class),
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class), new AiProperties(),
				mock(Environment.class), mock(JobWatchdog.class));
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
	void returnsCompleteSnapshotForOwnedRun() throws Exception {
		seedOwnedRun();
		UiRunSnapshot snapshot = snapshot(42L, 7L);
		when(this.store.readUiSnapshot(RUN_ID)).thenReturn(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		when(this.store.readUiSnapshotVersion(RUN_ID)).thenReturn(7L);

		this.mvc.perform(get("/api/ai/runs/{runId}/ui-snapshot", RUN_ID))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.coveredSeq").value("42"))
			.andExpect(jsonPath("$.data.snapshotVersion").value("7"))
			.andExpect(jsonPath("$.data.tenantId").value("1"))
			.andExpect(jsonPath("$.data.userId").value("101"))
			.andExpect(jsonPath("$.data.status").value(RunSnapshot.DONE))
			.andExpect(jsonPath("$.data.parts[0].text").value("快照正文"))
			.andExpect(jsonPath("$.data.pending[0].toolCallId").value("call-api"));
	}

	@Test
	void pendingOutboxIsReportedAsIncompleteHistory() throws Exception {
		seedOwnedRun();
		UiRunSnapshot snapshot = snapshot(42L, 7L);
		when(this.store.readUiSnapshot(RUN_ID)).thenReturn(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(snapshot));
		when(this.store.readUiSnapshotVersion(RUN_ID)).thenReturn(7L);
		when(this.store.readTerminalOutbox(RUN_ID)).thenReturn(new RunStore.TerminalOutboxState(
				null, com.example.configmgr.ai.run.TerminalOutbox.PENDING, 0L));

		this.mvc.perform(get("/api/ai/runs/{runId}/ui-snapshot", RUN_ID))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.historyComplete").value(false))
			.andExpect(jsonPath("$.data.transcriptDegraded").value(true));
	}

	@Test
	void snapshotReadFailureReturns503SnapshotUnavailable() throws Exception {
		seedOwnedRun();
		when(this.store.readUiSnapshot(RUN_ID)).thenThrow(new IllegalStateException("redis down"));

		this.mvc.perform(get("/api/ai/runs/{runId}/ui-snapshot", RUN_ID))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value(ErrorCodes.AI_SNAPSHOT_UNAVAILABLE));
	}

	@Test
	void corruptSnapshotReturns503InsteadOfZeroCoveredSeq() throws Exception {
		seedOwnedRun();
		when(this.store.readUiSnapshot(RUN_ID)).thenReturn("{broken");
		when(this.store.readUiSnapshotVersion(RUN_ID)).thenReturn(3L);

		this.mvc.perform(get("/api/ai/runs/{runId}/ui-snapshot", RUN_ID))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value(ErrorCodes.AI_SNAPSHOT_UNAVAILABLE));
	}

	@Test
	void foreignRunSnapshotIsInvisible() throws Exception {
		RunSnapshot foreign = new RunSnapshot();
		foreign.setRunId(RUN_ID);
		foreign.setTenantId(2L);
		foreign.setUserId(202L);
		when(this.store.get(RUN_ID)).thenReturn(foreign);

		this.mvc.perform(get("/api/ai/runs/{runId}/ui-snapshot", RUN_ID))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value(ErrorCodes.UNKNOWN_RUN));
	}

	private void seedOwnedRun() {
		RunSnapshot owned = new RunSnapshot();
		owned.setRunId(RUN_ID);
		owned.setSessionId("session-api");
		owned.setTenantId(1L);
		owned.setUserId(101L);
		owned.setStatus(RunSnapshot.DONE);
		when(this.store.get(RUN_ID)).thenReturn(owned);
	}

	private static UiRunSnapshot snapshot(long coveredSeq, long version) {
		UiRunSnapshot.Part part = new UiRunSnapshot.Part("text", "快照正文", null, 1L, 1000L, 1000L, 1000L,
				true, null, null);
		UiRunSnapshot.Pending pending = new UiRunSnapshot.Pending(0, "call-api", "create_task",
				PendingToolCall.KIND_CONFIRM, "{}", PendingToolCall.PENDING, true, null, null, null, null,
				null, null, null, false, null, 0L, 0L, null, false, false, null);
		return new UiRunSnapshot(RUN_ID, "session-api", 1L, 101L, 3L, version, coveredSeq, RunSnapshot.DONE,
				List.of(part), List.of(pending), null, 9000L);
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
