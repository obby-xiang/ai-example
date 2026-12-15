package com.example.configmgr.common;

import org.springframework.lang.NonNull;

import java.util.Objects;

/**
 * 业务对象不存在（HTTP 404）。默认携带机器可读码 {@value #DEFAULT_CODE}；
 * 需要更细的码时用两参构造（AI 工具执行路径据此把"未找到"如实交给统一信封，而不是吞成字符串）。
 */
public class ResourceNotFoundException extends RuntimeException {

    /**
     * 未指定具体码时的默认码（前后端与工具信封共用）。
     */
    public static final String DEFAULT_CODE = ErrorCodes.RESOURCE_NOT_FOUND;

    private final String code;

    public ResourceNotFoundException(String message) {
        this(DEFAULT_CODE, message);
    }

    public ResourceNotFoundException(@NonNull String code, @NonNull String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(message, "message must not be null");
    }

    public ResourceNotFoundException(@NonNull String code, @NonNull String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(message, "message must not be null");
    }

    public static ResourceNotFoundException of(String entity, Object id) {
        return new ResourceNotFoundException(entity + " not found: " + id);
    }

    public static ResourceNotFoundException of(String entity, Object id, Throwable cause) {
        return new ResourceNotFoundException(DEFAULT_CODE, entity + " not found: " + id, cause);
    }

    public String getCode() {
        return code;
    }
}
