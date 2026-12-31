package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真实 standalone Redis（127.0.0.1:6379）验证导入 COMMITTING 四键决策、guarded undo/清除与投影。
 */
class ImportCommittingDecisionRedisTest {

    private static final String HOST = System.getProperty("test.redis.host", "127.0.0.1");

    private static final int PORT = Integer.parseInt(System.getProperty("test.redis.port", "6379"));

    private static final long TASK_ID = 7L;

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redis;

    private RunStore store;

    private LeaseService leaseService;

    private RequestContextUtils.SafeCloseable identity;

    private String runId;

    private String toolCallId;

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
        this.leaseService = new LeaseService(this.redis, properties, new FakeRenewScheduler(), "inst-import-redis");
        this.store = new RunStore(this.redis, properties, this.leaseService);
        this.runId = "import-committing-redis-" + UUID.randomUUID();
        this.toolCallId = "host-start-precheck-" + this.runId + "-" + TASK_ID;
    }

    @AfterEach
    void tearDown() {
        if (this.redis != null && this.store != null) {
            this.redis.delete(List.of(this.store.pendingKey(this.runId), this.store.decidedKey(this.runId),
                    this.store.claimKey(this.runId), this.store.importUndoKey(this.runId),
                    this.store.importCommitLeaseKey(this.runId, this.toolCallId),
                    RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, this.runId)));
        }
        if (this.connectionFactory != null) {
            this.connectionFactory.destroy();
        }
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void committingDecisionClearAndUndoAreAtomicAndAttemptGuarded() throws Exception {
        PendingToolCall original = newPending();
        this.store.putPending(this.runId, original);
        String originalJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(original);
        PendingToolCall committing = committingCopy(original, "attempt-1");

        assertThat(this.store.tryApplyImportCommittingDecision(this.runId, committing, "attempt-1", originalJson).won())
                .isTrue();
        PendingToolCall stored = this.store.pendingRaw(this.runId, this.toolCallId);
        assertThat(stored.isCommitting()).isTrue();
        assertThat(stored.getPreflight()).containsKey("submission");
        assertThat(this.store.decidedStatus(this.runId, this.toolCallId)).isEqualTo(PendingToolCall.APPROVED);
        assertThat(this.store.importUndoRaw(this.runId, this.toolCallId)).contains("attempt-1");
        assertThat(this.redis.getExpire(this.store.pendingKey(this.runId), java.util.concurrent.TimeUnit.MILLISECONDS))
                .isPositive();
        assertThat(this.store.tryApplyImportCommittingDecision(this.runId, committingCopy(original, "attempt-1"),
                "attempt-1", originalJson).won()).as("decided guard 阻止第二次业务决策").isFalse();

        assertThat(this.store.clearImportCommittingUndo(this.runId, this.toolCallId, "wrong-attempt")).isFalse();
        assertThat(this.store.clearImportCommittingUndo(this.runId, this.toolCallId, "attempt-1")).isTrue();
        PendingToolCall cleared = this.store.pendingRaw(this.runId, this.toolCallId);
        assertThat(cleared.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(cleared.isCommitting()).isFalse();
        assertThat(cleared.getAcceptanceAttempt()).isEqualTo("attempt-1");
        assertThat(this.store.importUndoRaw(this.runId, this.toolCallId)).isNull();
        assertThat(this.store.decidedStatus(this.runId, this.toolCallId)).isEqualTo(PendingToolCall.APPROVED);

        String undoRun = "import-undo-redis-" + UUID.randomUUID();
        String undoCallId = "host-start-precheck-" + undoRun + "-" + TASK_ID;
        PendingToolCall undoOriginal = newPending();
        undoOriginal.setToolCallId(undoCallId);
        this.store.putPending(undoRun, undoOriginal);
        String undoOriginalJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(undoOriginal);
        PendingToolCall undoCommitting = committingCopy(undoOriginal, "attempt-2");
        assertThat(this.store.tryApplyImportCommittingDecision(undoRun, undoCommitting, "attempt-2",
                undoOriginalJson).won()).isTrue();
        assertThat(this.store.undoImportCommitting(undoRun, undoCallId, "wrong-attempt")).isFalse();
        assertThat(this.store.undoImportCommitting(undoRun, undoCallId, "attempt-2")).isTrue();
        PendingToolCall restored = this.store.pendingRaw(undoRun, undoCallId);
        assertThat(restored.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(restored.getPreflight()).containsEntry("reportHash", "prep-old")
                .doesNotContainKey("submission");
        assertThat(this.store.decidedStatus(undoRun, undoCallId)).isNull();
        assertThat(this.store.importUndoRaw(undoRun, undoCallId)).isNull();
        this.redis.delete(List.of(this.store.pendingKey(undoRun), this.store.decidedKey(undoRun),
                this.store.claimKey(undoRun), this.store.importUndoKey(undoRun),
                RunStore.runScopedKey(RunStore.FENCE_RUN_PREFIX, undoRun)));
    }

    @Test
    void uncommittedCommittingPendingProjectsAsPendingWithoutSubmissionUntilVerified() throws Exception {
        PendingToolCall original = newPending();
        this.store.putPending(this.runId, original);
        String originalJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(original);
        assertThat(this.store.tryApplyImportCommittingDecision(this.runId, committingCopy(original, "attempt-p"),
                "attempt-p", originalJson).won()).isTrue();
        List<Boolean> committed = new ArrayList<>(List.of(false));
        this.store.setImportAcceptanceProjection(pending -> committed.getFirst());

        PendingToolCall projectedPending = this.store.pending(this.runId, this.toolCallId);
        assertThat(projectedPending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(projectedPending.getPreflight()).doesNotContainKey("submission");
        PendingToolCall batchPending = this.store.pendings(this.runId).getFirst();
        assertThat(batchPending.getStatus()).isEqualTo(PendingToolCall.PENDING);
        assertThat(batchPending.getPreflight()).doesNotContainKey("submission");

        committed.set(0, true);
        PendingToolCall projectedApproved = this.store.pending(this.runId, this.toolCallId);
        assertThat(projectedApproved.getStatus()).isEqualTo(PendingToolCall.APPROVED);
        assertThat(projectedApproved.isCommitting()).isFalse();
        assertThat(projectedApproved.getPreflight()).containsKey("submission");
    }

    @Test
    void activeCommitLeaseBlocksCancelSecondAcquireAndRecoveryUndo() throws Exception {
        PendingToolCall original = newPending();
        this.store.putPending(this.runId, original);
        String originalJson = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(original);
        assertThat(this.store.tryApplyImportCommittingDecision(this.runId, committingCopy(original, "attempt-lease"),
                "attempt-lease", originalJson).won()).isTrue();
        String token = UUID.randomUUID().toString();
        RunStore.ImportCommitLease lease = this.store.tryAcquireImportCommitLease(this.runId, this.toolCallId,
                "attempt-lease", List.of("file-a", "file-b"), token);
        assertThat(lease.acquired()).isTrue();
        assertThat(lease.token()).isEqualTo(token);
        assertThat(lease.fileIds()).containsExactly("file-a", "file-b");
        RunStore.ImportCommitLease conflict = this.store.tryAcquireImportCommitLease(this.runId, this.toolCallId,
                "attempt-other", List.of("file-c"), "other-token");
        assertThat(conflict.acquired()).isFalse();
        assertThat(conflict.attempt()).isEqualTo("attempt-lease");
        assertThat(conflict.fileIds()).containsExactly("file-a", "file-b");
        assertThat(this.store.hasActiveImportCommitLease(this.runId, this.toolCallId)).isTrue();
        assertThat(this.store.cancelPendings(this.runId)).isZero();
        assertThat(this.store.pendingRaw(this.runId, this.toolCallId).isCommitting()).isTrue();
        assertThat(this.store.importUndoRaw(this.runId, this.toolCallId)).isNotNull();
        assertThat(this.store.isPendingCancelled(this.runId, committingCopy(original, "attempt-lease"))).isFalse();
        assertThat(this.store.pendingRaw(this.runId, this.toolCallId).isCommitting()).isTrue();

        assertThat(this.store.releaseImportCommitLease(this.runId, this.toolCallId, "wrong-token")).isFalse();
        assertThat(this.store.releaseImportCommitLease(this.runId, this.toolCallId, token)).isTrue();
        assertThat(this.store.hasActiveImportCommitLease(this.runId, this.toolCallId)).isFalse();
        assertThat(this.store.tryAcquireImportCommitLease(this.runId, this.toolCallId, "attempt-recover",
                List.of(), "recover-token").acquired()).isTrue();
        assertThat(this.store.releaseImportCommitLease(this.runId, this.toolCallId, "recover-token")).isTrue();
    }

    private PendingToolCall newPending() {
        PendingToolCall pending = new PendingToolCall();
        pending.setToolCallId(this.toolCallId);
        pending.setName("start_precheck");
        pending.setType("function");
        pending.setKind(PendingToolCall.KIND_CONFIRM);
        pending.setStatus(PendingToolCall.PENDING);
        pending.setHostIssued(true);
        pending.setArguments("{\"taskId\":" + TASK_ID + "}");
        pending.setPreflight(new LinkedHashMap<>(Map.of("reportHash", "prep-old")));
        return pending;
    }

    private PendingToolCall committingCopy(PendingToolCall original, String attempt) {
        PendingToolCall copy = new PendingToolCall();
        copy.setToolCallId(original.getToolCallId());
        copy.setName(original.getName());
        copy.setType(original.getType());
        copy.setKind(original.getKind());
        copy.setArguments(original.getArguments());
        copy.setHostIssued(original.isHostIssued());
        copy.setStatus(PendingToolCall.APPROVED);
        copy.setAcceptance(PendingToolCall.ACCEPTANCE_COMMITTING);
        copy.setAcceptanceAttempt(attempt);
        copy.setReason("用户在确认门中批准");
        Map<String, Object> preflight = new LinkedHashMap<>(original.getPreflight());
        preflight.put("submission", Map.of("mode", "ZIP", "defCodes", List.of("A"), "files", List.of(),
                "serverFiles", List.of()));
        copy.setPreflight(preflight);
        return copy;
    }
}
