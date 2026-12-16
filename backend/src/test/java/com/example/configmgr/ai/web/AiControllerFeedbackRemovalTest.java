package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.history.ConversationTranscriptStore;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 1：赞踩反馈全链删除后的契约守卫。
 *
 * <p>GET/POST {@code /api/ai/feedback} 均必须 404；成功的 {@code /history} 响应不得再包含
 * {@code feedbacks} 成员。
 */
class AiControllerFeedbackRemovalTest {

	private static final String SESSION = "1001";

	private final ConversationTranscriptStore transcript = mock(ConversationTranscriptStore.class);

	private RequestContextUtils.SafeCloseable identity;

	@BeforeEach
	void bindIdentity() {
		this.identity = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void releaseIdentity() {
		if (this.identity != null) {
			this.identity.close();
		}
	}

	@Test
	void feedbackGetAndPostEndpointsAreRemoved() throws Exception {
		MockMvc mvc = mockMvc();

		mvc.perform(get("/api/ai/feedback"))
				.andExpect(status().isNotFound());
		mvc.perform(post("/api/ai/feedback")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
				.andExpect(status().isNotFound());
	}

	@Test
	void successfulHistoryResponseHasNoFeedbacksMember() throws Exception {
		List<TranscriptEntry> entries = List.of(
				TranscriptEntries.user("run-a", 1L, 10L, "原话"),
				TranscriptEntries.assistant("run-a", 1L, 20L, "原文回答", null, null));
		when(this.transcript.readPage(anyString(), any(), any()))
				.thenReturn(new ConversationTranscriptStore.ReadPage(entries, 2L, 7L, null, false, false));

		mockMvc().perform(get("/api/ai/history/" + SESSION))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.data.sessionId").value(SESSION))
				.andExpect(jsonPath("$.data.messages.length()").value(2))
				.andExpect(jsonPath("$.data.feedbacks").doesNotExist());
	}

	private MockMvc mockMvc() {
		AiController controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class),
				mock(ConfirmGate.class), mock(RunStore.class), mock(RunRegistry.class),
				mock(CancellationRegistry.class), mock(RedisAvailability.class),
				mock(ThreadPoolTaskExecutor.class), new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(controller, "transcript", this.transcript);
		return com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}
}
