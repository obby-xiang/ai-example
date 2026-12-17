package com.example.configmgr.task.service;

import com.example.configmgr.ai.run.AiTaskCreationStore;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-task-creation-it;DB_CLOSE_DELAY=-1",
        "spring.data.redis.database=15",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=./target/ai-task-creation-it-files"
})
class TaskServiceContinuationTest {

    @Autowired
    private TaskService service;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private StringRedisTemplate redis;

    private RequestContextUtils.SafeCloseable identity;

    private final List<String> redisKeys = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDown() {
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
    void sameRunRetryReusesTheTaskWithoutCreatingAnother() {
        String runId = "run-same";
        String slot = slot(runId);

        TaskService.CreateOutcome first = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", runId);
        TaskService.CreateOutcome retry = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", runId);

        assertThat(first.reused()).isFalse();
        assertThat(retry.reused()).isTrue();
        assertThat(retry.task().getId()).isEqualTo(first.task().getId());
        assertThat(taskRepository.count()).isEqualTo(1L);
        assertThat(redis.opsForHash().entries(slot))
                .containsEntry("taskId", String.valueOf(first.task().getId()));
    }

    @Test
    void crossRunContinuationKeepsPerRunKeysAndInterleavedRuns() {
        Task target = this.service.create(Task.TaskType.EXPORT, "导出任务");
        String runA = "run-a";
        String runB = "run-b";
        slot(runA);
        slot(runB);

        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", runA, target.getId()).reused())
                .isTrue();
        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", runA, target.getId()).reused())
                .as("同 run 同 key 复用").isTrue();
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "另一个标题", runA, target.getId()))
                .as("同 run 异 key 冲突").isInstanceOf(ConflictException.class);

        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "另一个标题", runB, target.getId()).reused())
                .isTrue();
        assertThat(this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", runA, target.getId()).reused())
                .as("交错 run 各自保留 key").isTrue();
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", runB, target.getId()))
                .as("run-b 的旧 key 不能被 run-a 的 key 覆盖").isInstanceOf(ConflictException.class);
        assertThat(taskRepository.count()).as("continuation 只复用既有目标").isEqualTo(1L);
    }

    @Test
    void sameRunExplicitContinuationCannotReturnAnotherTaskCreatedInTheRun() {
        Task existing = this.service.create(Task.TaskType.EXPORT, "导出任务");
        String runId = "run-same-target";
        slot(runId);

        this.service.createIdempotent(Task.TaskType.EXPORT, "导出任务", runId);

        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", runId, existing.getId()))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("explicit continuation target");
        assertThat(taskRepository.count()).isEqualTo(2L);
    }

    @Test
    void sameRunContinuationOfTheInRunTaskReusesIt() {
        String runId = "run-same-own";
        slot(runId);

        TaskService.CreateOutcome created = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", runId);
        TaskService.CreateOutcome outcome = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", runId, created.task().getId());

        assertThat(outcome.reused()).isTrue();
        assertThat(outcome.task().getId()).isEqualTo(created.task().getId());
        assertThat(taskRepository.count()).isEqualTo(1L);
    }

    @Test
    void sameRunContinuationOfTheInRunTaskWithDifferentKeyConflicts() {
        String runId = "run-same-own-key";
        slot(runId);

        TaskService.CreateOutcome created = this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", runId);

        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "另一个标题", runId, created.task().getId()))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("already created in this turn");
        assertThat(taskRepository.count()).isEqualTo(1L);
    }

    @Test
    void continuationTargetThatIsMissingCompletedOrWrongTypeFailsClosed() {
        String missingRun = "run-missing";
        slot(missingRun);
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", missingRun, 999_999L))
                .isInstanceOf(ConflictException.class)
                .extracting("code").isEqualTo(ErrorCodes.TARGET_INVALID);
        assertThat(redis.hasKey(AiTaskCreationStore.runSlotKey(missingRun)))
                .as("无效目标不得形成 canonical 映射").isFalse();

        Task completed = this.service.create(Task.TaskType.EXPORT, "已完成");
        completed.setStatus(Task.TaskStatus.COMPLETED);
        taskRepository.save(completed);
        String completedRun = "run-completed";
        slot(completedRun);
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", completedRun, completed.getId()))
                .isInstanceOf(ConflictException.class)
                .extracting("code").isEqualTo(ErrorCodes.TARGET_INVALID);
        assertThat(redis.hasKey(AiTaskCreationStore.runSlotKey(completedRun))).isFalse();

        Task importTask = this.service.create(Task.TaskType.IMPORT, "导入任务");
        String importRun = "run-import";
        slot(importRun);
        assertThatThrownBy(() -> this.service.createIdempotent(
                Task.TaskType.EXPORT, "导出任务", importRun, importTask.getId()))
                .isInstanceOf(ConflictException.class)
                .extracting("code").isEqualTo(ErrorCodes.TARGET_INVALID);
        assertThat(redis.hasKey(AiTaskCreationStore.runSlotKey(importRun))).isFalse();
        assertThat(taskRepository.count()).as("无效目标不得创建新任务").isEqualTo(2L);
    }

    @Test
    void effectiveDefinitionCodesSharesEmptyAndClearRules() {
        Task task = task(7L, Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
        com.example.configmgr.task.entity.TaskItem item = new com.example.configmgr.task.entity.TaskItem();
        item.setTaskId(7L);
        item.setDefCode("MERP_HTAX_SS_140");
        task.setItems(java.util.List.of(item));

        assertThat(TaskService.effectiveDefinitionCodes(task, java.util.List.of(), false))
                .containsExactly("MERP_HTAX_SS_140");
        assertThat(TaskService.effectiveDefinitionCodes(task, null, false))
                .containsExactly("MERP_HTAX_SS_140");
        assertThat(TaskService.effectiveDefinitionCodes(task, java.util.List.of(), true)).isEmpty();
        assertThat(TaskService.effectiveDefinitionCodes(task,
                java.util.List.of("MERP_HTAX_SS_030"), false)).containsExactly("MERP_HTAX_SS_030");
    }

    private String slot(String runId) {
        String slot = AiTaskCreationStore.runSlotKey(runId);
        this.redisKeys.add(slot);
        return slot;
    }

    private static Task task(long id, Task.TaskType type, Task.TaskStatus status) {
        Task task = new Task();
        task.setId(id);
        task.setType(type);
        task.setStatus(status);
        task.setTitle("导出任务");
        task.setCurrentStep(TaskSteps.first(type));
        return task;
    }
}
