package com.example.configmgr.common;

/**
 * 已有会话在真实口子链路上被确认已处于销毁（purge）状态。
 *
 * <p>
 * 与 {@link SessionExpiredException} 区分：这是确定的销毁终态，必须以
 * {@link ErrorCodes#SESSION_PURGED} 失败关闭，而不是"过期"；调用方不得重建旧会话。
 */
public class SessionPurgedException extends RuntimeException {

    private final String sessionId;

    public SessionPurgedException(String sessionId) {
        super("Session purged: " + sessionId);
        this.sessionId = sessionId;
    }

    public String sessionId() {
        return this.sessionId;
    }

}
