package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.ConversationViewSnapshot;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AiControllerConversationSnapshotDegradedTest {

	private static final String CID = "1001";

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

	@SuppressWarnings("unchecked")
	private AiController controller(ConversationEventStore events) {
		RedisAvailability redisAvailability = mock(RedisAvailability.class);
		when(redisAvailability.isAvailable()).thenReturn(true);
		when(redisAvailability.describeForResponse()).thenReturn(java.util.Map.of());
		AiController built = new AiController(mock(AiAvailability.class), mock(ObjectProvider.class),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
				mock(RunStore.class), mock(RunRegistry.class), mock(CancellationRegistry.class),
				redisAvailability, mock(ThreadPoolTaskExecutor.class), new AiProperties(),
				mock(Environment.class), mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(built, "conversationEventStore", events);
		return built;
	}

	private MockMvc mockMvc(ConversationEventStore events) {
		return com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller(events)).build();
	}

	@Test
	void snapshotApiExposesDegradedFlagFromProjectedSnapshot() throws Exception {
		ConversationEventStore events = mock(ConversationEventStore.class);
		when(events.snapshot(CID)).thenReturn(new ConversationViewSnapshot(CID, 3L, 2L, null, "IDLE",
				List.of(), List.of(), true));

		mockMvc(events).perform(get("/api/ai/conversations/" + CID + "/snapshot"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.conversationId").value(CID))
				.andExpect(jsonPath("$.degraded").value(true));
	}

	@Test
	void snapshotApiExposesFalseDegradedFlagForCompleteSnapshot() throws Exception {
		ConversationEventStore events = mock(ConversationEventStore.class);
		when(events.snapshot(CID)).thenReturn(new ConversationViewSnapshot(CID, 3L, 2L, null, "IDLE",
				List.of(), List.of(), false));

		mockMvc(events).perform(get("/api/ai/conversations/" + CID + "/snapshot"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.degraded").value(false));
	}
}
