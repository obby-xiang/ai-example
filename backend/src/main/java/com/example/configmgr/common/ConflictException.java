package com.example.configmgr.common;

import org.springframework.lang.NonNull;

import java.util.Objects;

/**
 * 业务冲突（HTTP 409）。带一个机器可读的 {@code code}（如 {@code JOB_ALREADY_FINAL}），
 * 供前端按码分支处理。
 */
public class ConflictException extends RuntimeException {

    private final String code;

    public ConflictException(@NonNull String code, @NonNull String message) {
        super(message);
        this.code = Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(message, "message must not be null");
    }

    public ConflictException(@NonNull String code, @NonNull String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(message, "message must not be null");
    }

    public String getCode() {
        return code;
    }
}
