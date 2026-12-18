package com.example.configmgr.task.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.run.AiTaskCreationStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-task-creation-recovery-it;DB_CLOSE_DELAY=-1",
        "spring.data.redis.database=15",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/ai-task-creation-recovery-it-files"
})
class AiTaskCreationRecoveryTest {

    @Autowired
    private TaskService taskService;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private StringRedisTemplate redis;

    @MockitoSpyBean
    private AiTaskCreationStore taskCreationStore;

    private final List<String> redisKeys = new ArrayList<>();

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUpIdentity() {
        taskRepository.deleteAll();
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void cleanup() {
        taskRepository.deleteAll();
        for (String key : this.redisKeys) {
            redis.delete(key);
        }
        this.redisKeys.clear();
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void oldOwnerCommitsAfterTakeoverRecoveryConflictsOnPrimaryKeyAndReusesWinner() throws Exception {
        TaskService.CreateOutcome ownerOutcome = runCommitAfterTakeover(false);
        assertThat(ownerOutcome.reused()).isFalse();
        long winnerId = ownerOutcome.task().getId();
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(taskRepository.findById(winnerId)).isPresent();
    }

    @Test
    void oldOwnerCommitsAfterTakeoverRecoveryWithDifferentKeyConflicts() throws Exception {
        TaskService.CreateOutcome ownerOutcome = runCommitAfterTakeover(true);
        assertThat(ownerOutcome.reused()).isFalse();
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(taskRepository.findById(ownerOutcome.task().getId())).isPresent();
    }

    @Test
    void oldOwnerRollsBackAfterBindThenRecoveryUsesSamePrimaryKey() throws Exception {
        String runId = unique("run-rollback");
        String title = "回滚恢复任务";
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, runId);
        String slot = slot(runId);
        CountDownLatch bound = new CountDownLatch(1);
        doAnswer(invocation -> {
            if ("A-rollback".equals(Thread.currentThread().getName())) {
                Object real = invocation.callRealMethod();
                bound.countDown();
                throw new IllegalStateException("simulated rollback after bind");
            }
            return invocation.callRealMethod();
        }).when(this.taskCreationStore).isTaskIdBound(anyString(), anyString(), anyLong(), anyLong(), anyString());

        ExecutorService pool = Executors.newSingleThreadExecutor(r -> new Thread(r, "A-rollback"));
        try {
            Future<TaskService.CreateOutcome> ownerFuture = pool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, title, runId)));
            assertThat(bound.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(ownerFuture.get(10, TimeUnit.SECONDS)).as("A 绑定后异常必须回滚失败").isNull();
        } catch (java.util.concurrent.ExecutionException ex) {
            assertThat(ex.getCause()).isInstanceOf(RuntimeException.class);
        } finally {
            pool.shutdownNow();
        }
        assertThat(taskRepository.count()).as("A 回滚后数据库不得残留任务").isZero();
        Map<Object, Object> afterRollback = redis.opsForHash().entries(slot);
        assertThat(afterRollback).containsEntry("key", key);
        String taskId = String.valueOf(afterRollback.get("taskId"));
        assertThat(taskId).isNotBlank().isNotEqualTo("null");

        redis.opsForHash().put(slot, "leaseUntil", "0");
        TaskService.CreateOutcome recovered = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));

        assertThat(recovered.reused()).isFalse();
        assertThat(recovered.task().getId()).as("恢复必须复用 slot 已绑定的同一个主键").isEqualTo(Long.valueOf(taskId));
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(taskRepository.findById(Long.valueOf(taskId))).isPresent();
        Map<Object, Object> slotHash = redis.opsForHash().entries(slot);
        assertThat(slotHash).containsEntry("key", key)
                .containsEntry("target", taskId)
                .containsEntry("taskId", taskId)
                .containsEntry("epoch", "2")
                .doesNotContainKeys("pendingKey", "pendingTarget");
    }

    @Test
    void continuationAgainstExpiredBoundSlotWithDifferentTargetConflictsWithoutRecovery() {
        Task other = taskService.create(Task.TaskType.EXPORT, "其他目标");
        String runId = unique("run-cont-target-mismatch");
        String slot = slot(runId);
        String staleTitle = "已回滚创建";
        String staleKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, staleTitle, runId);
        TaskService.CreateOutcome created = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, staleTitle, runId));
        long staleId = created.task().getId();
        taskRepository.deleteById(staleId);
        taskRepository.flush();
        redis.opsForHash().put(slot, "leaseUntil", "0");

        assertThatThrownBy(() -> withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, "显式续接", runId, other.getId())))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("explicit continuation target");

        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(taskRepository.findById(other.getId())).isPresent();
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("key", staleKey)
                .containsEntry("taskId", String.valueOf(staleId))
                .containsEntry("epoch", "1")
                .doesNotContainKeys("pendingKey", "pendingTarget");
    }

    @Test
    void boundContinuationTargetDeletedIsTargetInvalidWithoutResurrection() {
        Task target = taskService.create(Task.TaskType.EXPORT, "被删除目标");
        long targetId = target.getId();
        String runId = unique("run-cont-deleted");
        String title = "删除后同目标续接";
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, runId);
        String slot = slot(runId);
        assertThat(withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId, targetId)).reused()).isTrue();
        taskRepository.deleteById(targetId);
        taskRepository.flush();
        redis.opsForHash().put(slot, "leaseUntil", "0");

        assertThatThrownBy(() -> withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId, targetId)))
                .isInstanceOfSatisfying(ConflictException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.TARGET_INVALID);
                    assertThat(ex.getMessage()).contains("does not exist");
                });
        assertThat(taskRepository.findById(targetId)).isEmpty();
        assertThat(taskRepository.count()).isZero();
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("key", key)
                .containsEntry("taskId", String.valueOf(targetId))
                .doesNotContainKeys("pendingKey", "pendingTarget");
    }

    @Test
    void boundContinuationTargetCompletedOrCancelledIsTargetInvalid() {
        Task target = taskService.create(Task.TaskType.EXPORT, "状态目标");
        long targetId = target.getId();
        String runId = unique("run-cont-status");
        String title = "状态目标续接";
        slot(runId);
        assertThat(withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId, targetId)).reused()).isTrue();

        target.setStatus(Task.TaskStatus.COMPLETED);
        taskRepository.save(target);
        taskRepository.flush();
        assertThatThrownBy(() -> withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId, targetId)))
                .isInstanceOfSatisfying(ConflictException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.TARGET_INVALID);
                    assertThat(ex.getMessage()).contains("COMPLETED");
                });
        assertThat(taskRepository.count()).isEqualTo(1L);

        Task reloaded = taskRepository.findById(targetId).orElseThrow();
        reloaded.setStatus(Task.TaskStatus.CANCELLED);
        taskRepository.save(reloaded);
        taskRepository.flush();
        assertThatThrownBy(() -> withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId, targetId)))
                .isInstanceOfSatisfying(ConflictException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.TARGET_INVALID);
                    assertThat(ex.getMessage()).contains("CANCELLED");
                });
        assertThat(taskRepository.count()).isEqualTo(1L);
    }

    @Test
    void boundContinuationTypeMismatchIsTargetInvalid() {
        Task exportTarget = taskService.create(Task.TaskType.EXPORT, "导出目标");
        String runId = unique("run-cont-import-request");
        String title = "导入类型续接";
        slot(runId);
        assertThat(withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, title, runId,
                exportTarget.getId())).reused()).isTrue();
        assertThatThrownBy(() -> withIdentity(() -> taskService.createIdempotent(Task.TaskType.IMPORT, title, runId,
                exportTarget.getId())))
                .isInstanceOfSatisfying(ConflictException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.TARGET_INVALID);
                    assertThat(ex.getMessage()).contains("is not an ACTIVE EXPORT task");
                });
        assertThat(taskRepository.count()).isEqualTo(1L);

        Task importTarget = taskService.create(Task.TaskType.IMPORT, "导入目标");
        String importRun = unique("run-cont-import-target");
        String importTitle = "目标类型不符续接";
        String importSlot = slot(importRun);
        String importKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, importTitle, importRun);
        AiTaskCreationStore.SlotView started = taskCreationStore.loadOrStart(importSlot, importKey, "",
                "seed-owner");
        assertThat(taskCreationStore.isTaskIdBound(importSlot, started.owner(), started.epoch(),
                importTarget.getId(), importKey)).isTrue();
        assertThatThrownBy(() -> withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT,
                importTitle, importRun, importTarget.getId())))
                .isInstanceOfSatisfying(ConflictException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.TARGET_INVALID);
                    assertThat(ex.getMessage()).contains("is not an ACTIVE EXPORT task");
                });
        assertThat(taskRepository.count()).isEqualTo(2L);
    }

    @Test
    void staleSnapshotAfterPendingPromotionUsesCurrentCanonicalKeyForNewKey() throws Exception {
        runStaleSnapshotAfterPendingPromotion(true);
    }

    @Test
    void staleSnapshotAfterPendingPromotionUsesCurrentCanonicalKeyForOldKey() throws Exception {
        runStaleSnapshotAfterPendingPromotion(false);
    }

    private void runStaleSnapshotAfterPendingPromotion(boolean cUsesNewKey) throws Exception {
        String runId = unique(cUsesNewKey ? "run-stale-new-key" : "run-stale-old-key");
        String titleA = "旧键任务";
        String titleB = "新键任务";
        String keyA = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleA, runId);
        String keyB = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleB, runId);
        String slot = slot(runId);
        CountDownLatch aBound = new CountDownLatch(1);
        CountDownLatch bTaken = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        CountDownLatch cLoaded = new CountDownLatch(1);
        CountDownLatch releaseC = new CountDownLatch(1);
        doAnswer(invocation -> {
            if ("A-rollback".equals(Thread.currentThread().getName())) {
                invocation.callRealMethod();
                aBound.countDown();
                throw new IllegalStateException("simulated rollback after bind");
            }
            return invocation.callRealMethod();
        }).when(this.taskCreationStore).isTaskIdBound(anyString(), anyString(), anyLong(), anyLong(), anyString());
        doAnswer(invocation -> {
            Object real = invocation.callRealMethod();
            if ("B-takeover".equals(Thread.currentThread().getName())) {
                bTaken.countDown();
                if (!releaseB.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for releaseB");
                }
            }
            return real;
        }).when(this.taskCreationStore).takeover(anyString(), any(), anyString(), anyString(), anyString());
        doAnswer(invocation -> {
            Object real = invocation.callRealMethod();
            if ("C-stale".equals(Thread.currentThread().getName())) {
                cLoaded.countDown();
                if (!releaseC.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for releaseC");
                }
            }
            return real;
        }).when(this.taskCreationStore).loadOrStart(anyString(), anyString(), anyString(), anyString());

        ExecutorService ownerPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "A-rollback"));
        ExecutorService takeoverPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "B-takeover"));
        ExecutorService stalePool = Executors.newSingleThreadExecutor(r -> new Thread(r, "C-stale"));
        try {
            Future<TaskService.CreateOutcome> ownerFuture = ownerPool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, titleA, runId)));
            assertThat(aBound.await(15, TimeUnit.SECONDS)).isTrue();
            try {
                ownerFuture.get(15, TimeUnit.SECONDS);
                throw new AssertionError("A bind 后异常必须失败回滚");
            } catch (java.util.concurrent.ExecutionException ex) {
                assertThat(ex.getCause()).isInstanceOf(RuntimeException.class);
            }
            assertThat(taskRepository.count()).isZero();
            Map<Object, Object> afterA = redis.opsForHash().entries(slot);
            String taskId = String.valueOf(afterA.get("taskId"));
            assertThat(taskId).isNotBlank().isNotEqualTo("null");
            assertThat(afterA).containsEntry("key", keyA).containsEntry("epoch", "1")
                    .doesNotContainKeys("pendingKey", "pendingTarget");
            redis.opsForHash().put(slot, "leaseUntil", "0");

            Future<TaskService.CreateOutcome> takeoverFuture = takeoverPool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, titleB, runId)));
            assertThat(bTaken.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(redis.opsForHash().entries(slot))
                    .as("B 接管只写 pending，canonical 仍为旧 K1")
                    .containsEntry("key", keyA)
                    .containsEntry("pendingKey", keyB)
                    .containsEntry("epoch", "2");

            String titleC = cUsesNewKey ? titleB : titleA;
            Future<TaskService.CreateOutcome> staleFuture = stalePool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, titleC, runId)));
            assertThat(cLoaded.await(15, TimeUnit.SECONDS)).isTrue();

            releaseB.countDown();
            TaskService.CreateOutcome takeoverOutcome = takeoverFuture.get(15, TimeUnit.SECONDS);
            assertThat(takeoverOutcome.reused()).isFalse();
            assertThat(takeoverOutcome.task().getId()).isEqualTo(Long.valueOf(taskId));
            assertThat(taskRepository.count()).isEqualTo(1L);
            assertThat(redis.opsForHash().entries(slot))
                    .containsEntry("key", keyB)
                    .containsEntry("target", taskId)
                    .containsEntry("taskId", taskId)
                    .containsEntry("epoch", "2")
                    .doesNotContainKeys("pendingKey", "pendingTarget");

            releaseC.countDown();
            TaskService.CreateOutcome staleOutcome = null;
            Exception staleError = null;
            try {
                staleOutcome = staleFuture.get(15, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException ex) {
                staleError = ex.getCause() instanceof Exception cause ? cause : ex;
            }
            if (cUsesNewKey) {
                assertThat(staleError).isNull();
                assertThat(staleOutcome.reused()).as("当前 canonical 已提升为 K2，同 key C 必须复用 X").isTrue();
                assertThat(staleOutcome.task().getId()).isEqualTo(Long.valueOf(taskId));
            } else {
                assertThat(staleError).isInstanceOf(ConflictException.class);
                assertThat(staleError.getMessage()).contains("already created in this turn");
            }
            assertThat(taskRepository.count()).as("并发交错后数据库仍只有 X").isEqualTo(1L);
            assertThat(taskRepository.findById(Long.valueOf(taskId))).isPresent();
        } finally {
            releaseB.countDown();
            releaseC.countDown();
            ownerPool.shutdownNow();
            takeoverPool.shutdownNow();
            stalePool.shutdownNow();
        }
    }

    @Test
    void visibleTaskWithExpiredStalePendingReusesCanonicalKeyWithoutWaitingAndCleansPending() {
        String runId = unique("run-visible-stale-reuse");
        String title = "可见残留待决复用";
        String slot = slot(runId);
        TaskService.CreateOutcome created = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
        long taskId = created.task().getId();
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, runId);
        String pendingKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, "残留另一标题", runId);
        attachStaleExpiredPending(slot, key, String.valueOf(taskId), pendingKey);

        long startedAt = System.nanoTime();
        TaskService.CreateOutcome reused = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertThat(reused.reused()).isTrue();
        assertThat(reused.task().getId()).isEqualTo(taskId);
        assertThat(elapsedMillis).as("可见任务不得等待 20s 重试").isLessThan(2_000L);
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("key", key)
                .containsEntry("target", String.valueOf(taskId))
                .containsEntry("taskId", String.valueOf(taskId))
                .containsEntry("epoch", "2")
                .doesNotContainKeys("pendingKey", "pendingTarget", "owner", "leaseUntil");
    }

    @Test
    void visibleTaskWithExpiredStalePendingConflictsOrContinuesByCanonicalKey() {
        String runId = unique("run-visible-stale-conflict");
        String title = "可见残留待决冲突";
        String slot = slot(runId);
        TaskService.CreateOutcome created = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
        long taskId = created.task().getId();
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, runId);
        String pendingKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, "残留键", runId);
        attachStaleExpiredPending(slot, key, String.valueOf(taskId), pendingKey);

        long conflictStarted = System.nanoTime();
        assertThatThrownBy(() -> withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, "异键标题", runId)))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("already created in this turn");
        long conflictElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - conflictStarted);
        assertThat(conflictElapsed).isLessThan(2_000L);
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("key", key)
                .containsEntry("taskId", String.valueOf(taskId))
                .doesNotContainKeys("pendingKey", "pendingTarget", "owner", "leaseUntil");

        String continuationRun = unique("run-visible-stale-continuation");
        String continuationTitle = "可见残留待决续接";
        String continuationSlot = slot(continuationRun);
        String continuationKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, continuationTitle,
                continuationRun);
        assertThat(withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, continuationTitle,
                continuationRun, taskId)).reused()).isTrue();
        String continuationPendingKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, "续接残留",
                continuationRun);
        attachStaleExpiredPending(continuationSlot, continuationKey, String.valueOf(taskId),
                continuationPendingKey);

        long continuationStarted = System.nanoTime();
        TaskService.CreateOutcome reused = withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT,
                continuationTitle, continuationRun, taskId));
        long continuationElapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - continuationStarted);
        assertThat(reused.reused()).isTrue();
        assertThat(reused.task().getId()).isEqualTo(taskId);
        assertThat(continuationElapsed).isLessThan(2_000L);
        assertThat(taskRepository.count()).as("DB 仍只有 X").isEqualTo(1L);
        assertThat(redis.opsForHash().entries(continuationSlot))
                .containsEntry("key", continuationKey)
                .containsEntry("taskId", String.valueOf(taskId))
                .doesNotContainKeys("pendingKey", "pendingTarget", "owner", "leaseUntil");
    }

    @Test
    void visibleStalePendingCleanupExceptionStillReusesCanonicalKeyAndWarns() {
        String runId = unique("run-visible-cleanup-throw");
        String title = "清理异常仍复用";
        String slot = slot(runId);
        TaskService.CreateOutcome created = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
        long taskId = created.task().getId();
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, runId);
        String pendingKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, "清理异常残留", runId);
        attachStaleExpiredPending(slot, key, String.valueOf(taskId), pendingKey);
        IllegalStateException cleanupFailure = new IllegalStateException("simulated visible cleanup failure");
        doAnswer(invocation -> {
            throw cleanupFailure;
        }).when(this.taskCreationStore).isPendingClearedAndReleased(anyString(), anyString(), anyLong());
        ListAppender<ILoggingEvent> logs = attachTaskServiceLogs();
        try {
            long startedAt = System.nanoTime();
            TaskService.CreateOutcome reused = withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            assertThat(reused.reused()).isTrue();
            assertThat(reused.task().getId()).isEqualTo(taskId);
            assertThat(elapsedMillis).isLessThan(2_000L);
        } finally {
            detachTaskServiceLogs(logs);
        }
        assertThat(taskRepository.count()).isEqualTo(1L);
        ILoggingEvent warn = findWarn(logs, "visible slot pending cleanup failed");
        assertThat(warn.getThrowableProxy()).isNotNull();
        assertThat(warn.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("key", key)
                .containsEntry("taskId", String.valueOf(taskId))
                .containsEntry("pendingKey", pendingKey);
    }

    @Test
    void visibleStalePendingCleanupFalseStillConflictsByCanonicalKeyAndWarns() {
        String runId = unique("run-visible-cleanup-false");
        String title = "清理未生效仍冲突";
        String slot = slot(runId);
        TaskService.CreateOutcome created = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
        long taskId = created.task().getId();
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, runId);
        String pendingKey = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, "清理未生效残留", runId);
        attachStaleExpiredPending(slot, key, String.valueOf(taskId), pendingKey);
        doAnswer(invocation -> false)
                .when(this.taskCreationStore).isPendingClearedAndReleased(anyString(), anyString(), anyLong());
        ListAppender<ILoggingEvent> logs = attachTaskServiceLogs();
        try {
            long startedAt = System.nanoTime();
            assertThatThrownBy(() -> withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, "异键清理未生效", runId)))
                    .isInstanceOf(ConflictException.class)
                    .hasMessageContaining("already created in this turn");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)).isLessThan(2_000L);
        } finally {
            detachTaskServiceLogs(logs);
        }
        assertThat(taskRepository.count()).isEqualTo(1L);
        ILoggingEvent warn = findWarn(logs, "visible slot pending cleanup did not apply");
        assertThat(warn.getLevel()).isEqualTo(Level.WARN);
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("key", key)
                .containsEntry("taskId", String.valueOf(taskId))
                .containsEntry("pendingKey", pendingKey);
    }

    @Test
    void startLeaseFailureUnboundCleanupExceptionPreservesOriginalException() {
        String runId = unique("run-startlease-cleanup-unbound");
        String title = "未绑定清理异常保留";
        String slot = slot(runId);
        AiStateUnavailableException original = new AiStateUnavailableException(
                "simulated startLease failure", new IllegalStateException("scheduler rejected"));
        IllegalStateException cleanupFailure = new IllegalStateException("simulated abort cleanup failure");
        doAnswer(invocation -> {
            throw original;
        }).when(this.taskCreationStore).startLease(anyString(), anyString(), anyLong());
        doAnswer(invocation -> {
            throw cleanupFailure;
        }).when(this.taskCreationStore).isUnboundAborted(anyString(), anyString(), anyLong(), anyString(), anyString());
        ListAppender<ILoggingEvent> logs = attachTaskServiceLogs();
        try {
            assertThatThrownBy(() -> withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, title, runId)))
                    .satisfies(ex -> {
                        assertThat(ex).isSameAs(original);
                        assertThat(ex).isInstanceOfSatisfying(AiStateUnavailableException.class, coded ->
                                assertThat(coded.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE));
                        assertThat(ex.getCause()).isSameAs(original.getCause());
                        assertThat(ex.getSuppressed()).contains(cleanupFailure);
                    });
        } finally {
            detachTaskServiceLogs(logs);
        }
        assertThat(taskRepository.count()).isZero();
        assertThat(redis.hasKey(slot)).as("清理失败时槽保持原状，不被伪装成清理成功").isTrue();
        ILoggingEvent warn = findWarn(logs, "unbound slot cleanup failed");
        assertThat(warn.getThrowableProxy()).isNotNull();
        assertThat(warn.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
    }

    @Test
    void startLeaseFailureBoundPendingCleanupExceptionPreservesOriginalException() {
        Task placeholder = taskService.create(Task.TaskType.EXPORT, "绑定清理占位");
        long taskId = placeholder.getId();
        taskRepository.deleteById(taskId);
        taskRepository.flush();
        String runId = unique("run-startlease-cleanup-bound");
        String titleA = "绑定清理旧题";
        String keyA = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleA, runId);
        String slot = slot(runId);
        AiTaskCreationStore.SlotView started = taskCreationStore.loadOrStart(slot, keyA, "", "seed-owner");
        assertThat(taskCreationStore.isTaskIdBound(slot, started.owner(), started.epoch(), taskId, keyA)).isTrue();
        redis.opsForHash().put(slot, "leaseUntil", "0");
        AiStateUnavailableException original = new AiStateUnavailableException(
                "simulated bound startLease failure", new IllegalStateException("scheduler rejected"));
        IllegalStateException cleanupFailure = new IllegalStateException("simulated pending cleanup failure");
        doAnswer(invocation -> {
            throw original;
        }).when(this.taskCreationStore).startLease(anyString(), anyString(), anyLong());
        doAnswer(invocation -> {
            throw cleanupFailure;
        }).when(this.taskCreationStore).isPendingClearedAndReleased(anyString(), anyString(), anyLong());
        ListAppender<ILoggingEvent> logs = attachTaskServiceLogs();
        String titleB = "绑定清理新题";
        try {
            assertThatThrownBy(() -> withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, titleB, runId)))
                    .satisfies(ex -> {
                        assertThat(ex).isSameAs(original);
                        assertThat(ex).isInstanceOfSatisfying(AiStateUnavailableException.class, coded ->
                                assertThat(coded.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE));
                        assertThat(ex.getCause()).isSameAs(original.getCause());
                        assertThat(ex.getSuppressed()).contains(cleanupFailure);
                    });
        } finally {
            detachTaskServiceLogs(logs);
        }
        assertThat(taskRepository.count()).isZero();
        Map<Object, Object> entries = redis.opsForHash().entries(slot);
        assertThat(entries)
                .containsEntry("key", keyA)
                .containsEntry("taskId", String.valueOf(taskId))
                .containsEntry("epoch", "2")
                .containsEntry("pendingKey", TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleB, runId));
        assertThat(String.valueOf(entries.get("owner"))).isNotBlank();
        ILoggingEvent warn = findWarn(logs, "pending cleanup failed");
        assertThat(warn.getThrowableProxy()).isNotNull();
        assertThat(warn.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
    }

    @Test
    void visibleSlotWithMismatchedCurrentTaskIdFailsClosed() {
        String runId = unique("run-visible-taskid-mismatch");
        String title = "当前槽任务号不一致";
        String slot = slot(runId);
        TaskService.CreateOutcome created = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
        long taskId = created.task().getId();
        AiTaskCreationStore.SlotView mismatched = new AiTaskCreationStore.SlotView(
                AiTaskCreationStore.Status.BOUND_ACTIVE, "BOUND_ACTIVE", "other-key", "other-target",
                String.valueOf(taskId + 1000L), "other-owner", 1L, Long.MAX_VALUE, "", "");
        doAnswer(invocation -> mismatched).when(this.taskCreationStore).readSlot(anyString());

        assertThatThrownBy(() -> withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId)))
                .isInstanceOfSatisfying(AiStateUnavailableException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE);
                    assertThat(ex.getMessage()).contains("state is unknown");
                });
        assertThat(taskRepository.count()).as("不得新建、复用或恢复任务").isEqualTo(1L);
        assertThat(taskRepository.findById(taskId)).isPresent();
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("taskId", String.valueOf(taskId))
                .doesNotContainKeys("pendingKey", "pendingTarget");
    }

    @Test
    void visibleSlotWithMissingCurrentTaskIdFailsClosed() {
        String runId = unique("run-visible-taskid-missing");
        String title = "当前槽任务号缺失";
        String slot = slot(runId);
        TaskService.CreateOutcome created = withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
        long taskId = created.task().getId();
        AiTaskCreationStore.SlotView missing = new AiTaskCreationStore.SlotView(
                AiTaskCreationStore.Status.BOUND_ACTIVE, "BOUND_ACTIVE", "other-key", "other-target",
                "", "other-owner", 1L, Long.MAX_VALUE, "", "");
        doAnswer(invocation -> missing).when(this.taskCreationStore).readSlot(anyString());

        assertThatThrownBy(() -> withIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, title, runId)))
                .isInstanceOfSatisfying(AiStateUnavailableException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE);
                    assertThat(ex.getMessage()).contains("state is unknown");
                });
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(taskRepository.findById(taskId)).isPresent();
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("taskId", String.valueOf(taskId))
                .doesNotContainKeys("pendingKey", "pendingTarget");
    }

    @Test
    void startLeaseCapacityRejectionCleansUnboundSlotAndAllowsRetry() throws Exception {
        String capacitySlot = slot(unique("run-capacity-unbound-dummy"));
        AiTaskCreationStore.SlotView capacityView = taskCreationStore.loadOrStart(capacitySlot, "cap-key", "",
                "cap-owner");
        List<AiTaskCreationStore.LeaseHandle> fillers = fillLeaseCapacity(capacitySlot, capacityView);
        String runId = unique("run-capacity-unbound");
        String title = "容量拒绝未绑定";
        String slot = slot(runId);
        try {
            assertThatThrownBy(() -> withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, title, runId)))
                    .isInstanceOfSatisfying(AiStateUnavailableException.class, ex ->
                            assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE));
            assertThat(redis.hasKey(slot)).as("未绑定槽必须被 abortUnbound 清理").isFalse();
            assertThat(taskRepository.count()).isZero();
            closeAll(fillers);
            TaskService.CreateOutcome retried = withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, title, runId));
            assertThat(retried.reused()).isFalse();
            assertThat(retried.task().getId()).isPositive();
            assertThat(taskRepository.count()).isEqualTo(1L);
        } finally {
            closeAll(fillers);
        }
    }

    @Test
    void startLeaseCapacityRejectionCleansBoundPendingAndAllowsRecovery() throws Exception {
        Task placeholder = taskService.create(Task.TaskType.EXPORT, "占用占位");
        long taskId = placeholder.getId();
        taskRepository.deleteById(taskId);
        taskRepository.flush();
        String runId = unique("run-capacity-bound");
        String titleA = "绑定待清题";
        String keyA = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleA, runId);
        String slot = slot(runId);
        AiTaskCreationStore.SlotView started = taskCreationStore.loadOrStart(slot, keyA, "", "seed-owner");
        assertThat(taskCreationStore.isTaskIdBound(slot, started.owner(), started.epoch(), taskId, keyA)).isTrue();
        redis.opsForHash().put(slot, "leaseUntil", "0");

        String capacitySlot = slot(unique("run-capacity-bound-dummy"));
        AiTaskCreationStore.SlotView capacityView = taskCreationStore.loadOrStart(capacitySlot, "cap-key", "",
                "cap-owner");
        List<AiTaskCreationStore.LeaseHandle> fillers = fillLeaseCapacity(capacitySlot, capacityView);
        String titleB = "容量拒绝已绑定";
        try {
            assertThatThrownBy(() -> withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, titleB, runId)))
                    .isInstanceOfSatisfying(AiStateUnavailableException.class, ex ->
                            assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE));
            assertThat(redis.opsForHash().entries(slot))
                    .containsEntry("key", keyA)
                    .containsEntry("target", String.valueOf(taskId))
                    .containsEntry("taskId", String.valueOf(taskId))
                    .containsEntry("epoch", "2")
                    .doesNotContainKeys("pendingKey", "pendingTarget", "owner", "leaseUntil");
            assertThat(taskRepository.count()).isZero();
            closeAll(fillers);
            TaskService.CreateOutcome recovered = withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, titleB, runId));
            assertThat(recovered.reused()).isFalse();
            assertThat(recovered.task().getId()).isEqualTo(taskId);
            assertThat(taskRepository.count()).isEqualTo(1L);
            assertThat(redis.opsForHash().entries(slot))
                    .containsEntry("key", TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleB, runId))
                    .containsEntry("taskId", String.valueOf(taskId))
                    .doesNotContainKeys("pendingKey", "pendingTarget");
        } finally {
            closeAll(fillers);
        }
    }

    @Test
    void oldUnboundOwnerLosesBindAfterTakeoverAndRollsBack() throws Exception {
        String runId = unique("run-unbound-takeover");
        String titleA = "A未绑定任务";
        String titleB = "B接管任务";
        String keyB = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleB, runId);
        String slot = slot(runId);
        CountDownLatch atBind = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch bTookOver = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        CountDownLatch aRetriedAfterRollback = new CountDownLatch(1);
        AtomicInteger aLoads = new AtomicInteger();
        doAnswer(invocation -> {
            if ("A-unbound".equals(Thread.currentThread().getName())) {
                atBind.countDown();
                if (!releaseA.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for releaseA");
                }
            }
            return invocation.callRealMethod();
        }).when(this.taskCreationStore).isTaskIdBound(anyString(), anyString(), anyLong(), anyLong(), anyString());
        doAnswer(invocation -> {
            Object real = invocation.callRealMethod();
            if ("B-takeover".equals(Thread.currentThread().getName())) {
                bTookOver.countDown();
                if (!releaseB.await(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for releaseB");
                }
            }
            return real;
        }).when(this.taskCreationStore).takeover(anyString(), any(), anyString(), anyString(), anyString());
        doAnswer(invocation -> {
            Object real = invocation.callRealMethod();
            if ("A-unbound".equals(Thread.currentThread().getName()) && aLoads.incrementAndGet() > 1) {
                aRetriedAfterRollback.countDown();
            }
            return real;
        }).when(this.taskCreationStore).loadOrStart(anyString(), anyString(), anyString(), anyString());

        ExecutorService ownerPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "A-unbound"));
        ExecutorService takeoverPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "B-takeover"));
        Future<TaskService.CreateOutcome> ownerFuture;
        Future<TaskService.CreateOutcome> takeoverFuture;
        TaskService.CreateOutcome takeoverOutcome;
        try {
            ownerFuture = ownerPool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, titleA, runId)));
            assertThat(atBind.await(15, TimeUnit.SECONDS)).isTrue();
            redis.opsForHash().put(slot, "leaseUntil", "0");
            takeoverFuture = takeoverPool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, titleB, runId)));
            assertThat(bTookOver.await(15, TimeUnit.SECONDS))
                    .as("B 必须完成 takeover 并推进 epoch 后才允许 A 继续")
                    .isTrue();
            Map<Object, Object> afterTakeover = redis.opsForHash().entries(slot);
            assertThat(afterTakeover)
                    .containsEntry("key", keyB)
                    .containsEntry("target", "")
                    .containsEntry("epoch", "2");
            assertThat(String.valueOf(afterTakeover.get("owner"))).isNotBlank();
            releaseA.countDown();
            assertThat(aRetriedAfterRollback.await(15, TimeUnit.SECONDS))
                    .as("A 旧 epoch bind 失败并回滚后重试才释放 B").isTrue();
            releaseB.countDown();
            takeoverOutcome = takeoverFuture.get(15, TimeUnit.SECONDS);
            assertThat(takeoverOutcome.reused()).isFalse();
            assertThat(taskRepository.count()).as("B 接管并提交后数据库只有 B 的任务").isEqualTo(1L);
            try {
                TaskService.CreateOutcome outcome = ownerFuture.get(15, TimeUnit.SECONDS);
                assertThat(outcome).as("旧 owner 因 key 不同必须冲突失败").isNull();
            } catch (java.util.concurrent.ExecutionException ex) {
                assertThat(ex.getCause()).isInstanceOf(ConflictException.class);
            }
        } finally {
            releaseA.countDown();
            releaseB.countDown();
            ownerPool.shutdownNow();
            takeoverPool.shutdownNow();
        }
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(taskRepository.findAll()).extracting(Task::getTitle).containsExactly("B接管任务");
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("key", keyB)
                .containsEntry("target", String.valueOf(takeoverOutcome.task().getId()))
                .containsEntry("taskId", String.valueOf(takeoverOutcome.task().getId()))
                .containsEntry("epoch", "2");
    }

    private TaskService.CreateOutcome runCommitAfterTakeover(boolean differentKeyOnRecovery) throws Exception {
        String runId = unique(differentKeyOnRecovery ? "run-a-commit-diff-key" : "run-a-commit-same-key");
        String titleA = "A先提交任务";
        String keyA = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleA, runId);
        String titleB = differentKeyOnRecovery ? "B异键恢复" : titleA;
        String keyB = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, titleB, runId);
        String slot = slot(runId);
        CountDownLatch aBound = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch bTaken = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        doAnswer(invocation -> {
            if ("A-commit".equals(Thread.currentThread().getName())) {
                Object real = invocation.callRealMethod();
                aBound.countDown();
                if (!releaseA.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for releaseA");
                }
                return real;
            }
            return invocation.callRealMethod();
        }).when(this.taskCreationStore).isTaskIdBound(anyString(), anyString(), anyLong(), anyLong(), anyString());
        doAnswer(invocation -> {
            if ("B-recover".equals(Thread.currentThread().getName())) {
                Object real = invocation.callRealMethod();
                bTaken.countDown();
                if (!releaseB.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for releaseB");
                }
                return real;
            }
            return invocation.callRealMethod();
        }).when(this.taskCreationStore).takeover(anyString(), org.mockito.ArgumentMatchers.any(),
                anyString(), anyString(), anyString());

        ExecutorService ownerPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "A-commit"));
        ExecutorService recoveryPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "B-recover"));
        try {
            Future<TaskService.CreateOutcome> ownerFuture = ownerPool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, titleA, runId)));
            assertThat(aBound.await(10, TimeUnit.SECONDS)).isTrue();
            Map<Object, Object> boundBeforeTakeover = redis.opsForHash().entries(slot);
            String taskId = String.valueOf(boundBeforeTakeover.get("taskId"));
            assertThat(taskId).isNotBlank().isNotEqualTo("null");
            assertThat(boundBeforeTakeover).containsEntry("key", keyA).containsEntry("epoch", "1");
            redis.opsForHash().put(slot, "leaseUntil", "0");

            Future<TaskService.CreateOutcome> recoveryFuture = recoveryPool.submit(() ->
                    withIdentity(() -> taskService.createIdempotent(Task.TaskType.EXPORT, titleB, runId)));
            assertThat(bTaken.await(10, TimeUnit.SECONDS)).isTrue();
            Map<Object, Object> duringTakeover = redis.opsForHash().entries(slot);
            assertThat(duringTakeover)
                    .as("接管只写 pending，不提前覆盖 canonical")
                    .containsEntry("key", keyA)
                    .containsEntry("target", taskId)
                    .containsEntry("taskId", taskId)
                    .containsEntry("epoch", "2")
                    .containsEntry("pendingKey", keyB)
                    .containsEntry("pendingTarget", "");
            assertThat(taskRepository.count()).as("A 事务尚未提交，B 尚不可见任务").isZero();

            releaseA.countDown();
            TaskService.CreateOutcome committed = ownerFuture.get(15, TimeUnit.SECONDS);
            assertThat(committed.reused()).isFalse();
            assertThat(String.valueOf(committed.task().getId())).isEqualTo(taskId);
            assertThat(taskRepository.count()).isEqualTo(1L);

            releaseB.countDown();
            TaskService.CreateOutcome recovered;
            Exception recoveryError = null;
            try {
                recovered = recoveryFuture.get(15, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException ex) {
                recovered = null;
                recoveryError = ex.getCause() instanceof Exception cause ? cause : ex;
            }

            if (differentKeyOnRecovery) {
                assertThat(recoveryError).isInstanceOf(ConflictException.class);
            } else {
                assertThat(recoveryError).isNull();
                assertThat(recovered.reused()).isTrue();
                assertThat(recovered.task().getId()).isEqualTo(committed.task().getId());
            }
            assertThat(taskRepository.count()).as("同主键 fence：数据库始终只有一个任务").isEqualTo(1L);
            assertThat(taskRepository.findById(committed.task().getId())).isPresent();
            Map<Object, Object> afterConflict = redis.opsForHash().entries(slot);
            assertThat(afterConflict)
                    .as("主键冲突清理后保留原 canonical，清掉 pending")
                    .containsEntry("key", keyA)
                    .containsEntry("target", taskId)
                    .containsEntry("taskId", taskId)
                    .containsEntry("epoch", "2")
                    .doesNotContainKeys("pendingKey", "pendingTarget", "owner", "leaseUntil");

            TaskService.CreateOutcome thirdSameKey = withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, titleA, runId));
            assertThat(thirdSameKey.reused()).isTrue();
            assertThat(thirdSameKey.task().getId()).isEqualTo(committed.task().getId());
            assertThatThrownBy(() -> withIdentity(() ->
                    taskService.createIdempotent(Task.TaskType.EXPORT, "第三调用异标题", runId)))
                    .isInstanceOf(ConflictException.class);
            assertThat(taskRepository.count()).as("第三调用后仍只有原任务").isEqualTo(1L);
            return committed;
        } finally {
            releaseA.countDown();
            releaseB.countDown();
            ownerPool.shutdownNow();
            recoveryPool.shutdownNow();
        }
    }

    private static ListAppender<ILoggingEvent> attachTaskServiceLogs() {
        Logger logger = (Logger) LoggerFactory.getLogger(TaskService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachTaskServiceLogs(ListAppender<ILoggingEvent> appender) {
        Logger logger = (Logger) LoggerFactory.getLogger(TaskService.class);
        logger.detachAppender(appender);
    }

    private static ILoggingEvent findWarn(ListAppender<ILoggingEvent> appender, String fragment) {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .filter(event -> event.getFormattedMessage().contains(fragment))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing WARN log fragment: " + fragment));
    }

    private void attachStaleExpiredPending(String slot, String canonicalKey, String taskId, String pendingKey) {
        AiTaskCreationStore.SlotView active = this.taskCreationStore.readSlot(slot);
        assertThat(active.status()).isEqualTo(AiTaskCreationStore.Status.BOUND_ACTIVE);
        assertThat(active.key()).isEqualTo(canonicalKey);
        assertThat(active.taskId()).isEqualTo(taskId);
        this.redis.opsForHash().put(slot, "leaseUntil", "0");
        AiTaskCreationStore.SlotView expired = this.taskCreationStore.readSlot(slot);
        assertThat(expired.status()).isEqualTo(AiTaskCreationStore.Status.BOUND_EXPIRED);
        AiTaskCreationStore.TakeoverResult taken = this.taskCreationStore.takeover(slot, expired, "stale-owner",
                pendingKey, "");
        assertThat(taken.takenOver()).isTrue();
        this.redis.opsForHash().put(slot, "leaseUntil", "0");
        assertThat(this.redis.opsForHash().entries(slot))
                .containsEntry("key", canonicalKey)
                .containsEntry("target", taskId)
                .containsEntry("taskId", taskId)
                .containsEntry("owner", "stale-owner")
                .containsEntry("pendingKey", pendingKey)
                .containsEntry("epoch", "2");
    }

    private List<AiTaskCreationStore.LeaseHandle> fillLeaseCapacity(String capacitySlot,
                                                                    AiTaskCreationStore.SlotView view) {
        List<AiTaskCreationStore.LeaseHandle> handles = new ArrayList<>();
        for (int index = 0; index < 32; index++) {
            handles.add(this.taskCreationStore.startLease(capacitySlot, view.owner(), view.epoch()));
        }
        return handles;
    }

    private static void closeAll(List<AiTaskCreationStore.LeaseHandle> handles) {
        for (AiTaskCreationStore.LeaseHandle handle : handles) {
            handle.close();
        }
    }

    private String slot(String runId) {
        String slot = AiTaskCreationStore.runSlotKey(runId);
        redisKeys.add(slot);
        return slot;
    }

    private static <T> T withIdentity(java.util.function.Supplier<T> action) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            return action.get();
        }
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }
}
