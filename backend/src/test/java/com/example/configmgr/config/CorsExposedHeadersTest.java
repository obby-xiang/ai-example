package com.example.configmgr.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.web.AiController;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * <b>C-1（返修第 2 轮）</b>：reattach 的归档截断响应头必须对跨源前端<b>可读</b>。
 *
 * <h2>为什么需要这条用例</h2>
 * 浏览器只在 {@code Access-Control-Expose-Headers} 里列出的自定义响应头才能被 JS 读到；
 * 没列出时 {@code fetch} 拿到的 {@code headers.get('archive-trimmed')} 恒为 {@code null} ——
 * 后端"发出了"、前端"永远看不到"，表现为静默降级（用户看不到"不可完整恢复"的提示）。
 * 前端用 <b>fetch</b> 消费 SSE（不是 EventSource），因此这条 CORS 配置是契约的一部分。
 */
class CorsExposedHeadersTest {

	@Test
	void archiveTrimHeadersAreExposedToCrossOriginFrontends() {
		CorsConfiguration config = WebConfig.corsConfiguration(WebConfig.DEFAULT_ALLOWED_ORIGINS);

		List<String> exposed = config.getExposedHeaders();
		assertThat(exposed).as("必须显式暴露三个归档截断头（否则前端读不到）")
			.contains(AiController.HEADER_ARCHIVE_TRIMMED, AiController.HEADER_ARCHIVE_FROM,
					AiController.HEADER_ARCHIVE_TO);
		assertThat(config.getAllowCredentials()).as("fetch 带凭据（身份头），暴露头与之同时生效").isTrue();
	}

	@Test
	void defaultOriginsStayLocalAndBareWildcardIsRejectedWithCredentials() {
		CorsConfiguration config = WebConfig.corsConfiguration(WebConfig.DEFAULT_ALLOWED_ORIGINS);

		assertThat(config.getAllowedOriginPatterns())
			.as("默认只放行本机开发前端；部署必须用 app.web.cors.allowed-origins 显式覆盖")
			.containsExactly("http://localhost:*", "http://127.0.0.1:*");
		assertThat(config.getAllowCredentials()).isTrue();
		assertThatThrownBy(() -> WebConfig.corsConfiguration("*"))
			.as("credentials 开启时不允许裸 * 通配源")
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
	}

	@Test
	void blankConfiguredOriginsAreDroppedWithoutOpeningCrossOrigin() {
		CorsConfiguration config = WebConfig.corsConfiguration(" , https://console.example.com ,");

		assertThat(config.getAllowedOriginPatterns()).containsExactly("https://console.example.com");
	}

	@Test
	void preflightStillAdvertisesMethodsAndCredentialsForConfiguredOrigins() throws Exception {
		WebConfig web = new WebConfig();
		MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/ai/chat");
		request.addHeader("Origin", "http://localhost:5173");
		request.addHeader("Access-Control-Request-Method", "POST");
		request.addHeader("Access-Control-Request-Headers", "content-type,x-tenant-id");
		MockHttpServletResponse response = new MockHttpServletResponse();

		web.corsFilter().getFilter().doFilter(request, response, (req, res) -> {
		});

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(response.getHeader("Access-Control-Allow-Origin")).isEqualTo("http://localhost:5173");
		assertThat(response.getHeader("Access-Control-Allow-Methods")).contains("POST", "OPTIONS");
		assertThat(response.getHeader("Access-Control-Allow-Credentials")).isEqualTo("true");
		assertThat(response.getHeader("Access-Control-Max-Age")).isEqualTo("3600");
	}

	@Test
	void defaultOriginPropertyFallsBackToLocalhostOnly() {
		new ApplicationContextRunner()
			.withUserConfiguration(WebConfig.class)
			.run(context -> {
				WebConfig web = context.getBean(WebConfig.class);
				assertThat(web.corsConfiguration((String) ReflectionTestUtils.getField(web, "allowedOrigins"))
					.getAllowedOriginPatterns())
					.as("未配置时默认只放行本机开发前端")
					.containsExactly("http://localhost:*", "http://127.0.0.1:*");
			});
	}

	@Test
	void configuredOriginsBindFromPropertyIntoTheCorsFilter() {
		new ApplicationContextRunner()
			.withUserConfiguration(WebConfig.class)
			.withPropertyValues(
					"app.web.cors.allowed-origins=https://console.example.com,https://ops.example.com")
			.run(context -> {
				WebConfig web = context.getBean(WebConfig.class);
				assertThat(ReflectionTestUtils.getField(web, "allowedOrigins"))
					.as("Spring 必须把活动配置注入到 CORS 允许源")
					.isEqualTo("https://console.example.com,https://ops.example.com");
				assertThat(web.corsConfiguration((String) ReflectionTestUtils.getField(web, "allowedOrigins"))
					.getAllowedOriginPatterns())
					.as("逗号分隔配置解析为两个有界 origin")
					.containsExactly("https://console.example.com", "https://ops.example.com");
				assertThat(web.corsFilter().getFilter()).isNotNull();
			});
	}

	@Test
	void anyHostPatternIsRejectedWithCredentials() {
		assertThatThrownBy(() -> WebConfig.corsConfiguration("http://*"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
		assertThatThrownBy(() -> WebConfig.corsConfiguration("https://*:*"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
	}

	@Test
	void localAndSubdomainPatternsRemainAllowed() {
		CorsConfiguration config = WebConfig.corsConfiguration(
				"http://localhost:*,https://*.example.com,https://*.example.co.uk");

		assertThat(config.getAllowedOriginPatterns())
			.containsExactly("http://localhost:*", "https://*.example.com", "https://*.example.co.uk");
	}

	@Test
	void overBroadHostPatternsAreRejectedWithCredentials() {
		assertThatThrownBy(() -> WebConfig.corsConfiguration("http://*.*"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
		assertThatThrownBy(() -> WebConfig.corsConfiguration("http://*.com"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
		assertThatThrownBy(() -> WebConfig.corsConfiguration("http://*example.com"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
		assertThatThrownBy(() -> WebConfig.corsConfiguration("http://*.co.uk"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
		assertThatThrownBy(() -> WebConfig.corsConfiguration("http://*.blogspot.com"))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining("credentials");
	}

	@Test
	void unparsableHostSuffixWarningDoesNotLeakOriginButRejectionResultIsUnchanged() {
		String internalOrigin = "https://*.tenant-secret-host!bad.example.com";
		ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		Logger logger = (Logger) LoggerFactory.getLogger(WebConfig.class);
		logger.addAppender(appender);
		try {
			assertThatThrownBy(() -> WebConfig.corsConfiguration(internalOrigin))
				.as("原拒绝行为不变：仍按 any-host pattern 拒绝并保留既有异常文案")
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("credentials")
				.hasMessageContaining(internalOrigin);

			assertThat(appender.list).as("不可解析 host suffix 必须记录 WARN").isNotEmpty();
			ILoggingEvent warn = appender.list.getFirst();
			assertThat(warn.getLevel()).isEqualTo(Level.WARN);
			assertThat(warn.getFormattedMessage())
				.as("日志不得输出完整 origin/host 或内部地址")
				.doesNotContain(internalOrigin)
				.doesNotContain("tenant-secret-host")
				.doesNotContain("!bad")
				.doesNotContain("https://");
			assertThat(warn.getThrowableProxy()).as("不得记录原始 Throwable").isNull();

			assertThat(WebConfig.corsConfiguration(WebConfig.DEFAULT_ALLOWED_ORIGINS).getAllowedOriginPatterns())
				.as("有效 CORS 配置语义不变")
				.containsExactly("http://localhost:*", "http://127.0.0.1:*");
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

}
