package com.example.configmgr.config;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.util.List;

/**
 * 明确把 Spring MVC 的 Jackson 消息转换器指向 {@link AppJson#MAPPER}。
 *
 * <p>{@link AppJson} 不是 Spring Bean，也不通过 {@code @Bean} 重新暴露
 * {@code ObjectMapper}。Spring Boot 的 Jackson 自动配置已排除，避免容器再创建第二个实例；
 * 这里只在 MVC 转换器上显式绑定静态常量。
 */
@Configuration
public class AppJsonWebConfig implements WebMvcConfigurer {

    @Override
    public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        boolean found = false;
        for (HttpMessageConverter<?> converter : converters) {
            if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
                jackson.setObjectMapper(AppJson.MAPPER);
                found = true;
            }
        }
        if (!found) {
            converters.add(new MappingJackson2HttpMessageConverter(AppJson.MAPPER));
        }
    }

    /**
     * 部分自动配置（如 Spring Data Web 的投影转换器）会在 MVC 扩展点之后再创建 Jackson
     * 转换器。这里在适配器/异常解析器初始化完成后统一绑定静态实例，避免遗留默认 mapper。
     */
    @Bean
    static BeanPostProcessor appJsonConverterBinder() {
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
                jackson.setObjectMapper(AppJson.MAPPER);
            }
        }
    }
}
