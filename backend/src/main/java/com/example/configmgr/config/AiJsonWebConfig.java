package com.example.configmgr.config;

import com.example.configmgr.ai.config.AiJsonUtils;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.util.List;

/** 把 Spring MVC 的 Jackson 消息转换器显式绑定到唯一实例 {@link AiJsonUtils#OBJECT_MAPPER}。 */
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

    @Bean
    static BeanPostProcessor aiJsonConverterBinder() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof RequestMappingHandlerAdapter adapter) {
                    bind(adapter.getMessageConverters());
                } else if (bean instanceof ExceptionHandlerExceptionResolver resolver) {
                    bind(resolver.getMessageConverters());
                }
                return bean;
            }
        };
    }

    private static void bind(List<HttpMessageConverter<?>> converters) {
        for (HttpMessageConverter<?> converter : converters) {
            if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
                jackson.setObjectMapper(AiJsonUtils.OBJECT_MAPPER);
            }
        }
    }
}
