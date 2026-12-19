package com.example.configmgr.ai.tenant;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;

/**
 * 一次运行的不可变上下文：身份（允许显式缺失）与语言（仅 {@code ZH}/{@code EN}，默认 {@code ZH}）。
 *
 * <p>
 * {@code identity == null} 表示<b>显式无身份</b>；{@code language} 始终非空，只保存 {@code ZH}/{@code EN}。
 * 语言归一集中在此：{@code zh*} → {@code ZH}，{@code en*} → {@code EN}，缺失、空白、畸形、不支持、
 * {@code q=0} 或未知值一律回落 {@code ZH}，不读取 JVM 默认语言。
 */
@Slf4j
public record RequestContext(TenantUser identity, String language) {

    /**
     * 中文（默认语言）。
     */
    public static final String ZH = "ZH";

    /**
     * 英文。
     */
    public static final String EN = "EN";

    /**
     * 默认语言：{@code ZH}。
     */
    public static final String DEFAULT_LANGUAGE = ZH;

    public RequestContext {
        language = normalizeLanguage(language);
    }

    /**
     * 归一语言值：{@code en*} → {@code EN}；{@code zh*} 及其它缺失/空白/畸形/不支持/{@code q=0}/未知值 → {@code ZH}。
     */
    public static String normalizeLanguage(String language) {
        String value = StringUtils.trimToEmpty(language);
        if (StringUtils.isEmpty(value)) {
            return ZH;
        }
        String tag = StringUtils.trimToEmpty(StringUtils.substringBefore(value, ";"));
        if (hasZeroQuality(StringUtils.substringAfter(value, ";"))) {
            return ZH;
        }
        return Strings.CI.startsWith(tag, "en") ? EN : ZH;
    }

    private static boolean hasZeroQuality(String parameters) {
        if (StringUtils.isEmpty(parameters)) {
            return false;
        }
        for (String part : StringUtils.split(parameters, ';')) {
            String parameter = StringUtils.trimToEmpty(part);
            if (Strings.CI.startsWith(parameter, "q=")) {
                String quality = StringUtils.trimToEmpty(StringUtils.substringAfter(parameter, "="));
                try {
                    double q = Double.parseDouble(quality);
                    return !Double.isFinite(q) || q <= 0.0 || q > 1.0;
                } catch (NumberFormatException ex) {
                    log.warn("Invalid language quality parameter; falling back to ZH", ex);
                    return true;
                }
            }
        }
        return false;
    }

}
