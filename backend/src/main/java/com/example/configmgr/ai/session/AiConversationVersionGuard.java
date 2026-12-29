package com.example.configmgr.ai.session;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.SessionExpiredException;
import com.example.configmgr.common.SessionPurgedException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 会话主版本准入判定（唯一版本事实在会话锚点 {@code conversationVersion}）。
 *
 * <p>
 * 只认受控新建入口写入的不可变整数版本；首版之前存在的无版本锚点属于 {@link VersionDecision#INVALID}，
 * 不回填、不默认 {@link #CURRENT}。只有整数且不等于 {@link #CURRENT} 的版本属于
 * {@link VersionDecision#UNSUPPORTED}。purge guard/pending 优先于版本判定；Redis 读取异常或结果不可知
 * 返回 {@link VersionDecision#UNAVAILABLE}，不得冒充旧版、缺失或过期。
 */
@Slf4j
@Component
public class AiConversationVersionGuard {

    /**
     * 当前二进制唯一支持的主版本（硬编码，不新增全局版本/发布状态机）。
     */
    public static final long CURRENT = 1L;

    public enum VersionDecision {

        CURRENT,

        UNSUPPORTED,

        INVALID,

        NOT_FOUND,

        UNAVAILABLE,

        PURGING

    }

    private final StringRedisTemplate redis;

    @Autowired
    public AiConversationVersionGuard(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 判定当前请求身份下会话锚点的版本状态（只读，不写键、不续期）。
     */
    public VersionDecision evaluate(String sessionId) {
        TenantUser identity = RequestContextUtils.require();
        return evaluate(sessionId, identity.tenantId(), identity.userId());
    }

    /**
     * 判定显式身份下会话锚点的版本状态（只读，不写键、不续期）。
     */
    public VersionDecision evaluate(String sessionId, long tenantId, long userId) {
        AiSessionService.requireValidSessionId(sessionId);
        try {
            if (isPurgeGuarded(sessionId, tenantId, userId)) {
                return VersionDecision.PURGING;
            }
            String raw = this.redis.opsForValue().get(AiSessionService.keyFor(sessionId, tenantId, userId));
            if (raw == null) {
                return VersionDecision.NOT_FOUND;
            }
            return versionOf(sessionId, raw);
        } catch (RuntimeException ex) {
            log.warn("Failed to evaluate session conversation version sessionId={}", sessionId, ex);
            return VersionDecision.UNAVAILABLE;
        }
    }

    /**
     * 直接会话读取准入（当前请求身份）：仅拒绝不可判定的 INVALID/UNAVAILABLE。
     *
     * <p>CURRENT、合法旧版 UNSUPPORTED、NOT_FOUND 与 PURGING 沿用各自既有读语义
     * （UNSUPPORTED/NOT_FOUND 只读不续期）。
     */
    public VersionDecision requireDirectReadAllowed(String sessionId) {
        TenantUser identity = RequestContextUtils.require();
        return requireDirectReadAllowed(sessionId, identity.tenantId(), identity.userId());
    }

    /**
     * 显式身份下直接会话读取准入：INVALID 抛 503 AI_CONVERSATION_VERSION_INVALID，
     * UNAVAILABLE 抛 503 AI_REDIS_UNAVAILABLE；其余状态返回判定结果。
     */
    public VersionDecision requireDirectReadAllowed(String sessionId, long tenantId, long userId) {
        VersionDecision decision = evaluate(sessionId, tenantId, userId);
        if (decision == VersionDecision.INVALID) {
            throw AiConversationVersionException.invalid(sessionId);
        }
        if (decision == VersionDecision.UNAVAILABLE) {
            throw new AiStateUnavailableException(
                    "Failed to evaluate session conversation version sessionId=" + sessionId);
        }
        return decision;
    }

    /**
     * 要求会话为 {@link VersionDecision#CURRENT}；非当前状态按既有失败口径抛出，不得继续写入。
     */
    public VersionDecision requireCurrent(String sessionId) {
        TenantUser identity = RequestContextUtils.require();
        return requireCurrent(sessionId, identity.tenantId(), identity.userId());
    }

    /**
     * 要求显式身份下会话为 {@link VersionDecision#CURRENT}；非当前状态按既有失败口径抛出。
     */
    public VersionDecision requireCurrent(String sessionId, long tenantId, long userId) {
        VersionDecision decision = evaluate(sessionId, tenantId, userId);
        switch (decision) {
            case CURRENT -> {
                return decision;
            }
            case UNSUPPORTED -> throw AiConversationVersionException.unsupported(sessionId);
            case INVALID -> throw AiConversationVersionException.invalid(sessionId);
            case UNAVAILABLE -> throw new AiStateUnavailableException(
                    "Failed to evaluate session conversation version sessionId=" + sessionId);
            case PURGING -> throw new SessionPurgedException(sessionId);
            case NOT_FOUND -> throw new SessionExpiredException(sessionId);
        }
        throw new IllegalStateException("Unhandled conversation version decision: " + decision);
    }

    private boolean isPurgeGuarded(String sessionId, long tenantId, long userId) {
        Boolean guarded = this.redis.hasKey(SessionPurgeGuard.keyFor(sessionId, tenantId, userId));
        if (guarded == null) {
            throw new IllegalStateException("Session purge guard state is unknown");
        }
        if (guarded) {
            return true;
        }
        Boolean pending = this.redis.hasKey(SessionPurgePendingStore.pendingKey(sessionId, tenantId, userId));
        if (pending == null) {
            throw new IllegalStateException("Session purge pending state is unknown");
        }
        return pending;
    }

    private VersionDecision versionOf(String sessionId, String raw) {
        JsonNode root;
        try {
            root = AiJsonUtils.OBJECT_MAPPER.readTree(raw);
        } catch (Exception ex) {
            log.warn("Failed to parse conversation version anchor sessionId={}", sessionId, ex);
            return VersionDecision.INVALID;
        }
        if (root == null || !root.isObject()) {
            return VersionDecision.INVALID;
        }
        JsonNode version = root.get("conversationVersion");
        if (version == null || version.isNull() || !version.isIntegralNumber() || !version.canConvertToLong()) {
            return VersionDecision.INVALID;
        }
        return version.longValue() == CURRENT ? VersionDecision.CURRENT : VersionDecision.UNSUPPORTED;
    }

}
