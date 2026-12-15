package com.example.configmgr.ai.config;

import com.example.configmgr.ai.config.db.AiProviderRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B10（空表 + 无 env）：0 行、{@code /health} 503 {@code AI_UNAVAILABLE} 原文案、
 * {@code /chat} 503 且<b>不建流</b>，{@code /api/ai/providers} 空表 —— 这是"零迁移风险"的基线。
 *
 * <p>
 * 无 provider 时 {@code /health} 503 的 {@code model} 跟随 {@code application.yml} 的
 * {@code ${AI_MODEL:}} 空默认，且不暴露 {@code baseUrl}；这是当前对外响应契约的整链路面证据。
 *
 * <p>
 * <b>证红</b>：去掉 {@code AiController#chat} 的 availability 门（或让可用性恒 true）
 * ⇒ {@code chatStillReturns503WithoutBuildingAStream} 红。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
		"spring.datasource.url=jdbc:h2:mem:ai-config-empty;DB_CLOSE_DELAY=-1",
		// 显式清空 env key（覆盖 application.yml 的 ${AI_API_KEY:...} 占位）
		"spring.ai.openai.api-key=",
		"app.ai.config.reload-interval=0s" })
@org.junit.jupiter.api.extension.ExtendWith(com.example.configmgr.ai.tenant.TenantContextExtension.class)
class AiConfigUnavailableSpringTest {

	@Autowired
	private AiProviderRepository providerRepository;

	@Autowired
	private AiAvailability availability;

	@Autowired
	private AiConfigService configService;

	@Autowired
	private MockMvc mockMvc;

	@Test
	void seedingIsSkippedWhenBothTheTableAndTheEnvKeyAreEmpty() {
		assertThat(this.providerRepository.count()).isZero();
		assertThat(this.configService.listProviders()).isEmpty();
		assertThat(this.availability.isAvailable()).isFalse();
		assertThat(this.availability.code()).isEqualTo("AI_UNAVAILABLE");
		assertThat(this.availability.reason())
			.isEqualTo("AI 能力未启用：请在「设置 → AI」配置供应商与 API Key");
	}

	@Test
	void healthKeeps503ShapeWithNoProvider() throws Exception {
		this.mockMvc.perform(get("/api/ai/health"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.available").value(false))
			.andExpect(jsonPath("$.code").value("AI_UNAVAILABLE"))
			// model 跟随 application.yml 的空默认；/health 不暴露 baseUrl
			.andExpect(jsonPath("$.model").value(""))
			.andExpect(jsonPath("$.baseUrl").doesNotExist())
			// 新增键以空值出现（additive，不改变 503 语义）
			.andExpect(jsonPath("$.defaultModelId").doesNotExist())
			.andExpect(jsonPath("$.providerId").doesNotExist())
			.andExpect(jsonPath("$.providers").isEmpty())
			.andExpect(jsonPath("$.message")
				.value("AI 能力未启用：请在「设置 → AI」配置供应商与 API Key"));
	}

	@Test
	void chatStillReturns503WithoutBuildingAStream() throws Exception {
		// 身份边界（2026-10-30）：/api/ai/chat 属于对话数据面，必须带身份头；无 key 的 503 语义不变。
		this.mockMvc
			.perform(post("/api/ai/chat").header("X-Tenant-Id", "1")
				.header("X-User-Id", "101")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"sessionId\":\"1001\",\"message\":\"你好\"}"))
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.code").value("AI_UNAVAILABLE"))
			.andExpect(jsonPath("$.message")
				.value("AI 能力未启用：请在「设置 → AI」配置供应商与 API Key"));
	}

	@Test
	void readOnlyConfigEndpointsDegradeToEmpty() throws Exception {
		this.mockMvc.perform(get("/api/ai/providers").header("X-Tenant-Id", "1").header("X-User-Id", "101"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.success").value(true))
			.andExpect(jsonPath("$.data").isEmpty());
	}

	@Test
	void removedStartupResumeEndpointsReturn404() throws Exception {
		this.mockMvc.perform(get("/api/ai/startup-resume").header("X-Tenant-Id", "1").header("X-User-Id", "101"))
			.andExpect(status().isNotFound());
		this.mockMvc
			.perform(post("/api/ai/startup-resume/scan").header("X-Tenant-Id", "1").header("X-User-Id", "101"))
			.andExpect(status().isNotFound());
	}

}
