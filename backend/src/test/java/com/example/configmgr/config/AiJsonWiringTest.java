package com.example.configmgr.config;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.FrameSizeLimiter;
import com.example.configmgr.ai.run.SseChatEmitter;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.lang.reflect.Field;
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
        assertThat(((MappingJackson2HttpMessageConverter) converters.get(0)).getObjectMapper())
                .isSameAs(AiJsonUtils.OBJECT_MAPPER);
    }

    @Test
    void handlerAdapterConvertersStayOnAiJsonMapperAfterInitialization() {
        RequestMappingHandlerAdapter adapter = new RequestMappingHandlerAdapter();
        MappingJackson2HttpMessageConverter converter = new MappingJackson2HttpMessageConverter(AiJsonUtils.OBJECT_MAPPER);
        adapter.setMessageConverters(List.of(converter));

        AiJsonWebConfig.aiJsonConverterBinder().postProcessAfterInitialization(adapter, "adapter");

        assertThat(converter.getObjectMapper()).isSameAs(AiJsonUtils.OBJECT_MAPPER);
    }

    @Test
    void exceptionResolverConvertersStayOnAiJsonMapperAfterInitialization() {
        ExceptionHandlerExceptionResolver resolver = new ExceptionHandlerExceptionResolver();
        MappingJackson2HttpMessageConverter converter = new MappingJackson2HttpMessageConverter(AiJsonUtils.OBJECT_MAPPER);
        resolver.setMessageConverters(List.of(converter));

        AiJsonWebConfig.aiJsonConverterBinder().postProcessAfterInitialization(resolver, "resolver");

        assertThat(converter.getObjectMapper()).isSameAs(AiJsonUtils.OBJECT_MAPPER);
    }

    @Test
    void sseEmitterUsesAiJsonMapper() throws Exception {
        SseChatEmitter emitter = new SseChatEmitter("run-1", null, null, null, 8,
                FrameSizeLimiter.MIN_FRAME_BYTES, null, null, null, null);
        Field field = SseChatEmitter.class.getDeclaredField("objectMapper");
        field.setAccessible(true);
        assertThat(field.get(emitter)).isSameAs(AiJsonUtils.OBJECT_MAPPER);
    }
}
