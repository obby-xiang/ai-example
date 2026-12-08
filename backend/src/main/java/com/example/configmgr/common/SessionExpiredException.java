package com.example.configmgr.common;

/**
 * 已有会话在真实口子链路上被确认已过期（{@code expectExistingSession=true} 且口子不存在）。
 *
 * <p>
 * 语义与 {@link AiStateUnavailableException} 相反：这是<b>确定</b>的过期终态，不是"状态未知"；
 * 调用方必须以 {@link ErrorCodes#SESSION_EXPIRED} 失败关闭，不得用 ensure 重建旧 sessionId。
 */
public class SessionExpiredException extends RuntimeException {

    private final String sessionId;

    public SessionExpiredException(String sessionId) {
        super("Session expired: " + sessionId);
        this.sessionId = sessionId;
    }

    public String sessionId() {
        return this.sessionId;
    }

}
