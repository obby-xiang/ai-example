package com.example.configmgr.config;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** REST 与 SSE 必须绑定同一个 AiJsonUtils.OBJECT_MAPPER。 */
class AiJsonWiringTest {

    @Test
    void springMvcConverterUsesAiJsonMapper() {
        List<HttpMessageConverter<?>> converters = new ArrayList<>();
        new AiJsonWebConfig().extendMessageConverters(converters);
        assertThat(converters).hasSize(1);
        assertThat(((MappingJackson2HttpMessageConverter) converters.getFirst()).getObjectMapper())
                .isSameAs(AiJsonUtils.OBJECT_MAPPER);
    }

    @Test
    void existingJacksonConverterIsKeptAndBoundToTheUniqueMapper() {
        MappingJackson2HttpMessageConverter existing = new MappingJackson2HttpMessageConverter(AiJsonUtils.OBJECT_MAPPER);
        List<HttpMessageConverter<?>> converters = new ArrayList<>(List.of(existing));

        new AiJsonWebConfig().extendMessageConverters(converters);

        assertThat(converters).hasSize(1);
        assertThat(converters.getFirst()).isSameAs(existing);
        assertThat(existing.getObjectMapper()).isSameAs(AiJsonUtils.OBJECT_MAPPER);
    }

}
