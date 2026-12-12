package com.example.configmgr.common;

import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.MessageSource;
import org.springframework.context.i18n.LocaleContext;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 错误响应体的唯一出口：把 {@code code} + 参数 + locale 变成"给前端/脚本看的 message"。
 *
 * <p>
 * 中文 locale 保留调用方含中文的安全动态业务文案（任务号、定义编码、字段编码等标识）；
 * 英文技术异常消息不直出，改取 {@code messages_zh.properties} 的 {@code error.<CODE>}，缺键回退通用安全中文。
 * 非中文 locale 优先取 {@code messages_en.properties} 的 {@code error.<CODE>}，缺键才回落调用方文案。
 * 底层异常消息只能由调用方按类型和安全白名单显式传入，工厂不做任意异常原文透出。
 *
 * <p>
 * {@code args} 为 {@code NON_NULL} 字段：不新增响应键，公开形状不变。
 */
@Component
public class ErrorBodyFactory {

    /**
     * messages 键前缀（{@code error.TASK_FINALIZED}）。
     */
    public static final String KEY_PREFIX = "error.";

    @NonNull
    private static final String SAFE_ZH_MESSAGE = "请求无法完成，请稍后重试。";

    private final ObjectProvider<MessageSource> messageSource;

    public ErrorBodyFactory(ObjectProvider<MessageSource> messageSource) {
        this.messageSource = messageSource;
    }

    /**
     * 业务信封形态（默认形态，字段形状不变）。
     */
    public ApiResponse<Object> envelope(String code, String fallbackMessage, Map<String, Object> args, Locale locale) {
        return envelope(code, fallbackMessage, args, locale, true);
    }

    /**
     * 同上；{@code localizeByCode=false} 时保留调用方已本地化的独立文案。
     */
    public ApiResponse<Object> envelope(String code, String fallbackMessage, Map<String, Object> args, Locale locale,
                                        boolean localizeByCode) {
        ApiResponse<Object> body = ApiResponse.error(code,
                message(code, fallbackMessage, locale, localizeByCode));
        if (MapUtils.isNotEmpty(args)) {
            body.setArgs(new LinkedHashMap<>(args));
        }
        return body;
    }

    /**
     * 无码异常的类型缺省码：{@code IllegalArgumentException} → ILLEGAL_ARGUMENT 等。
     */
    public static String codeOf(Throwable error, String fallbackCode) {
        if (error instanceof CodedException coded && StringUtils.isNotBlank(coded.getCode())) {
            return coded.getCode();
        }
        return fallbackCode;
    }

    /**
     * 本地化 message；中文只在调用方文案含中文时保留，非中文缺键时回落安全文案。
     *
     * <p>结构化参数由 {@link #envelope}/{@link #problem} 原样回填，不参与文案本地化。
     */
    public String message(String code, String fallbackMessage, Locale locale) {
        return message(code, fallbackMessage, locale, true);
    }

    /**
     * 同上；{@code localizeByCode=false} 用于按 HTTP 状态等独立语义选择的本地化文案。
     */
    public String message(String code, String fallbackMessage, Locale locale, boolean localizeByCode) {
        if (!localizeByCode) {
            return StringUtils.defaultString(fallbackMessage);
        }
        if (isChinese(locale) && containsHan(fallbackMessage)) {
            return fallbackMessage;
        }
        String localized = lookup(KEY_PREFIX + code, locale);
        if (localized != null) {
            return localized;
        }
        if (isChinese(locale)) {
            return SAFE_ZH_MESSAGE;
        }
        return StringUtils.defaultString(fallbackMessage);
    }

    static boolean isChinese(Locale locale) {
        return locale == null || Strings.CI.equals("zh", locale.getLanguage());
    }

    private static boolean containsHan(String text) {
        return text != null && text.codePoints()
                .anyMatch(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
    }

    /**
     * RFC 9457 形态（仅在请求 {@code Accept} 含 {@code application/problem+json} 时使用）。
     *
     * <p>默认形态不变：{@code spring.mvc.problemdetails.enabled} 保持不设，Spring 内建异常的
     * 响应体仍是信封（开了会把 404/405 整体换形，直接打红 E2E 的形态断言）。
     */
    public ProblemDetail problem(String code, HttpStatus status, String fallbackMessage,
                                 Map<String, Object> args, String instance, Locale locale) {
        return problem(code, status, fallbackMessage, args, instance, locale, true);
    }

    /**
     * 同上；{@code localizeByCode=false} 时保留调用方已本地化的独立文案。
     */
    public ProblemDetail problem(String code, HttpStatus status, String fallbackMessage,
                                 Map<String, Object> args, String instance, Locale locale, boolean localizeByCode) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status,
                message(code, fallbackMessage, locale, localizeByCode));
        detail.setType(URI.create("urn:cfg:error:" + code));
        // 码级文案没有 .title 键：标题固定用稳定码，不再做必然落空的查找。
        detail.setTitle(code);
        if (instance != null) {
            detail.setInstance(URI.create(instance));
        }
        detail.setProperty("code", code);
        if (MapUtils.isNotEmpty(args)) {
            detail.setProperty("args", new LinkedHashMap<>(args));
        }
        return detail;
    }

    private String lookup(String key, Locale locale) {
        var source = messageSource.getIfAvailable();
        if (source == null || key == null) {
            return null;
        }
        return source.getMessage(key, null, null, locale);
    }

    /**
     * 当前请求 locale（无上下文时硬编码 zh-CN，不回落 JVM 默认 —— CI 是 en-US 机）。
     *
     * <p>与 {@code GlobalExceptionHandler} 的拒绝出口同一取值口径：单一源放在这里，
     * 直接构造 controller 的调用（无 locale 上下文）也得到中文安全动态文案。
     */
    public static Locale requestLocale() {
        LocaleContext context = LocaleContextHolder.getLocaleContext();
        Locale locale = context == null ? null : context.getLocale();
        return ObjectUtils.getIfNull(locale, Locale.SIMPLIFIED_CHINESE);
    }
}
