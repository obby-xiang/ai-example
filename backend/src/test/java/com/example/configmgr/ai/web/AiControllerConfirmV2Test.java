package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RecoveryCoordinator;
import com.example.configmgr.ai.run.RecoveryExecutionResult;
import com.example.configmgr.ai.run.ResumeCommand;
import com.example.configmgr.ai.run.ResumeDecision;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.TestRunIds;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.job.service.JobWatchdog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B3d-g1：版本化确认契约与旧恢复端点退出。
 */
class AiControllerConfirmV2Test {

	private static final String CONVERSATION = "1001";

	private static final String RUN_ID = TestRunIds.of(CONVERSATION, "confirm-v2");

	private static final String CARD_ID = "tool:card-1";

	private final RecoveryCoordinator coordinator = mock(RecoveryCoordinator.class);

	private final RunStore runStore = mock(RunStore.class);

	private AiController controller;

	private RequestContextUtils.SafeCloseable scope;

	@BeforeEach
	void setUp() {
		this.scope = RequestContextUtils.useContext(1L, 101L);
		this.controller = new AiController(mock(AiAvailability.class), provider(null),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class),
				mock(ConfirmGate.class), this.runStore, mock(RunRegistry.class),
				mock(CancellationRegistry.class), mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class),
				new AiProperties(), mock(Environment.class), mock(JobWatchdog.class));
		ReflectionTestUtils.setField(this.controller, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(this.controller, "recoveryCoordinator", this.coordinator);
	}

	@org.junit.jupiter.api.AfterEach
	void tearDown() {
		if (this.scope != null) {
			this.scope.close();
		}
	}

	@Test
	void confirmUsesVersionedDecisionContract() {
		doReturn(new RecoveryExecutionResult("APPROVED", null, CONVERSATION, RUN_ID, "new-run", CARD_ID,
				com.example.configmgr.ai.fact.PendingStatus.APPROVED))
			.when(this.coordinator).execute(eq(CONVERSATION), eq(RUN_ID),
				eq(new ResumeCommand(CARD_ID, ResumeDecision.APPROVE, 3)));

		ResponseEntity<?> response = this.controller.confirm(new ConfirmRequest(CONVERSATION, RUN_ID, CARD_ID,
				ResumeDecision.APPROVE, 3, null, null, null));

		assertThat(response.getStatusCode().value()).isEqualTo(202);
		assertThat(body(response)).containsEntry("outcome", "APPROVED")
			.containsEntry("conversationId", CONVERSATION)
			.containsEntry("runId", RUN_ID)
			.containsEntry("cardId", CARD_ID)
			.containsEntry("newRunId", "new-run");
		verify(this.coordinator).execute(eq(CONVERSATION), eq(RUN_ID),
			eq(new ResumeCommand(CARD_ID, ResumeDecision.APPROVE, 3)));

		assertStatus("REJECTED", 200);
		assertStatus("CANCELLED", 200);
		assertStatus("VERSION_MISMATCH", 409);
		assertStatus("STALE_CARD", 409);
		assertStatus("CLAIM_HELD", 409);
		assertStatus("UNAVAILABLE", 503);
		assertStatus("NOT_FOUND", 404);
		assertStatus("EXPIRED", 410);
		assertStatus("PURGING", 410);
	}

	@Test
	void nonToolCardIdIsRejectedWithoutExecutionOrWorkspaceWriteBack() {
		ResponseEntity<?> response = this.controller.confirm(new ConfirmRequest(CONVERSATION, RUN_ID, "card-1",
				ResumeDecision.APPROVE, 3, "approved",
				new AiChatRequest.Context("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of()), null));

		assertThat(response.getStatusCode().value()).isEqualTo(400);
		assertThat(body(response)).containsEntry("code", "BAD_REQUEST");
		org.mockito.Mockito.verifyNoInteractions(this.coordinator, this.runStore);
	}

	@Test
	void legacyResumeEndpointAndClientAreRemoved() throws Exception {
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller).build();

		mvc.perform(post("/api/ai/runs/{runId}/resume", RUN_ID)).andExpect(status().isNotFound());
		mvc.perform(get("/api/ai/startup-resume")).andExpect(status().isNotFound());
		mvc.perform(post("/api/ai/startup-resume/scan")).andExpect(status().isNotFound());
	}

	private void assertStatus(String outcome, int status) {
		doReturn(new RecoveryExecutionResult(outcome, null, CONVERSATION, RUN_ID, null, null, null))
			.when(this.coordinator).execute(eq(CONVERSATION), eq(RUN_ID), any(ResumeCommand.class));
		ResponseEntity<?> response = this.controller.confirm(new ConfirmRequest(CONVERSATION, RUN_ID, CARD_ID,
				ResumeDecision.REJECT, 3, "reason", null, null));
		assertThat(response.getStatusCode().value()).as("outcome=%s", outcome).isEqualTo(status);
		assertThat(body(response)).containsEntry("outcome", outcome);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> body(ResponseEntity<?> response) {
		assertThat(response.getBody()).isInstanceOf(Map.class);
		return (Map<String, Object>) response.getBody();
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider(T bean) {
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(bean);
		return provider;
	}

}
