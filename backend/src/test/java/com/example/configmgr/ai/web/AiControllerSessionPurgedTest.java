package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.example.configmgr.ai.fact.ConversationPurgeGuard;
import com.example.configmgr.ai.fact.FactAccessException;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
 * 已销毁会话不能以同 id 静默开新轮：{@code /chat} 在创建 run 前查 purge guard。
 *
 * <p>三态：命中 → 410 {@code SESSION_PURGED}（提示换 sessionId）；未命中 → 原流程；
 * 守卫读失败 → 503（fail-closed，不能当"未销毁"放行）。
 */
class AiControllerSessionPurgedTest {

	private final AiProperties properties = new AiProperties();

	private final ResilientChatService service = mock(ResilientChatService.class);

	private final RunStore runStore = mock(RunStore.class);

	private final RunRegistry runRegistry = mock(RunRegistry.class);

	private final SseChatEmitter out = mock(SseChatEmitter.class);

	private final com.example.configmgr.ai.fact.ConversationFactStore facts =
			mock(com.example.configmgr.ai.fact.ConversationFactStore.class);

	private final com.example.configmgr.ai.run.ClaimCoordinator claims =
			mock(com.example.configmgr.ai.run.ClaimCoordinator.class);

	private final com.example.configmgr.ai.run.ClaimToken claim = new com.example.configmgr.ai.run.ClaimToken(
			"owner-purged", 1L, java.time.Instant.now().plusSeconds(60));

	private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

	private final AiAvailability availability = mock(AiAvailability.class);

	@Test
	void purgedSessionGets410AndDoesNotAcquireOrCreateRun() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(guard.isArmed("1001")).thenReturn(true);
		AiController controller = controller(guard);

		com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build()
			.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
				.content("{\"sessionId\":\"1001\",\"message\":\"你好\"}"))
			.andExpect(status().isGone())
			.andExpect(jsonPath("$.code").value("SESSION_PURGED"))
			.andExpect(jsonPath("$.sessionId").value("1001"));

		verify(this.claims, never()).tryClaim(any());
		verify(this.runStore, never()).create(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
				org.mockito.ArgumentMatchers.anyLong());
		verify(this.service, never()).chatWithContext(any(), any(), any());
	}

	@Test
	void guardReadFailureIs503FailClosed() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(guard.isArmed("1001")).thenThrow(new AiStateUnavailableException("守卫不可读", null));
		AiController controller = controller(guard);

		com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build()
			.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
				.content("{\"sessionId\":\"1001\",\"message\":\"你好\"}"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));

		verify(this.claims, never()).tryClaim(any());
	}

	@Test
	void purgedHistoryReadReturns410SessionPurged() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(guard.isArmed("1001")).thenReturn(true);
		when(this.facts.load("1001")).thenThrow(FactAccessException.expired());
		AiController controller = controller(guard);

		com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build()
			.perform(get("/api/ai/history/1001"))
			.andExpect(status().isGone())
			.andExpect(jsonPath("$.code").value("SESSION_PURGED"))
			.andExpect(jsonPath("$.sessionId").value("1001"))
			.andExpect(jsonPath("$.action").value("NEW_SESSION"));

		verify(guard).isArmed("1001");
		verify(this.facts).load("1001");
	}

	@Test
	void purgedContextReadReturns410SessionPurged() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(guard.isArmed("1001")).thenReturn(true);
		when(this.facts.load("1001")).thenThrow(FactAccessException.expired());
		AiController controller = controller(guard);

		com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build()
			.perform(get("/api/ai/context/1001"))
			.andExpect(status().isGone())
			.andExpect(jsonPath("$.code").value("SESSION_PURGED"))
			.andExpect(jsonPath("$.sessionId").value("1001"));

		verify(guard).isArmed("1001");
		verify(this.facts).load("1001");
		verify(this.facts, never()).listPending(anyString());
	}

	@Test
	void purgeGuardReadFailureOnHistoryAndContextStays503() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(guard.isArmed("1001")).thenThrow(new AiStateUnavailableException("守卫不可读", null));
		when(this.facts.load("1001")).thenThrow(FactAccessException.expired());
		AiController controller = controller(guard);
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		mvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));
		mvc.perform(get("/api/ai/context/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));

		verify(guard, org.mockito.Mockito.times(2)).isArmed("1001");
	}

	@Test
	void independentRuntimeFailureOnReadFacesStays503WithoutGuardLookup() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(this.facts.load("1001")).thenThrow(new IllegalStateException("redis down"));
		AiController controller = controller(guard);
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		mvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));
		mvc.perform(get("/api/ai/context/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));

		verify(guard, never()).isArmed(anyString());
	}

	@Test
	void factAccessFailureWithUnarmedGuardStays503Not410() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(guard.isArmed("1001")).thenReturn(false);
		when(this.facts.load("1001")).thenThrow(FactAccessException.expired());
		AiController controller = controller(guard);
		MockMvc mvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();

		mvc.perform(get("/api/ai/history/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));
		mvc.perform(get("/api/ai/context/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));

		verify(guard, org.mockito.Mockito.times(2)).isArmed("1001");
	}

	@Test
	void notPurgedSessionIsNotBlockedByTheGuard() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		when(guard.isArmed("1001")).thenReturn(false);
		AiController controller = controller(guard);

		com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build()
			.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
				.content("{\"sessionId\":\"1001\",\"message\":\"你好\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.code").doesNotExist());

		// 证明力：守卫放行后确实进入了会话 claim（不是从别处提前返回 200）
		verify(this.claims).tryClaim(any());
	}

	@Test
	void invalidSessionIdIsRejectedBeforeAnyRedisSideEffect() throws Exception {
		ConversationPurgeGuard guard = mock(ConversationPurgeGuard.class);
		AiController controller = controller(guard);

		com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build()
			.perform(post("/api/ai/chat").contentType(MediaType.APPLICATION_JSON)
				.content("{\"sessionId\":\"{}\",\"message\":\"你好\"}"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"))
			.andExpect(jsonPath("$.message").value(containsString("正十进制")));

		verify(this.redisAvailability, never()).isAvailable();
		verify(this.claims, never()).tryClaim(any());
		verify(this.service, never()).chatWithContext(any(), any(), any());
		verify(guard, never()).isArmed(anyString());
	}

	private AiController controller(ConversationPurgeGuard guard) {
		when(this.availability.isAvailable()).thenReturn(true);
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.redisAvailability.reason()).thenReturn("Redis 不可用");
		when(this.redisAvailability.describeForResponse()).thenReturn(java.util.Map.of("available", false));
		when(this.runRegistry.of(anyString())).thenReturn(this.out);
		AiController controller = new AiController(this.availability, providerOf(this.service),
				mock(ChatMemory.class),
				mock(ChatMemoryRepository.class), mock(ConfirmGate.class), this.runStore,
				this.runRegistry, mock(CancellationRegistry.class), this.redisAvailability,
				mock(ThreadPoolTaskExecutor.class), this.properties, mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(controller, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(controller, "sessionPurgeGuard", guard);
		ReflectionTestUtils.setField(controller, "conversationFactStore", this.facts);
		ReflectionTestUtils.setField(controller, "projectionBuilder",
				mock(com.example.configmgr.ai.projection.ProjectionBuilder.class));
		ReflectionTestUtils.setField(controller, "claimCoordinator", this.claims);
		when(this.claims.tryClaim(any())).thenReturn(java.util.Optional.of(this.claim));
		when(this.claims.release(any(), any())).thenReturn(true);
		return controller;
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> providerOf(T bean) {
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(bean);
		return provider;
	}

}
