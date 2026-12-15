package com.example.configmgr.ai.tenant;

import com.example.configmgr.common.ErrorCodes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模型配置子树必须进入租户身份边界：缺身份 400，合法身份建立上下文。
 */
class ConfigTenantBoundaryTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Test
    void configSubtreesRequireTenantIdentity() throws Exception {
        for (String path : new String[] { "/api/ai/providers", "/api/ai/models", "/api/ai/settings/defaults",
                "/api/ai/providers/1/models" }) {
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean called = new AtomicBoolean(false);
            new TenantIdentityFilter().doFilter(new MockHttpServletRequest("GET", path), response,
                    (req, res) -> called.set(true));
            assertThat(called).as("配置接口缺身份不得进入业务链: %s", path).isFalse();
            assertThat(response.getStatus()).as("配置接口缺身份必须 400: %s", path).isEqualTo(400);
            JsonNode body = this.mapper.readTree(response.getContentAsByteArray());
            assertThat(body.path("code").asText()).isEqualTo(ErrorCodes.TENANT_IDENTITY_REQUIRED);
        }
    }

    @Test
    void configSubtreeBindsValidTenantIdentity() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/ai/providers");
        request.addHeader("X-Tenant-Id", "2");
        request.addHeader("X-User-Id", "202");
        MockHttpServletResponse response = new MockHttpServletResponse();
        final long[] seen = new long[2];
        FilterChain chain = (req, res) -> {
            seen[0] = RequestContextUtils.getTenantId();
            seen[1] = RequestContextUtils.getUserId();
        };

        new TenantIdentityFilter().doFilter(request, response, chain);

        assertThat(seen).containsExactly(2L, 202L);
        assertThat(RequestContextUtils.currentOrNull()).isNull();
    }
}
