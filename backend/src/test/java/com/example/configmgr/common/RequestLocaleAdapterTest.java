package com.example.configmgr.common;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.config.WebConfig;
import com.example.configmgr.testutil.AiJsonMockMvc;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.config.annotation.InterceptorRegistration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.i18n.AcceptHeaderLocaleResolver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 国际化第 2 步：HTTP 语言适配器（{@link RequestLocaleAdapter}）的直接测试。
 */
class RequestLocaleAdapterTest {

    private final RequestLocaleAdapter adapter = new RequestLocaleAdapter();

    private final RecordingBodyFactory bodyFactory = recordingBodyFactory();

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler(this.bodyFactory);

    @AfterEach
    void resetContexts() {
        LocaleContextHolder.resetLocaleContext();
        rawHolder().remove();
    }

    @Test
    void preHandleMapsSupportedAndUnsupportedLocalesWhilePreservingIdentity() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/test");
        MockHttpServletResponse response = new MockHttpServletResponse();

        try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(
                new TenantUser(7L, 70L), RequestContext.EN)) {
            LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
            assertThat(this.adapter.preHandle(request, response, new Object())).isTrue();
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(7L, 70L));
            this.adapter.afterCompletion(request, response, new Object(), null);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(7L, 70L));

            LocaleContextHolder.setLocale(Locale.FRANCE);
            assertThat(this.adapter.preHandle(request, response, new Object())).isTrue();
            assertThat(RequestContextUtils.currentLocale()).as("不支持语言回落 ZH").isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(7L, 70L));
            this.adapter.afterCompletion(request, response, new Object(), null);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);

            LocaleContextHolder.setLocale(Locale.US);
            assertThat(this.adapter.preHandle(request, response, new Object())).isTrue();
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(7L, 70L));
            this.adapter.afterCompletion(request, response, new Object(), null);
        }
        assertThat(rawHolder().get()).isNull();
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
    }

    @Test
    void openLocaleContextNestsAndRestoresCompleteOuterContextAndRawMissing() {
        LocaleContextHolder.setLocale(Locale.US);
        try (RequestContextUtils.SafeCloseable outer = RequestLocaleAdapter.openLocaleContext()) {
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isNull();
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(null, RequestContext.EN));

            LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
            try (RequestContextUtils.SafeCloseable zh = RequestLocaleAdapter.openLocaleContext()) {
                assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
                assertThat(rawHolder().get()).isEqualTo(new RequestContext(null, RequestContext.ZH));
            }
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(null, RequestContext.EN));
        }
        assertThat(rawHolder().get()).as("无旧上下文关闭后恢复原始缺失").isNull();
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);

        try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(
                new TenantUser(1L, 101L), RequestContext.ZH)) {
            LocaleContextHolder.setLocale(Locale.US);
            try (RequestContextUtils.SafeCloseable inner = RequestLocaleAdapter.openLocaleContext()) {
                assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
                assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
            }
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(1L, 101L));
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(new TenantUser(1L, 101L), RequestContext.ZH));
        }
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void afterCompletionClearsWithoutOldContextAndRestoresOuterContext() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/test");
        MockHttpServletResponse response = new MockHttpServletResponse();

        LocaleContextHolder.setLocale(Locale.US);
        this.adapter.preHandle(request, response, new Object());
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
        this.adapter.afterCompletion(request, response, new Object(), null);
        assertThat(rawHolder().get()).as("无旧上下文恢复缺失").isNull();
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);

        try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(
                new TenantUser(2L, 202L), RequestContext.ZH)) {
            LocaleContextHolder.setLocale(Locale.US);
            this.adapter.preHandle(request, response, new Object());
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));

            this.adapter.afterCompletion(request, response, new Object(), null);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(2L, 202L));
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(new TenantUser(2L, 202L), RequestContext.ZH));
        }
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void afterCompletionWithoutHandleIsNoOp() {
        try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(
                new TenantUser(3L, 303L), RequestContext.EN)) {
            this.adapter.afterCompletion(new MockHttpServletRequest("GET", "/api/test"),
                    new MockHttpServletResponse(), new Object(), null);
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(3L, 303L));
        }
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void afterConcurrentHandlingStartedClosesAndRemovesHandleAndNextDispatchCreatesFreshHandle() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/test");
        MockHttpServletResponse response = new MockHttpServletResponse();
        LocaleContextHolder.setLocale(Locale.US);

        this.adapter.preHandle(request, response, new Object());
        List<Object> initialHandles = scopeHandles(request);
        assertThat(initialHandles).hasSize(1);
        Object initialHandle = initialHandles.getFirst();
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.EN);

        this.adapter.afterConcurrentHandlingStarted(request, response, new Object());
        assertThat(scopeHandles(request)).isEmpty();
        assertThat(rawHolder().get()).as("afterConcurrentHandlingStarted 在创建线程关闭并移除").isNull();
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);

        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        this.adapter.preHandle(request, response, new Object());
        List<Object> secondHandles = scopeHandles(request);
        assertThat(secondHandles).hasSize(1);
        assertThat(secondHandles.getFirst()).isNotSameAs(initialHandle);
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        this.adapter.afterCompletion(request, response, new Object(), null);
        assertThat(scopeHandles(request)).isEmpty();
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void asyncDispatchOnAnotherThreadCreatesAndClosesItsOwnScopeWithoutCrossThreadClose() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/test");
        MockHttpServletResponse response = new MockHttpServletResponse();
        LocaleContextHolder.setLocale(Locale.US);
        this.adapter.preHandle(request, response, new Object());
        this.adapter.afterConcurrentHandlingStarted(request, response, new Object());

        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<String> workerLanguage = new AtomicReference<>();
        AtomicReference<List<Object>> workerHandles = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
            try {
                this.adapter.preHandle(request, response, new Object());
                workerLanguage.set(RequestContextUtils.currentLocale());
                workerHandles.set(scopeHandles(request));
                this.adapter.afterCompletion(request, response, new Object(), null);
                assertThat(scopeHandles(request)).isEmpty();
            } catch (Throwable ex) {
                failure.set(ex);
            } finally {
                LocaleContextHolder.resetLocaleContext();
            }
        });
        worker.start();
        worker.join(5_000L);

        assertThat(failure.get()).isNull();
        assertThat(workerLanguage.get()).isEqualTo(RequestContext.ZH);
        assertThat(workerHandles.get()).hasSize(1);
        assertThat(scopeHandles(request)).isEmpty();
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void standaloneMvcWithExplicitAdapterExposesMappedLanguageAndRestoresOuterContext() throws Exception {
        MockMvc mvc = mockMvcWithExplicitAdapter();
        try (RequestContextUtils.SafeCloseable outer = RequestContextUtils.useContext(
                new TenantUser(9L, 909L), RequestContext.ZH)) {
            mvc.perform(get("/api/test/locale").header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.language").value(RequestContext.EN))
                    .andExpect(jsonPath("$.tenant").value("9:909"));
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(new TenantUser(9L, 909L));
        }
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void notFoundIsLocalizedInEnglishAndChineseAndRestoresContext() {
        LocaleContextHolder.setLocale(Locale.US);
        ResponseEntity<?> english = this.handler.handleWebFamily(
                new NoHandlerFoundException("GET", "/api/missing", new HttpHeaders()),
                new MockHttpServletRequest("GET", "/api/missing"), new MockHttpServletResponse());
        assertThat(english.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(((ApiResponse<?>) english.getBody()).getCode()).isEqualTo(ErrorCodes.RESOURCE_NOT_FOUND);
        assertThat(((ApiResponse<?>) english.getBody()).getMessage()).isEqualTo("Resource not found");
        assertThat(this.bodyFactory.languageDuringEnvelope.get()).isEqualTo(RequestContext.EN);
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        assertThat(rawHolder().get()).isNull();

        LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
        ResponseEntity<?> chinese = this.handler.handleWebFamily(
                new NoHandlerFoundException("GET", "/api/missing", new HttpHeaders()),
                new MockHttpServletRequest("GET", "/api/missing"), new MockHttpServletResponse());
        assertThat(chinese.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(((ApiResponse<?>) chinese.getBody()).getMessage()).isEqualTo("请求的资源不存在");
        assertThat(this.bodyFactory.languageDuringEnvelope.get()).isEqualTo(RequestContext.ZH);
    }

    @Test
    void methodNotAllowed405IsEnglishAndChineseWithAllowHeader() throws Exception {
        MockMvc mvc = mockMvcWithExplicitAdapter();
        this.bodyFactory.languageDuringEnvelope.set(null);
        mvc.perform(post("/api/test/get-only").header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string(HttpHeaders.ALLOW, org.hamcrest.Matchers.containsString("GET")))
                .andExpect(jsonPath("$.code").value(ErrorCodes.BAD_REQUEST))
                .andExpect(jsonPath("$.message").value("Bad request"));
        assertThat(this.bodyFactory.languageDuringEnvelope.get()).isEqualTo(RequestContext.EN);
        assertThat(rawHolder().get()).isNull();

        this.bodyFactory.languageDuringEnvelope.set(null);
        mvc.perform(post("/api/test/get-only").header(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string(HttpHeaders.ALLOW, org.hamcrest.Matchers.containsString("GET")))
                .andExpect(jsonPath("$.message").value("该接口不支持此请求方法"));
        assertThat(this.bodyFactory.languageDuringEnvelope.get()).isEqualTo(RequestContext.ZH);
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void unsupportedMediaType415IsEnglishAndChineseWithAcceptHeader() throws Exception {
        MockMvc mvc = mockMvcWithExplicitAdapter();
        this.bodyFactory.languageDuringEnvelope.set(null);
        mvc.perform(post("/api/test/json-only")
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en-US")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().exists(HttpHeaders.ACCEPT))
                .andExpect(jsonPath("$.code").value(ErrorCodes.BAD_REQUEST))
                .andExpect(jsonPath("$.message").value("Bad request"));
        assertThat(this.bodyFactory.languageDuringEnvelope.get()).isEqualTo(RequestContext.EN);
        assertThat(rawHolder().get()).isNull();

        this.bodyFactory.languageDuringEnvelope.set(null);
        mvc.perform(post("/api/test/json-only")
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "zh-CN")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().exists(HttpHeaders.ACCEPT))
                .andExpect(jsonPath("$.message").value("请求内容类型不受支持"));
        assertThat(this.bodyFactory.languageDuringEnvelope.get()).isEqualTo(RequestContext.ZH);
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void sseResponseBodylessRuleRemainsUnchangedWithLocaleContext() {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        LocaleContextHolder.setLocale(Locale.US);

        ResponseEntity<?> handled = this.handler.handleWebFamily(
                new ResponseStatusException(HttpStatus.BAD_REQUEST, "stream"),
                new MockHttpServletRequest("GET", "/api/stream"), response);

        assertThat(handled.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(handled.getBody()).isNull();
        assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void webConfigRegistersAdapterForApiPaths() {
        WebConfig web = new WebConfig();
        InterceptorRegistry registry = mock(InterceptorRegistry.class);
        InterceptorRegistration registration = mock(InterceptorRegistration.class);
        when(registry.addInterceptor(any(HandlerInterceptor.class))).thenReturn(registration);
        when(registration.addPathPatterns(any(String[].class))).thenReturn(registration);

        web.addInterceptors(registry);

        ArgumentCaptor<HandlerInterceptor> interceptor = ArgumentCaptor.forClass(HandlerInterceptor.class);
        verify(registry).addInterceptor(interceptor.capture());
        assertThat(interceptor.getValue()).isInstanceOf(RequestLocaleAdapter.class);
        verify(registration).addPathPatterns("/api/**");
    }

    private MockMvc mockMvcWithExplicitAdapter() {
        AcceptHeaderLocaleResolver localeResolver = new AcceptHeaderLocaleResolver();
        localeResolver.setDefaultLocale(Locale.SIMPLIFIED_CHINESE);
        return AiJsonMockMvc.standaloneSetup(new ProbeController())
                .setControllerAdvice(this.handler)
                .setLocaleResolver(localeResolver)
                .addInterceptors(new RequestLocaleAdapter())
                .build();
    }

    private static RecordingBodyFactory recordingBodyFactory() {
        ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
        messageSource.setBasename("messages");
        messageSource.setDefaultEncoding(StandardCharsets.UTF_8.name());
        messageSource.setFallbackToSystemLocale(false);
        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton(MessageSource.class.getName(), messageSource);
        return new RecordingBodyFactory(beanFactory.getBeanProvider(MessageSource.class));
    }

    private static List<Object> scopeHandles(HttpServletRequest request) {
        List<Object> handles = new ArrayList<>();
        for (String name : Collections.list(request.getAttributeNames())) {
            Object value = request.getAttribute(name);
            if (value instanceof RequestContextUtils.SafeCloseable) {
                handles.add(value);
            }
        }
        return handles;
    }

    @SuppressWarnings("unchecked")
    private static ThreadLocal<RequestContext> rawHolder() {
        return (ThreadLocal<RequestContext>) ReflectionTestUtils.getField(RequestContextUtils.class, "HOLDER");
    }

    private static final class RecordingBodyFactory extends ErrorBodyFactory {

        private final AtomicReference<String> languageDuringEnvelope = new AtomicReference<>();

        private RecordingBodyFactory(ObjectProvider<MessageSource> messageSource) {
            super(messageSource);
        }

        @Override
        public ApiResponse<Object> envelope(String code, String fallbackMessage, Map<String, Object> args,
                                            String language, boolean localizeByCode) {
            this.languageDuringEnvelope.set(RequestContextUtils.currentLocale());
            return super.envelope(code, fallbackMessage, args, language, localizeByCode);
        }

        @Override
        public ProblemDetail problem(String code, HttpStatus status, String fallbackMessage,
                                     Map<String, Object> args, String instance, String language, boolean localizeByCode) {
            this.languageDuringEnvelope.set(RequestContextUtils.currentLocale());
            return super.problem(code, status, fallbackMessage, args, instance, language, localizeByCode);
        }
    }

    @RestController
    static class ProbeController {

        @GetMapping("/api/test/get-only")
        String getOnly() {
            return "ok";
        }

        @PostMapping(value = "/api/test/json-only", consumes = MediaType.APPLICATION_JSON_VALUE)
        Map<String, Object> jsonOnly(@RequestBody Map<String, Object> body) {
            return body;
        }

        @GetMapping("/api/test/locale")
        Map<String, Object> locale() {
            TenantUser identity = RequestContextUtils.currentOrNull();
            return Map.of(
                    "language", RequestContextUtils.currentLocale(),
                    "tenant", identity == null ? "none" : identity.tenantId() + ":" + identity.userId());
        }
    }
}
