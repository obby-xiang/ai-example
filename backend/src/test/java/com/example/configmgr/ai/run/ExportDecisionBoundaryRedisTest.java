package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.history.TranscriptEntries;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真实 standalone Redis（127.0.0.1:6379）验证导出批准六键原子边界：draft/confirmed/latest/pending/decided
 * 同脚本写入、guard-lost/Redis 失败/取消不改旧 draft 且同 revision 可直接重试、脚本写失败回滚含 draft、
 * 重复请求不改 revision/sequence、换任务清理与历史值保护、受理后执行失败保留。
 */
class ExportDecisionBoundaryRedisTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");

    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6379"));

    private static final String DRAFT_SESSION_ID = "session-redis";

    private static final AtomicLong TASK_SEQ = new AtomicLong(981000000L);

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redis;

    private RunStore store;

    private ExportFilterDraftStore draftStore;

    private RequestContextUtils.SafeCloseable identity;

    private final List<String> cleanupKeys = new ArrayList<>();

    private final List<ExportJobInput.Item> firstItems = List.of(
            new ExportJobInput.Item("MERP_HTAX_SS_030", Map.of("taxCalcCommunityCode", List.of("0021", "0031"))));

    private final List<ExportJobInput.Item> secondItems = List.of(
            new ExportJobInput.Item("MERP_HTAX_SS_030", Map.of("taxCalcCommunityCode", List.of("0099"))));

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.connectionFactory = new LettuceConnectionFactory(HOST, PORT);
        this.connectionFactory.afterPropertiesSet();
        this.connectionFactory.start();
        boolean reachable;
        try (RedisConnection connection = this.connectionFactory.getConnection()) {
            reachable = "PONG".equals(connection.ping());
        } catch (RuntimeException ex) {
            reachable = false;
        }
        assumeTrue(reachable, "Redis " + HOST + ":" + PORT + " is not available");
        this.redis = new StringRedisTemplate(this.connectionFactory);
        this.redis.afterPropertiesSet();
        AiProperties properties = new AiProperties();
        this.store = new RunStore(this.redis, properties);
        this.draftStore = new ExportFilterDraftStore(this.redis, properties);
    }

    @AfterEach
    void tearDown() {
        try {
            if (this.redis != null && !this.cleanupKeys.isEmpty()) {
                this.redis.delete(this.cleanupKeys);
            }
        } finally {
            if (this.connectionFactory != null) {
                this.connectionFactory.destroy();
            }
            if (this.identity != null) {
                this.identity.close();
            }
        }
    }

    @Test
    void approveAtomicallyWritesDraftConfirmedLatestPendingAndDecidedOnRealRedis() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 1L);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        this.store.putPending(runId, pending(runId, toolCallId, PendingToolCall.PENDING));
        ExportFilterDraftStore.Draft draft = new ExportFilterDraftStore.Draft(this.firstItems, 2L);

        RunStore.DecisionClaim claim = this.store.tryApplyExportDecision(runId, approved(runId, toolCallId),
                draft, draftKey, confirmedKey, latestKey);

        assertThat(claim.won()).isTrue();
        assertThat(claim.recorded()).startsWith(PendingToolCall.APPROVED + "|");
        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.store.decidedStatus(runId, toolCallId)).isEqualTo(PendingToolCall.APPROVED);
        JsonNode draftNode = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(draftKey));
        assertThat(draftNode.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.firstItems));
        assertThat(draftNode.path("revision").asText()).isEqualTo("2");
        JsonNode confirmed = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(confirmedKey));
        assertThat(confirmed).isEqualTo(draftNode);
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(latestKey));
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.firstItems));
        assertThat(latest.path("revision").asText()).isEqualTo("2");
        assertThat(latest.path("ownerRunId").asText()).isEqualTo(runId);
        assertThat(latest.path("ownerToolCallId").asText()).isEqualTo(toolCallId);
        assertThat(latest.path("sequence").asLong()).isEqualTo(1L);
        assertThat(this.redis.getExpire(draftKey, TimeUnit.MILLISECONDS)).isPositive();
        Long confirmedTtl = this.redis.getExpire(confirmedKey, TimeUnit.MILLISECONDS);
        Long latestTtl = this.redis.getExpire(latestKey, TimeUnit.MILLISECONDS);
        assertThat(confirmedTtl).isPositive();
        assertThat(latestTtl).isPositive();
        assertThat(confirmedKey).contains("{1:101}");
        assertThat(latestKey).contains("{1:101}");
        assertThat(draftKey).contains("{1:101}");
        assertThat(this.store.pendingKey(runId)).contains("{1:101}");
    }

    @Test
    void duplicateAndGuardConflictDoNotRewriteDraftConfirmedLatestOrIncreaseRevisionSequence() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 1L);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        this.store.putPending(runId, pending(runId, toolCallId, PendingToolCall.PENDING));
        RunStore.DecisionClaim first = this.store.tryApplyExportDecision(runId, approved(runId, toolCallId),
                new ExportFilterDraftStore.Draft(this.firstItems, 2L), draftKey, confirmedKey, latestKey);
        assertThat(first.won()).isTrue();
        String draftBefore = this.redis.opsForValue().get(draftKey);
        String confirmedBefore = this.redis.opsForValue().get(confirmedKey);
        String latestBefore = this.redis.opsForValue().get(latestKey);

        RunStore.DecisionClaim duplicate = this.store.tryApplyExportDecision(runId, approved(runId, toolCallId),
                new ExportFilterDraftStore.Draft(this.secondItems, 9L), draftKey, confirmedKey, latestKey);

        assertThat(duplicate.won()).isFalse();
        assertThat(this.redis.opsForValue().get(draftKey)).isEqualTo(draftBefore);
        assertThat(this.redis.opsForValue().get(confirmedKey)).isEqualTo(confirmedBefore);
        assertThat(this.redis.opsForValue().get(latestKey)).isEqualTo(latestBefore);
        assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(latestBefore).path("sequence").asLong()).isEqualTo(1L);
        assertThat(AiJsonUtils.OBJECT_MAPPER.readTree(confirmedBefore).path("revision").asText()).isEqualTo("2");

        String otherRun = runId();
        String otherTool = toolCallId();
        String otherDraft = seedDraft(otherRun, this.firstItems, 1L);
        String otherDraftBefore = this.redis.opsForValue().get(otherDraft);
        String otherConfirmed = track(ExportFilterDraftStore.confirmedKey(otherRun, otherTool));
        this.store.putPending(otherRun, pending(otherRun, otherTool, PendingToolCall.PENDING));
        this.redis.opsForHash().put(this.store.decidedKey(otherRun), otherTool, "APPROVED|1|other-instance");
        RunStore.DecisionClaim conflict = this.store.tryApplyExportDecision(otherRun, approved(otherRun, otherTool),
                new ExportFilterDraftStore.Draft(this.secondItems, 2L), otherDraft, otherConfirmed, latestKey);

        assertThat(conflict.won()).isFalse();
        assertThat(this.redis.opsForValue().get(otherDraft)).isEqualTo(otherDraftBefore);
        assertThat(this.redis.hasKey(otherConfirmed)).isFalse();
        assertThat(this.redis.opsForValue().get(latestKey)).isEqualTo(latestBefore);
    }

    @Test
    void guardLostKeepsOldDraftAndSameRevisionRetryAfterRemovingGuardSucceeds() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 1L);
        String draftBefore = this.redis.opsForValue().get(draftKey);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        PendingToolCall pending = pending(runId, toolCallId, PendingToolCall.PENDING);
        this.store.putPending(runId, pending);
        PendingToolCall approved = approved(runId, toolCallId);
        this.redis.opsForHash().put(this.store.decidedKey(runId), toolCallId, "APPROVED|1|other-instance");

        RunStore.DecisionClaim lost = this.store.tryApplyExportDecision(runId, approved,
                new ExportFilterDraftStore.Draft(this.secondItems, 2L), draftKey, confirmedKey, latestKey);

        assertThat(lost.won()).isFalse();
        assertThat(lost.recorded()).isEqualTo("APPROVED|1|other-instance");
        assertThat(this.redis.opsForValue().get(draftKey)).isEqualTo(draftBefore);
        assertThat(this.redis.getExpire(draftKey, TimeUnit.MILLISECONDS)).isPositive();
        assertThat(this.redis.hasKey(confirmedKey)).isFalse();
        assertThat(this.redis.hasKey(latestKey)).isFalse();
        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.PENDING);

        this.redis.opsForHash().delete(this.store.decidedKey(runId), toolCallId);
        RunStore.DecisionClaim retried = this.store.tryApplyExportDecision(runId, approved,
                new ExportFilterDraftStore.Draft(this.secondItems, 2L), draftKey, confirmedKey, latestKey);

        assertThat(retried.won()).isTrue();
        JsonNode draft = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(draftKey));
        assertThat(draft.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.secondItems));
        assertThat(draft.path("revision").asText()).isEqualTo("2");
        JsonNode confirmed = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(confirmedKey));
        assertThat(confirmed).isEqualTo(draft);
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(latestKey));
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.secondItems));
        assertThat(latest.path("sequence").asLong()).isEqualTo(1L);
        assertThat(latest.path("ownerRunId").asText()).isEqualTo(runId);
        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
    }

    @Test
    void redisFailureKeepsOldDraftAndSameRevisionRetrySucceeds() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 4L);
        String draftBefore = this.redis.opsForValue().get(draftKey);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        String corruptLatest = "{\"items\":[]}";
        this.redis.opsForValue().set(latestKey, corruptLatest, Duration.ofMinutes(40));
        this.store.putPending(runId, pending(runId, toolCallId, PendingToolCall.PENDING));
        PendingToolCall approved = approved(runId, toolCallId);
        ExportFilterDraftStore.Draft retryDraft = new ExportFilterDraftStore.Draft(this.secondItems, 5L);

        assertThatThrownBy(() -> this.store.tryApplyExportDecision(runId, approved,
                retryDraft, draftKey, confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.redis.opsForValue().get(draftKey)).isEqualTo(draftBefore);
        assertThat(this.redis.getExpire(draftKey, TimeUnit.MILLISECONDS)).isPositive();
        assertThat(this.redis.hasKey(confirmedKey)).isFalse();
        assertThat(this.redis.opsForValue().get(latestKey)).isEqualTo(corruptLatest);
        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(this.store.decidedStatus(runId, toolCallId)).isNull();

        this.redis.delete(latestKey);
        RunStore.DecisionClaim retried = this.store.tryApplyExportDecision(runId, approved,
                retryDraft, draftKey, confirmedKey, latestKey);

        assertThat(retried.won()).isTrue();
        JsonNode draft = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(draftKey));
        assertThat(draft.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.secondItems));
        assertThat(draft.path("revision").asText()).isEqualTo("5");
        JsonNode confirmed = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(confirmedKey));
        assertThat(confirmed).isEqualTo(draft);
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(latestKey));
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.secondItems));
        assertThat(latest.path("sequence").asLong()).isEqualTo(1L);
        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
    }

    @Test
    void scriptFailureRollsBackAllKeysIncludingDraftAndSameRevisionRetrySucceeds() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 1L);
        String oldDraft = this.redis.opsForValue().get(draftKey);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        String oldConfirmed = draftJson(this.secondItems, 5L);
        String oldLatest = latestJson(this.firstItems, 1L, "owner-run", "owner-tool", 4L);
        this.redis.opsForValue().set(confirmedKey, oldConfirmed, Duration.ofMinutes(30));
        this.redis.opsForValue().set(latestKey, oldLatest, Duration.ofMinutes(40));
        this.store.putPending(runId, pending(runId, toolCallId, PendingToolCall.PENDING));
        PendingToolCall approved = approved(runId, toolCallId);
        ExportFilterDraftStore.Draft retryDraft = new ExportFilterDraftStore.Draft(this.secondItems, 2L);
        String decidedKey = track(this.store.decidedKey(runId));
        this.redis.opsForValue().set(decidedKey, "wrong-type-for-hset", Duration.ofMinutes(10));

        assertThatThrownBy(() -> this.store.tryApplyExportDecision(runId, approved,
                retryDraft, draftKey, confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);

        assertThat(this.redis.opsForValue().get(draftKey)).isEqualTo(oldDraft);
        assertThat(this.redis.getExpire(draftKey, TimeUnit.MILLISECONDS)).isPositive();
        assertThat(this.redis.opsForValue().get(confirmedKey)).isEqualTo(oldConfirmed);
        assertThat(this.redis.opsForValue().get(latestKey)).isEqualTo(oldLatest);
        assertThat(this.redis.getExpire(confirmedKey, TimeUnit.MILLISECONDS)).isPositive();
        assertThat(this.redis.getExpire(latestKey, TimeUnit.MILLISECONDS)).isPositive();
        assertThat(this.redis.opsForValue().get(decidedKey)).isEqualTo("wrong-type-for-hset");
        PendingToolCall raw = this.store.pendingRaw(runId, toolCallId);
        assertThat(raw.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(raw.isExecuted()).isFalse();

        this.redis.delete(decidedKey);
        RunStore.DecisionClaim retried = this.store.tryApplyExportDecision(runId, approved,
                retryDraft, draftKey, confirmedKey, latestKey);

        assertThat(retried.won()).isTrue();
        JsonNode draft = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(draftKey));
        assertThat(draft.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.secondItems));
        assertThat(draft.path("revision").asText()).isEqualTo("2");
        JsonNode confirmed = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(confirmedKey));
        assertThat(confirmed.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.secondItems));
        assertThat(confirmed.path("revision").asText()).isEqualTo("2");
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(this.redis.opsForValue().get(latestKey));
        assertThat(latest.path("items")).isEqualTo(AiJsonUtils.OBJECT_MAPPER.valueToTree(this.secondItems));
        assertThat(latest.path("revision").asText()).isEqualTo("2");
        assertThat(latest.path("sequence").asLong()).isEqualTo(5L);
        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.APPROVED);
    }

    @Test
    void cancelBeforeApprovalLeavesNoConfirmedOrLatestForThisAttemptAndKeepsDraft() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 1L);
        String draftBefore = this.redis.opsForValue().get(draftKey);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        this.store.putPending(runId, pending(runId, toolCallId, PendingToolCall.PENDING));

        this.store.cancelPendings(runId);

        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(this.store.decidedStatus(runId, toolCallId)).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(this.redis.opsForValue().get(draftKey)).isEqualTo(draftBefore);
        assertThat(this.redis.hasKey(confirmedKey)).isFalse();
        assertThat(this.redis.hasKey(latestKey)).isFalse();
    }

    @Test
    void failedDecisionThenCancelLeavesNoConfirmedOrLatestForThisAttemptAndKeepsDraft() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 1L);
        String draftBefore = this.redis.opsForValue().get(draftKey);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        this.store.putPending(runId, pending(runId, toolCallId, PendingToolCall.PENDING));

        assertThatThrownBy(() -> this.store.tryApplyExportDecision(runId, approved(runId, toolCallId),
                new ExportFilterDraftStore.Draft(this.firstItems, 0L), draftKey, confirmedKey, latestKey))
                .isInstanceOf(AiStateUnavailableException.class);
        assertThat(this.redis.opsForValue().get(draftKey)).isEqualTo(draftBefore);
        this.store.cancelPendings(runId);

        assertThat(this.store.pendingRaw(runId, toolCallId).getStatus()).isEqualTo(PendingToolCall.CANCELLED);
        assertThat(this.redis.opsForValue().get(draftKey)).isEqualTo(draftBefore);
        assertThat(this.redis.hasKey(confirmedKey)).isFalse();
        assertThat(this.redis.hasKey(latestKey)).isFalse();
        assertThat(this.store.decidedStatus(runId, toolCallId)).isEqualTo(PendingToolCall.CANCELLED);
    }

    @Test
    void taskSwitchCleanupProtectsNewestLatestAndHistoricalConfirmed() throws Exception {
        String runA = runId();
        String toolA = toolCallId();
        String runB = runId();
        String toolB = toolCallId();
        long taskId = nextTaskId();
        String draftA = seedDraft(runA, this.firstItems, 1L);
        String draftB = seedDraft(runB, this.secondItems, 2L);
        String confirmedA = track(ExportFilterDraftStore.confirmedKey(runA, toolA));
        String confirmedB = track(ExportFilterDraftStore.confirmedKey(runB, toolB));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        this.store.putPending(runA, pending(runA, toolA, PendingToolCall.PENDING));
        this.store.putPending(runB, pending(runB, toolB, PendingToolCall.PENDING));
        assertThat(this.store.tryApplyExportDecision(runA, approved(runA, toolA),
                new ExportFilterDraftStore.Draft(this.firstItems, 2L), draftA, confirmedA, latestKey).won()).isTrue();
        assertThat(this.store.tryApplyExportDecision(runB, approved(runB, toolB),
                new ExportFilterDraftStore.Draft(this.secondItems, 3L), draftB, confirmedB, latestKey).won()).isTrue();
        String newerLatest = this.redis.opsForValue().get(latestKey);

        this.draftStore.deleteConfirmed(runA, toolA, taskId);

        assertThat(this.redis.hasKey(confirmedA)).isFalse();
        assertThat(this.redis.hasKey(confirmedB)).isTrue();
        assertThat(this.redis.opsForValue().get(latestKey)).isEqualTo(newerLatest);
        JsonNode latest = AiJsonUtils.OBJECT_MAPPER.readTree(newerLatest);
        assertThat(latest.path("ownerRunId").asText()).isEqualTo(runB);
        assertThat(latest.path("ownerToolCallId").asText()).isEqualTo(toolB);
        assertThat(latest.path("sequence").asLong()).isEqualTo(2L);
        assertThat(latest.path("revision").asText()).isEqualTo("3");
    }

    @Test
    void acceptedExecutionFailureKeepsConfirmedLatestAndSubmittedValues() throws Exception {
        String runId = runId();
        String toolCallId = toolCallId();
        long taskId = nextTaskId();
        String draftKey = seedDraft(runId, this.firstItems, 1L);
        String confirmedKey = track(ExportFilterDraftStore.confirmedKey(runId, toolCallId));
        String latestKey = track(ExportFilterDraftStore.latestKey(taskId));
        String arguments = arguments(taskId, this.firstItems, 2L);
        PendingToolCall pending = pending(runId, toolCallId, PendingToolCall.PENDING);
        pending.setArguments(arguments);
        this.store.putPending(runId, pending);
        PendingToolCall approved = approved(runId, toolCallId);
        approved.setArguments(arguments);
        assertThat(this.store.tryApplyExportDecision(runId, approved,
                new ExportFilterDraftStore.Draft(this.firstItems, 2L), draftKey, confirmedKey, latestKey).won())
                .isTrue();
        String confirmedAfterAccept = this.redis.opsForValue().get(confirmedKey);
        String latestAfterAccept = this.redis.opsForValue().get(latestKey);

        PendingToolCall failed = this.store.pendingRaw(runId, toolCallId);
        failed.setStatus(PendingToolCall.EXECUTED);
        failed.setOutcome("failed");
        failed.setCode("EXPORT_FAILED");
        failed.setResultText("导出作业执行失败");
        Map<String, Object> state = TranscriptEntries.toolCallState(failed, PendingToolCall.EXECUTED);

        assertThat(state).containsKey("submittedValues");
        assertThat(String.valueOf(state.get("submittedValues"))).contains("MERP_HTAX_SS_030");
        assertThat(this.redis.opsForValue().get(confirmedKey)).isEqualTo(confirmedAfterAccept);
        assertThat(this.redis.opsForValue().get(latestKey)).isEqualTo(latestAfterAccept);
        assertThat(this.redis.getExpire(confirmedKey, TimeUnit.MILLISECONDS)).isPositive();
        assertThat(this.redis.getExpire(latestKey, TimeUnit.MILLISECONDS)).isPositive();
    }

    private String runId() {
        return "export-decision-redis-" + UUID.randomUUID();
    }

    private String toolCallId() {
        return "call-export-" + UUID.randomUUID();
    }

    private static long nextTaskId() {
        return TASK_SEQ.incrementAndGet();
    }

    private String track(String key) {
        this.cleanupKeys.add(key);
        return key;
    }

    private String seedDraft(String runId, List<ExportJobInput.Item> items, long revision) throws Exception {
        String draftKey = track(ExportFilterDraftStore.draftKey(DRAFT_SESSION_ID, runId));
        this.redis.opsForValue().set(draftKey, draftJson(items, revision), Duration.ofMinutes(32));
        return draftKey;
    }

    private PendingToolCall pending(String runId, String toolCallId, String status) {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(toolCallId);
        pending.setName(AiToolNames.START_EXPORT);
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(status);
        pending.setArguments("{\"taskId\":\"" + nextTaskId() + "\"}");
        this.cleanupKeys.add(this.store.pendingKey(runId));
        this.cleanupKeys.add(this.store.decidedKey(runId));
        this.cleanupKeys.add(this.store.claimKey(runId));
        return pending;
    }

    private static PendingToolCall approved(String runId, String toolCallId) {
        PendingToolCall approved = new PendingToolCall();
        approved.setToolCallId(toolCallId);
        approved.setName(AiToolNames.START_EXPORT);
        approved.setKind(PendingToolCall.KIND_CONFIRM);
        approved.setStatus(PendingToolCall.APPROVED);
        approved.setReason("用户批准");
        approved.setArguments("{}");
        return approved;
    }

    private String arguments(long taskId, List<ExportJobInput.Item> items, long revision) throws Exception {
        ObjectNode node = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
        node.put("taskId", String.valueOf(taskId));
        node.set("items", AiJsonUtils.OBJECT_MAPPER.valueToTree(items));
        node.set("currentValues", AiJsonUtils.OBJECT_MAPPER.valueToTree(items));
        node.put("revision", String.valueOf(revision));
        node.put("fingerprint", ToolPreflightService.exportFingerprint(taskId, items));
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(node);
    }

    private static String draftJson(List<ExportJobInput.Item> items, long revision) throws Exception {
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new ExportFilterDraftStore.Draft(items, revision));
    }

    private static String latestJson(List<ExportJobInput.Item> items, long revision, String ownerRunId,
                                     String ownerToolCallId, long sequence) throws Exception {
        ObjectNode latest = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(draftJson(items, revision));
        latest.put("ownerRunId", ownerRunId);
        latest.put("ownerToolCallId", ownerToolCallId);
        latest.put("sequence", sequence);
        return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(latest);
    }
}
