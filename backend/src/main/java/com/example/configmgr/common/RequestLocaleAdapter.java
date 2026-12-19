package com.example.configmgr.common;

import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.lang.Nullable;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

/**
 * HTTP 语言适配器：把 MVC 已解析的 {@link LocaleContextHolder} 语言映射到项目运行上下文。
 *
 * <p>每次 dispatch 建立并持有独立作用域句柄；普通请求在 {@link #afterCompletion} 恢复，
 * 异步 SSE 在 {@link #afterConcurrentHandlingStarted} 于创建线程关闭并移除本次句柄，
 * 后续 async dispatch 的 {@code preHandle} 重新创建新句柄，不复用已关闭句柄。
 */
public class RequestLocaleAdapter implements AsyncHandlerInterceptor {

    private static final String SCOPE_ATTRIBUTE = RequestLocaleAdapter.class.getName() + ".localeContext";

    static RequestContextUtils.SafeCloseable openLocaleContext() {
        String language = RequestContext.normalizeLanguage(LocaleContextHolder.getLocale().toLanguageTag());
        return RequestContextUtils.useContext(RequestContextUtils.currentOrNull(), language);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        RequestContextUtils.SafeCloseable scope = openLocaleContext();
        request.setAttribute(SCOPE_ATTRIBUTE, scope);
        return true;
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response, Object handler) {
        closeAndRemove(request);
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                @Nullable Exception ex) {
        closeAndRemove(request);
    }

    private static void closeAndRemove(HttpServletRequest request) {
        if (request == null) {
            return;
        }
        Object scope = request.getAttribute(SCOPE_ATTRIBUTE);
        if (!(scope instanceof RequestContextUtils.SafeCloseable closeable)) {
            return;
        }
        request.removeAttribute(SCOPE_ATTRIBUTE);
        closeable.close();
    }
}
