package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.feedback.RedisFeedbackStore;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SessionActivityRenewal;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.SessionGate;
import com.example.configmgr.ai.session.SessionPurgeGuard;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R2：对话内赞踩 {@code POST /api/ai/feedback}（每会话 Redis HASH，field=messageId；
 * 无 GET/列表；写前 guard/锚点、写后复检、统一续期）。
 */
class AiControllerFeedbackTest {

	private static final long TENANT_A = 1L;

	private static final long USER_A = 101L;

	private static final String SESSION = "1001";

	private final RedisFeedbackStore feedbackStore = mock(RedisFeedbackStore.class);

	private final AiSessionService sessions = mock(AiSessionService.class);

	private final SessionPurgeGuard purgeGuard = mock(SessionPurgeGuard.class);

	private final SessionActivityRenewal renewal = mock(SessionActivityRenewal.class);

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller()).build();

	@Test
	void firstUpsertCreatesAndSecondUpsertUpdatesSameField() throws Exception {
		when(this.feedbackStore.upsert(eq(SESSION), eq("m-1"), eq(1), isNull(), isNull(), eq(TENANT_A), eq(USER_A)))
			.thenReturn(true);
		when(this.feedbackStore.upsert(eq(SESSION), eq("m-1"), eq(-1), eq("答非所问"), eq("摘要"), eq(TENANT_A),
				eq(USER_A))).thenReturn(false);

		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.saved").value(true))
			.andExpect(jsonPath("$.data.cancelled").value(false)));
		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION
						+ "\",\"rating\":-1,\"reason\":\"答非所问\",\"excerpt\":\"摘要\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.saved").value(false)));

		verify(this.feedbackStore).upsert(SESSION, "m-1", 1, null, null, TENANT_A, USER_A);
		verify(this.feedbackStore).upsert(SESSION, "m-1", -1, "答非所问", "摘要", TENANT_A, USER_A);
		verify(this.renewal, org.mockito.Mockito.times(2)).renewActivity(eq(TENANT_A), eq(USER_A), eq(SESSION),
				isNull(), eq(AiSessionService.keyFor(SESSION, TENANT_A, USER_A)));
	}

	@Test
	void excerptContainingASecretIsStoredAsRedactedPlaceholder() throws Exception {
		String key = "s" + "k-" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4";

		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-9\",\"sessionId\":\"" + SESSION + "\",\"rating\":1,\"excerpt\":\"回复里带出 "
						+ key + " 这一段\"}"))
			.andExpect(status().isOk()));

		ArgumentCaptor<String> excerpt = ArgumentCaptor.forClass(String.class);
		verify(this.feedbackStore).upsert(eq(SESSION), eq("m-9"), eq(1), isNull(), excerpt.capture(),
				eq(TENANT_A), eq(USER_A));
		assertThat(excerpt.getValue()).isEqualTo("[已隐去]");
	}

	@Test
	void ratingZeroCancelsTheField() throws Exception {
		when(this.feedbackStore.cancel(SESSION, "m-2", TENANT_A, USER_A)).thenReturn(true);

		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-2\",\"sessionId\":\"" + SESSION + "\",\"rating\":0}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.saved").value(false))
			.andExpect(jsonPath("$.data.cancelled").value(true)));

		verify(this.feedbackStore, never()).upsert(anyString(), anyString(), anyInt(), any(), any(),
				anyLong(), anyLong());
	}

	@Test
	void nonIntegralRatingIsRejectedWithoutAnyStoreCall() throws Exception {
		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-9\",\"sessionId\":\"" + SESSION + "\",\"rating\":1.9}"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST")));
		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-9\",\"sessionId\":\"" + SESSION + "\",\"rating\":-0.9}"))
			.andExpect(status().isBadRequest()));

		verify(this.feedbackStore, never()).upsert(anyString(), anyString(), anyInt(), any(), any(),
				anyLong(), anyLong());
		verify(this.feedbackStore, never()).cancel(anyString(), anyString(), anyLong(), anyLong());
	}

	@Test
	void invalidPayloadRejectedWith400() throws Exception {
		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":5}"))
			.andExpect(status().isBadRequest()));
		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isBadRequest()));
	}

	@Test
	void feedbackListGetIsRemoved() throws Exception {
		asUserA(() -> this.mockMvc.perform(get("/api/ai/feedback"))
			.andExpect(status().isMethodNotAllowed()));
	}

	@Test
	void missingSessionIsRejectedWithoutWrite() throws Exception {
		when(this.sessions.anchorExists(SESSION, TENANT_A, USER_A)).thenReturn(false);

		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isBadRequest()));

		verify(this.feedbackStore, never()).upsert(anyString(), anyString(), anyInt(), any(), any(),
				anyLong(), anyLong());
	}

	@Test
	void purgedSessionIsRejectedWithoutWrite() throws Exception {
		when(this.purgeGuard.isArmed(SESSION)).thenReturn(true);

		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isGone())
			.andExpect(jsonPath("$.code").value("SESSION_PURGED")));

		verify(this.feedbackStore, never()).upsert(anyString(), anyString(), anyInt(), any(), any(),
				anyLong(), anyLong());
	}

	@Test
	void postWritePurgeRaceDeletesFeedbackAndReturns410() throws Exception {
		when(this.purgeGuard.isArmed(SESSION, TENANT_A, USER_A)).thenReturn(true);

		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isGone())
			.andExpect(jsonPath("$.code").value("SESSION_PURGED")));

		verify(this.feedbackStore).deleteSession(SESSION, TENANT_A, USER_A);
		verify(this.renewal, never()).renewActivity(anyLong(), anyLong(), anyString(), any(), anyString());
	}

	@Test
	void redisFailureMapsTo503() throws Exception {
		when(this.feedbackStore.upsert(eq(SESSION), eq("m-1"), eq(1), isNull(), isNull(), eq(TENANT_A), eq(USER_A)))
			.thenThrow(new AiStateUnavailableException("redis down", null));

		asUserA(() -> this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isServiceUnavailable()));
	}

	@Test
	void feedbackWithoutIdentityFailsClosed() throws Exception {
		this.mockMvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));

		verify(this.feedbackStore, never()).upsert(anyString(), anyString(), anyInt(), any(), any(),
				anyLong(), anyLong());
	}

	@Test
	void anchorReadFailureBeforeWriteMapsTo503() throws Exception {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.hasKey(anyString())).thenThrow(new RuntimeException("redis down"));
		MockMvc mvc = mockMvcWith(new AiSessionService(redis, new AiProperties()));

		asUserA(() -> mvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isServiceUnavailable()));

		verify(this.feedbackStore, never()).upsert(anyString(), anyString(), anyInt(), any(), any(),
				anyLong(), anyLong());
	}

	@Test
	void anchorReadFailureAfterWriteMapsTo503() throws Exception {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		when(redis.hasKey(anyString())).thenReturn(true).thenThrow(new RuntimeException("redis down"));
		MockMvc mvc = mockMvcWith(new AiSessionService(redis, new AiProperties()));

		asUserA(() -> mvc.perform(post("/api/ai/feedback").contentType(MediaType.APPLICATION_JSON)
				.content("{\"messageId\":\"m-1\",\"sessionId\":\"" + SESSION + "\",\"rating\":1}"))
			.andExpect(status().isServiceUnavailable()));

		verify(this.feedbackStore).upsert(SESSION, "m-1", 1, null, null, TENANT_A, USER_A);
	}

	private MockMvc mockMvcWith(AiSessionService service) {
		AiController controller = controller();
		ReflectionTestUtils.setField(controller, "aiSessionService", service);
		return com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(controller).build();
	}

	private void asUserA(ThrowingRunnable body) throws Exception {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_A)) {
			body.run();
		}
	}

	@FunctionalInterface
	private interface ThrowingRunnable {

		void run() throws Exception;

	}

	private AiController controller() {
		AiController controller = new AiController(mock(AiAvailability.class), provider(), provider(), provider(),
				mock(ChatMemory.class), mock(ChatMemoryRepository.class), mock(SessionGate.class),
				mock(ConfirmGate.class), mock(RunStore.class), mock(RunRegistry.class),
				mock(CancellationRegistry.class), mock(RedisAvailability.class),
				mock(ThreadPoolTaskExecutor.class), new AiProperties(),
				mock(Environment.class), mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(controller, "feedbackStore", this.feedbackStore);
		ReflectionTestUtils.setField(controller, "aiSessionService", this.sessions);
		ReflectionTestUtils.setField(controller, "sessionPurgeGuard", this.purgeGuard);
		ReflectionTestUtils.setField(controller, "sessionActivityRenewal", this.renewal);
		when(this.sessions.anchorExists(SESSION, TENANT_A, USER_A)).thenReturn(true);
		return controller;
	}

	private static <T> ObjectProvider<T> provider() {
		@SuppressWarnings("unchecked")
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		return provider;
	}
}
