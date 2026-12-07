package com.example.configmgr.ai.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.support.RetryTemplate;

/**
 * 模型调用重试模板的装配点。
 *
 * <p>
 * {@code spring-ai-autoconfigure-retry} 的 {@code retryTemplate} 带
 * {@code @ConditionalOnMissingBean}，自动配置在用户 bean 之后求值，因此本类的 bean 会取代它的
 * 缺省策略（10 次尝试 / 2s×5 上限 3min）。缺少这一步时，自动配置会提供缺省模板，
 * {@link AiProviderRegistry} 的 {@code getIfAvailable(...)} 会取到它，本类策略不会生效。
 *
 * <p>
 * 面很窄：只换 {@code RetryTemplate}，不动 {@code ResponseErrorHandler}（HTTP code → 异常的映射
 * 仍由 autoconfig 给），也不改任何 {@code spring.ai.*} 键。
 */
@Configuration
public class AiRetryConfig {

    @Bean
    public RetryTemplate retryTemplate() {
        return AiRetryDefaults.retryTemplate();
    }

}
