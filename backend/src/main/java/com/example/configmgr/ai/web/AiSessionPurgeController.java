package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.RedisAvailability;
import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.ConversationPurgeService;
import com.example.configmgr.ai.session.RedisSessionClock;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ErrorCodes;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 会话销毁端点（{@code DELETE /api/ai/session/{sessionId}}）。
 *
 * <p>显式 DELETE 与到期 sweeper 共用 {@link ConversationPurgeService}。入口先按当前用户身份
 * 做 meta-only owner 校验，再以记录身份执行系统 purge；跨租户/跨用户同一 sessionId 互不可见。
 *
 * <h2>HTTP 契约</h2>
 * <ul>
 * <li><b>幂等 200</b>：会话不存在、重复删除都返回 200；{@code complete=true}；</li>
 * <li><b>活跃 run 延后/失败可重试</b>：200 + {@code complete=false} + {@code phase}/{@code errors}；</li>
 * <li><b>状态不可确认</b>：503 {@code AI_REDIS_UNAVAILABLE}，不冒充成功；</li>
 * <li>响应是裸对象，保留 {@code clientCleanup} 供前端删除浏览器镜像/草稿。</li>
 * </ul>
 *
 * <p>本端点不删除浏览器 {@code sessionStorage}；{@code clientCleanup} 只回报精确键。
 * {@code identity} 是本次请求的身份快照。
 */
@RestController
@RequestMapping("/api/ai")
public class AiSessionPurgeController {

    private static final Logger log = LoggerFactory.getLogger(AiSessionPurgeController.class);

    private static final String CLIENT_MIRROR_PREFIX = "ai-mirror:";

    private static final String CLIENT_DRAFT_PREFIX = "cm.ai.form.draft.";

    private final ConversationPurgeService purgeService;

    private final ConversationFactStore facts;

    private final RedisAvailability redisAvailability;

    private final RedisSessionClock clock;

    public AiSessionPurgeController(ConversationPurgeService purgeService, ConversationFactStore facts,
                                    RedisAvailability redisAvailability, RedisSessionClock clock) {
        this.purgeService = purgeService;
        this.facts = facts;
        this.redisAvailability = redisAvailability;
        this.clock = clock;
    }

    /**
     * 会话销毁：{@code DELETE /session/{sid}}。
     */
    @DeleteMapping("/session/{sessionId}")
    public ResponseEntity<Map<String, Object>> purge(@PathVariable String sessionId) {
        if (!AiSessionService.isValidSessionId(sessionId)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(errorBody("BAD_REQUEST", "sessionId 必须是正十进制 Long 字符串"));
        }
        if (!this.redisAvailability.isAvailable()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(redisUnavailable());
        }
        TenantUser identity = RequestContextUtils.currentOrNull();
        if (identity == null) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(errorBody(ErrorCodes.TENANT_IDENTITY_REQUIRED,
                            "缺少租户/用户身份上下文，会话销毁不可跨身份执行"));
        }
        return purgeAsOwner(sessionId, identity);
    }

    private ResponseEntity<Map<String, Object>> purgeAsOwner(String sessionId, TenantUser identity) {
        ConversationFactStore.OwnerAccess access;
        try {
            access = this.facts.ownerAccess(sessionId, this.clock.now());
        } catch (IllegalArgumentException ex) {
            log.warn("session purge rejected sessionId={}", sessionId, ex);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(errorBody("BAD_REQUEST", "会话销毁请求无效，请检查请求后重试"));
        } catch (RuntimeException ex) {
            log.warn("session purge owner check failed sessionId={}", sessionId, ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(redisUnavailable());
        }
        if (access == ConversationFactStore.OwnerAccess.NOT_FOUND) {
            return ResponseEntity.ok(idempotentBody(sessionId, identity));
        }
        ConversationFactStore.PurgeTarget target;
        try {
            target = this.facts.purgeTargetForSystem(sessionId, null);
        } catch (RuntimeException ex) {
            log.warn("session purge target read failed sessionId={}", sessionId, ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(redisUnavailable());
        }
        if (!target.isFound()) {
            if (target.status() == ConversationFactStore.PurgeTarget.Status.ABSENT) {
                return ResponseEntity.ok(idempotentBody(sessionId, identity));
            }
            log.warn("session purge target unknown sessionId={}", sessionId);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(redisUnavailable());
        }
        if (!owns(target, identity)) {
            return ResponseEntity.ok(idempotentBody(sessionId, identity));
        }
        return executePurge(sessionId, identity, target);
    }

    private ResponseEntity<Map<String, Object>> executePurge(String sessionId, TenantUser identity,
                                                             ConversationFactStore.PurgeTarget target) {
        ConversationPurgeService.PurgeOutcome outcome;
        try {
            outcome = this.purgeService.purge(sessionId,
                    new TenantUser(target.tenantId(), target.userId()),
                    target.epoch(), target.expiresAt(), true);
        } catch (IllegalArgumentException ex) {
            log.warn("session purge rejected sessionId={}", sessionId, ex);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(errorBody("BAD_REQUEST", "会话销毁请求无效，请检查请求后重试"));
        } catch (RuntimeException ex) {
            log.warn("session purge failed sessionId={}", sessionId, ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(redisUnavailable());
        }
        Map<String, Object> body = outcomeBody(sessionId, identity, outcome);
        log.info("session purge endpoint sessionId={} complete={} status={} phase={} errors={}",
                sessionId, body.get("complete"), outcome.status(), outcome.phase(),
                outcome.errors().size());
        return ResponseEntity.ok(body);
    }

    private static boolean owns(ConversationFactStore.PurgeTarget target, TenantUser identity) {
        return target.tenantId() == identity.tenantId() && target.userId() == identity.userId();
    }

    private Map<String, Object> idempotentBody(String sessionId, TenantUser identity) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("complete", true);
        body.put("found", false);
        body.put("phase", "ABSENT");
        body.put("deletedKeys", 0);
        body.put("inProgress", false);
        body.put("deferred", List.of());
        body.put("errors", List.of());
        body.put("clientCleanup", clientCleanup(sessionId, identity));
        body.put("identity", identityBody(identity));
        return body;
    }

    private Map<String, Object> outcomeBody(String sessionId, TenantUser identity,
                                            ConversationPurgeService.PurgeOutcome outcome) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", sessionId);
        body.put("complete", outcome.status() == ConversationPurgeService.PurgeOutcome.Status.COMPLETED);
        body.put("found", true);
        body.put("phase", outcome.phase());
        body.put("deletedKeys", outcome.deletedKeys());
        body.put("inProgress", outcome.status() == ConversationPurgeService.PurgeOutcome.Status.IN_PROGRESS);
        body.put("deferred", List.of());
        body.put("errors", outcome.errors());
        body.put("clientCleanup", clientCleanup(sessionId, identity));
        body.put("identity", identityBody(identity));
        return body;
    }

    private static Map<String, Object> identityBody(TenantUser identity) {
        return Map.of("tenantId", identity.tenantId(), "userId", identity.userId());
    }

    private static Map<String, Object> clientCleanup(String sessionId, TenantUser identity) {
        String segment = TenantKeyScope.segmentOf(identity);
        String draftPrefix = CLIENT_DRAFT_PREFIX
                + StringUtils.left(segment, StringUtils.length(segment) - 1) + ".";
        return Map.of("mirrorKey", CLIENT_MIRROR_PREFIX + segment + sessionId,
                "draftPrefix", draftPrefix, "draftToolCallIds", List.of());
    }

    private static Map<String, Object> errorBody(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        return body;
    }

    private Map<String, Object> redisUnavailable() {
        Map<String, Object> body = errorBody(RedisAvailability.code(),
                Objects.toString(this.redisAvailability.reason(), "Redis 不可用"));
        body.put("redis", this.redisAvailability.describeForResponse());
        return body;
    }

}
