package com.example.configmgr.config;

import com.example.configmgr.ai.tenant.TenantIdentityFilter;
import com.example.configmgr.ai.web.AiController;
import com.example.configmgr.common.RequestLocaleAdapter;
import com.google.common.net.InternetDomainName;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.ArrayList;
import java.util.List;

@Slf4j
@Configuration
public class WebConfig implements WebMvcConfigurer {

    /**
     * 默认允许源：仅本机开发前端。
     *
     * <p>部署 profile 必须用 {@code app.web.cors.allowed-origins} 显式给出真实源。
     */
    static final String DEFAULT_ALLOWED_ORIGINS = "http://localhost:*,http://127.0.0.1:*";

    /**
     * 逗号分隔的 origin pattern。用 String + Commons {@code StringUtils.split} 显式解析，
     * 不依赖 {@code @Value} 对集合类型的隐式转换（裸容器不会按逗号拆分）。
     */
    @Value("${app.web.cors.allowed-origins:http://localhost:*,http://127.0.0.1:*}")
    private String allowedOrigins = DEFAULT_ALLOWED_ORIGINS;

    /**
     * CORS：必须<b>显式注册且排在身份过滤器之前</b>。
     *
     * <p>
     * 裸 {@code Filter} Bean 的注册顺序是 {@code LOWEST_PRECEDENCE}，排在身份过滤器之后 ——
     * 身份拒绝的 400 就不带 {@code Access-Control-Allow-Origin}，浏览器只报 network error。
     * 这里改用 {@link FilterRegistrationBean} 固定顺序（{@code HIGHEST_PRECEDENCE + 5}），
     * 让 CORS 头在业务链之前写好，拒绝响应也能被前端读到错误码。
     */
    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilter() {
        CorsConfiguration config = corsConfiguration(this.allowedOrigins);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        FilterRegistrationBean<CorsFilter> registration =
                new FilterRegistrationBean<>(new CorsFilter(source));
        registration.addUrlPatterns("/api/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        registration.setName("corsFilter");
        return registration;
    }

    /**
     * CORS 配置本体（包内可见：用例要断言"自定义响应头可被前端读到"）。
     *
     * <p><b>允许源</b>：来自 {@code app.web.cors.allowed-origins}（逗号分隔的 Spring
     * origin pattern），默认只放行本机开发前端；部署 profile 必须显式配置真实前端源。
     * 因为 {@code allowCredentials(true)}，裸 {@code *}、host 仅由通配/点组成、通配不是完整最左
     * 标签（如 {@code *example.com}）、通配后不足两个固定域标签（如 {@code *.com}）、或通配后缀
     * 本身是公共后缀（如 {@code *.co.uk}、{@code *.blogspot.com}）的 pattern 都直接拒绝启动，
     * 不允许"credentials + 通配源"的组合。空白项被丢弃，空列表等价于不开放跨源。
     *
     * <p><b>exposedHeaders</b>：浏览器只把 {@code Access-Control-Expose-Headers} 里列出的
     * 自定义响应头交给 JS。reattach 用 {@code archive-trimmed/archive-from/archive-to} 告知
     * "归档缺口"，不加这一项时后端发了、跨源前端 {@code headers.get(...)} 恒为 null
     * （静默降级成"永远没有裁剪"）。前端走 fetch 消费 SSE，因此这里是契约的一部分。
     */
    static CorsConfiguration corsConfiguration(String configuredOrigins) {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(validatedOrigins(configuredOrigins));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of(AiController.HEADER_ARCHIVE_TRIMMED, AiController.HEADER_ARCHIVE_FROM,
                AiController.HEADER_ARCHIVE_TO));
        config.setAllowCredentials(true);
        config.setMaxAge(3600L);
        return config;
    }

    private static List<String> validatedOrigins(String configuredOrigins) {
        List<String> origins = new ArrayList<>();
        String[] parts = StringUtils.split(StringUtils.defaultString(configuredOrigins), ',');
        for (String origin : ArrayUtils.nullToEmpty(parts)) {
            if (StringUtils.isNotBlank(origin)) {
                String value = StringUtils.strip(origin);
                if (isAnyHostPattern(value)) {
                    throw new IllegalStateException("app.web.cors.allowed-origins must not contain '*' or a"
                            + " host pattern that is too broad while credentials are enabled: " + value);
                }
                origins.add(value);
            }
        }
        return List.copyOf(origins);
    }

    private static boolean isAnyHostPattern(String pattern) {
        String hostAndPort = Strings.CS.contains(pattern, "://")
                ? StringUtils.substringAfter(pattern, "://") : pattern;
        String host = StringUtils.substringBeforeLast(hostAndPort, ":");
        if (!Strings.CS.contains(host, "*")) {
            return false;
        }
        if (!Strings.CS.startsWith(host, "*.")) {
            return true;
        }
        String suffix = StringUtils.substring(host, 2);
        if (Strings.CS.contains(suffix, "*")
                || Strings.CS.startsWith(suffix, ".")
                || Strings.CS.endsWith(suffix, ".")
                || Strings.CS.contains(suffix, "..")) {
            return true;
        }
        String[] labels = StringUtils.split(suffix, '.');
        if (ArrayUtils.getLength(labels) < 2) {
            return true;
        }
        try {
            return InternetDomainName.from(suffix).isPublicSuffix();
        } catch (IllegalArgumentException ex) {
            log.warn("Cannot parse CORS allowed-origin host suffix, treating as any-host pattern exception={}",
                    ex.getClass().getSimpleName());
            return true;
        }
    }

    /**
     * 安全响应头：{@code /api/*} 上发 CSP <b>Report-Only</b> + nosniff + no-referrer。
     * 页面本体由 Vite 承载、本过滤器覆盖不到 —— 实际生效面与"不做强制模式"的理由见
     * {@link SecurityHeadersFilter} 类注。
     */
    @Bean
    public FilterRegistrationBean<SecurityHeadersFilter> securityHeadersFilter() {
        FilterRegistrationBean<SecurityHeadersFilter> registration =
                new FilterRegistrationBean<>(new SecurityHeadersFilter());
        registration.addUrlPatterns("/api/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        registration.setName("securityHeadersFilter");
        return registration;
    }

    /**
     * 租户/用户身份边界：{@code /api/ai/*} 对话数据面与 {@code /api/tasks/*} 任务业务面读取
     * {@code X-Tenant-Id}/{@code X-User-Id} 并建立上下文；模型配置/健康/工具/身份目录除外
     * （见 {@code TenantIdentityFilter#shouldNotFilter}）。排在安全响应头之后。
     */
    @Bean
    public FilterRegistrationBean<TenantIdentityFilter> tenantIdentityFilter() {
        FilterRegistrationBean<TenantIdentityFilter> registration =
                new FilterRegistrationBean<>(new TenantIdentityFilter());
        registration.addUrlPatterns("/api/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        registration.setName("tenantIdentityFilter");
        return registration;
    }

    /**
     * 注册 HTTP 语言适配器，覆盖需要项目语言上下文的 MVC API 路径。
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RequestLocaleAdapter()).addPathPatterns("/api/**");
    }
}
