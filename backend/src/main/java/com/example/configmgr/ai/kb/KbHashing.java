package com.example.configmgr.ai.kb;

import org.apache.commons.lang3.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * sha256 小工具（manifest 的 {@code sha} 与增量判据共用一把尺）。
 */
public final class KbHashing {

    private KbHashing() {
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK does not provide SHA-256", e);
        }
    }

    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * manifest 正文 sha 的唯一口径：去首个 BOM，CRLF/CR 统一为 LF，再按 UTF-8 计算。
     */
    public static String sha256Text(String raw) {
        return sha256Hex(normalizeText(raw));
    }

    public static String normalizeText(String raw) {
        String text = StringUtils.defaultString(raw).replace("\r\n", "\n").replace('\r', '\n');
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        return text;
    }

}
