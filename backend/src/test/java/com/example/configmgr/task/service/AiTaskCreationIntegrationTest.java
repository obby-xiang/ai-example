package com.example.configmgr.task.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.AiTaskCreationStore;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-task-creation-it;DB_CLOSE_DELAY=-1",
        "spring.data.redis.database=15",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/ai-task-creation-it-files"
})
class AiTaskCreationIntegrationTest {

    @Autowired
    private TaskService taskService;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private TaskItemRepository taskItemRepository;

    @Autowired
    private TaskFileRepository taskFileRepository;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private JobHeartbeatRegistry heartbeatRegistry;

    @Autowired
    private JobItemRepository jobItemRepository;

    @Autowired
    private ValidationIssueRepository issueRepository;

    @Autowired
    private ConfigStagingRowRepository stagingRowRepository;

    @Autowired
    private FileStorageService fileStorage;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private AiTaskCreationStore taskCreationStore;

    @Autowired
    private RunStore runStore;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private DataSource dataSource;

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
    void newCreationUsesRedisSlotAndDoesNotWriteAiMetadataToTask() throws Exception {
        String runId = unique("run-new");
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, "导出任务", runId);
        String slot = slot(runId);

        TaskService.CreateOutcome outcome;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            outcome = taskService.createIdempotent(Task.TaskType.EXPORT, "导出任务", runId);
        }

        assertThat(outcome.reused()).isFalse();
        assertThat(outcome.task().getId()).isPositive();
        Task stored = taskRepository.findById(outcome.task().getId()).orElseThrow();
        assertThat(stored.getSettingsJson()).as("AI 创建元数据不得写入业务 settings_json")
                .satisfiesAnyOf(json -> assertThat(json).isNull(), json -> assertThat(json).doesNotContain(
                        "aiCreateKey", "aiCreateRun", "aiCreateRuns"));
        Map<Object, Object> hash = redis.opsForHash().entries(slot);
        assertThat(hash).as("run 槽应保存 canonical 绑定事实")
                .containsEntry("key", key)
                .containsEntry("target", String.valueOf(outcome.task().getId()))
                .containsEntry("taskId", String.valueOf(outcome.task().getId()));
        assertThat(redis.getExpire(slot)).as("槽 TTL 应为会话内容 TTL（新桶不得 PERSIST）").isPositive();
        long expectedTtl = new com.example.configmgr.ai.config.AiProperties().getEffectiveSessionContentTtl()
                .getSeconds();
        assertThat(redis.getExpire(slot, TimeUnit.SECONDS)).isBetween(expectedTtl - 30, expectedTtl);
    }

    @Test
    void sameRunDifferentKeyConflictsAndSameKeyReuses() {
        String runId = unique("run-conflict");
        slot(runId);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            TaskService.CreateOutcome first = taskService.createIdempotent(
                    Task.TaskType.EXPORT, "同轮任务", runId);
            TaskService.CreateOutcome retry = taskService.createIdempotent(
                    Task.TaskType.EXPORT, "同轮任务", runId);
            assertThat(retry.reused()).isTrue();
            assertThat(retry.task().getId()).isEqualTo(first.task().getId());
            assertThatThrownBy(() -> taskService.createIdempotent(Task.TaskType.EXPORT, "同轮另一标题", runId))
                    .isInstanceOf(ConflictException.class)
                    .hasMessageContaining("already created in this turn");
        }
        assertThat(taskRepository.count()).isEqualTo(1L);
    }

    @Test
    void continuationThenNewWithSameKeyReusesTheContinuedTarget() {
        Task existing = taskService.create(Task.TaskType.EXPORT, "导出任务");
        String runId = unique("run-continuation-new");
        slot(runId);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            TaskService.CreateOutcome continued = taskService.createIdempotent(
                    Task.TaskType.EXPORT, "导出任务", runId, existing.getId());
            assertThat(continued.reused()).isTrue();
            assertThat(continued.task().getId()).isEqualTo(existing.getId());

            TaskService.CreateOutcome fresh = taskService.createIdempotent(
                    Task.TaskType.EXPORT, "导出任务", runId);
            assertThat(fresh.reused()).as("continuation 先形成槽后，同 key NEW 必须复用同目标")
                    .isTrue();
            assertThat(fresh.task().getId()).isEqualTo(existing.getId());
        }
        assertThat(taskRepository.count()).as("不得创建第二个任务").isEqualTo(1L);
        Task stored = taskRepository.findById(existing.getId()).orElseThrow();
        assertThat(stored.getSettingsJson()).as("continuation 映射不写业务 settings")
                .satisfiesAnyOf(json -> assertThat(json).isNull(),
                        json -> assertThat(json).doesNotContain("aiCreateRuns"));
    }

    @Test
    void continuationSameKeyReusesDifferentKeyOrTargetConflicts() {
        Task first = taskService.create(Task.TaskType.EXPORT, "目标A");
        Task second = taskService.create(Task.TaskType.EXPORT, "目标B");
        String runId = unique("run-continuation-conflict");
        String slotKey = slot(runId);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            TaskService.CreateOutcome continued = taskService.createIdempotent(
                    Task.TaskType.EXPORT, "续接标题", runId, first.getId());
            assertThat(continued.reused()).isTrue();
            TaskService.CreateOutcome retry = taskService.createIdempotent(
                    Task.TaskType.EXPORT, "续接标题", runId, first.getId());
            assertThat(retry.reused()).isTrue();
            assertThat(retry.task().getId()).isEqualTo(first.getId());
            assertThatThrownBy(() -> taskService.createIdempotent(
                    Task.TaskType.EXPORT, "另一个标题", runId, first.getId()))
                    .isInstanceOf(ConflictException.class)
                    .hasMessageContaining("already created in this turn");
            assertThatThrownBy(() -> taskService.createIdempotent(
                    Task.TaskType.EXPORT, "续接标题", runId, second.getId()))
                    .isInstanceOf(ConflictException.class)
                    .hasMessageContaining("explicit continuation target");
            assertThat(redis.opsForHash().entries(slotKey))
                    .containsEntry("taskId", String.valueOf(first.getId()))
                    .containsEntry("target", String.valueOf(first.getId()));
        }
        assertThat(taskRepository.count()).isEqualTo(2L);
    }

    @Test
    void businessSettingsArePreservedAndNoAiKeysWritten() {
        Task existing = taskService.create(Task.TaskType.EXPORT, "业务设置保留");
        existing.setSettingsJson("{\"importMode\":\"MERGE\",\"selectionInitialized\":true}");
        taskRepository.save(existing);
        String runId = unique("run-business-settings");
        slot(runId);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            taskService.createIdempotent(Task.TaskType.EXPORT, "业务设置保留", runId, existing.getId());
            taskService.createIdempotent(Task.TaskType.EXPORT, "业务设置保留", runId, existing.getId());
        }
        Task stored = taskRepository.findById(existing.getId()).orElseThrow();
        assertThat(stored.getSettingsJson()).contains("\"importMode\":\"MERGE\"")
                .contains("\"selectionInitialized\":true")
                .doesNotContain("aiCreateKey", "aiCreateRun", "aiCreateRuns");
    }

    @Test
    void noRunNewIsScopedByIdentityAndDifferentKeysCreateSeparately() {
        String titleA = unique("幂等标题A");
        String titleB = unique("幂等标题B");
        Long firstId;
        Long thirdId;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            TaskService.CreateOutcome first = taskService.createIdempotent(Task.TaskType.EXPORT, titleA, null);
            TaskService.CreateOutcome retry = taskService.createIdempotent(Task.TaskType.EXPORT, titleA, null);
            TaskService.CreateOutcome differentKey = taskService.createIdempotent(
                    Task.TaskType.EXPORT, titleB, null);
            firstId = first.task().getId();
            thirdId = differentKey.task().getId();
            assertThat(retry.reused()).isTrue();
            assertThat(retry.task().getId()).isEqualTo(firstId);
            assertThat(differentKey.reused()).as("无 runId 不同 key 应分别创建").isFalse();
            assertThat(thirdId).isNotEqualTo(firstId);
            trackKeySlot(titleA);
            trackKeySlot(titleB);
        }
        long secondId;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            trackKeySlot(titleA);
            TaskService.CreateOutcome other = taskService.createIdempotent(Task.TaskType.EXPORT, titleA, null);
            secondId = other.task().getId();
            assertThat(secondId).as("不同租户+用户同 key 必须各自创建，不共享全局幂等")
                    .isNotEqualTo(firstId)
                    .isNotEqualTo(thirdId);
            assertThat(other.reused()).isFalse();
        }
        assertThat(taskRepository.count()).isEqualTo(3L);
        assertThatThrownBy(() -> runWithoutIdentity(() ->
                taskService.createIdempotent(Task.TaskType.EXPORT, unique("无身份"), "run-no-identity")))
                .as("缺少租户/用户身份时创建槽必须失败关闭")
                .isInstanceOf(RuntimeException.class);
        assertThat(taskRepository.count()).as("失败关闭不得创建任务").isEqualTo(3L);
    }

    @Test
    void noRunContinuationReusesTargetWithoutCreatingKeySlot() {
        Task target = taskService.create(Task.TaskType.EXPORT, "无run续接目标");
        String title = unique("无run续接标题");
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, null);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            String keySlot = AiTaskCreationStore.keySlotKey(key);
            redisKeys.add(keySlot);
            TaskService.CreateOutcome outcome = taskService.createIdempotent(
                    Task.TaskType.EXPORT, title, null, target.getId());
            assertThat(outcome.reused()).isTrue();
            assertThat(outcome.task().getId()).isEqualTo(target.getId());
            assertThat(redis.hasKey(keySlot)).as("无 runId continuation 不建立 key 槽").isFalse();
            assertThatThrownBy(() -> taskService.createIdempotent(
                    Task.TaskType.EXPORT, title, null, 999_999L))
                    .isInstanceOf(ConflictException.class)
                    .extracting("code").isEqualTo(ErrorCodes.TARGET_INVALID);
            assertThat(redis.hasKey(keySlot)).isFalse();
            assertThatCode(() -> taskService.createIdempotent(
                    Task.TaskType.EXPORT, title, null, target.getId())).doesNotThrowAnyException();
        }
    }

    @Test
    void concurrentFirstNewAcrossTwoInstancesCreatesOneTaskAndReuses() throws Exception {
        TaskService secondService = secondTaskService();
        String runId = unique("run-concurrent-new");
        slot(runId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            Callable<TaskService.CreateOutcome> first = () -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await(5, TimeUnit.SECONDS);
                    return taskService.createIdempotent(Task.TaskType.EXPORT, "并发首次新建", runId);
                }
            };
            Callable<TaskService.CreateOutcome> second = () -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await(5, TimeUnit.SECONDS);
                    return secondService.createIdempotent(Task.TaskType.EXPORT, "并发首次新建", runId);
                }
            };
            Future<TaskService.CreateOutcome> firstFuture = pool.submit(first);
            Future<TaskService.CreateOutcome> secondFuture = pool.submit(second);
            start.countDown();
            TaskService.CreateOutcome one = firstFuture.get(20, TimeUnit.SECONDS);
            TaskService.CreateOutcome two = secondFuture.get(20, TimeUnit.SECONDS);
            assertThat(List.of(one.reused(), two.reused())).as("并发首次 NEW 只允许一个创建者")
                    .containsExactlyInAnyOrder(false, true);
            assertThat(one.task().getId()).isEqualTo(two.task().getId());
        } finally {
            pool.shutdownNow();
        }
        assertThat(taskRepository.count()).isEqualTo(1L);
    }

    @Test
    void concurrentNewAndContinuationNeverCreatesTwoNewTasksOrCrossesTarget() throws Exception {
        Task target = taskService.create(Task.TaskType.EXPORT, "并发续接目标");
        String runId = unique("run-concurrent-continuation");
        slot(runId);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        TaskService.CreateOutcome newOutcome;
        Exception continuationError;
        try {
            CountDownLatch start = new CountDownLatch(1);
            Callable<TaskService.CreateOutcome> newCall = () -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await(5, TimeUnit.SECONDS);
                    return taskService.createIdempotent(Task.TaskType.EXPORT, "并发续接标题", runId);
                }
            };
            Callable<TaskService.CreateOutcome> continuationCall = () -> {
                try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
                    start.await(5, TimeUnit.SECONDS);
                    return taskService.createIdempotent(Task.TaskType.EXPORT, "并发续接标题", runId, target.getId());
                }
            };
            Future<TaskService.CreateOutcome> newFuture = pool.submit(newCall);
            Future<TaskService.CreateOutcome> continuationFuture = pool.submit(continuationCall);
            start.countDown();
            newOutcome = newFuture.get(20, TimeUnit.SECONDS);
            try {
                TaskService.CreateOutcome continued = continuationFuture.get(20, TimeUnit.SECONDS);
                assertThat(continued.task().getId()).isEqualTo(target.getId());
                continuationError = null;
            } catch (java.util.concurrent.ExecutionException ex) {
                continuationError = ex.getCause() instanceof Exception cause ? cause : ex;
            }
        } finally {
            pool.shutdownNow();
        }
        long count = taskRepository.count();
        if (continuationError != null) {
            assertThat(continuationError).isInstanceOf(ConflictException.class);
            assertThat(newOutcome.reused()).isFalse();
            assertThat(newOutcome.task().getId()).isNotEqualTo(target.getId());
            assertThat(count).as("NEW 赢时只新增一个任务，不出现双新建").isEqualTo(2L);
        } else {
            assertThat(newOutcome.reused()).isTrue();
            assertThat(newOutcome.task().getId()).as("continuation 赢时 NEW 必须复用目标").isEqualTo(target.getId());
            assertThat(count).isEqualTo(1L);
        }
    }

    @Test
    void deleteRunRemovesTaskCreationSlotAndNoRunSlotIsNotDeleted() {
        String runId = unique("run-delete-slot");
        String slot = slot(runId);
        String noRunTitle = unique("无run键槽");
        String noRunKeySlot;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            taskService.createIdempotent(Task.TaskType.EXPORT, "待删轮任务", runId);
            taskService.createIdempotent(Task.TaskType.EXPORT, noRunTitle, null);
            String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, noRunTitle, null);
            noRunKeySlot = AiTaskCreationStore.keySlotKey(key);
            redisKeys.add(noRunKeySlot);
            assertThat(redis.hasKey(slot)).isTrue();
            assertThat(redis.hasKey(noRunKeySlot)).isTrue();
            runStore.deleteRun(runId);
            assertThat(redis.hasKey(slot)).as("deleteRun 必须同槽删除创建槽").isFalse();
            assertThat(redis.hasKey(noRunKeySlot)).as("无 runId 键槽不进入 deleteRun").isTrue();
        }
    }

    @Test
    void sameRunAndTitleAreIsolatedAcrossTenants() {
        String runId = unique("run-tenant-isolation");
        String title = unique("租户隔离标题");
        String slotOne;
        String slotTwo;
        Long taskOne;
        Long taskTwo;
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            slotOne = AiTaskCreationStore.runSlotKey(runId);
            redisKeys.add(slotOne);
            taskOne = taskService.createIdempotent(Task.TaskType.EXPORT, title, runId).task().getId();
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(2L, 202L)) {
            slotTwo = AiTaskCreationStore.runSlotKey(runId);
            redisKeys.add(slotTwo);
            taskTwo = taskService.createIdempotent(Task.TaskType.EXPORT, title, runId).task().getId();
        }
        assertThat(slotOne).isNotEqualTo(slotTwo);
        assertThat(taskOne).isNotEqualTo(taskTwo);
        assertThat(redis.hasKey(slotOne)).isTrue();
        assertThat(redis.hasKey(slotTwo)).isTrue();
    }

    @Test
    void realActivityTouchRenewsTaskCreationSlot() {
        String runId = unique("run-touch-slot");
        String slot = slot(runId);
        String sessionId = String.valueOf(Math.abs(System.nanoTime()));
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            RunSnapshot snapshot = new RunSnapshot();
            snapshot.setTenantId(1L);
            snapshot.setUserId(101L);
            snapshot.setModelId("test-model");
            snapshot.setRunId(runId);
            snapshot.setSessionId(sessionId);
            snapshot.setStatus(RunSnapshot.RUNNING);
            runStore.save(snapshot);
            redisKeys.add(runStore.runKey(runId));
            redisKeys.add(runStore.sessionCurrentKey(sessionId));
            String gateKey = com.example.configmgr.ai.tenant.TenantKeyScope.scoped(
                    "ai:session:", 1L, 101L, sessionId);
            redisKeys.add(gateKey);
            redisKeys.add(com.example.configmgr.ai.tenant.TenantKeyScope.scoped(
                    "ai:session:user-activity:", 1L, 101L, sessionId));
            redis.opsForValue().set(gateKey, "{}", java.time.Duration.ofHours(24));
            try {
                taskService.createIdempotent(Task.TaskType.EXPORT, "真实活动续期", runId);
                redis.expire(slot, java.time.Duration.ofSeconds(120));
                assertThat(redis.getExpire(slot, TimeUnit.SECONDS)).isLessThanOrEqualTo(120L);
                assertThat(runStore.isActiveRunTouched(runId)).isTrue();
                assertThat(redis.getExpire(slot, TimeUnit.SECONDS))
                        .as("真实活动 READ 续期必须续满创建槽").isGreaterThan(90000L);
            } finally {
                runStore.deleteRun(runId);
            }
        }
    }

    @Test
    void boundActiveSlotWithVisibleTaskReusesImmediatelyWithoutWaitingOrCreating() {
        Task existing = taskService.create(Task.TaskType.EXPORT, "已可见任务");
        String runId = unique("run-visible-reuse");
        String slot = slot(runId);
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, "已可见任务", runId);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            AiTaskCreationStore.SlotView started = taskCreationStore.loadOrStart(slot, key, "", "crashed-owner");
            assertThat(taskCreationStore.isTaskIdBound(slot, started.owner(), started.epoch(), existing.getId(), key))
                    .isTrue();
            long startedAt = System.nanoTime();
            TaskService.CreateOutcome reused = taskService.createIdempotent(
                    Task.TaskType.EXPORT, "已可见任务", runId);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            assertThat(reused.reused()).isTrue();
            assertThat(reused.task().getId()).isEqualTo(existing.getId());
            assertThat(elapsedMillis).as("DB 可见即复用，不等待 lease 过期").isLessThan(2_000L);
        }
        assertThat(taskRepository.count()).isEqualTo(1L);
    }

    @Test
    void tasksTableHasNoAiCreateColumnsOrUniqueConstraints() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            List<String> columns = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME = 'TASKS'")) {
                try (ResultSet results = statement.executeQuery()) {
                    while (results.next()) {
                        columns.add(results.getString(1).toLowerCase());
                    }
                }
            }
            assertThat(columns).doesNotContain("ai_create_run", "ai_create_key");
            List<String> constraints = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT CONSTRAINT_NAME FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS WHERE TABLE_NAME = 'TASKS'")) {
                try (ResultSet results = statement.executeQuery()) {
                    while (results.next()) {
                        constraints.add(results.getString(1).toLowerCase());
                    }
                }
            }
            assertThat(constraints).doesNotContain("uq_tasks_ai_create_run", "uq_tasks_ai_create_key");
        }
    }

    @Test
    void taskJsonStillHasSettingsAndNoImplicitAiField() throws Exception {
        Task task = taskService.create(Task.TaskType.EXPORT, "JSON-契约");
        task.setSettingsJson("{\"importMode\":\"MERGE\"}");
        taskRepository.save(task);
        Task stored = taskRepository.findById(task.getId()).orElseThrow();
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(stored));
        assertThat(node.path("settingsJson").asText()).contains("importMode");
        assertThat(node.has("aiCreateRun")).isFalse();
        assertThat(node.has("aiCreateKey")).isFalse();
    }

    private TaskService secondTaskService() {
        return new TaskService(taskRepository, taskItemRepository, taskFileRepository, jobRepository,
                heartbeatRegistry, jobItemRepository, issueRepository, stagingRowRepository, fileStorage,
                transactionManager, taskCreationStore);
    }

    private String slot(String runId) {
        String slot = AiTaskCreationStore.runSlotKey(runId);
        redisKeys.add(slot);
        return slot;
    }

    private void trackKeySlot(String title) {
        String key = TaskService.createIdempotencyKey(Task.TaskType.EXPORT, title, null);
        redisKeys.add(AiTaskCreationStore.keySlotKey(key));
    }

    private static void runWithoutIdentity(Runnable action) {
        try {
            java.lang.reflect.Method clear = RequestContextUtils.class.getDeclaredMethod("clearContext");
            clear.setAccessible(true);
            try (AutoCloseable ignored = (AutoCloseable) clear.invoke(null)) {
                action.run();
            }
        } catch (java.lang.reflect.InvocationTargetException ex) {
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(ex.getCause());
        } catch (Exception ex) {
            if (ex instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(ex);
        }
    }

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }
}
