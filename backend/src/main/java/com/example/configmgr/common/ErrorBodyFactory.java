package com.example.configmgr.common;

import com.example.configmgr.ai.tenant.RequestContext;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 错误响应体的唯一出口：把 {@code code} + 参数 + 显式语言（{@code ZH}/{@code EN}）变成"给前端/脚本看的 message"。
 *
 * <p>
 * 中文语言保留调用方含中文的安全动态业务文案（任务号、定义编码、字段编码等标识）；
 * 英文技术异常消息不直出，改取 {@code messages_zh.properties} 的 {@code error.<CODE>}，缺键回退通用安全中文。
 * 英文优先取 {@code messages_en.properties} 的 {@code error.<CODE>}，缺键才回落调用方文案。
 * 语言只接受显式字符串参数，不读取 Holder 或 JVM 默认语言。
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
    public ApiResponse<Object> envelope(String code, String fallbackMessage, Map<String, Object> args,
                                        String language) {
        return envelope(code, fallbackMessage, args, language, true);
    }

    /**
     * 同上；{@code localizeByCode=false} 时保留调用方已本地化的独立文案。
     */
    public ApiResponse<Object> envelope(String code, String fallbackMessage, Map<String, Object> args,
                                        String language, boolean localizeByCode) {
        ApiResponse<Object> body = ApiResponse.error(code,
                message(code, fallbackMessage, language, localizeByCode));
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
    public String message(String code, String fallbackMessage, String language) {
        return message(code, fallbackMessage, language, true);
    }

    /**
     * 同上；{@code localizeByCode=false} 用于按 HTTP 状态等独立语义选择的本地化文案。
     */
    public String message(String code, String fallbackMessage, String language, boolean localizeByCode) {
        if (!localizeByCode) {
            return StringUtils.defaultString(fallbackMessage);
        }
        if (isChinese(language) && containsHan(fallbackMessage)) {
            return fallbackMessage;
        }
        String localized = lookup(KEY_PREFIX + code, language);
        if (localized != null) {
            return localized;
        }
        if (isChinese(language)) {
            return SAFE_ZH_MESSAGE;
        }
        return StringUtils.defaultString(fallbackMessage);
    }

    static boolean isChinese(String language) {
        return ObjectUtils.notEqual(RequestContext.EN, RequestContext.normalizeLanguage(language));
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
                                 Map<String, Object> args, String instance, String language) {
        return problem(code, status, fallbackMessage, args, instance, language, true);
    }

    /**
     * 同上；{@code localizeByCode=false} 时保留调用方已本地化的独立文案。
     */
    public ProblemDetail problem(String code, HttpStatus status, String fallbackMessage,
                                 Map<String, Object> args, String instance, String language,
                                 boolean localizeByCode) {
        ProblemDetail detail = ProblemDetail.forStatusAndDetail(status,
                message(code, fallbackMessage, language, localizeByCode));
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

    private String lookup(String key, String language) {
        var source = messageSource.getIfAvailable();
        if (source == null || key == null) {
            return null;
        }
        Locale queryLocale = RequestContext.EN.equals(RequestContext.normalizeLanguage(language))
                ? Locale.ENGLISH : Locale.SIMPLIFIED_CHINESE;
        return source.getMessage(key, null, null, queryLocale);
    }
}
