package com.example.configmgr.ai.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 模型配置跨租户隔离：provider/model/settings 全部在请求身份的租户边界内读写。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-config-tenant-isolation;DB_CLOSE_DELAY=-1",
        "spring.ai.openai.api-key=",
        "app.ai.config.reload-interval=0s",
        "app.ai.resume.on-startup=false",
        "AI_SECRET_KEK=WlpaWlpaWlpaWlpaWlpaWlpaWlpaWlpaWlpaWlpaWlo=" })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AiConfigTenantIsolationTest {

    private static final String KEY = "tenant-probe-key-11223344";

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private static Long tenantOneProviderId;

    @Test
    @Order(1)
    void providersRequireIdentityHeaders() throws Exception {
        this.mockMvc.perform(get("/api/ai/providers"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));
        this.mockMvc.perform(get("/api/ai/models"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));
        this.mockMvc.perform(get("/api/ai/settings/defaults"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TENANT_IDENTITY_REQUIRED"));
    }

    @Test
    @Order(2)
    void eachTenantSeesOnlyItsOwnProvidersModelsAndSettings() throws Exception {
        MvcResult createdResult = this.mockMvc
                .perform(post("/api/ai/providers").header("X-Tenant-Id", "1").header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"shared\",\"displayName\":\"租户一端点\",\"baseUrl\":\"https://api.deepseek.com\","
                                + "\"apiKey\":\"" + KEY + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andReturn();
        JsonNode created = this.mapper.readTree(createdResult.getResponse().getContentAsString());
        tenantOneProviderId = created.path("data").path("id").asLong();

        this.mockMvc
                .perform(post("/api/ai/providers/" + tenantOneProviderId + "/models").header("X-Tenant-Id", "1")
                        .header("X-User-Id", "101").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"modelId\":\"tenant-one-model\",\"isDefault\":true}"))
                .andExpect(status().isOk());

        this.mockMvc
                .perform(put("/api/ai/settings/defaults").header("X-Tenant-Id", "1").header("X-User-Id", "101")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"providerId\":" + tenantOneProviderId
                                + ",\"modelId\":\"tenant-one-model\",\"temperature\":0.4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.modelId").value("tenant-one-model"));

        // 租户二看不到租户一的行，但可以创建同名 code 的自己的 provider。
        this.mockMvc.perform(get("/api/ai/providers").header("X-Tenant-Id", "2").header("X-User-Id", "201"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        this.mockMvc.perform(get("/api/ai/models").header("X-Tenant-Id", "2").header("X-User-Id", "201"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        this.mockMvc.perform(get("/api/ai/settings/defaults").header("X-Tenant-Id", "2").header("X-User-Id", "201"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.modelId").doesNotExist())
                .andExpect(jsonPath("$.data.temperature").doesNotExist());

        this.mockMvc.perform(get("/api/ai/providers/" + tenantOneProviderId + "/models")
                        .header("X-Tenant-Id", "2").header("X-User-Id", "201"))
                .andExpect(status().isNotFound());

        this.mockMvc
                .perform(post("/api/ai/providers").header("X-Tenant-Id", "2").header("X-User-Id", "201")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"shared\",\"displayName\":\"租户二端点\",\"baseUrl\":\"https://api.deepseek.com\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));

        this.mockMvc.perform(get("/api/ai/providers").header("X-Tenant-Id", "1").header("X-User-Id", "101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].code").value("shared"))
                .andExpect(jsonPath("$.data[0].displayName").value("租户一端点"));
        this.mockMvc.perform(get("/api/ai/providers").header("X-Tenant-Id", "2").header("X-User-Id", "201"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].code").value("shared"))
                .andExpect(jsonPath("$.data[0].displayName").value("租户二端点"));
    }

    @Test
    @Order(3)
    void persistedRowsCarryTenantId() {
        assertThat(this.jdbcTemplate.queryForList(
                "SELECT tenant_id FROM ai_provider WHERE code='shared' ORDER BY tenant_id", Long.class))
                .containsExactly(1L, 2L);
        assertThat(this.jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_setting WHERE tenant_id=1 AND setting_key='default.modelId'", Long.class))
                .isEqualTo(1L);
        assertThat(this.jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ai_setting WHERE tenant_id=2 AND setting_key='default.modelId'", Long.class))
                .isZero();
    }
}
