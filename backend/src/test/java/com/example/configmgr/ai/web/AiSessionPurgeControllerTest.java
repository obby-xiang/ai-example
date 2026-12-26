package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.session.AiSessionPurgeService;
import com.example.configmgr.ai.session.AiSessionPurgeService.ClientCleanup;
import com.example.configmgr.ai.session.AiSessionPurgeService.ContextView;
import com.example.configmgr.ai.session.AiSessionPurgeService.DeferredView;
import com.example.configmgr.ai.session.AiSessionPurgeService.MemoryView;
import com.example.configmgr.ai.session.AiSessionPurgeService.PurgeResult;
import com.example.configmgr.ai.session.AiSessionPurgeService.RunView;
import com.example.configmgr.ai.session.AiSessionPurgeService.SessionView;
import com.example.configmgr.ai.session.AiSessionPurgeService.TranscriptView;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code DELETE /api/ai/session/{sessionId}} 的 HTTP 契约。
 *
 * <p>响应即 {@link PurgeResult#toBody()} 的当前形状：顶层 {@code complete/found/aborted/deferred/
 * errors}，各删除面嵌在 {@code memory/transcript/context/session} 对象里，另附
 * {@code identity} 身份快照。成功与“部分成功/活跃 run 延后”都是 200，但 {@code complete} 不恒 true；
 * Redis 不可用才 503；{@code clientCleanup} 交给前端删 sessionStorage 镜像/草稿。
 */
class AiSessionPurgeControllerTest {

	private final AiSessionPurgeService service = mock(AiSessionPurgeService.class);

	private final RedisAvailability redisAvailability = mock(RedisAvailability.class);

	private final AiSessionPurgeController controller = new AiSessionPurgeController(this.service, this.redisAvailability);

	private final MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(this.controller).build();

	@Test
	void completePurgeReturns200WithPerSurfaceDetailAndClientCleanup() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.service.purge(eq("1001"), anyString())).thenReturn(result(true, List.of()));

		purgeWithIdentity(delete("/api/ai/session/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.sessionId").value("1001"))
			.andExpect(jsonPath("$.complete").value(true))
			.andExpect(jsonPath("$.found").value(true))
			.andExpect(jsonPath("$.aborted").value(false))
			.andExpect(jsonPath("$.memory.deleted").value(true))
			.andExpect(jsonPath("$.memory.existed").value(true))
			.andExpect(jsonPath("$.memory.messages").value(2))
			.andExpect(jsonPath("$.transcript.deleted").value(true))
			.andExpect(jsonPath("$.transcript.entries").value(7))
			.andExpect(jsonPath("$.context.deletedKeys").value(5))
			.andExpect(jsonPath("$.session.recordDeleted").value(true))
			.andExpect(jsonPath("$.runs[0].runId").value("r-1"))
			.andExpect(jsonPath("$.runs[0].deleted").value(true))
			.andExpect(jsonPath("$.clientCleanup.mirrorKey").value("ai-mirror:1001"))
			.andExpect(jsonPath("$.clientCleanup.draftToolCallIds[0]").value("call-1"))
			.andExpect(jsonPath("$.identity.tenantId").value(1))
			.andExpect(jsonPath("$.identity.userId").value(101));
	}

	@Test
	void redisUnavailableReasonKeepsNullDefaultAndBlankDistinct() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(false);
		when(this.redisAvailability.reason()).thenReturn(null);
		this.mockMvc.perform(delete("/api/ai/session/1001"))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.message").value("AI 服务暂不可用，请稍后重试。"));

		when(this.redisAvailability.reason()).thenReturn("");
		this.mockMvc.perform(delete("/api/ai/session/1001"))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.message").value(""));

		when(this.redisAvailability.reason()).thenReturn("redis down");
		this.mockMvc.perform(delete("/api/ai/session/1001"))
				.andExpect(status().isServiceUnavailable())
				.andExpect(jsonPath("$.message").value("redis down"));
	}

	@Test
	void legacyHistoryDeletePathIsGoneAndNeverCallsTheService() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(true);

		purgeWithIdentity(delete("/api/ai/history/1001"))
			// 旧别名入口已下线：只剩 DELETE /session/{sid} 一条销毁路径
			.andExpect(status().isNotFound());

		verify(this.service, never()).purge(anyString(), anyString());
	}

	@Test
	void deferredActiveRunIs200ButCompleteIsFalseAndTheReasonIsReported() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.service.purge(eq("1001"), anyString()))
			.thenReturn(result(false, List.of(new DeferredView("r-2", "RUNNING", "RUN_ACTIVE"))));

		purgeWithIdentity(delete("/api/ai/session/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.complete").value(false))
			.andExpect(jsonPath("$.deferred[0].runId").value("r-2"))
			.andExpect(jsonPath("$.deferred[0].status").value("RUNNING"))
			.andExpect(jsonPath("$.deferred[0].reason").value("RUN_ACTIVE"))
			.andExpect(jsonPath("$.errors").isEmpty())
			.andExpect(jsonPath("$.warnings").isEmpty());
	}

	@Test
	void partialFailureProjectsSafeDiagnosticsWithoutRelaxingComplete() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		PurgeResult partial = new PurgeResult("1001", "purge-1", false, true, null,
				new MemoryView(true, 2, false),
				new TranscriptView(true, 7L, false),
				List.of(new RunView("r-1", "DONE", false, false, false)),
				List.of(new DeferredView("r-2", "RUNNING", "RUN_ACTIVE")),
				new ContextView(true, true, true, 0),
				new SessionView(false, false),
				new ClientCleanup("ai-mirror:1001", "cm.ai.form.draft.", List.of("call-1")),
				List.of("run[r-1]: 14 键删除失败（可重试）：操作失败 ai:xevents:{1:101}:run:r-1"),
				List.of("run[r-2]: 取消标志未能写入 Redis（仅进程内生效） snapshotIdentity=1:101"));
		when(this.service.purge(eq("1001"), anyString())).thenReturn(partial);

		purgeWithIdentity(delete("/api/ai/session/1001"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.complete").value(false))
			.andExpect(jsonPath("$.errors[0]").value("部分会话数据未能删除，请稍后重试。"))
			.andExpect(jsonPath("$.warnings[0]").value("部分会话数据暂未完全清理，请稍后重试。"))
			.andExpect(jsonPath("$.errors.length()").value(1))
			.andExpect(jsonPath("$.warnings.length()").value(1))
			.andExpect(jsonPath("$.deferred[0].runId").value("r-2"))
			.andExpect(jsonPath("$.deferred[0].reason").value("RUN_ACTIVE"));

		assertThat(partial.errors()).hasSize(1);
		assertThat(partial.errors().getFirst()).contains("14 键", "ai:xevents:{1:101}:run:r-1");
		assertThat(partial.warnings()).hasSize(1);
		assertThat(partial.warnings().getFirst()).contains("Redis", "snapshotIdentity=1:101");
		assertThat(partial.complete()).isFalse();
	}

	/**
	 * <b>purge 响应与身份同步</b>（租户任务 2 收尾组）：响应回报这次销毁的身份快照，
	 * 作为本次身份内销毁操作的取证面。
	 */
	@Test
	void purgeResponseEchoesTheCurrentIdentity() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.service.purge(eq("1001"), anyString())).thenReturn(result(true, List.of()));

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			this.mockMvc.perform(delete("/api/ai/session/1001"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.identity.tenantId").value(1))
				.andExpect(jsonPath("$.identity.userId").value(101));
		}
	}

	@Test
	void redisUnavailableFailsFastWithoutCallingTheService() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(false);

		this.mockMvc.perform(delete("/api/ai/session/1001"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_REDIS_UNAVAILABLE"));

		verify(this.service, never()).purge(anyString(), anyString());
	}

	@Test
	void blankSessionIdIsBadRequest() {
		when(this.redisAvailability.isAvailable()).thenReturn(true);

		ResponseEntity<Map<String, Object>> response = this.controller.purge(" ");

		assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
		assertEquals("BAD_REQUEST", response.getBody().get("code"));
		verify(this.service, never()).purge(any(), any());
	}

	@Test
	void invalidSessionIdIsBadRequestBeforeServiceAndRedis() {
		ResponseEntity<Map<String, Object>> response = this.controller.purge("{}");

		assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
		assertEquals("BAD_REQUEST", response.getBody().get("code"));
		verify(this.service, never()).purge(any(), any());
		verify(this.redisAvailability, never()).isAvailable();
	}

	@Test
	void serviceIllegalArgumentIsBadRequest() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(true);
		when(this.service.purge(eq("1001"), anyString())).thenThrow(new IllegalArgumentException("sessionId 非法"));

		purgeWithIdentity(delete("/api/ai/session/1001"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("BAD_REQUEST"));
	}

	/**
	 * <b>无身份 fail-closed</b>（租户任务 2 收尾组）：销毁是身份内的操作，没有身份上下文时
	 * 不执行任何删除（不回落"默认租户"，也不按 sessionId 全量删），直接 400 {@code TENANT_IDENTITY_REQUIRED}。
	 */
	@Test
	void purgeWithoutIdentityFailsClosed() throws Exception {
		when(this.redisAvailability.isAvailable()).thenReturn(true);

		this.mockMvc.perform(delete("/api/ai/session/1001"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));

		verify(this.service, never()).purge(anyString(), anyString());
	}

	/** 带身份执行请求（MockMvc 在 {@code perform} 内即执行，断言可在作用域外继续）。 */
	private org.springframework.test.web.servlet.ResultActions purgeWithIdentity(
			org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			return this.mockMvc.perform(request);
		}
	}

	private static PurgeResult result(boolean complete, List<DeferredView> deferred) {
		return new PurgeResult("1001", "purge-1", complete, true, null,
				new MemoryView(true, 2, true),
				new TranscriptView(true, 7L, true),
				List.of(new RunView("r-1", "DONE", false, true, false)), deferred,
				new ContextView(true, true, true, 5),
				new SessionView(true, true),
				new ClientCleanup("ai-mirror:1001", "cm.ai.form.draft.", List.of("call-1")),
				List.of(), List.of());
	}

}
