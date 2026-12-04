package com.example.configmgr.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@link AiJsonWebConfig} 的单点接线验证：正常响应与 {@code @ExceptionHandler} 响应都使用唯一实例
 * {@code AiJsonUtils.OBJECT_MAPPER}。
 *
 * <p>
 * 判据取 mapper 的两个可观察特征：{@code long} 输出为十进制字符串、{@code LocalDateTime} 输出为固定
 * 秒级格式。两条路径都命中，说明 MVC 的消息转换器列表（请求映射适配器与异常解析器共享）已绑定唯一实例。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-json-web-config;DB_CLOSE_DELAY=-1"
})
@Import(AiJsonWebConfigBindingTest.ProbeConfiguration.class)
class AiJsonWebConfigBindingTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void normalResponseUsesTheUniqueMapper() throws Exception {
        this.mockMvc.perform(get("/__probe/json/normal"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.big").value("9007199254740993"))
                .andExpect(jsonPath("$.at").value("2026-12-04 01:02:03"));
    }

    @Test
    void exceptionHandlerResponseUsesTheUniqueMapper() throws Exception {
        this.mockMvc.perform(get("/__probe/json/fail"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.big").value("9007199254740993"))
                .andExpect(jsonPath("$.at").value("2026-12-04 01:02:03"));
    }

    @TestConfiguration
    static class ProbeConfiguration {

        @Bean
        ProbeController probeController() {
            return new ProbeController();
        }
    }

    @RestController
    static class ProbeController {

        @GetMapping("/__probe/json/normal")
        Map<String, Object> normal() {
            return payload();
        }

        @GetMapping("/__probe/json/fail")
        Map<String, Object> fail() {
            throw new ProbeFailure();
        }

        @ExceptionHandler(ProbeFailure.class)
        @ResponseStatus(HttpStatus.BAD_REQUEST)
        Map<String, Object> handleProbeFailure() {
            return payload();
        }

        private static Map<String, Object> payload() {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("big", 9007199254740993L);
            payload.put("at", LocalDateTime.of(2026, 12, 4, 1, 2, 3));
            return payload;
        }
    }

    static class ProbeFailure extends RuntimeException {
    }
}
