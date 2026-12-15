package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ConversationEventStore;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 会话事件回放失败必须 503（{@code AI_REDIS_UNAVAILABLE}）且带 {@code Retry-After}，不是 500。
 *
 * <p>{@code GET /api/ai/conversations/{conversationId}/events} 经 {@link ConversationEventStore#replay}
 * 读取事件页：回放读失败（{@code AiStateUnavailableException}）必须映射为可重试 503 与稳定错误体。
 */
class AiControllerEventsStateUnavailableTest {

	private static final String CONVERSATION_ID = "conv-events-down";

	private RequestContextUtils.SafeCloseable identityScope;

	@BeforeEach
	void bindIdentity() {
		this.identityScope = RequestContextUtils.useContext(1L, 101L);
	}

	@AfterEach
	void releaseIdentity() {
		if (this.identityScope != null) {
			this.identityScope.close();
		}
	}

	@Test
	void conversationEventReplayFailureReturns503InsteadOf500() throws Exception {
		ConversationEventStore events = mock(ConversationEventStore.class);
		when(events.replay(anyString(), anyLong(), anyInt(), any(), any()))
				.thenThrow(new AiStateUnavailableException("replay read failed"));

		AiController controller = new AiController(mock(AiAvailability.class), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class),
				mock(ConfirmGate.class), mock(RunStore.class), mock(RunRegistry.class), mock(CancellationRegistry.class),
				mock(RedisAvailability.class), mock(ThreadPoolTaskExecutor.class),
				new AiProperties(), mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(controller, "conversationEventStore", events);
		GlobalExceptionHandler handler = new GlobalExceptionHandler(new ErrorBodyFactory(provider()));
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).setControllerAdvice(handler).build();

		mvc.perform(get("/api/ai/conversations/" + CONVERSATION_ID + "/events"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER))
			.andExpect(jsonPath("$.code").value(ErrorCodes.AI_REDIS_UNAVAILABLE))
			.andExpect(jsonPath("$.message").value("AI 服务暂不可用，请稍后重试。"));
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> provider() {
		return mock(ObjectProvider.class);
	}

}
