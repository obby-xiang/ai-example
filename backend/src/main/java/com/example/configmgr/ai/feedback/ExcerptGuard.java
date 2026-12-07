package com.example.configmgr.ai.feedback;

import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 高置信凭据判定：命中时由调用方决定整条替换文本，本类只回答"是否敏感"。
 *
 * <p>当前消费者：{@code AiController} 的反馈归档（{@code excerpt} 命中后存 {@code [已隐去]}）
 * 与 {@code ResilientChatService} 的日志正文脱敏（命中后整段隐去、只留原文字符数）。本类不产出
 * 掩码文本、不记规则 id、不写台账。
 *
 * <p>规则字面量按 {@code scripts/githooks/scan-lib.sh} 的"扫描器不自报"纪律拼接构造。
 */
public final class ExcerptGuard {

    /**
     * 私钥块最多匹配的正文长度（防一条假头吞掉整篇）。
     */
    private static final int PRIVATE_KEY_BODY_MAX = 8192;

    private static final String P_SK = "s" + "k-";
    private static final String P_AKIA = "AK" + "IA";
    private static final String P_PEM_HEAD = "-----BEGIN ";
    private static final String P_PEM_FOOT = "-----END ";
    private static final String P_PEM_KEY = "PRIVATE KEY-----";
    private static final String P_BEARER = "B" + "earer";
    private static final String PEM_ALGO = "[A-Z0-9 ]{0,32}";

    private static final List<Pattern> PATTERNS = List.of(
            // 私钥块整段
            Pattern.compile(P_PEM_HEAD + PEM_ALGO + P_PEM_KEY + "[\\s\\S]{1," + PRIVATE_KEY_BODY_MAX + "}?"
                    + P_PEM_FOOT + PEM_ALGO + P_PEM_KEY),
            // 裸头（截断/未闭合的私钥同样是私钥本体）
            Pattern.compile(P_PEM_HEAD + PEM_ALGO + P_PEM_KEY),
            Pattern.compile("(?<![A-Za-z0-9])" + P_SK + "[A-Za-z0-9_\\-]{20,}"),
            Pattern.compile("(?<![A-Za-z0-9])" + P_AKIA + "[0-9A-Z]{16}(?![0-9A-Z])"),
            Pattern.compile("(?i)\\b" + P_BEARER + "\\s+[A-Za-z0-9\\-._~+/]{24,}=*"),
            // Oracle thin：jdbc:oracle:thin:user/pass@host
            Pattern.compile("(?i)\\bjdbc:[a-z0-9]+:([a-z0-9]+:)?[A-Za-z0-9_.\\-]{1,64}[:/][^\\s@/]{1,128}@"),
            Pattern.compile("(?i)\\bjdbc:[a-z0-9]+://[^\\s/:@]{1,64}:[^\\s/@]{1,128}@"),
            Pattern.compile("(?i)\\b(?:password|passwd|pwd)\\s*=\\s*(?![<{$\\[])[^\\s&;,\"']{8,}"),
            Pattern.compile("(?i)\\b[a-z][a-z0-9+.\\-]{1,20}://[^\\s/:@]{1,64}:[^\\s/@]{1,128}@"));

    private ExcerptGuard() {
    }

    /**
     * 摘录里是否出现高置信凭据（{@code null}/空串 = 不敏感）。
     *
     * <p>裸私钥头也算：截断的私钥同样是私钥本体。
     */
    public static boolean isSensitive(String text) {
        if (StringUtils.isBlank(text)) {
            return false;
        }
        for (Pattern pattern : PATTERNS) {
            if (pattern.matcher(text).find()) {
                return true;
            }
        }
        return false;
    }

}
