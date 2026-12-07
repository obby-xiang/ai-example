package com.example.configmgr.common;

import lombok.NonNull;

/**
 * 业务冲突（HTTP 409）。带一个机器可读的 {@code code}（如 {@code JOB_ALREADY_FINAL}），
 * 供前端按码分支处理。
 */
public class ConflictException extends RuntimeException {

    private final String code;

    public ConflictException(@NonNull String code, @NonNull String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
