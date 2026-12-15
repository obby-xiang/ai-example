package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.projection.ModelProjection;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.RunIdentityScope;
import com.example.configmgr.ai.tenant.RunKeyScope;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiContext;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.math.NumberUtils;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 轮次读模型（B3d）：{@code GET /api/ai/runs} 与单轮描述的唯一实现。
 *
 * <p>列表与描述共用 B3c {@link RunKeyScope.RunRef}（conversationId + runId）作为条目读模型：
 * 每条记录先在其<b>记录身份</b>作用域内读取快照，再从快照派生 conversationId（会话槽），
 * 列表项显式携带 {@code conversationId}。这里只读运行态 Redis，不驱动模型、不写事实、不碰业务表。
 */
@Slf4j
@Service
public class RunQueryService {

    private final RunStore store;

    private final CancellationRegistry cancellations;

    private final AiProperties properties;

    private final ResilientChatService chatService;

    public RunQueryService(RunStore store, CancellationRegistry cancellations, AiProperties properties,
                           ResilientChatService chatService) {
        this.store = store;
        this.cancellations = cancellations;
        this.properties = properties;
        this.chatService = chatService;
    }

    /**
     * 当前身份的轮次列表页（有界分页 + 权威续页游标）。
     */
    public RunPage listRuns(long offset, int limit) {
        TenantUser current = RequestContextUtils.require();
        RunStore.RunListPage page = this.store.runListPage(current.tenantId(), current.userId(),
                offset, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        Set<RunKeyScope.RunRef> seen = new LinkedHashSet<>();
        for (RunStore.RunListEntry entry : page.entries()) {
            appendListed(items, seen, entry.runId(), current.tenantId(), current.userId());
        }
        return new RunPage(items, page.offset(), page.limit(), page.nextOffset(), page.complete());
    }

    /**
     * 单轮明细（台账 + 待决条目 + 历史角色序列），条目携带 conversationId。
     */
    public Map<String, Object> describe(String runId) {
        RunSnapshot snapshot = this.store.get(runId);
        if (snapshot == null) {
            return Map.of("exists", false);
        }
        RunKeyScope.RunRef ref = new RunKeyScope.RunRef(
                StringUtils.defaultString(snapshot.getSessionId()), runId);
        return describe(ref, snapshot);
    }

    /**
     * 当前身份一页轮次（REST 契约：{@code items} + 权威分页游标）。
     */
    public record RunPage(@JsonProperty("items") List<Map<String, Object>> items,
                          @JsonProperty("offset") long offset, @JsonProperty("limit") int limit,
                          @JsonProperty("nextOffset") long nextOffset,
                          @JsonProperty("complete") boolean complete) {

        public RunPage {
            items = List.copyOf(CollectionUtils.emptyIfNull(items));
        }

    }

    private void appendListed(List<Map<String, Object>> out, Set<RunKeyScope.RunRef> seen,
                              String runId, long tenantId, long userId) {
        try (RunIdentityScope.Scope ignored = RunIdentityScope.open(tenantId, userId)) {
            RunSnapshot snapshot = this.store.get(runId, tenantId, userId);
            if (snapshot == null) {
                return;
            }
            RunKeyScope.RunRef ref = new RunKeyScope.RunRef(
                    StringUtils.defaultString(snapshot.getSessionId()), runId);
            if (!seen.add(ref)) {
                return;
            }
            out.add(listItem(ref, snapshot, tenantId, userId));
        }
    }

    private Map<String, Object> listItem(RunKeyScope.RunRef ref, RunSnapshot snapshot,
                                         long tenantId, long userId) {
        String runId = ref.runId();
        List<PendingToolCall> pendings = this.store.pendingsLenient(runId);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("runId", runId);
        item.put("conversationId", ref.conversationId());
        item.put("tenantId", snapshot.getTenantId());
        item.put("userId", snapshot.getUserId());
        item.put("sessionId", ref.conversationId());
        item.put("status", snapshot.getStatus());
        item.put("round", snapshot.getRound());
        item.put("messageCount", CollectionUtils.size(b1Messages(snapshot)));
        item.put("createdBy", snapshot.getCreatedBy());
        item.put("resumedBy", snapshot.getResumedBy());
        item.put("updatedAtMs", snapshot.getUpdatedAtMs());
        item.put("pending", pendings.stream().map(PendingToolCall::asMap).toList());
        item.put("pendingUnresolved", pendingIds(pendings, false));
        item.put("ledgerCounts", this.store.ledgerCounts(runId));
        CancellationRegistry.CancelState cancelState = cancelState(runId);
        boolean cancelled = cancelState == CancellationRegistry.CancelState.CANCELLED;
        if (cancelState == CancellationRegistry.CancelState.UNKNOWN && log.isDebugEnabled()) {
            log.debug("discovery: cancel state unknown, continuing as not cancelled runId={}", runId);
        }
        long activeAtMs = activeAtMs(snapshot);
        long heartbeatAtMs = this.store.lastBeatAtMs(runId);
        long livenessAtMs = Objects.equals(RunSnapshot.SUSPENDED, snapshot.getStatus())
                ? Math.max(activeAtMs, heartbeatAtMs) : activeAtMs;
        item.put("activeAtMs", activeAtMs);
        item.put("activeAgeMs", System.currentTimeMillis() - livenessAtMs);
        item.put("lastHeartbeatAtMs", heartbeatAtMs);
        item.put("zombieAgeThresholdMs", this.properties.getResume().getZombieAge().toMillis());
        item.put("cancelled", cancelled);
        item.put("zombieRunning", isZombieRunning(snapshot, activeAtMs));
        item.put("unresolvedExternal", pendingIds(pendings, true));
        return item;
    }

    private Map<String, Object> describe(RunKeyScope.RunRef ref, RunSnapshot snapshot) {
        String runId = ref.runId();
        List<Message> history = b1Messages(snapshot);
        List<String> roles = history.stream()
                .map(message -> message.getMessageType().name())
                .collect(Collectors.toList());
        List<PendingToolCall> pendings = this.store.pendingsLenient(runId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("exists", true);
        out.put("runId", runId);
        out.put("conversationId", ref.conversationId());
        out.put("snapshot", snapshot.asMap());
        out.put("context", snapshot.getContext());
        out.put("historyRoles", roles);
        out.put("inFlight", snapshot.getInFlightToolCalls().stream().map(PendingToolCall::asMap).toList());
        out.put("pending", pendings.stream().map(PendingToolCall::asMap).toList());
        List<Map<String, Object>> ledger = this.store.ledger(runId);
        out.put("ledger", ledger);
        out.put("ledgerCounts", RunStore.ledgerCountsOf(ledger));
        out.put("instanceId", this.store.instanceId());
        out.put("failureScene", failureScene(snapshot, pendings, history));
        out.put("keys", describeKeys(ref, snapshot));
        return out;
    }

    private Map<String, Object> failureScene(RunSnapshot snapshot, List<PendingToolCall> pendings,
                                             List<Message> history) {
        Map<String, Object> scene = new LinkedHashMap<>();
        scene.put("status", snapshot.getStatus());
        scene.put("error", snapshot.getError());
        scene.put("finalText", snapshot.getFinalText());
        scene.put("partialChars", StringUtils.length(snapshot.getAssistantContent()));
        scene.put("toolCallsSettled", pendings.stream()
                .noneMatch(pending -> Objects.equals(PendingToolCall.PENDING, pending.getStatus())
                        && ObjectUtils.notEqual(PendingToolCall.KIND_BACKEND, pending.getKind())));
        scene.put("toolPairsComplete", isToolPairsComplete(history));
        scene.put("attempts", snapshot.getAttempts());
        return scene;
    }

    private Map<String, Object> describeKeys(RunKeyScope.RunRef ref, RunSnapshot snapshot) {
        String runId = ref.runId();
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("state", this.store.runKey(runId));
        keys.put("pending", this.store.pendingKey(runId));
        keys.put("ledger", this.store.ledgerKey(runId));
        keys.put("claim", this.store.claimKey(runId));
        keys.put("lease", this.store.runLeaseKey(runId));
        keys.put("fence", this.store.fenceKey(runId));
        Long taskId = contextTaskId(snapshot);
        String jobType = contextJobType(snapshot);
        keys.put("lockTask", taskId == null || taskId <= 0L ? null : LeaseKeys.task(taskId));
        keys.put("lockJob", taskId == null || taskId <= 0L || jobType == null ? null
                : LeaseKeys.job(taskId, jobType));
        return keys;
    }

    private CancellationRegistry.CancelState cancelState(String runId) {
        return this.cancellations == null ? CancellationRegistry.CancelState.NOT_CANCELLED
                : this.cancellations.cancelState(runId);
    }

    private long activeAtMs(RunSnapshot snapshot) {
        long lastEvent = this.store.lastActivityAtMs(snapshot.getRunId());
        return Math.max(snapshot.getUpdatedAtMs(), lastEvent);
    }

    private boolean isZombieRunning(RunSnapshot snapshot, long activeAtMs) {
        return Objects.equals(RunSnapshot.RUNNING, snapshot.getStatus())
                && System.currentTimeMillis() - activeAtMs
                > this.properties.getResume().getZombieAge().toMillis();
    }

    private static List<String> pendingIds(List<PendingToolCall> pendings, boolean externalOnly) {
        return pendings.stream()
                .filter(pending -> Objects.equals(PendingToolCall.PENDING, pending.getStatus()))
                .filter(pending -> !externalOnly
                        || ObjectUtils.notEqual(PendingToolCall.KIND_BACKEND, pending.getKind()))
                .map(PendingToolCall::getToolCallId)
                .toList();
    }

    private List<Message> b1Messages(RunSnapshot snapshot) {
        if (this.chatService == null) {
            return List.of();
        }
        ModelProjection projection = this.chatService.buildProjection(snapshot.getSessionId(),
                AiContext.fromMap(snapshot.getContext()), false, null);
        return ResilientChatService.toSpringMessages(projection.messages());
    }

    private static Long contextTaskId(RunSnapshot snapshot) {
        Object value = snapshot.getContext().get("taskId");
        if (value instanceof Number number) {
            return number.longValue();
        }
        return value == null ? null : NumberUtils.createLong(String.valueOf(value));
    }

    private static String contextJobType(RunSnapshot snapshot) {
        for (String field : List.of("step", "taskType")) {
            Object value = snapshot.getContext().get(field);
            if (StringUtils.isNotBlank(Objects.toString(value, null))) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    private static boolean isToolPairsComplete(List<Message> history) {
        Set<String> calls = new LinkedHashSet<>();
        Set<String> responses = new LinkedHashSet<>();
        for (Message message : ObjectUtils.getIfNull(history, List.<Message>of())) {
            if (message instanceof AssistantMessage assistant) {
                addToolCallIds(assistant, calls);
            }
            if (message instanceof ToolResponseMessage toolResponse) {
                addToolResponseIds(toolResponse, responses);
            }
        }
        return Objects.equals(calls, responses);
    }

    private static void addToolCallIds(AssistantMessage assistant, Set<String> calls) {
        if (!assistant.hasToolCalls()) {
            return;
        }
        for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
            if (call.id() != null) {
                calls.add(call.id());
            }
        }
    }

    private static void addToolResponseIds(ToolResponseMessage toolResponse, Set<String> responses) {
        if (toolResponse.getResponses() == null) {
            return;
        }
        for (ToolResponseMessage.ToolResponse response : toolResponse.getResponses()) {
            if (response.id() != null) {
                responses.add(response.id());
            }
        }
    }

}
