package com.example.configmgr.ai.session;

import com.example.configmgr.common.ErrorCodes;
import org.springframework.http.HttpStatus;

import java.util.Objects;

/**
 * 会话主版本不允许继续写入或状态无法确认。
 *
 * <p>409 + {@code AI_CONVERSATION_VERSION_UNSUPPORTED}：合法非当前整数版本；
 * 503 + {@code AI_CONVERSATION_VERSION_INVALID}：锚点存在但版本缺失、非整数或不可解析。
 */
public class AiConversationVersionException extends RuntimeException {

    private final String code;

    private final HttpStatus httpStatus;

    public AiConversationVersionException(String code, HttpStatus httpStatus, String message) {
        this(code, httpStatus, message, null);
    }

    public AiConversationVersionException(String code, HttpStatus httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.httpStatus = httpStatus;
    }

    public static AiConversationVersionException unsupported(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return new AiConversationVersionException(ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED,
                HttpStatus.CONFLICT, "此对话版本已停止，请新建对话。");
    }

    public static AiConversationVersionException invalid(String sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        return new AiConversationVersionException(ErrorCodes.AI_CONVERSATION_VERSION_INVALID,
                HttpStatus.SERVICE_UNAVAILABLE, "对话会话状态无法确认，请稍后重试。");
    }

    public String getCode() {
        return this.code;
    }

    public HttpStatus httpStatus() {
        return this.httpStatus;
    }

}
