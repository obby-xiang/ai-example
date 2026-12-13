package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.common.GraphemeText;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.math.BigInteger;
import java.util.Map;

/**
 * 会话内的业务产物引用信封（B5b）：{@code artifactId/version/sha256/name/mime/size/summary/preview}。
 *
 * <h2>字段口径</h2>
 * <ul>
 * <li>{@code artifactId}：业务 {@code TaskFile.id} 的不透明字符串，必填；</li>
 * <li>{@code version}：业务行版本，必填且 {@code > 0}；</li>
 * <li>{@code sha256}：内容指纹，仅此一个名字；缺失表示不可验证，非空必须是 64 位小写十六进制；</li>
 * <li>{@code name}/{@code mime}/{@code summary}：必填；{@code size} 为真实字节数（{@code >= 0}）；</li>
 * <li>{@code preview}：可选，按 {@link GraphemeText} 截断到 {@link #PREVIEW_MAX_CHARS}。</li>
 * </ul>
 * 信封禁止正文、URL、存储路径、token 与 {@code toolCallId}：调用方配对使用
 * {@code ToolResultView.toolCallId} / {@code artifact_ref.partId}，不复制进引用。
 */
@Slf4j
public record ArtifactRef(@JsonProperty("artifactId") String artifactId,
                          @JsonProperty("version") long version,
                          @JsonProperty("sha256") String sha256,
                          @JsonProperty("name") String name,
                          @JsonProperty("mime") String mime,
                          @JsonProperty("size") long size,
                          @JsonProperty("summary") String summary,
                          @JsonProperty("preview") String preview) {

    /**
     * 预览字符上限（UTF-16 下标，截断按字素边界）。
     */
    public static final int PREVIEW_MAX_CHARS = 2048;

    private static final int SHA256_HEX_LENGTH = 64;

    private static final String POINTER_ID = "artifactId";

    private static final String POINTER_VERSION = "version";

    /**
     * 指针 payload 的只读 reader：在协议 Map 口径上要求整个输入没有尾随 token。
     */
    private static final ObjectReader POINTER_READER = ProtocolJson.MAP_READER
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public ArtifactRef {
        if (StringUtils.isBlank(artifactId)) {
            throw new IllegalArgumentException("artifactId is required");
        }
        if (version <= 0L) {
            throw new IllegalArgumentException("version must be positive");
        }
        if (StringUtils.isBlank(name)) {
            throw new IllegalArgumentException("name is required");
        }
        if (StringUtils.isBlank(mime)) {
            throw new IllegalArgumentException("mime is required");
        }
        if (size < 0L) {
            throw new IllegalArgumentException("size must not be negative");
        }
        if (StringUtils.isBlank(summary)) {
            throw new IllegalArgumentException("summary is required");
        }
        sha256 = normalizeSha256(sha256);
        preview = normalizePreview(preview);
    }

    /**
     * sha256 是否可用于内容校验；缺失/空白表示不可验证。
     */
    @JsonIgnore
    public boolean isVerifiable() {
        return this.sha256 != null;
    }

    /**
     * artifactRefs HASH 的 field：{@code artifactId:version}，只构造、不反向解析。
     */
    public String storageField() {
        return storageField(this.artifactId, this.version);
    }

    public static String storageField(String artifactId, long version) {
        if (StringUtils.isBlank(artifactId)) {
            throw new IllegalArgumentException("artifactId is required");
        }
        if (version <= 0L) {
            throw new IllegalArgumentException("version must be positive");
        }
        return artifactId + ":" + version;
    }

    /**
     * 从 {@code artifact_ref} part 的指针 payload（只允许 {@code {artifactId,version}}）推导存储 field。
     *
     * @throws IllegalArgumentException payload 不是指针、含额外字段或版本非法
     */
    public static String pointerField(String payload) {
        if (StringUtils.isBlank(payload)) {
            throw new IllegalArgumentException("artifact_ref payload is required");
        }
        Map<String, Object> pointer;
        try {
            pointer = POINTER_READER.readValue(payload);
        } catch (JsonProcessingException ex) {
            log.warn("artifact_ref payload is not a JSON object", ex);
            throw new IllegalArgumentException("artifact_ref payload must be a JSON object", ex);
        }
        if (pointer == null || pointer.size() != 2
                || !pointer.containsKey(POINTER_ID) || !pointer.containsKey(POINTER_VERSION)) {
            throw new IllegalArgumentException(
                    "artifact_ref payload must contain only artifactId and version");
        }
        Object artifactId = pointer.get(POINTER_ID);
        if (!(artifactId instanceof String text) || StringUtils.isBlank(text)) {
            throw new IllegalArgumentException("artifact_ref artifactId must be a non-blank string");
        }
        return storageField(text, positiveIntegralVersion(pointer.get(POINTER_VERSION)));
    }

    private static long positiveIntegralVersion(Object value) {
        if (!(value instanceof Byte || value instanceof Short || value instanceof Integer
                || value instanceof Long || value instanceof BigInteger)) {
            throw new IllegalArgumentException("artifact_ref version must be a positive integer");
        }
        long version;
        if (value instanceof BigInteger big) {
            if (big.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0
                    || big.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                throw new IllegalArgumentException("artifact_ref version is out of long range");
            }
            version = big.longValue();
        } else {
            version = ((Number) value).longValue();
        }
        if (version <= 0L) {
            throw new IllegalArgumentException("artifact_ref version must be positive");
        }
        return version;
    }

    private static String normalizeSha256(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        if (value.length() != SHA256_HEX_LENGTH) {
            throw new IllegalArgumentException("sha256 must be 64 lowercase hex characters");
        }
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            boolean lowercaseHex = (current >= '0' && current <= '9')
                    || (current >= 'a' && current <= 'f');
            if (!lowercaseHex) {
                throw new IllegalArgumentException("sha256 must be 64 lowercase hex characters");
            }
        }
        return value;
    }

    private static String normalizePreview(String value) {
        if (StringUtils.isBlank(value)) {
            return null;
        }
        if (value.length() <= PREVIEW_MAX_CHARS) {
            return value;
        }
        int boundary = GraphemeText.precedingBoundary(value, PREVIEW_MAX_CHARS);
        return value.substring(0, boundary);
    }

}
