package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiAvailability;
import com.example.configmgr.ai.config.AiConfigService;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.gate.InputSanitizer;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.ClaimCoordinator;
import com.example.configmgr.ai.run.ClaimRequest;
import com.example.configmgr.ai.run.ClaimToken;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.RunExecutionContext;
import com.example.configmgr.ai.run.RunIds;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批③ {@code POST /api/ai/chat} 的模型/参数闸（设计稿 §3.6 + 矩阵 B3-5/6/7）。
 *
 * <h2>闸的位置与理由</h2>
 * 两条校验都在<b>开流之前</b>（HTTP 400 + 稳定码），且排在限流/长度之后、会话门之前：
 * ① 所有请求都计数（沿用批① "防洪优先"的闸序）；② 被拒的请求不占 in-flight 位。
 *
 * <h2>证红方式</h2>
 * <ul>
 * <li>去掉 {@code MODEL_NOT_FOUND} 分支 ⇒ {@code unknownModelIsRejectedBeforeTheStreamOpens} 红；</li>
 * <li>把 {@code validateParams} 的三段删掉 ⇒ {@code outOfRangeParamsAreRejected} 红（会 200 开流，
 *     脏值到 registry 才被"静默忽略"，用户以为生效了）。</li>
 * </ul>
 */
class AiControllerChatModelTest {

	private static final String SESSION = "1001";

	private final AiProperties properties = new AiProperties();

	private final ResilientChatService service = mock(ResilientChatService.class);

	private final RunRegistry runRegistry = mock(RunRegistry.class);

	private final SseChatEmitter out = mock(SseChatEmitter.class);

	private final AiConfigService configService = mock(AiConfigService.class);

	private final ConversationFactStore facts = mock(ConversationFactStore.class);

	private final ClaimCoordinator claims = mock(ClaimCoordinator.class);

	private final ClaimToken claim = new ClaimToken("owner-chat-model", 1L, Instant.now().plusSeconds(60));

	private final AiController controller = controller();

	@Test
	void unknownModelIsRejectedBeforeTheStreamOpens() {
		when(this.configService.resolveChatTarget(org.mockito.ArgumentMatchers.eq(7L),
				org.mockito.ArgumentMatchers.eq("ghost-model"))).thenReturn(Optional.empty());

		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest(SESSION, "你好", null, "ghost-model", 7L, null, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
		assertThat(body(response)).containsEntry("code", "MODEL_NOT_FOUND");
		verify(this.service, org.mockito.Mockito.never()).chatWithContext(any(), any(), any());
	}

	@Test
	void requestedModelIdReachesTheService() {
		when(this.configService.resolveChatTarget(org.mockito.ArgumentMatchers.eq(7L),
				org.mockito.ArgumentMatchers.eq("deepseek-pro"))).thenReturn(Optional.of(target("deepseek-pro")));

		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest(SESSION, "你好", null, "deepseek-pro", 7L, null, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		ArgumentCaptor<AiChatRequest> captor = ArgumentCaptor.forClass(AiChatRequest.class);
		verify(this.service, timeout(2000)).chatWithContext(any(RunExecutionContext.class), captor.capture(),
				any(SseChatEmitter.class));
		assertThat(captor.getValue().modelId()).isEqualTo("deepseek-pro");
	}

	@Test
	void outOfRangeParamsAreRejected() {
		for (AiChatRequest.Params params : new AiChatRequest.Params[] {
				new AiChatRequest.Params(2.5d, null, null), new AiChatRequest.Params(null, 1.5d, null),
				new AiChatRequest.Params(null, null, 0) }) {
			ResponseEntity<?> response = this.controller.chat(
					new AiChatRequest(SESSION, "你好", null, null, null, params, null, null, null));

			assertThat(response.getStatusCode()).as("越界参数：%s", params).isEqualTo(HttpStatus.BAD_REQUEST);
			assertThat(body(response)).containsEntry("code", "INVALID_PARAM");
		}
	}

	@Test
	void legacyBodyWithoutModelFieldsStillOpensTheStream() {
		// 旧前端（三键体）在新后端上零影响：不查模型、不看参数
		ResponseEntity<?> response = this.controller.chat(new AiChatRequest(SESSION, "你好", null, null, null, null, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
	}

	@Test
	void runIdCarriesSessionId() {
		ResponseEntity<?> response = this.controller.chat(
				new AiChatRequest(SESSION, "你好", null, null, null, null, null, null, null));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		ArgumentCaptor<ClaimRequest> request = ArgumentCaptor.forClass(ClaimRequest.class);
		verify(this.claims).tryClaim(request.capture());
		String runId = request.getValue().runId();
		assertThat(RunIds.isValid(runId)).as("runId 必须是 <cid>.<canonical-uuid>：%s", runId).isTrue();
		assertThat(RunIds.conversationIdOf(runId)).as("runId 必须自带会话").isEqualTo(SESSION);
	}

	@Test
	void unknownJsonKeyIsIgnoredByProductionObjectMapper() throws Exception {
		// 当前 mapper 配置 FAIL_ON_UNKNOWN_PROPERTIES=false：未知键被忽略，请求照常进入控制器。
		// 共享工厂已绑定生产同款 mapper，断言对应真实部署行为。
		MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller).build();

		mockMvc.perform(post("/api/ai/chat").contentType("application/json")
			.content("{\"sessionId\":\"1001\",\"message\":\"m\",\"surprise\":1}"))
			.andExpect(status().isOk());
	}

	// ── 装配 ────────────────────────────────────────────────────────────────

	private AiConfigService.ChatTarget target(String modelId) {
		AiConfigService.ResolvedProvider resolved = new AiConfigService.ResolvedProvider(7L, "deepseek",
				"http://placeholder", "/chat/completions", modelId, "sk-test-0123456789", "fp", false);
		return new AiConfigService.ChatTarget(resolved, modelId, true);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> body(ResponseEntity<?> response) {
		assertThat(response.getBody()).isInstanceOf(Map.class);
		return (Map<String, Object>) response.getBody();
	}

	private AiController controller() {
		when(this.runRegistry.of(any())).thenReturn(this.out);
		AiAvailability availability = mock(AiAvailability.class);
		when(availability.isAvailable()).thenReturn(true);
		RedisAvailability redisAvailability = mock(RedisAvailability.class);
		when(redisAvailability.isAvailable()).thenReturn(true);
		AiController built = new AiController(availability, providerOf(this.service),
				mock(ChatMemory.class),
				mock(ChatMemoryRepository.class), mock(ConfirmGate.class),
				mock(RunStore.class), this.runRegistry, mock(CancellationRegistry.class), redisAvailability,
				directExecutor(), this.properties, mock(Environment.class),
				mock(com.example.configmgr.job.service.JobWatchdog.class));
		ReflectionTestUtils.setField(built, "inputSanitizer", new InputSanitizer());
		ReflectionTestUtils.setField(built, "aiConfigService", this.configService);
		ReflectionTestUtils.setField(built, "conversationFactStore", this.facts);
		ReflectionTestUtils.setField(built, "claimCoordinator", this.claims);
		when(this.claims.tryClaim(any(ClaimRequest.class))).thenReturn(Optional.of(this.claim));
		when(this.claims.release(any(), any(ClaimToken.class))).thenReturn(true);
		return built;
	}

	/** 同步执行器：{@code service.chat} 的 captor 断言不必等线程调度。 */
	private static ThreadPoolTaskExecutor directExecutor() {
		ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
			@Override
			public void execute(Runnable task) {
				task.run();
			}
		};
		executor.initialize();
		return executor;
	}

	@SuppressWarnings("unchecked")
	private static <T> ObjectProvider<T> providerOf(T bean) {
		ObjectProvider<T> provider = mock(ObjectProvider.class);
		when(provider.getIfAvailable()).thenReturn(bean);
		return provider;
	}

}
