package com.example.configmgr.config;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * 把 Spring MVC 的 Jackson 消息转换器显式绑定到唯一实例 {@link AiJsonUtils#OBJECT_MAPPER}。
 *
 * <p>
 * MVC 的消息转换器列表由 {@code WebMvcConfigurationSupport} 创建并在请求映射适配器与
 * {@code @ExceptionHandler} 解析器之间共享，因此这里改一次即可覆盖正常响应与异常响应。
 */
@Configuration
public class AiJsonWebConfig implements WebMvcConfigurer {

    @Override
    public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        boolean found = false;
        for (HttpMessageConverter<?> converter : converters) {
            if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
                jackson.setObjectMapper(AiJsonUtils.OBJECT_MAPPER);
                found = true;
            }
        }
        if (!found) {
            converters.add(new MappingJackson2HttpMessageConverter(AiJsonUtils.OBJECT_MAPPER));
        }
    }
}
