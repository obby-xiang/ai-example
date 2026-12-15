package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.history.TranscriptEntry;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.resultview.ResultView;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.tool.ToolResultUserText;
import com.example.configmgr.ai.tool.TruncationContract;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.jackson.JsonValues;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单轮对话的 SSE 帧写出器（会话事件内核接线版）。
 *
 * <p>业务帧统一映射为会话事件并经 {@link ConversationEventStore#append} 归档；实时 /chat 订阅者
 * 仍接收与既有协议一致的帧体。消息/part 事件带完整 {@code messageId/partId/open/closed/replay}，
 * 其余事件不带这些字段。终帧由 {@link TerminalCommit} 统一提交终态事件，本类只负责实时交付。
 */
@Slf4j
public class SseChatEmitter {

    public static final String HEARTBEAT_TYPE = "heartbeat";

    private static final AtomicLong EVICTED_TOTAL = new AtomicLong();

    public static long evictedTotal() {
        return EVICTED_TOTAL.get();
    }

    private final String runId;

    private final String conversationId;

    private final Object identityLock = new Object();

    private volatile String assistantMessageId;

    private final Map<String, ToolCallIdentity> toolCallIdentities = new ConcurrentHashMap<>();

    private final Set<String> toolHostedMessages = ConcurrentHashMap.newKeySet();

    private boolean identityResolved;

    private String identityTurnId;

    private int maxMessageSeq;

    private volatile String textSegmentMessageId;

    private volatile String reasoningSegmentMessageId;

    private final RunStore store;

    private final ConversationEventStore events;

    private final ConversationSnapshotProjector projector;

    private final ToolResultLimiter resultLimiter;

    private final Object emitLock = new Object();

    private final List<Subscription> subscribers = new CopyOnWriteArrayList<>();

    private final AtomicLong localSeq = new AtomicLong();

    private final AtomicLong heartbeatSeq = new AtomicLong();

    private final AtomicLong eventSequence = new AtomicLong();

    private final AtomicLong lastSeq = new AtomicLong();

    private final AtomicLong driveStartSeq = new AtomicLong();

    private final AtomicLong lastTerminalSeq = new AtomicLong();

    private final AtomicBoolean textSegmentStarted = new AtomicBoolean();

    private final AtomicBoolean reasoningSegmentStarted = new AtomicBoolean();

    private final AtomicBoolean terminalFrameSeen = new AtomicBoolean();

    private final AtomicBoolean terminating = new AtomicBoolean();

    private final AtomicBoolean driveTerminalSeen = new AtomicBoolean();

    private final AtomicLong reasoningChars = new AtomicLong();

    private final StringBuilder pendingReasoning = new StringBuilder();

    private final StringBuilder assistantText = new StringBuilder();

    private final Set<String> toolStarts = ConcurrentHashMap.newKeySet();

    private final Set<String> toolResults = ConcurrentHashMap.newKeySet();

    private boolean archiveStateRecovered;

    private boolean archiveFailurePending;

    private volatile long confirmedVersion;

    private Map<String, Object> terminalFrameContent;

    private volatile Runnable recycleHook;

    public SseChatEmitter(String runId, RunStore store, ConversationEventStore events,
                          ConversationSnapshotProjector projector, ToolResultLimiter resultLimiter) {
        this.runId = runId;
        this.conversationId = RunIds.conversationIdOf(runId);
        this.store = store;
        this.events = events;
        this.projector = projector;
        this.resultLimiter = resultLimiter;
        restoreArchivedState();
    }

    private boolean isArchiveConfigured() {
        return this.events != null && this.projector != null && this.store != null;
    }

    private void restoreArchivedState() {
        synchronized (this.emitLock) {
            if (this.archiveStateRecovered || !isArchiveConfigured()) {
                return;
            }
            TenantUser current = RequestContextUtils.currentOrNull();
            if (current == null) {
                return;
            }
            try (RunIdentityScope.Scope ignored = RunIdentityScope.open(current.tenantId(), current.userId())) {
                ConversationViewSnapshot snapshot = this.projector.project(this.conversationId);
                List<ConversationDelta> archived = this.events.activeRunEvents(this.conversationId, this.runId, 500);
                restoreSequence(snapshot, archived);
                restoreIdentity(snapshot, archived);
                restoreMessage(snapshot);
                this.archiveStateRecovered = true;
            } catch (AiStateUnavailableException | DataAccessResourceFailureException | QueryTimeoutException ex) {
                log.warn("SSE archive state recovery unavailable runId={}", this.runId, ex);
            } catch (RuntimeException ex) {
                log.warn("SSE archive state recovery failed runId={}", this.runId, ex);
                throw ex;
            }
        }
    }

    private void restoreSequence(ConversationViewSnapshot snapshot, List<ConversationDelta> archived) {
        this.localSeq.set(snapshot.coveredSeq());
        this.lastSeq.set(snapshot.coveredSeq());
        this.eventSequence.set(CollectionUtils.size(archived));
        if (snapshot.version() > 0L) {
            this.confirmedVersion = Math.max(this.confirmedVersion, snapshot.version());
        }
    }

    private void restoreIdentity(ConversationViewSnapshot snapshot, List<ConversationDelta> archived) {
        synchronized (this.identityLock) {
            String turnId = resolveTurnId();
            this.identityTurnId = turnId;
            int maxSeq = 0;
            String streamingId = null;
            int streamingSeq = -1;
            if (snapshot != null) {
                for (ConversationViewSnapshot.ViewMessage message : snapshot.messages()) {
                    int seq = messageSeqOf(turnId, message.messageId());
                    maxSeq = Math.max(maxSeq, seq);
                    if (isStreamingAssistantMessage(turnId, message) && seq >= streamingSeq) {
                        streamingId = message.messageId();
                        streamingSeq = seq;
                    }
                    registerToolIdentitiesFromSnapshotMessage(message, turnId);
                }
            }
            for (ConversationDelta delta : archived) {
                maxSeq = Math.max(maxSeq, messageSeqOf(turnId, delta.messageId()));
                registerToolIdentityFromDelta(delta, turnId);
            }
            this.maxMessageSeq = Math.max(this.maxMessageSeq, maxSeq);
            if (StringUtils.isNotBlank(streamingId)) {
                this.assistantMessageId = streamingId;
            } else {
                this.assistantMessageId = allocateNextMessageIdLocked();
            }
            this.identityResolved = true;
        }
    }

    private void registerToolIdentityFromDelta(ConversationDelta delta, String turnId) {
        Object rawId = delta.payload() == null ? null : delta.payload().get("toolCallId");
        if (!(rawId instanceof String toolCallId) || StringUtils.isBlank(toolCallId)) {
            return;
        }
        if (StringUtils.isBlank(delta.partId())) {
            return;
        }
        String host = assistantHostOf(delta.partId(), delta.messageId(), turnId);
        if (StringUtils.isBlank(host)) {
            return;
        }
        this.toolHostedMessages.add(host);
        this.toolCallIdentities.putIfAbsent(toolCallId, new ToolCallIdentity(host, delta.partId()));
        this.maxMessageSeq = Math.max(this.maxMessageSeq, messageSeqOf(turnId, host));
    }

    private void registerToolIdentitiesFromSnapshotMessage(ConversationViewSnapshot.ViewMessage message,
                                                           String turnId) {
        for (ConversationViewSnapshot.ViewPart part : message.parts()) {
            if (!isToolViewKind(part.kind())) {
                continue;
            }
            Map<String, Object> payload = parsePayload(part.payload());
            String toolCallId = payloadString(payload, "toolCallId");
            if (StringUtils.isBlank(toolCallId)) {
                toolCallId = payloadString(payload, "id");
            }
            if (StringUtils.isBlank(toolCallId)) {
                continue;
            }
            String host = assistantHostOf(part.partId(), message.messageId(), turnId);
            if (StringUtils.isBlank(host)) {
                continue;
            }
            this.toolHostedMessages.add(host);
            this.toolCallIdentities.putIfAbsent(toolCallId, new ToolCallIdentity(host, part.partId()));
            this.maxMessageSeq = Math.max(this.maxMessageSeq, messageSeqOf(turnId, host));
        }
    }

    private static boolean isStreamingAssistantMessage(String turnId, ConversationViewSnapshot.ViewMessage message) {
        return Strings.CI.equals("assistant", StringUtils.defaultString(message.role()))
                && Strings.CI.equals("streaming", StringUtils.defaultString(message.status()))
                && messageSeqOf(turnId, message.messageId()) > 0;
    }

    private static boolean isToolViewKind(String kind) {
        return Strings.CI.contains(StringUtils.defaultString(kind), "tool");
    }

    private static String assistantHostOf(String partId, String messageId, String turnId) {
        if (Strings.CS.contains(StringUtils.defaultString(partId), ":tool:")) {
            String host = StringUtils.substringBefore(partId, ":tool:");
            if (messageSeqOf(turnId, host) > 0) {
                return host;
            }
        }
        if (StringUtils.isNotBlank(messageId)) {
            String host = Strings.CS.removeEnd(messageId, ":r");
            if (messageSeqOf(turnId, host) > 0) {
                return host;
            }
        }
        return null;
    }

    private static Map<String, Object> parsePayload(String raw) {
        String candidate = StringUtils.trimToNull(raw);
        if (candidate == null || !Strings.CS.startsWith(candidate, "{")) {
            return Map.of();
        }
        try {
            return ProtocolJson.MAP_READER.readValue(candidate);
        } catch (JsonProcessingException ex) {
            log.warn("invalid snapshot tool payload JSON chars={}", StringUtils.length(candidate), ex);
            return Map.of();
        }
    }

    private static String payloadString(Map<String, Object> payload, String key) {
        Object value = payload.get(key);
        return value instanceof String text ? text : null;
    }

    private static int messageSeqOf(String turnId, String messageId) {
        String prefix = StringUtils.join(turnId, ":m");
        if (messageId == null || !Strings.CS.startsWith(messageId, prefix)) {
            return 0;
        }
        String suffix = StringUtils.substringAfter(messageId, prefix);
        suffix = StringUtils.substringBefore(suffix, ":");
        if (!StringUtils.isNumeric(suffix)) {
            return 0;
        }
        int seq = NumberUtils.toInt(suffix, -1);
        if (seq < 0) {
            throw new NumberFormatException("message sequence overflow: " + messageId);
        }
        return seq;
    }

    private String resolveTurnId() {
        if (this.store != null && RequestContextUtils.currentOrNull() != null) {
            try {
                RunSnapshot snapshot = this.store.get(this.runId);
                if (snapshot != null && StringUtils.isNotBlank(snapshot.getTurnId())) {
                    return snapshot.getTurnId();
                }
            } catch (RuntimeException ex) {
                log.warn("SSE turn identity lookup failed runId={}", this.runId, ex);
            }
        }
        return this.runId;
    }

    private void ensureIdentityResolvedLocked() {
        if (this.identityResolved) {
            return;
        }
        this.identityTurnId = resolveTurnId();
        if (StringUtils.isBlank(this.assistantMessageId)) {
            this.assistantMessageId = allocateNextMessageIdLocked();
        }
        this.identityResolved = true;
    }

    private String allocateNextMessageIdLocked() {
        int nextSeq = this.maxMessageSeq < 1 ? 2 : Math.max(2, this.maxMessageSeq + 1);
        this.maxMessageSeq = nextSeq;
        return MessageTurnFactAdapter.messageId(this.identityTurnId, nextSeq);
    }

    private String currentStreamMessageId() {
        synchronized (this.identityLock) {
            ensureIdentityResolvedLocked();
            if (this.toolHostedMessages.contains(this.assistantMessageId)) {
                this.assistantMessageId = allocateNextMessageIdLocked();
            }
            return this.assistantMessageId;
        }
    }

    private ToolCallIdentity reserveToolIdentity(String toolCallId) {
        if (StringUtils.isBlank(toolCallId)) {
            throw new AiStateUnavailableException(
                    "canonical tool call missing model toolCallId runId=" + this.runId);
        }
        synchronized (this.identityLock) {
            ensureIdentityResolvedLocked();
            ToolCallIdentity existing = this.toolCallIdentities.get(toolCallId);
            if (existing != null) {
                return existing;
            }
            String host = this.assistantMessageId;
            if (this.toolHostedMessages.contains(host)) {
                host = allocateNextMessageIdLocked();
                this.assistantMessageId = host;
            }
            this.toolHostedMessages.add(host);
            ToolCallIdentity identity = new ToolCallIdentity(host,
                    MessageTurnFactAdapter.toolPartId(host, 1));
            this.toolCallIdentities.put(toolCallId, identity);
            return identity;
        }
    }

    private void restoreMessage(ConversationViewSnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        synchronized (this.identityLock) {
            String turnId = StringUtils.defaultIfBlank(this.identityTurnId, resolveTurnId());
            String current = this.assistantMessageId;
            for (ConversationViewSnapshot.ViewMessage message : snapshot.messages()) {
                if (messageSeqOf(turnId, message.messageId()) <= 0
                        || !Strings.CI.equals("assistant", StringUtils.defaultString(message.role()))) {
                    continue;
                }
                for (ConversationViewSnapshot.ViewPart part : message.parts()) {
                    restorePart(message.messageId(), current, part);
                }
            }
        }
    }

    private void restorePart(String messageId, String currentMessageId,
                             ConversationViewSnapshot.ViewPart part) {
        boolean open = part.open() && !part.closed();
        if (Objects.equals(MessageTurnFactAdapter.textPartId(messageId), part.partId())) {
            if (Objects.equals(currentMessageId, messageId)) {
                this.textSegmentStarted.set(open);
                this.textSegmentMessageId = messageId;
            }
            this.assistantText.append(StringUtils.defaultString(part.payload()));
        }
        if (Objects.equals(MessageTurnFactAdapter.reasoningPartId(messageId), part.partId())) {
            if (Objects.equals(currentMessageId, messageId)) {
                this.reasoningSegmentStarted.set(open);
                this.reasoningChars.set(StringUtils.length(part.payload()));
                this.reasoningSegmentMessageId = messageId;
            }
        }
    }

    private record ToolCallIdentity(String assistantMessageId, String partId) {

        private String resultMessageId() {
            return MessageTurnFactAdapter.resultMessageId(this.assistantMessageId);
        }
    }

    public String runId() {
        return this.runId;
    }

    public void setRecycleHook(Runnable hook) {
        this.recycleHook = hook;
    }

    public void enableAttachKeepalive(ScheduledExecutorService scheduler) {
        // 会话事件流由 ConversationEventStreamService 负责 15s 保活。
    }

    public void invalidateProjectionForClaim() {
        // 会话事件内核以 Redis 权威状态为准，无本地重投影缓存需要失效。
    }

    public int subscriberCount() {
        int count = 0;
        for (Subscription sub : this.subscribers) {
            if (!sub.closed) {
                count++;
            }
        }
        return count;
    }

    public boolean isTerminating() {
        return this.terminating.get();
    }

    public int inFlightEmits() {
        return 0;
    }

    public long lastIssuedSeq() {
        return this.lastSeq.get();
    }

    public void beginDrive() {
        this.driveStartSeq.set(this.lastSeq.get());
        this.driveTerminalSeen.set(false);
    }

    public Boolean terminalFrameArchived() {
        return this.terminalFrameSeen.get();
    }

    public Boolean cancelDoneArchived() {
        return this.terminalFrameSeen.get();
    }

    public Boolean terminalFrameArchivedSinceDriveStart() {
        return this.driveTerminalSeen.get();
    }

    public void attach(SseEmitter emitter) {
        Subscription sub = new Subscription(emitter);
        if (this.terminating.get()) {
            try {
                emitter.complete();
            } catch (RuntimeException ex) {
                if (log.isDebugEnabled()) {
                    log.debug("attach to terminated emitter failed runId={}", this.runId, ex);
                }
            }
            return;
        }
        this.subscribers.add(sub);
        emitter.onCompletion(() -> remove(sub));
        emitter.onTimeout(() -> remove(sub));
        emitter.onError(ex -> remove(sub));
    }

    private void remove(Subscription sub) {
        sub.closed = true;
        this.subscribers.remove(sub);
    }

    public void completeSubscriptions() {
        List<Subscription> targets = new ArrayList<>(this.subscribers);
        this.subscribers.clear();
        for (Subscription sub : targets) {
            sub.closed = true;
            try {
                sub.emitter.complete();
            } catch (RuntimeException ex) {
                if (log.isDebugEnabled()) {
                    log.debug("complete subscriber failed runId={}", this.runId, ex);
                }
            }
        }
    }

    public void complete() {
        this.terminating.set(true);
        completeSubscriptions();
        Runnable hook = this.recycleHook;
        if (hook != null) {
            try {
                hook.run();
            } catch (RuntimeException ex) {
                if (log.isDebugEnabled()) {
                    log.debug("emitter recycle hook failed runId={}", this.runId, ex);
                }
            }
        }
    }

    public String transcriptFullText() {
        restoreArchivedState();
        synchronized (this.emitLock) {
            return this.assistantText.toString();
        }
    }

    public List<TranscriptEntry.SegmentView> transcriptSegments(String entryId,
                                                                List<TranscriptEntry.ToolCallView> calls,
                                                                String text, String reasoning) {
        return List.of();
    }

    private Map<String, Object> frame(String type) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", type);
        frame.put("atMs", System.currentTimeMillis());
        frame.put("conversationId", this.conversationId);
        frame.put("tabId", null);
        return frame;
    }

    public void start(String sessionId) {
        Map<String, Object> frame = frame("start");
        frame.put("runId", this.runId);
        frame.put("sessionId", sessionId);
        emit(frame);
    }

    public void delta(String text) {
        restoreArchivedState();
        synchronized (this.emitLock) {
            if (text != null) {
                this.assistantText.append(text);
            }
        }
        emitDeltaText(null, text);
    }

    public void reasoningDelta(String text) {
        if (StringUtils.isEmpty(text)) {
            return;
        }
        restoreArchivedState();
        synchronized (this.emitLock) {
            if (this.reasoningSegmentStarted.compareAndSet(false, true)) {
                this.reasoningChars.set(0L);
                this.reasoningSegmentMessageId = currentStreamMessageId();
                messageBoundary("start", "reasoning", null);
            }
            this.reasoningChars.addAndGet(StringUtils.length(text));
            emitDeltaText("reasoning", text);
        }
    }

    private void emitDeltaText(String kind, String text) {
        if (text == null) {
            emitDeltaFrame(kind, null);
            return;
        }
        if (StringUtils.isEmpty(text)) {
            return;
        }
        int maxChars = 4000;
        for (int offset = 0; offset < text.length(); offset += maxChars) {
            String chunk = text.substring(offset, Math.min(text.length(), offset + maxChars));
            emitDeltaFrame(kind, chunk);
        }
    }

    private void emitDeltaFrame(String kind, String text) {
        Map<String, Object> frame = frame("delta");
        String messageId = currentStreamMessageId();
        frame.put("messageId", messageId);
        boolean reasoning = "reasoning".equals(kind);
        if (reasoning) {
            this.reasoningSegmentMessageId = messageId;
        } else {
            this.textSegmentMessageId = messageId;
        }
        frame.put("partId", reasoning ? MessageTurnFactAdapter.reasoningPartId(messageId)
                : MessageTurnFactAdapter.textPartId(messageId));
        if (kind != null) {
            frame.put("kind", kind);
        }
        frame.put("text", text);
        emit(frame);
    }

    public void flushReasoningTail() {
        synchronized (this.emitLock) {
            flushPendingReasoning();
        }
    }

    private void flushPendingReasoning() {
        if (this.pendingReasoning.length() == 0) {
            return;
        }
        String text = this.pendingReasoning.toString();
        this.pendingReasoning.setLength(0);
        emitDeltaFrame("reasoning", text);
    }

    public boolean reasoningEnd() {
        return isReasoningEnded();
    }

    public boolean textStart() {
        return isTextStarted();
    }

    public boolean textEnd(int chars) {
        return isTextEnded(chars);
    }

    public boolean isReasoningEnded() {
        restoreArchivedState();
        synchronized (this.emitLock) {
            if (!this.reasoningSegmentStarted.compareAndSet(true, false)) {
                return false;
            }
            flushPendingReasoning();
            messageBoundary("end", "reasoning", Map.of("chars", (int) this.reasoningChars.getAndSet(0)));
            return true;
        }
    }

    public void messageBoundary(String phase, String kind, Map<String, Object> extra) {
        Map<String, Object> frame = frame("message_" + phase);
        boolean reasoning = "reasoning".equals(kind);
        String messageId = reasoning
                ? StringUtils.defaultIfBlank(this.reasoningSegmentMessageId, currentStreamMessageId())
                : StringUtils.defaultIfBlank(this.textSegmentMessageId, currentStreamMessageId());
        frame.put("messageId", messageId);
        frame.put("partId", reasoning ? MessageTurnFactAdapter.reasoningPartId(messageId)
                : MessageTurnFactAdapter.textPartId(messageId));
        frame.put("kind", kind);
        if (extra != null) {
            frame.putAll(extra);
        }
        emit(frame);
    }

    public boolean isTextStarted() {
        restoreArchivedState();
        synchronized (this.emitLock) {
            isReasoningEnded();
            if (!this.textSegmentStarted.compareAndSet(false, true)) {
                return false;
            }
            this.textSegmentMessageId = currentStreamMessageId();
            messageBoundary("start", "text", null);
            return true;
        }
    }

    public boolean isTextEnded(int chars) {
        restoreArchivedState();
        synchronized (this.emitLock) {
            isReasoningEnded();
            if (!this.textSegmentStarted.compareAndSet(true, false)) {
                return false;
            }
            messageBoundary("end", "text", Map.of("chars", chars));
            return true;
        }
    }

    public void suspended(List<PendingToolCall> pendings, String stateKey, String pendingKey, String writtenBy) {
        Map<String, Object> frame = frame("suspended");
        frame.put("runId", this.runId);
        frame.put("toolCalls", pendings.stream().map(PendingToolCall::asMap).toList());
        frame.put("stateKey", stateKey);
        frame.put("pendingKey", pendingKey);
        frame.put("writtenBy", writtenBy);
        emit(frame);
    }

    public void heartbeat(Map<String, Object> data) {
        if (!isArchiveConfigured() || !this.archiveStateRecovered) {
            log.warn("SSE heartbeat archive unavailable runId={}", this.runId);
            return;
        }
        Map<String, Object> frame = frame("heartbeat");
        if (data != null) {
            frame.putAll(data);
        }
        frame.put("heartbeatSeq", this.heartbeatSeq.incrementAndGet());
        long version = resolveVersionForProtocol();
        if (version <= 0L) {
            log.warn("SSE heartbeat version unavailable runId={}", this.runId);
            return;
        }
        applyProtocolFields(frame, version);
        deliverOnly(frame);
    }

    public void stage(String phase, long elapsedMs, int attempt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("phase", phase);
        data.put("elapsedMs", Math.max(0L, elapsedMs));
        data.put("attempt", Math.max(0, attempt));
        heartbeat(data);
    }

    public void toolStart(PendingToolCall pending) {
        restoreArchivedState();
        String toolCallId = pending == null ? null : pending.getToolCallId();
        ToolCallIdentity identity = reserveToolIdentity(toolCallId);
        Map<String, Object> frame = frame("tool_start");
        frame.put("toolCallId", toolCallId);
        frame.put("messageId", identity.assistantMessageId());
        frame.put("partId", identity.partId());
        frame.put("name", pending.getName());
        frame.put("kind", pending.getKind());
        frame.put("args", pending.getArguments());
        emit(frame);
        this.toolStarts.add(toolCallId);
    }

    public boolean ensureToolStart(PendingToolCall pending) {
        return isToolStartEmitted(pending);
    }

    public boolean isToolStartEmitted(PendingToolCall pending) {
        String toolCallId = pending == null ? null : pending.getToolCallId();
        if (toolCallId == null) {
            return false;
        }
        if (this.toolStarts.contains(toolCallId)) {
            return true;
        }
        toolStart(pending);
        return true;
    }

    public enum ToolResultPresence {
        PRESENT, MISSING, UNKNOWN
    }

    public ToolResultPresence toolResultPresence(PendingToolCall pending) {
        String toolCallId = pending == null ? null : pending.getToolCallId();
        if (toolCallId == null) {
            return ToolResultPresence.UNKNOWN;
        }
        return this.toolResults.contains(toolCallId) ? ToolResultPresence.PRESENT : ToolResultPresence.MISSING;
    }

    public void toolResult(PendingToolCall pending, boolean reused, String result) {
        isToolResultArchivedInternal(pending, reused, result, null, null);
    }

    public void toolResult(PendingToolCall pending, boolean reused, String result, ResultView resultView) {
        isToolResultArchivedInternal(pending, reused, result, resultView, null);
    }

    public void toolResult(PendingToolCall pending, boolean reused, String result, ResultView resultView,
                           Map<String, Object> userTextArgs) {
        isToolResultArchivedInternal(pending, reused, result, resultView, userTextArgs);
    }

    public boolean isToolResultArchivedInternal(PendingToolCall pending, boolean reused, String result,
                                                ResultView resultView, Map<String, Object> userTextArgs) {
        restoreArchivedState();
        ToolCallIdentity identity = reserveToolIdentity(pending == null ? null : pending.getToolCallId());
        ToolOutcome outcome = pending.effectiveOutcome();
        String code = pending.effectiveCode();
        Map<String, Object> frame = frame("tool_result");
        frame.put("toolCallId", pending.getToolCallId());
        frame.put("name", pending.getName());
        frame.put("kind", pending.getKind());
        frame.put("executed", pending.isExecuted());
        frame.put("executedBy", pending.getExecutedBy());
        frame.put("reused", reused);
        frame.put("status", pending.getStatus());
        frame.put("outcome", outcome.wire());
        frame.put("code", code);
        frame.put("retryable", outcome.retryable(code));
        Map<String, Object> target = ToolResultEnvelope.targetOf(pending.getArguments(), pending.getCreatedTaskId(),
                pending.getCreatedJobId());
        if (MapUtils.isNotEmpty(target)) {
            frame.put("target", target);
        }
        frame.put("messageId", identity.resultMessageId());
        frame.put("partId", identity.partId());
        Map<String, Object> effectiveUserTextArgs = new LinkedHashMap<>();
        if (Objects.equals(ErrorCodes.PRECHECK_FAILED, code)) {
            effectiveUserTextArgs.putAll(ToolResultUserText.preflightUserTextArgs(pending.getPreflight()));
        }
        if (MapUtils.isNotEmpty(userTextArgs)) {
            effectiveUserTextArgs.putAll(userTextArgs);
        }
        Map<String, Object> displayArgs = new LinkedHashMap<>(target);
        displayArgs.putAll(effectiveUserTextArgs);
        frame.put("result", ToolResultUserText.forUser(outcome, pending.getName(), code, result, displayArgs));
        frame.put("userTextCode", ToolResultUserText.userTextCode(outcome, pending.getName(), code, displayArgs));
        if (MapUtils.isNotEmpty(effectiveUserTextArgs)) {
            frame.put("userTextArgs", effectiveUserTextArgs);
        }
        if (resultView != null) {
            frame.put("resultView", resultView.toMap());
        }
        Map<String, Object> preflight = com.example.configmgr.ai.history.TranscriptEntries.displayPreflight(
                pending.getPreflight());
        if (MapUtils.isNotEmpty(preflight)) {
            frame.put("preflight", preflight);
        }
        markModelView(frame, pending.getName(), result);
        boolean archived = emit(frame);
        if (archived) {
            this.toolResults.add(pending.getToolCallId());
        }
        return archived;
    }

    public void confirmRequest(PendingToolCall pending) {
        Map<String, Object> frame = frame("confirm_request");
        frame.put("toolCallId", pending.getToolCallId());
        if (StringUtils.isNotBlank(pending.getCardId())) {
            frame.put("cardId", pending.getCardId());
        }
        if (pending.getCardVersion() != null && pending.getCardVersion() > 0) {
            frame.put("cardVersion", pending.getCardVersion());
        }
        frame.put("name", pending.getName());
        frame.put("args", pending.getArguments());
        frame.put("summary", pending.getArguments());
        frame.put("preflight", pending.getPreflight());
        frame.put("irreversible", pending.isIrreversible());
        frame.put("kind", "CONFIRM");
        emit(frame);
    }

    public void confirmDecision(PendingToolCall pending, String decision, String reason, long waitedMs) {
        Map<String, Object> frame = frame("confirm_decision");
        frame.put("toolCallId", pending.getToolCallId());
        frame.put("name", pending.getName());
        frame.put("decision", decision);
        frame.put("status", pending.getStatus());
        frame.put("reason", reason);
        frame.put("waitedMs", waitedMs);
        frame.put("preflightHash", pending.getPreflight() == null ? null
                : pending.getPreflight().get("reportHash"));
        emit(frame);
    }

    public boolean frontendToolRequest(PendingToolCall pending, Integer timeoutSeconds) {
        Map<String, Object> frame = frame("frontend_tool_request");
        frame.put("toolCallId", pending.getToolCallId());
        frame.put("name", pending.getName());
        frame.put("kind", pending.isHitl() ? "FRONTEND" : "FRONTEND");
        frame.put("args", pending.getArguments());
        if (StringUtils.isNotBlank(pending.getExecutionToken())) {
            frame.put("executionToken", pending.getExecutionToken());
        }
        if (timeoutSeconds != null) {
            frame.put("timeoutSeconds", timeoutSeconds);
            frame.put("expiresAt", expiresAtEpochMs(frame, timeoutSeconds));
        }
        return emit(frame);
    }

    public void frontendToolResult(PendingToolCall pending, String result) {
        restoreArchivedState();
        ToolCallIdentity identity = reserveToolIdentity(pending == null ? null : pending.getToolCallId());
        ToolOutcome outcome = pending.effectiveOutcome();
        String code = pending.effectiveCode();
        Map<String, Object> frame = frame("frontend_tool_result");
        frame.put("toolCallId", pending.getToolCallId());
        frame.put("name", pending.getName());
        frame.put("kind", pending.getKind());
        frame.put("executed", false);
        frame.put("status", pending.getStatus());
        frame.put("outcome", outcome.wire());
        frame.put("code", code);
        frame.put("retryable", outcome.retryable(code));
        Map<String, Object> target = ToolResultEnvelope.targetOf(pending.getArguments(), pending.getCreatedTaskId(),
                pending.getCreatedJobId());
        if (MapUtils.isNotEmpty(target)) {
            frame.put("target", target);
        }
        frame.put("messageId", identity.resultMessageId());
        frame.put("partId", identity.partId());
        frame.put("result", ToolResultUserText.forUser(outcome, pending.getName(), code, result, target));
        frame.put("userTextCode", ToolResultUserText.userTextCode(outcome, pending.getName(), code, target));
        markModelView(frame, pending.getName(), result);
        emit(frame);
    }

    private void markModelView(Map<String, Object> frame, String toolName, String result) {
        if (this.resultLimiter == null || StringUtils.isEmpty(result)) {
            return;
        }
        ToolResultLimiter.Truncation view = this.resultLimiter.forModel(toolName, result);
        if (!view.truncated()) {
            return;
        }
        frame.put(TruncationContract.TRUNCATED_FIELD, true);
        frame.put(TruncationContract.NOTICE_CODE_FIELD, TruncationContract.NOTICE_CODE_MODEL_VIEW_TRUNCATED);
        frame.put(TruncationContract.STRATEGY_FIELD, view.strategy());
        frame.put(TruncationContract.ORIGINAL_CHARS_FIELD, view.originalChars());
        frame.put(TruncationContract.RETURNED_CHARS_FIELD, view.returnedChars());
    }

    public void retry(Map<String, Object> data) {
        Map<String, Object> frame = frame("retry");
        if (data != null) {
            frame.putAll(data);
        }
        emit(frame);
    }

    public void done(Map<String, Object> usage, String model, Map<String, Object> extra) {
        done(usage, model, extra, null);
    }

    public enum TerminalEmitOutcome {
        APPENDED,
        TERMINAL_IDEMPOTENT,
        CONFLICT,
        NOT_ARCHIVED
    }

    public void done(Map<String, Object> usage, String model, Map<String, Object> extra, Map<String, Object> context) {
        emitTerminal(doneFrame(usage, model, extra, context));
    }

    public TerminalEmitOutcome doneWithOutcome(Map<String, Object> usage, String model,
                                               Map<String, Object> extra, Map<String, Object> context) {
        return emitTerminal(doneFrame(usage, model, extra, context));
    }

    private Map<String, Object> doneFrame(Map<String, Object> usage, String model,
                                          Map<String, Object> extra, Map<String, Object> context) {
        Map<String, Object> frame = frame("done");
        frame.put("runId", this.runId);
        if (MapUtils.isNotEmpty(usage)) {
            frame.put("usage", usage);
        }
        if (model != null) {
            frame.put("model", model);
        }
        if (extra != null) {
            frame.putAll(extra);
        }
        if (MapUtils.isNotEmpty(context)) {
            frame.put("context", context);
        }
        return frame;
    }

    public void context(Map<String, Object> data) {
        Map<String, Object> frame = frame("context");
        if (data != null) {
            frame.putAll(data);
        }
        frame.put("runId", this.runId);
        emit(frame);
    }

    public void error(String code, String message) {
        error(code, message, null);
    }

    public void error(String code, String message, Map<String, Object> extra) {
        Map<String, Object> frame = frame("error");
        frame.put("runId", this.runId);
        frame.put("code", code);
        frame.put("message", message);
        if (MapUtils.isNotEmpty(extra)) {
            frame.putAll(extra);
        }
        emitTerminal(frame);
    }

    public int unresolvedEnding(String code, String message, Map<String, Object> extra) {
        if (this.terminalFrameSeen.get() || this.subscribers.isEmpty()) {
            return 0;
        }
        Map<String, Object> frame = frame("error");
        frame.put("runId", this.runId);
        frame.put("code", code);
        frame.put("message", message);
        if (MapUtils.isNotEmpty(extra)) {
            frame.putAll(extra);
        }
        long version = resolveVersionForProtocol();
        boolean sequenceUnknown = isTerminalSequenceUnknown(version);
        Map<String, Object> effective = canonicalTerminalFrame(frame, sequenceUnknown);
        if (version <= 0L) {
            effective.put("unconfirmed", true);
        }
        applyProtocolFields(effective, Math.max(version, 0L));
        deliverOnly(effective);
        return this.subscribers.size();
    }

    /**
     * 发一帧业务事件：先映射为会话 Delta 归档，再按归档序号扇出实时帧。
     */
    private boolean emit(Map<String, Object> frame) {
        restoreArchivedState();
        synchronized (this.emitLock) {
            String type = String.valueOf(frame.get("type"));
            String eventKind = eventKindOf(type);
            EventFields fields = eventFieldsOf(type, frame);
            long seq;
            long version;
            if (fields != null) {
                if (!isArchiveConfigured()) {
                    return recordArchiveFailure(type);
                }
                if (this.archiveFailurePending) {
                    return false;
                }
                if (!this.archiveStateRecovered) {
                    return recordArchiveFailure(type);
                }
                AppendResult result = appendEvent(type, eventKind, fields);
                if (result == null || result.eventSeq() <= 0L || result.version() <= 0L) {
                    return recordArchiveFailure(type);
                }
                this.confirmedVersion = Math.max(this.confirmedVersion, result.version());
                version = result.version();
                seq = result.eventSeq();
            } else {
                version = resolveVersionForProtocol();
                if (version <= 0L) {
                    log.warn("SSE frame version unavailable runId={} type={}", this.runId, type);
                    return false;
                }
                seq = this.localSeq.incrementAndGet();
            }
            this.localSeq.accumulateAndGet(seq, Math::max);
            this.lastSeq.accumulateAndGet(seq, Math::max);
            frame.putIfAbsent("runId", this.runId);
            applyProtocolFields(frame, version);
            frame.put("seq", seq);
            return deliver(frame);
        }
    }

    private boolean recordArchiveFailure(String type) {
        this.archiveFailurePending = true;
        log.warn("SSE business frame archive unavailable runId={} type={}", this.runId, type);
        return false;
    }

    private TerminalEmitOutcome emitTerminal(Map<String, Object> frame) {
        restoreArchivedState();
        synchronized (this.emitLock) {
            if (this.terminalFrameSeen.get()) {
                return terminalRetryOutcome(frame);
            }
            long version = resolveVersionForProtocol();
            boolean sequenceUnknown = isTerminalSequenceUnknown(version);
            boolean unknownDone = sequenceUnknown && Objects.equals("done", frame.get("type"));
            Map<String, Object> effective = canonicalTerminalFrame(frame, sequenceUnknown);
            TerminalEmitOutcome outcome = unknownDone ? TerminalEmitOutcome.CONFLICT
                    : TerminalEmitOutcome.APPENDED;
            if (!sequenceUnknown) {
                assignTerminalSeq(effective);
            }
            if (version <= 0L) {
                effective.put("unconfirmed", true);
            }
            applyProtocolFields(effective, Math.max(version, 0L));
            effective.putIfAbsent("runId", this.runId);
            if (!deliver(effective)) {
                return TerminalEmitOutcome.NOT_ARCHIVED;
            }
            this.terminalFrameContent = terminalContent(effective);
            this.terminalFrameSeen.set(true);
            this.driveTerminalSeen.set(true);
            this.terminating.set(true);
            return outcome;
        }
    }

    private TerminalEmitOutcome terminalRetryOutcome(Map<String, Object> frame) {
        long version = resolveVersionForProtocol();
        boolean sequenceUnknown = isTerminalSequenceUnknown(version);
        Map<String, Object> normalized = canonicalTerminalFrame(frame, sequenceUnknown);
        if (version <= 0L) {
            normalized.put("unconfirmed", true);
        }
        applyProtocolFields(normalized, Math.max(version, 0L));
        return Objects.equals(this.terminalFrameContent, terminalContent(normalized))
                ? TerminalEmitOutcome.TERMINAL_IDEMPOTENT : TerminalEmitOutcome.CONFLICT;
    }

    private boolean isTerminalSequenceUnknown(long version) {
        return !isArchiveConfigured() || !this.archiveStateRecovered
                || this.archiveFailurePending || version <= 0L;
    }

    private Map<String, Object> canonicalTerminalFrame(Map<String, Object> frame, boolean sequenceUnknown) {
        Map<String, Object> normalized = sequenceUnknown && Objects.equals("done", frame.get("type"))
                ? unknownTerminalFrame() : new LinkedHashMap<>(frame);
        if (sequenceUnknown) {
            normalized.put("unconfirmed", true);
        }
        return normalized;
    }

    private void applyProtocolFields(Map<String, Object> frame, long version) {
        frame.put("conversationId", this.conversationId);
        frame.put("version", new com.fasterxml.jackson.databind.util.RawValue(Long.toString(version)));
        frame.put("tabId", com.fasterxml.jackson.databind.node.NullNode.getInstance());
    }

    private Map<String, Object> terminalContent(Map<String, Object> frame) {
        Map<String, Object> content = new LinkedHashMap<>(frame);
        content.remove("atMs");
        content.remove("seq");
        return content;
    }

    private long resolveVersionForProtocol() {
        if (this.confirmedVersion > 0L) {
            return this.confirmedVersion;
        }
        if (this.events == null) {
            return 0L;
        }
        try {
            ConversationEventStore.ConversationHead head = this.events.head(this.conversationId);
            if (head != null && head.version() > 0L) {
                this.confirmedVersion = Math.max(this.confirmedVersion, head.version());
                return this.confirmedVersion;
            }
        } catch (RuntimeException ex) {
            log.warn("SSE conversation head version unavailable runId={}", this.runId, ex);
        }
        return 0L;
    }

    private Map<String, Object> unknownTerminalFrame() {
        Map<String, Object> frame = frame("error");
        frame.put("runId", this.runId);
        frame.put("code", ErrorCodes.AI_REDIS_UNAVAILABLE);
        frame.put("message", "AI 服务暂不可用，请稍后重试。");
        frame.put("unconfirmed", true);
        return frame;
    }

    private void assignTerminalSeq(Map<String, Object> frame) {
        long seq = this.localSeq.incrementAndGet();
        this.lastSeq.accumulateAndGet(seq, Math::max);
        this.lastTerminalSeq.set(seq);
        frame.put("seq", seq);
    }

    private void deliverOnly(Map<String, Object> frame) {
        synchronized (this.emitLock) {
            deliver(frame);
        }
    }

    private boolean deliver(Map<String, Object> frame) {
        String json;
        try {
            json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(frame);
        } catch (Exception ex) {
            log.error("SSE frame serialization failed runId={} type={}", this.runId, frame.get("type"), ex);
            return false;
        }
        boolean delivered = false;
        for (Subscription sub : this.subscribers) {
            if (sub.closed) {
                continue;
            }
            try {
                sub.emitter.send(json);
                delivered = true;
            } catch (Exception ex) {
                sub.closed = true;
                this.subscribers.remove(sub);
                EVICTED_TOTAL.incrementAndGet();
                try {
                    sub.emitter.completeWithError(ex);
                } catch (RuntimeException ignored) {
                    // 连接已断开
                }
            }
        }
        boolean terminal = Objects.equals("done", frame.get("type")) || Objects.equals("error", frame.get("type"));
        if (terminal) {
            completeSubscriptions();
        }
        return delivered || this.subscribers.isEmpty();
    }

    private String eventKindOf(String type) {
        return type;
    }

    private static boolean isNonArchivedEventType(String type) {
        return "done".equals(type) || "error".equals(type) || "heartbeat".equals(type);
    }

    private static String partKindOf(boolean reasoning) {
        return reasoning ? "reasoning" : "text";
    }

    private EventFields eventFieldsOf(String type, Map<String, Object> frame) {
        if (isNonArchivedEventType(type)) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>(frame);
        payload.remove("type");
        payload.remove("seq");
        payload.remove("conversationId");
        payload.remove("version");
        payload.remove("tabId");
        if ("delta".equals(type)) {
            String text = frame.get("text") == null ? null : String.valueOf(frame.get("text"));
            boolean reasoning = "reasoning".equals(frame.get("kind"));
            String partKind = partKindOf(reasoning);
            payload.remove("text");
            payload.put("partKind", partKind);
            payload.put("role", "ASSISTANT");
            if (text != null) {
                payload.put("delta", text);
            }
            String messageId = frameString(frame, "messageId");
            String partId = frameString(frame, "partId");
            return new EventFields("delta", payload, "delta", messageId, partId, true, false);
        }
        if ("message_start".equals(type) || "message_end".equals(type)) {
            boolean reasoning = "reasoning".equals(frame.get("kind"));
            String partKind = partKindOf(reasoning);
            payload.put("partKind", partKind);
            payload.put("role", "ASSISTANT");
            boolean start = "message_start".equals(type);
            String messageId = frameString(frame, "messageId");
            String partId = frameString(frame, "partId");
            return new EventFields(type, payload, "delta", messageId, partId, start, !start);
        }
        if ("tool_start".equals(type)) {
            payload.put("partKind", "tool");
            payload.put("role", "ASSISTANT");
            payload.put("toolKind", frame.get("kind"));
            payload.put("status", "running");
            return new EventFields("tool_start", payload, "delta",
                    frameString(frame, "messageId"), frameString(frame, "partId"), true, false);
        }
        if ("tool_result".equals(type) || "frontend_tool_result".equals(type)) {
            return toolResultFields(type, payload, frame);
        }
        if ("confirm_request".equals(type) && !payload.containsKey("kind")) {
            payload.put("kind", "CONFIRM");
        }
        return new EventFields(type, payload, null, null, null, null, null);
    }

    private static String frameString(Map<String, Object> frame, String key) {
        Object value = frame.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private EventFields toolResultFields(String type, Map<String, Object> payload, Map<String, Object> frame) {
        payload.put("partKind", "tool");
        payload.put("role", "ASSISTANT");
        payload.put("toolKind", frame.get("kind"));
        return new EventFields(type, payload, "delta",
                frameString(frame, "messageId"), frameString(frame, "partId"), false, true);
    }

    private AppendResult appendEvent(String type, String kind, EventFields fields) {
        if (this.events == null || this.projector == null || this.store == null) {
            return null;
        }
        try {
            ClaimToken claim = this.store.claimFor(this.runId);
            long runEpoch = this.store.heldRunEpoch(this.runId);
            if (claim == null || runEpoch <= 0L) {
                throw new IllegalStateException("conversation run authority is not active");
            }
            TenantUser current = RequestContextUtils.currentOrNull();
            try (RunIdentityScope.Scope ignored = current == null ? null
                    : RunIdentityScope.open(current.tenantId(), current.userId())) {
                if (current == null) {
                    throw new IllegalStateException("conversation identity is required");
                }
                ConversationViewSnapshot base = this.projector.project(this.conversationId);
                if (base.version() <= 0L) {
                    throw new IllegalStateException("conversation active run is not initialized");
                }
                ConversationDelta candidateDelta = new ConversationDelta(this.conversationId, base.version(),
                        0L, this.runId, kind, fields.payload, fields.messageId, fields.partId,
                        fields.open, fields.closed, fields.replay);
                ConversationViewSnapshot snapshotBase = this.projector.applyCandidate(base, candidateDelta);
                long eventNo = this.eventSequence.incrementAndGet();
                ConversationEventCandidate candidate = new ConversationEventCandidate(this.conversationId,
                        this.runId, runEpoch, claim.fence(),
                        this.runId + ":" + type + ":" + eventNo, base.version(), kind, fields.payload,
                        fields.replay, fields.messageId, fields.partId, fields.open, fields.closed,
                        base.coveredSeq(), snapshotBase);
                AppendResult result = this.events.append(candidate);
                return result == null || result.eventSeq() <= 0L ? null : result;
            }
        } catch (AiStateUnavailableException | DataAccessResourceFailureException | QueryTimeoutException ex) {
            if (LogSampling.canAcquire("sse-conversation-event-append")) {
                log.warn("conversation event append unavailable runId={} type={} (live business frame suppressed)",
                        this.runId, type, ex);
            }
            return null;
        } catch (RuntimeException ex) {
            log.warn("conversation event append failed runId={} type={}", this.runId, type, ex);
            throw ex;
        }
    }

    private static long expiresAtEpochMs(Map<String, Object> frame, int timeoutSeconds) {
        return epochMs(frame.get("atMs")) + Math.max(0, timeoutSeconds) * 1000L;
    }

    private static long epochMs(Object atMs) {
        Long value = JsonValues.longValue(atMs);
        return value != null ? value : System.currentTimeMillis();
    }

    private record EventFields(String kind, Map<String, Object> payload, String replay, String messageId,
                               String partId, Boolean open, Boolean closed) {
    }

    private static final class Subscription {

        private final SseEmitter emitter;

        private volatile boolean closed;

        private Subscription(SseEmitter emitter) {
            this.emitter = emitter;
        }
    }
}
