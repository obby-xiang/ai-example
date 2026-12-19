package com.example.configmgr.common;

import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.testutil.AiJsonMockMvc;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.i18n.AcceptHeaderLocaleResolver;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 国际化最终验收 §10 缺口 A：standalone MockMvc 显式注册 {@link RequestLocaleAdapter}，
 * 通过真实 {@link SseEmitter} 与 {@link org.springframework.test.web.servlet.request.MockMvcRequestBuilders#asyncDispatch}
 * 覆盖 SSE 正常完成、容器超时/错误回调、控制器异常与跨线程 dispatch 的完整语言上下文生命周期。
 */
class RequestLocaleSseAsyncLifecycleTest {

    private static final TenantUser OUTER_IDENTITY = new TenantUser(9L, 909L);

    private static final TenantUser COMPLETE_THREAD_IDENTITY = new TenantUser(701L, 71L);

    private static final TenantUser DISPATCH_THREAD_IDENTITY = new TenantUser(702L, 72L);

    @AfterEach
    void resetContexts() {
        LocaleContextHolder.resetLocaleContext();
        rawHolder().remove();
    }

    @Test
    void normalSseInitialAndAsyncDispatchOnDifferentThreadsRestoreContextsWithoutResidualHandle() throws Exception {
        Harness harness = new Harness();
        MockMvc mvc = harness.buildMvc();
        AtomicReference<Observation> completeCaller = new AtomicReference<>();

        try (RequestContextUtils.SafeCloseable outer =
                     RequestContextUtils.useContext(OUTER_IDENTITY, RequestContext.ZH)) {
            MvcResult initial = mvc.perform(get("/api/test/sse").header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
                    .andExpect(request().asyncStarted())
                    .andReturn();

            assertThat(harness.controller.seen.get()).isNotNull();
            assertThat(harness.controller.seen.get().thread()).isEqualTo(Thread.currentThread().getName());
            assertThat(harness.controller.seen.get().language()).isEqualTo(RequestContext.EN);
            assertThat(harness.controller.seen.get().identity()).isEqualTo(OUTER_IDENTITY);
            assertThat(harness.controller.seen.get().handles()).hasSize(1);

            assertThat(harness.probe.preSeen).hasSize(1);
            assertThat(harness.probe.preSeen.getFirst().thread()).isEqualTo(Thread.currentThread().getName());
            assertThat(harness.probe.preSeen.getFirst().language()).isEqualTo(RequestContext.EN);
            assertThat(harness.probe.preSeen.getFirst().identity()).isEqualTo(OUTER_IDENTITY);
            assertThat(harness.probe.preSeen.getFirst().handles()).hasSize(1);
            Object initialHandle = harness.probe.preSeen.getFirst().handles().getFirst();

            assertThat(harness.probe.afterSeen).as("异步开始后不触发 afterCompletion").isEmpty();
            assertThat(scopeHandles(initial.getRequest())).as("初始 dispatch 结束时句柄已移除").isEmpty();
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(OUTER_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(OUTER_IDENTITY, RequestContext.ZH));

            SseEmitter emitter = harness.controller.emitter.get();
            assertThat(emitter).isNotNull();
            Thread completer = new Thread(() -> {
                rawHolder().remove();
                LocaleContextHolder.resetLocaleContext();
                try (RequestContextUtils.SafeCloseable preloaded =
                             RequestContextUtils.useContext(COMPLETE_THREAD_IDENTITY, RequestContext.EN)) {
                    emitter.complete();
                    completeCaller.set(new Observation(Thread.currentThread().getName(),
                            RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull(), List.of()));
                }
                catch (Throwable ex) {
                    harness.failures.add(ex);
                }
            }, "sse-complete-thread");
            completer.start();
            completer.join(5_000L);
            assertThat(completer.isAlive()).isFalse();

            assertThat(harness.failures).as("完成线程不得触发跨线程关闭").isEmpty();
            assertThat(harness.controller.completionSeen.get()).isNull();
            assertThat(completeCaller.get().language()).isEqualTo(RequestContext.EN);
            assertThat(completeCaller.get().identity()).isEqualTo(COMPLETE_THREAD_IDENTITY);

            AtomicReference<Observation> threadAfter = new AtomicReference<>();
            AtomicReference<RequestContext> rawAfterClose = new AtomicReference<>();
            Thread dispatcher = new Thread(() -> {
                rawHolder().remove();
                LocaleContextHolder.resetLocaleContext();
                try (RequestContextUtils.SafeCloseable preloaded =
                             RequestContextUtils.useContext(DISPATCH_THREAD_IDENTITY, RequestContext.ZH)) {
                    mvc.perform(asyncDispatch(initial))
                            .andExpect(status().isOk());
                    threadAfter.set(new Observation(Thread.currentThread().getName(),
                            RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull(), List.of()));
                }
                catch (Throwable ex) {
                    harness.failures.add(ex);
                }
                finally {
                    rawAfterClose.set(rawHolder().get());
                }
            }, "sse-async-dispatch-thread");
            dispatcher.start();
            dispatcher.join(5_000L);
            assertThat(dispatcher.isAlive()).isFalse();

            assertThat(harness.failures).isEmpty();
            assertThat(scopeHandles(initial.getRequest())).as("async dispatch 完成后句柄已移除").isEmpty();
            assertThat(initial.getResponse().getContentAsString()).contains("ping");
            assertThat(harness.probe.preSeen).hasSize(2);
            Observation dispatchPre = harness.probe.preSeen.get(1);
            assertThat(dispatchPre.thread()).isEqualTo("sse-async-dispatch-thread");
            assertThat(dispatchPre.language()).as("async dispatch 重新从请求语言解析 EN").isEqualTo(RequestContext.EN);
            assertThat(dispatchPre.identity()).as("async dispatch 保留该线程原有身份").isEqualTo(DISPATCH_THREAD_IDENTITY);
            assertThat(dispatchPre.handles()).hasSize(1);
            assertThat(dispatchPre.handles().getFirst()).as("async dispatch 必须新建句柄，不复用已关闭旧句柄")
                    .isNotSameAs(initialHandle);
            assertThat(harness.probe.afterSeen).hasSize(1);
            assertThat(harness.probe.afterSeen.getFirst().thread()).isEqualTo("sse-async-dispatch-thread");
            assertThat(harness.probe.afterSeen.getFirst().handles()).hasSize(1);

            assertThat(threadAfter.get().language()).as("async dispatch 结束后恢复该线程进入前语言 ZH")
                    .isEqualTo(RequestContext.ZH);
            assertThat(threadAfter.get().identity()).isEqualTo(DISPATCH_THREAD_IDENTITY);
            assertThat(rawAfterClose.get()).as("dispatch 线程关闭预置作用域后无原始上下文残留").isNull();

            Observation completion = harness.controller.completionSeen.get();
            assertThat(completion).isNotNull();
            assertThat(completion.thread()).isEqualTo("sse-async-dispatch-thread");
            assertThat(completion.language()).isEqualTo(RequestContext.ZH);
            assertThat(completion.identity()).isEqualTo(DISPATCH_THREAD_IDENTITY);
            assertThat(completion.thread()).isNotEqualTo(harness.controller.seen.get().thread());
            assertThat(harness.controller.timeoutSeen.get()).isNull();
            assertThat(harness.controller.errorSeen.get()).isNull();
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(OUTER_IDENTITY, RequestContext.ZH));
        }
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void timeoutCallbackRunsOnContainerThreadAndAsyncDispatchRestoresContextsWithBodylessSseRule() throws Exception {
        Harness harness = new Harness();
        MockMvc mvc = harness.buildMvc();
        AtomicReference<Observation> timeoutThreadAfter = new AtomicReference<>();

        try (RequestContextUtils.SafeCloseable outer =
                     RequestContextUtils.useContext(OUTER_IDENTITY, RequestContext.ZH)) {
            MvcResult initial = mvc.perform(get("/api/test/sse").header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            assertThat(scopeHandles(initial.getRequest())).isEmpty();
            byte[] initialBody = initial.getResponse().getContentAsByteArray();
            assertThat(new String(initialBody, StandardCharsets.UTF_8)).contains("event:ping");

            MockHttpServletRequest request = (MockHttpServletRequest) initial.getRequest();
            MockHttpServletResponse response = (MockHttpServletResponse) initial.getResponse();
            Thread containerThread = new Thread(() -> {
                rawHolder().remove();
                LocaleContextHolder.resetLocaleContext();
                try (RequestContextUtils.SafeCloseable preloaded =
                             RequestContextUtils.useContext(COMPLETE_THREAD_IDENTITY, RequestContext.EN)) {
                    fireAsyncListener(request, response, call -> {
                        try {
                            call.listener().onTimeout(new AsyncEvent(call.context(), request, response));
                        }
                        catch (Exception ex) {
                            harness.failures.add(ex);
                        }
                    });
                    timeoutThreadAfter.set(new Observation(Thread.currentThread().getName(),
                            RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull(), List.of()));
                }
                catch (Throwable ex) {
                    harness.failures.add(ex);
                }
            }, "sse-container-timeout-thread");
            containerThread.start();
            containerThread.join(5_000L);
            assertThat(containerThread.isAlive()).isFalse();

            assertThat(harness.failures).isEmpty();
            assertThat(harness.controller.timeoutSeen.get()).isNotNull();
            assertThat(harness.controller.timeoutSeen.get().thread()).isEqualTo("sse-container-timeout-thread");
            assertThat(harness.controller.timeoutSeen.get().language()).as("超时回调线程保持自身预置上下文")
                    .isEqualTo(RequestContext.EN);
            assertThat(harness.controller.timeoutSeen.get().identity()).isEqualTo(COMPLETE_THREAD_IDENTITY);
            assertThat(timeoutThreadAfter.get().language()).isEqualTo(RequestContext.EN);
            assertThat(timeoutThreadAfter.get().identity()).isEqualTo(COMPLETE_THREAD_IDENTITY);
            assertThat(scopeHandles(initial.getRequest())).isEmpty();

            AtomicReference<RequestContext> rawAfterClose = new AtomicReference<>();
            Thread dispatcher = new Thread(() -> {
                rawHolder().remove();
                LocaleContextHolder.resetLocaleContext();
                try (RequestContextUtils.SafeCloseable preloaded =
                             RequestContextUtils.useContext(DISPATCH_THREAD_IDENTITY, RequestContext.ZH)) {
                    mvc.perform(asyncDispatch(initial));
                }
                catch (Throwable ex) {
                    harness.failures.add(ex);
                }
                finally {
                    rawAfterClose.set(rawHolder().get());
                }
            }, "sse-timeout-async-dispatch-thread");
            dispatcher.start();
            dispatcher.join(5_000L);
            assertThat(dispatcher.isAlive()).isFalse();

            assertThat(harness.failures).isEmpty();
            assertThat(initial.getResponse().getContentAsByteArray())
                    .as("SSE 超时后不得追加 JSON 错误体（保持初始 SSE 帧原样）").isEqualTo(initialBody);
            assertThat(initial.getResponse().getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
            assertThat(scopeHandles(initial.getRequest())).isEmpty();
            assertThat(harness.probe.preSeen).hasSize(2);
            assertThat(harness.probe.preSeen.get(1).language()).isEqualTo(RequestContext.EN);
            assertThat(harness.probe.afterSeen).hasSize(1);
            assertThat(rawAfterClose.get()).isNull();
            Observation completion = harness.controller.completionSeen.get();
            assertThat(completion).isNotNull();
            assertThat(completion.thread()).isEqualTo("sse-timeout-async-dispatch-thread");
            assertThat(completion.language()).isEqualTo(RequestContext.ZH);
            assertThat(completion.identity()).isEqualTo(DISPATCH_THREAD_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(OUTER_IDENTITY, RequestContext.ZH));
        }
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void errorCallbackRunsOnContainerThreadAndAsyncDispatchRestoresContextsWithBodylessSseRule() throws Exception {
        Harness harness = new Harness();
        MockMvc mvc = harness.buildMvc();
        AtomicReference<Observation> errorThreadAfter = new AtomicReference<>();

        try (RequestContextUtils.SafeCloseable outer =
                     RequestContextUtils.useContext(OUTER_IDENTITY, RequestContext.ZH)) {
            MvcResult initial = mvc.perform(get("/api/test/sse").header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            assertThat(scopeHandles(initial.getRequest())).isEmpty();
            byte[] initialBody = initial.getResponse().getContentAsByteArray();
            assertThat(new String(initialBody, StandardCharsets.UTF_8)).contains("event:ping");

            MockHttpServletRequest request = (MockHttpServletRequest) initial.getRequest();
            MockHttpServletResponse response = (MockHttpServletResponse) initial.getResponse();
            java.io.IOException failure = new java.io.IOException("container stream error");
            Thread containerThread = new Thread(() -> {
                rawHolder().remove();
                LocaleContextHolder.resetLocaleContext();
                try (RequestContextUtils.SafeCloseable preloaded =
                             RequestContextUtils.useContext(COMPLETE_THREAD_IDENTITY, RequestContext.EN)) {
                    fireAsyncListener(request, response, call -> {
                        try {
                            call.listener().onError(new AsyncEvent(call.context(), request, response, failure));
                        }
                        catch (Exception ex) {
                            harness.failures.add(ex);
                        }
                    });
                    errorThreadAfter.set(new Observation(Thread.currentThread().getName(),
                            RequestContextUtils.currentLocale(), RequestContextUtils.currentOrNull(), List.of()));
                }
                catch (Throwable ex) {
                    harness.failures.add(ex);
                }
            }, "sse-container-error-thread");
            containerThread.start();
            containerThread.join(5_000L);
            assertThat(containerThread.isAlive()).isFalse();

            assertThat(harness.failures).isEmpty();
            assertThat(harness.controller.errorSeen.get()).isNotNull();
            assertThat(harness.controller.errorSeen.get().thread()).isEqualTo("sse-container-error-thread");
            assertThat(harness.controller.errorSeen.get().language()).isEqualTo(RequestContext.EN);
            assertThat(harness.controller.errorSeen.get().identity()).isEqualTo(COMPLETE_THREAD_IDENTITY);
            assertThat(errorThreadAfter.get().language()).isEqualTo(RequestContext.EN);
            assertThat(errorThreadAfter.get().identity()).isEqualTo(COMPLETE_THREAD_IDENTITY);
            assertThat(scopeHandles(initial.getRequest())).isEmpty();

            AtomicReference<RequestContext> rawAfterClose = new AtomicReference<>();
            Thread dispatcher = new Thread(() -> {
                rawHolder().remove();
                LocaleContextHolder.resetLocaleContext();
                try (RequestContextUtils.SafeCloseable preloaded =
                             RequestContextUtils.useContext(DISPATCH_THREAD_IDENTITY, RequestContext.ZH)) {
                    mvc.perform(asyncDispatch(initial));
                }
                catch (Throwable ex) {
                    harness.failures.add(ex);
                }
                finally {
                    rawAfterClose.set(rawHolder().get());
                }
            }, "sse-error-async-dispatch-thread");
            dispatcher.start();
            dispatcher.join(5_000L);
            assertThat(dispatcher.isAlive()).isFalse();

            assertThat(harness.failures).isEmpty();
            assertThat(initial.getResponse().getContentAsByteArray())
                    .as("SSE 错误回调后不得追加 JSON 错误体（保持初始 SSE 帧原样）").isEqualTo(initialBody);
            assertThat(initial.getResponse().getContentType()).startsWith(MediaType.TEXT_EVENT_STREAM_VALUE);
            assertThat(scopeHandles(initial.getRequest())).isEmpty();
            assertThat(harness.probe.preSeen).hasSize(2);
            assertThat(harness.probe.preSeen.get(1).language()).isEqualTo(RequestContext.EN);
            assertThat(harness.probe.afterSeen).hasSize(1);
            assertThat(rawAfterClose.get()).isNull();
            Observation completion = harness.controller.completionSeen.get();
            assertThat(completion).isNotNull();
            assertThat(completion.thread()).isEqualTo("sse-error-async-dispatch-thread");
            assertThat(completion.language()).isEqualTo(RequestContext.ZH);
            assertThat(completion.identity()).isEqualTo(DISPATCH_THREAD_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(OUTER_IDENTITY, RequestContext.ZH));
        }
        assertThat(rawHolder().get()).isNull();
    }

    @Test
    void controllerExceptionPathsKeepBodylessSseRuleAndLocalizedJsonWhileRestoringContexts() throws Exception {
        Harness harness = new Harness();
        MockMvc mvc = harness.buildMvc();

        try (RequestContextUtils.SafeCloseable outer =
                     RequestContextUtils.useContext(OUTER_IDENTITY, RequestContext.ZH)) {
            MvcResult streamingFailure = mvc.perform(get("/api/test/sse-controller-error")
                            .header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
                    .andExpect(status().isInternalServerError())
                    .andReturn();
            assertThat(streamingFailure.getResponse().getContentAsByteArray())
                    .as("控制器在 SSE 流上抛异常仍保持无体规则").isEmpty();
            assertThat(scopeHandles(streamingFailure.getRequest())).isEmpty();
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(OUTER_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(OUTER_IDENTITY, RequestContext.ZH));

            MvcResult jsonFailure = mvc.perform(get("/api/test/controller-error")
                            .header(HttpHeaders.ACCEPT_LANGUAGE, "en-US"))
                    .andExpect(status().isBadRequest())
                    .andReturn();
            assertThat(jsonFailure.getResponse().getContentAsString())
                    .contains("The request could not be completed");
            assertThat(scopeHandles(jsonFailure.getRequest())).isEmpty();
            assertThat(RequestContextUtils.currentLocale()).isEqualTo(RequestContext.ZH);
            assertThat(RequestContextUtils.currentOrNull()).isEqualTo(OUTER_IDENTITY);
            assertThat(rawHolder().get()).isEqualTo(new RequestContext(OUTER_IDENTITY, RequestContext.ZH));
        }
        assertThat(rawHolder().get()).isNull();
    }

    private static void fireAsyncListener(MockHttpServletRequest request, MockHttpServletResponse response,
                                          AsyncListenerEvent consumer) {
        MockAsyncContext asyncContext = (MockAsyncContext) request.getAsyncContext();
        assertThat(asyncContext).isNotNull();
        for (AsyncListener listener : new ArrayList<>(asyncContext.getListeners())) {
            consumer.accept(new ListenerCall(asyncContext, listener));
        }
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

    private static final class Harness {

        private final ProbeController controller = new ProbeController();

        private final ProbeInterceptor probe = new ProbeInterceptor();

        private final List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

        private MockMvc buildMvc() {
            AcceptHeaderLocaleResolver localeResolver = new AcceptHeaderLocaleResolver();
            localeResolver.setDefaultLocale(Locale.SIMPLIFIED_CHINESE);
            ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
            messageSource.setBasename("messages");
            messageSource.setDefaultEncoding(StandardCharsets.UTF_8.name());
            messageSource.setFallbackToSystemLocale(false);
            DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
            beanFactory.registerSingleton(MessageSource.class.getName(), messageSource);
            ErrorBodyFactory bodyFactory = new ErrorBodyFactory(
                    beanFactory.getBeanProvider(MessageSource.class));
            GlobalExceptionHandler handler = new GlobalExceptionHandler(bodyFactory);
            return AiJsonMockMvc.standaloneSetup(this.controller)
                    .setControllerAdvice(handler)
                    .setLocaleResolver(localeResolver)
                    .addInterceptors(new RequestLocaleAdapter(), this.probe)
                    .build();
        }
    }

    private static final class ProbeInterceptor implements HandlerInterceptor {

        private final List<Observation> preSeen = Collections.synchronizedList(new ArrayList<>());

        private final List<Observation> afterSeen = Collections.synchronizedList(new ArrayList<>());

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            this.preSeen.add(observe(request));
            return true;
        }

        @Override
        public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                    Exception ex) {
            this.afterSeen.add(observe(request));
        }

        private static Observation observe(HttpServletRequest request) {
            return new Observation(Thread.currentThread().getName(), RequestContextUtils.currentLocale(),
                    RequestContextUtils.currentOrNull(), scopeHandles(request));
        }
    }

    private record Observation(String thread, String language, TenantUser identity, List<Object> handles) {
    }

    private interface AsyncListenerEvent {

        void accept(ListenerCall event);
    }

    private record ListenerCall(MockAsyncContext context, AsyncListener listener) {
    }

    @RestController
    static class ProbeController {

        private final AtomicReference<SseEmitter> emitter = new AtomicReference<>();

        private final AtomicReference<Observation> seen = new AtomicReference<>();

        private final AtomicReference<Observation> completionSeen = new AtomicReference<>();

        private final AtomicReference<Observation> timeoutSeen = new AtomicReference<>();

        private final AtomicReference<Observation> errorSeen = new AtomicReference<>();

        @GetMapping(value = "/api/test/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter sse(HttpServletRequest request) {
            this.seen.set(new Observation(Thread.currentThread().getName(), RequestContextUtils.currentLocale(),
                    RequestContextUtils.currentOrNull(), scopeHandles(request)));
            SseEmitter out = new SseEmitter(-1L);
            out.onCompletion(() -> this.completionSeen.set(observe()));
            out.onTimeout(() -> this.timeoutSeen.set(observe()));
            out.onError(ex -> this.errorSeen.set(observe()));
            try {
                out.send(SseEmitter.event().name("ping").data("ok"));
            }
            catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
            this.emitter.set(out);
            return out;
        }

        @GetMapping(value = "/api/test/sse-controller-error", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        void sseControllerError(HttpServletResponse response) {
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "boom");
        }

        @GetMapping("/api/test/controller-error")
        void controllerError() {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "boom");
        }

        private static Observation observe() {
            return new Observation(Thread.currentThread().getName(), RequestContextUtils.currentLocale(),
                    RequestContextUtils.currentOrNull(), List.of());
        }
    }
}
