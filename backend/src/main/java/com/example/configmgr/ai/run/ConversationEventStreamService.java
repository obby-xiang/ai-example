package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.observe.AiTrace;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.AiStateUnavailableException;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 会话级事件 SSE 投递：建立连接时先按 cursor 连续回放，再通过有界调度 replay 对账续流。
 *
 * <p>没有现成会话级 wake 时使用共享单线程调度器做低频对账兜底；每连接最多一个调度任务，
 * 关闭/超时/错误或终帧投出后立即取消任务并移除会话，不新增无界线程，不做拓扑分支。
 */
@Slf4j
public class ConversationEventStreamService {

    public static final long DEFAULT_RECONCILE_INTERVAL_MILLIS = 1_000L;

    public static final long DEFAULT_KEEPALIVE_INTERVAL_MILLIS = 15_000L;

    /**
     * 空闲保活：无 eventSeq 的 heartbeat 帧，前端解码为 ignored，不推进 cursor、不入业务。
     */
    static final String KEEPALIVE_PAYLOAD = "{\"kind\":\"heartbeat\"}";

    private static final int DEFAULT_LIMIT = 100;

    private static final int MAX_LIMIT = 500;

    private static final int MAX_REPLAY_PAGES_PER_TICK = 10;

    private final ConversationEventStore events;

    private final ScheduledExecutorService scheduler;

    private final long reconcileIntervalMillis;

    private final long keepaliveIntervalMillis;

    private final AtomicLong sessionSequence = new AtomicLong();

    private final Map<Long, StreamSession> sessions = new ConcurrentHashMap<>();

    public ConversationEventStreamService(ConversationEventStore events, ScheduledExecutorService scheduler) {
        this(events, scheduler, DEFAULT_RECONCILE_INTERVAL_MILLIS, DEFAULT_KEEPALIVE_INTERVAL_MILLIS);
    }

    public ConversationEventStreamService(ConversationEventStore events, ScheduledExecutorService scheduler,
                                          long reconcileIntervalMillis) {
        this(events, scheduler, reconcileIntervalMillis, DEFAULT_KEEPALIVE_INTERVAL_MILLIS);
    }

    public ConversationEventStreamService(ConversationEventStore events, ScheduledExecutorService scheduler,
                                          long reconcileIntervalMillis, long keepaliveIntervalMillis) {
        this.events = Objects.requireNonNull(events, "events");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.reconcileIntervalMillis = Math.max(1L, reconcileIntervalMillis);
        this.keepaliveIntervalMillis = Math.max(1L, keepaliveIntervalMillis);
    }

    /**
     * 建立会话事件 SSE：第一帧由调度任务投递初始回放页，随后按游标连续追赶并转入实时续流。
     */
    public SseEmitter open(String conversationId, TenantUser identity, long cursor, int limit,
                           Long expectedVersion, String expectedRunId, ReplayPage initialPage) {
        long id = this.sessionSequence.incrementAndGet();
        SseEmitter emitter = new SseEmitter(-1L);
        StreamSession session = new StreamSession(id, conversationId, identity, cursor, normalizeLimit(limit),
                expectedVersion, expectedRunId, initialPage, emitter);
        this.sessions.put(id, session);
        emitter.onCompletion(() -> release(session));
        emitter.onTimeout(() -> release(session));
        emitter.onError(ex -> release(session));
        schedule(session, 0L);
        return emitter;
    }

    /**
     * 当前活跃会话流数量（测试/观测用）。
     */
    public int activeSessionCount() {
        return this.sessions.size();
    }

    private static int normalizeLimit(int limit) {
        return limit < 1 ? DEFAULT_LIMIT : Math.min(MAX_LIMIT, limit);
    }

    private void schedule(StreamSession session, long delayMillis) {
        synchronized (session) {
            if (session.closed) {
                return;
            }
            try {
                session.future = this.scheduler.schedule(AiTrace.wrap(() -> runTick(session)),
                        delayMillis, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException ex) {
                log.warn("conversation stream schedule rejected conversationId={} (stream closed)",
                        session.conversationId, ex);
                closeSession(session, ex);
            }
        }
    }

    private void runTick(StreamSession session) {
        if (session.closed) {
            return;
        }
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(session.identity)) {
            if (!deliverAvailable(session)) {
                return;
            }
            if (!sendKeepaliveIfDue(session)) {
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("conversation stream tick failed conversationId={}", session.conversationId, ex);
            closeWithError(session, ex);
            return;
        }
        schedule(session, Math.min(this.reconcileIntervalMillis, this.keepaliveIntervalMillis));
    }

    private boolean sendKeepaliveIfDue(StreamSession session) {
        if (session.closed) {
            return false;
        }
        long now = System.nanoTime();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(now - session.lastWriteNanos);
        if (elapsedMillis < this.keepaliveIntervalMillis) {
            return true;
        }
        try {
            session.emitter.send(KEEPALIVE_PAYLOAD);
        } catch (Exception ex) {
            log.warn("conversation stream keepalive failed conversationId={} (client disconnected)",
                    session.conversationId, ex);
            closeSession(session, ex);
            return false;
        }
        session.lastWriteNanos = now;
        return true;
    }

    private boolean deliverAvailable(StreamSession session) {
        ReplayPage page = session.pendingPage;
        session.pendingPage = null;
        int pages = 0;
        while (true) {
            if (page == null) {
                page = readNextPage(session);
                if (page == null) {
                    return false;
                }
            }
            if (!sendPage(session, page)) {
                return false;
            }
            pages++;
            boolean caughtUp = page.events().isEmpty() || session.cursor >= page.highSeq();
            if (caughtUp || pages >= MAX_REPLAY_PAGES_PER_TICK) {
                return !session.closed;
            }
            page = null;
        }
    }

    private ReplayPage readNextPage(StreamSession session) {
        ReplayPage page;
        try {
            page = this.events.replay(session.conversationId, session.cursor, session.limit,
                    session.expectedVersion, session.expectedRunId);
        } catch (RuntimeException ex) {
            log.warn("conversation stream replay failed conversationId={} cursor={} (stream closed)",
                    session.conversationId, session.cursor, ex);
            closeWithError(session, ex);
            return null;
        }
        if (page == null) {
            log.warn("conversation stream replay returned null conversationId={} (stream closed)",
                    session.conversationId);
            closeSession(session, new AiStateUnavailableException("conversation replay returned null"));
            return null;
        }
        return page;
    }

    private boolean sendPage(StreamSession session, ReplayPage page) {
        if (page.status() == ReplayPage.ReplayStatus.VERSION_MISMATCH
                || page.status() == ReplayPage.ReplayStatus.RUN_SWITCH) {
            closeForReplayMismatch(session, page);
            return false;
        }
        if (page.status() != ReplayPage.ReplayStatus.OK) {
            log.warn("conversation stream replay interrupted conversationId={} status={} (stream closed)",
                    session.conversationId, page.status());
            closeSession(session, new AiStateUnavailableException(
                    "conversation stream replay status " + page.status()));
            return false;
        }
        for (ConversationDelta delta : page.events()) {
            if (!sendDelta(session, delta)) {
                return false;
            }
            if (isTerminalDelta(delta) && isCurrentRunTerminal(session, delta, page)) {
                closeSession(session, null);
                return false;
            }
        }
        return true;
    }

    private void closeForReplayMismatch(StreamSession session, ReplayPage page) {
        ConversationEventStore.ConversationHead head = requireHead(session);
        if (isExpectedRunTerminal(session, page, head)) {
            log.info("conversation stream expected run terminal conversationId={} status={}",
                    session.conversationId, page.status());
        } else {
            log.info("conversation stream resnapshot required conversationId={} status={}",
                    session.conversationId, page.status());
        }
        closeSession(session, null);
    }

    private static boolean isExpectedRunTerminal(StreamSession session, ReplayPage page,
                                                 ConversationEventStore.ConversationHead head) {
        return StringUtils.isNotBlank(session.expectedRunId)
                && StringUtils.isBlank(head.activeRunId())
                && Objects.equals("IDLE", head.runStatus())
                && session.cursor >= page.highSeq();
    }

    private boolean isCurrentRunTerminal(StreamSession session, ConversationDelta delta, ReplayPage page) {
        if (delta.eventSeq() != page.highSeq()) {
            return false;
        }
        if (session.expectedVersion != null && delta.version() != session.expectedVersion) {
            return false;
        }
        if (StringUtils.isNotBlank(session.expectedRunId)
                && !Objects.equals(session.expectedRunId, delta.runId())) {
            return false;
        }
        ConversationEventStore.ConversationHead head = requireHead(session);
        if (delta.version() != head.version()) {
            return false;
        }
        return StringUtils.isBlank(head.activeRunId()) || Objects.equals(head.activeRunId(), delta.runId());
    }

    private ConversationEventStore.ConversationHead requireHead(StreamSession session) {
        ConversationEventStore.ConversationHead head;
        try {
            head = this.events.head(session.conversationId);
        } catch (RuntimeException ex) {
            throw new AiStateUnavailableException("conversation head read failed conversationId="
                    + session.conversationId, ex);
        }
        if (head == null) {
            throw new AiStateUnavailableException("conversation head unavailable conversationId="
                    + session.conversationId);
        }
        return head;
    }

    private boolean sendDelta(StreamSession session, ConversationDelta delta) {
        if (session.closed) {
            return false;
        }
        if (delta.eventSeq() != session.cursor + 1L) {
            log.warn("conversation stream sequence mismatch conversationId={} expected={} actual={}",
                    session.conversationId, session.cursor + 1L, delta.eventSeq());
            closeWithError(session, new IllegalStateException("conversation event sequence mismatch expected="
                    + (session.cursor + 1L) + " actual=" + delta.eventSeq()));
            return false;
        }
        String payload;
        try {
            payload = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(delta);
        } catch (JsonProcessingException ex) {
            log.warn("conversation stream delta serialization failed conversationId={} eventSeq={}",
                    session.conversationId, delta.eventSeq(), ex);
            closeWithError(session, new AiStateUnavailableException("conversation delta serialization failed", ex));
            return false;
        }
        try {
            session.emitter.send(payload);
        } catch (Exception ex) {
            log.warn("conversation stream write failed conversationId={} eventSeq={} (client disconnected)",
                    session.conversationId, delta.eventSeq(), ex);
            closeSession(session, ex);
            return false;
        }
        session.cursor = delta.eventSeq();
        session.lastWriteNanos = System.nanoTime();
        return true;
    }

    private static boolean isTerminalDelta(ConversationDelta delta) {
        if (Objects.equals("terminal", delta.kind()) || Objects.equals("done", delta.kind())) {
            return true;
        }
        Object terminal = delta.payload().get("terminal");
        return terminal instanceof Boolean flag && BooleanUtils.isTrue(flag);
    }

    private void closeWithError(StreamSession session, Throwable error) {
        closeSession(session, error);
    }

    private void closeSession(StreamSession session, Throwable error) {
        ScheduledFuture<?> future;
        synchronized (session) {
            if (session.closed) {
                return;
            }
            session.closed = true;
            future = session.future;
            session.future = null;
        }
        if (future != null) {
            future.cancel(false);
        }
        this.sessions.remove(session.id, session);
        try {
            if (error != null) {
                session.emitter.completeWithError(error);
            } else {
                session.emitter.complete();
            }
        } catch (RuntimeException ex) {
            log.warn("conversation stream close failed conversationId={}", session.conversationId, ex);
        }
    }

    private void release(StreamSession session) {
        ScheduledFuture<?> future;
        synchronized (session) {
            if (session.closed) {
                return;
            }
            session.closed = true;
            future = session.future;
            session.future = null;
        }
        if (future != null) {
            future.cancel(false);
        }
        this.sessions.remove(session.id, session);
    }

    private static final class StreamSession {

        private final long id;

        private final String conversationId;

        private final TenantUser identity;

        private final int limit;

        private final Long expectedVersion;

        private final String expectedRunId;

        private final SseEmitter emitter;

        private long cursor;

        private ReplayPage pendingPage;

        private ScheduledFuture<?> future;

        private long lastWriteNanos;

        private volatile boolean closed;

        private StreamSession(long id, String conversationId, TenantUser identity, long cursor, int limit,
                              Long expectedVersion, String expectedRunId, ReplayPage initialPage,
                              SseEmitter emitter) {
            this.id = id;
            this.conversationId = conversationId;
            this.identity = identity;
            this.cursor = cursor;
            this.limit = limit;
            this.expectedVersion = expectedVersion;
            this.expectedRunId = expectedRunId;
            this.pendingPage = initialPage;
            this.emitter = emitter;
            this.lastWriteNanos = System.nanoTime();
        }
    }
}
