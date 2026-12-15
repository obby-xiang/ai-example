package com.example.configmgr.ai.session;

import com.example.configmgr.ai.fact.ConversationFactStore;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.common.AiStateUnavailableException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;
import java.util.Objects;

/**
 * 唯一的真实用户活动入口：只有用户可见动作显式调用 {@link #recordUserActivity}。
 *
 * <p>后台 replay/reattach/polling/SSE/心跳/sweeper 以及存储层读取不得调用本服务，也不得
 * 在读取路径隐式续期。续期复用 B1 {@link ConversationFactStore#touchActivity}
 * （24h 滑动、节流、逐键 TTL、结构化 {@link ConversationFactStore.TouchResult}）与 B4
 * {@link SessionDueIndex}，不新增第二套 TTL 计算，也不读取 turn 正文。
 *
 * <p>只有 meta 的 {@code expiresAt} 实际前移才返回 {@link ActivityOutcome#RENEWED}，并把
 * touch 返回的权威 {@code expiresAt} 前移到 due；节流窗口内或 GT 未前移返回
 * {@link ActivityOutcome#THROTTLED}，不得把未发生的续期伪装成成功。touchActivity/due
 * 失败必须 WARN 后失败关闭。
 */
@Slf4j
public final class SessionActivityService {

    private final ConversationFactStore facts;

    private final SessionDueIndex due;

    private final RedisSessionClock clock;

    private final RunStore runs;

    public SessionActivityService(ConversationFactStore facts, SessionDueIndex due,
                                  RedisSessionClock clock) {
        this(facts, due, clock, null);
    }

    public SessionActivityService(ConversationFactStore facts, SessionDueIndex due,
                                  RedisSessionClock clock, RunStore runs) {
        this.facts = Objects.requireNonNull(facts, "facts");
        this.due = Objects.requireNonNull(due, "due");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.runs = runs;
    }

    /**
     * 记录一次真实用户活动；成功返回实际结局，失败抛 {@link AiStateUnavailableException}。
     */
    public ActivityOutcome recordUserActivity(String conversationId) {
        return recordUserActivity(conversationId, this.clock.now());
    }

    public ActivityOutcome recordUserActivity(String conversationId, Instant activityAt) {
        if (StringUtils.isBlank(conversationId)) {
            throw new IllegalArgumentException("conversationId is required");
        }
        Objects.requireNonNull(activityAt, "activityAt");
        Instant now = this.clock.now();
        ConversationFactStore.OwnerAccess access;
        try {
            access = this.facts.ownerAccess(conversationId, now);
        } catch (RuntimeException ex) {
            throw fail(conversationId, "owner", ex);
        }
        ActivityOutcome refusal = refusal(access);
        if (refusal != null) {
            return refusal;
        }
        Instant effectiveActivity = activityAt.isAfter(now) ? now : activityAt;
        ConversationFactStore.TouchResult touched;
        try {
            touched = this.facts.touchActivity(conversationId, effectiveActivity, now);
        } catch (ConversationFactStore.ActivityTouchException ex) {
            releaseThrottle(conversationId, ex.throttleToken(), ex);
            throw fail(conversationId, "touch", ex);
        } catch (RuntimeException ex) {
            throw fail(conversationId, "touch", ex);
        }
        switch (touched.outcome()) {
            case NOT_FOUND -> {
                return ActivityOutcome.NOT_FOUND;
            }
            case EXPIRED -> {
                return ActivityOutcome.EXPIRED;
            }
            case PURGING -> {
                return ActivityOutcome.PURGING;
            }
            case THROTTLED -> {
                if (touched.scriptExecuted()) {
                    reconcileDue(conversationId, touched);
                    renewRunRecord(conversationId, now, touched);
                }
                return ActivityOutcome.THROTTLED;
            }
            case RENEWED -> {
                reconcileDue(conversationId, touched);
                renewRunRecord(conversationId, now, touched);
                return ActivityOutcome.RENEWED;
            }
        }
        throw fail(conversationId, "touch", new AiStateUnavailableException("unknown touch outcome"));
    }

    /**
     * 已执行脚本但 advanced=0 时也必须按权威 expiresAt 做 due 只增对账；未获取 throttle
     * （scriptExecuted=false）才直接跳过。due 失败释放 throttle 并保留原始异常。
     */
    private void reconcileDue(String conversationId, ConversationFactStore.TouchResult touched) {
        if (touched.expiresAt() == null) {
            throw fail(conversationId, "touch", new AiStateUnavailableException("authoritative expiresAt missing"));
        }
        try {
            this.due.rescheduleForward(conversationId, touched.expiresAt());
        } catch (RuntimeException ex) {
            releaseThrottle(conversationId, touched.throttleToken(), ex);
            throw fail(conversationId, "due", ex);
        }
    }

    private void releaseThrottle(String conversationId, String token, RuntimeException original) {
        if (StringUtils.isBlank(token)) {
            return;
        }
        try {
            this.facts.releaseActivityThrottle(conversationId, token);
        } catch (RuntimeException ex) {
            log.warn("user activity throttle release failed conversationId={}", conversationId, ex);
            original.addSuppressed(ex);
        }
    }

    private void renewRunRecord(String conversationId, Instant now, ConversationFactStore.TouchResult touched) {
        RunStore store = this.runs;
        if (store == null) {
            return;
        }
        try {
            store.renewActiveRunRecordForActivity(conversationId, now);
        } catch (RuntimeException ex) {
            releaseThrottle(conversationId, touched.throttleToken(), ex);
            throw fail(conversationId, "run", ex);
        }
    }

    private static ActivityOutcome refusal(ConversationFactStore.OwnerAccess access) {
        return switch (access) {
            case OWNED -> null;
            case NOT_FOUND -> ActivityOutcome.NOT_FOUND;
            case EXPIRED -> ActivityOutcome.EXPIRED;
            case PURGING -> ActivityOutcome.PURGING;
        };
    }

    private static AiStateUnavailableException fail(String conversationId, String operation,
                                                    RuntimeException cause) {
        log.warn("user activity renewal failed conversationId={} operation={}", conversationId, operation, cause);
        return new AiStateUnavailableException("user activity renewal failed conversationId="
                + conversationId + " operation=" + operation, cause);
    }

    /**
     * 活动入口的业务结局：只有 {@link #RENEWED} 表示 expiresAt 实际前移。
     */
    public enum ActivityOutcome {

        RENEWED, THROTTLED, EXPIRED, PURGING, NOT_FOUND

    }
}
