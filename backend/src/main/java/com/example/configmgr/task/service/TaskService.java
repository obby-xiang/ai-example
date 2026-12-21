package com.example.configmgr.task.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.run.AiTaskCreationStore;
import com.example.configmgr.ai.run.AiTaskCreationStore.LeaseHandle;
import com.example.configmgr.ai.run.AiTaskCreationStore.SlotView;
import com.example.configmgr.ai.run.AiTaskCreationStore.TakeoverResult;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.job.service.JobHeartbeatRegistry;
import com.example.configmgr.task.entity.ReviewStatus;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.IterableUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.context.annotation.DependsOn;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
@DependsOn("aiTaskCreationStore")
public class TaskService {

    @PersistenceContext
    private EntityManager entityManager;

    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;
    private final TaskFileRepository taskFileRepository;
    private final JobRepository jobRepository;
    private final JobHeartbeatRegistry heartbeatRegistry;
    private final JobItemRepository jobItemRepository;
    private final ValidationIssueRepository issueRepository;
    private final ConfigStagingRowRepository stagingRowRepository;
    private final FileStorageService fileStorage;
    private final PlatformTransactionManager transactionManager;
    private final AiTaskCreationStore taskCreationStore;

    public List<Task> findAll() {
        return taskRepository.findAllOrdered();
    }

    /**
     * 按 {@code updatedAt DESC, id DESC} 限量读取最近任务及权威总数（工具与结果视图共用的同一批量口径）。
     *
     * <p>只读事务保证限量行查询与权威 {@code count()} 处于同一数据库快照；即使行查询为空
     * （或 {@code maxRows <= 0}），权威总数仍由同事务 {@code count()} 给出。
     */
    @Transactional(readOnly = true)
    public TaskListSnapshot listRecentTasks(int maxRows) {
        List<TaskRepository.RecentTaskRow> rows = maxRows <= 0
                ? List.of()
                : taskRepository.findRecentRows(PageRequest.of(0, maxRows));
        List<TaskListRow> mapped = rows.stream().map(TaskService::toTaskListRow).toList();
        return new TaskListSnapshot(taskRepository.count(), mapped);
    }

    private static TaskListRow toTaskListRow(TaskRepository.RecentTaskRow row) {
        return new TaskListRow(row.getId(), row.getType(), row.getTitle(), row.getCurrentStep(), row.getStatus());
    }

    /**
     * {@code list_tasks} 单行标量投影（只含工具文本与结果视图使用的字段）。
     */
    public record TaskListRow(Long id, Task.TaskType type, String title, String currentStep, Task.TaskStatus status) {
    }

    /**
     * 最近任务限量读取结果：{@code rows} 为受限行，{@code total} 为权威总数。
     */
    public record TaskListSnapshot(long total, List<TaskListRow> rows) {

        public TaskListSnapshot {
            rows = List.copyOf(rows);
        }
    }

    /**
     * 历史任务检索（任务中心列表）。
     *
     * <p>关键词里的 LIKE 通配符在此转义（Q16②）：调换 {@code \} 在前，避免二次转义；
     * 转义后的 {@code %} / {@code _} 只作字面量匹配，配合查询里的 {@code ESCAPE '\'}。
     */
    public Page<Task> search(Task.TaskType type, Task.TaskStatus status, String keyword, Pageable pageable) {
        return taskRepository.search(type, status, escapeLike(keyword), pageable);
    }

    /**
     * 带复核过滤的任务检索；{@code PENDING_MINE} 由当前请求身份确定复核人，不接受外部指定身份。
     */
    public Page<Task> search(Task.TaskType type, Task.TaskStatus status, String keyword, String review,
                             Pageable pageable) {
        if (StringUtils.isBlank(review)) {
            return search(type, status, keyword, pageable);
        }
        String normalized = StringUtils.upperCase(StringUtils.trim(review), Locale.ROOT);
        if (!Strings.CS.equals("PENDING_MINE", normalized)) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "Unknown review filter: " + review);
        }
        long reviewerId = RequestContextUtils.getUserId();
        return taskRepository.searchPendingReview(type, status, escapeLike(keyword),
                ReviewStatus.PENDING_REVIEW, reviewerId, pageable);
    }

    static String escapeLike(String keyword) {
        return StringUtils.replaceEach(keyword,
                new String[]{"\\", "%", "_"}, new String[]{"\\\\", "\\%", "\\_"});
    }

    /**
     * 读取任务及其条目；{@code Task.items} 为 EAGER 且 {@code @OrderBy("sortOrder ASC")}，
     * 实体映射已按排序加载，不再额外查询一次 task_items。
     */
    public Task findById(Long id) {
        return taskRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", id));
    }

    /**
     * 事务内锁任务行（{@code SELECT ... FOR UPDATE}）。
     *
     * <p>删除与建作业共用此锁，调用方必须已处于事务中。锁只覆盖任务行，作业状态写入走各自的
     * 短事务/条件 UPDATE，不反向往等待任务行，故不形成 job → task 的反向锁环。
     *
     * @throws ResourceNotFoundException 任务不存在（删除后又被建作业并发读到的情形）
     */
    public Task lockForUpdate(Long id) {
        return taskRepository.findByIdForUpdate(id)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", id));
    }

    /**
     * 复核锁定态下禁止修改任务输入；{@code REJECTED} 与未分配态允许继续准备新一轮输入。
     */
    public void assertReviewInputUnlocked(Task task) {
        ReviewStatus status = task.getReviewStatus();
        if (status == ReviewStatus.PENDING_REVIEW || status == ReviewStatus.APPROVED) {
            throw new ConflictException(ErrorCodes.REVIEW_LOCKED,
                    "Task #" + task.getId() + " is locked for review with status " + status
                            + "; input changes are forbidden (REVIEW_LOCKED)");
        }
    }

    /**
     * 启动作业恢复等“任务可能已被删除”的路径：锁不到任务行时返回 empty，不抛 404。
     */
    public Optional<Task> tryLockForUpdate(Long id) {
        return taskRepository.findByIdForUpdate(id);
    }

    /**
     * 状态判定等路径的裸取：直接委托 {@link TaskRepository#findById}，不额外查询 task_items。
     * 注意 {@code Task.items} 是实体级 EAGER 映射，裸取仍会随实体水合 items 集合，
     * 并不保证“不加载 items”；调用方需要无 items 的投影时应使用专门的标量投影查询。
     */
    public Optional<Task> findByIdRaw(Long id) {
        return taskRepository.findById(id);
    }

    @Transactional
    public Task create(Task.TaskType type, String title) {
        Task task = new Task();
        task.setType(type);
        task.setTitle(title);
        task.setCurrentStep(TaskSteps.first(type));
        task = taskRepository.save(task);
        return task;
    }

    /**
     * AR-03 宿主幂等 + 单轮上限 1：AI 创建任务<b>只走这一条</b>。
     *
     * <p>幂等键 = 规范化标题（name）+ 本轮 runId（parent/父作用域）+ 稳定参数（type）的 sha256；
     * 同一轮同一键复用、同一轮不同键冲突。创建/续接事实只存 Redis {@link AiTaskCreationStore}
     * 创建槽（run 槽带租户+用户同槽 tag；无 runId NEW 用同身份段键级槽），业务任务表与
     * {@code settings_json} 不再保存任何 AI 创建元数据。
     *
     * <p>独立短事务（REQUIRES_NEW）内创建任务行：NEW 在提交前调用 {@code bindTaskId} 绑定
     * canonical taskId（失败回滚）；continuation 校验目标后绑定既有 taskId。已绑定槽的
     * owner lease 到期接管必须使用同一个 taskId 做 {@code OVERRIDING SYSTEM VALUE} 恢复插入，
     * 让 {@code tasks.id} 主键成为旧、新 owner 的最终 DB fence；主键冲突表示原 canonical winner
     * 已成立，失败恢复者只清自己的 pending/lease，不清 canonical。提交结局未知不清槽，留给
     * lease+fence 收敛；提交成功后停止 owner 续租并直接返回。
     */
    public CreateOutcome createIdempotent(Task.TaskType type, String title, String runId) {
        return createIdempotent(type, title, runId, null);
    }

    /**
     * 带显式续接目标的创建：{@code continuationTaskId} 非空才复用当前 EXPORT 任务。
     * 续接资格只认“任务存在、仍是 ACTIVE、同类型 EXPORT”；目标不成立抛 {@link ConflictException}
     * （{@code TARGET_INVALID}），绝不回退成新建。continuation 与 NEW 共享同一 run 创建槽；
     * 无 runId continuation 保持直接校验并复用目标，不建立任何槽映射。
     */
    public CreateOutcome createIdempotent(Task.TaskType type, String title, String runId, Long continuationTaskId) {
        String normalizedTitle = normalizeCreateName(title);
        String runToken = StringUtils.isBlank(runId) ? null : StringUtils.trim(runId);
        String key = createIdempotencyKey(type, normalizedTitle, runToken);
        if (continuationTaskId != null && runToken == null) {
            return continueWithoutRunSlot(type, continuationTaskId);
        }
        String slotKey = runToken == null
                ? AiTaskCreationStore.keySlotKey(key)
                : AiTaskCreationStore.runSlotKey(runToken);
        String target = continuationTaskId == null ? "" : Long.toString(continuationTaskId);
        return createWithSlot(slotKey, key, target, type, normalizedTitle, continuationTaskId);
    }

    private CreateOutcome continueWithoutRunSlot(Task.TaskType type, Long continuationTaskId) {
        TransactionTemplate tx = newTransaction();
        return tx.execute(status -> new CreateOutcome(lockContinuationTarget(type, continuationTaskId), true));
    }

    private TransactionTemplate newTransaction() {
        TransactionTemplate tx = new TransactionTemplate(this.transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }

    private Task lockContinuationTarget(Task.TaskType type, Long continuationTaskId) {
        Task existing = this.taskRepository.findByIdForUpdate(continuationTaskId)
                .orElseThrow(() -> continuationInvalid(continuationTaskId, "does not exist"));
        requireContinuationEligible(existing, type, continuationTaskId);
        return existing;
    }

    private static void requireContinuationEligible(Task task, Task.TaskType type, Long continuationTaskId) {
        if (!isContinuationEligible(task, type)) {
            throw continuationInvalid(continuationTaskId,
                    task.getStatus() != Task.TaskStatus.ACTIVE
                            ? "is " + task.getStatus()
                            : "is not an ACTIVE " + type + " task");
        }
    }

    private CreateOutcome createWithSlot(String slotKey, String key, String target, Task.TaskType type,
                                         String normalizedTitle, Long continuationTaskId) {
        long deadline = this.taskCreationStore.newWaitDeadlineNanos();
        for (int attempt = 0; ; attempt++) {
            this.taskCreationStore.ensureWaitBudget(deadline);
            String owner = this.taskCreationStore.newOwnerToken();
            SlotView view = this.taskCreationStore.loadOrStart(slotKey, key, target, owner);
            try {
                CreateOutcome outcome = handleSlotView(slotKey, key, target, type, normalizedTitle,
                        continuationTaskId, owner, view);
                if (outcome != null) {
                    return outcome;
                }
            } catch (SlotRetryException ex) {
                log.warn("Task creation slot state changed; retrying within wait budget slotKey={} attempt={}",
                        slotKey, attempt, ex);
            }
            this.taskCreationStore.waitBeforeRetry(attempt, deadline);
        }
    }

    private CreateOutcome handleSlotView(String slotKey, String key, String target, Task.TaskType type,
                                         String normalizedTitle, Long continuationTaskId, String owner,
                                         SlotView view) {
        return switch (view.status()) {
            case STARTED -> createOnOwnedSlot(slotKey, key, target, type, normalizedTitle, continuationTaskId,
                    view.owner(), view.epoch());
            case EXPIRED -> takeOverUnbound(slotKey, view, owner, key, target, type, normalizedTitle,
                    continuationTaskId);
            case BOUND_ACTIVE, BOUND_EXPIRED -> resolveBoundOrRecover(slotKey, view, owner, key, target, type,
                    normalizedTitle, continuationTaskId);
            case BUSY -> null;
            default -> throw new AiStateUnavailableException(
                    "Unexpected task creation slot state: " + view.rawStatus());
        };
    }

    private CreateOutcome takeOverUnbound(String slotKey, SlotView view, String owner, String key, String target,
                                          Task.TaskType type, String normalizedTitle, Long continuationTaskId) {
        TakeoverResult taken = this.taskCreationStore.takeover(slotKey, view, owner, key, target);
        if (!taken.takenOver()) {
            throw new SlotRetryException();
        }
        return createOnOwnedSlot(slotKey, key, target, type, normalizedTitle, continuationTaskId,
                taken.view().owner(), taken.view().epoch());
    }

    private CreateOutcome resolveBoundOrRecover(String slotKey, SlotView view, String owner, String key,
                                                String target, Task.TaskType type, String normalizedTitle,
                                                Long continuationTaskId) {
        Long boundTaskId = view.taskIdAsLong();
        if (boundTaskId == null) {
            throw new AiStateUnavailableException("Task creation slot contains an invalid taskId");
        }
        requireMatchingContinuationTarget(boundTaskId, continuationTaskId);
        Task visible = this.taskRepository.findById(boundTaskId).orElse(null);
        if (continuationTaskId != null) {
            if (visible == null) {
                throw continuationInvalid(continuationTaskId, "does not exist");
            }
            requireContinuationEligible(visible, type, continuationTaskId);
        }
        if (visible != null) {
            SlotView current = this.taskCreationStore.readSlot(slotKey);
            Long currentTaskId = current.taskIdAsLong();
            if (currentTaskId == null || ObjectUtils.notEqual(currentTaskId, boundTaskId)) {
                throw new AiStateUnavailableException(
                        "Task creation slot canonical taskId changed or is missing; state is unknown");
            }
            if (StringUtils.isNotBlank(current.pendingKey())
                    || StringUtils.isNotBlank(current.pendingTarget())) {
                clearExpiredPendingForVisibleSlot(slotKey, current);
            }
            return resolveBoundWinner(current, visible, key, continuationTaskId);
        }
        if (view.status() == AiTaskCreationStore.Status.BOUND_ACTIVE) {
            return null;
        }
        TakeoverResult taken = this.taskCreationStore.takeover(slotKey, view, owner, key, target);
        if (!taken.takenOver()) {
            throw new SlotRetryException();
        }
        return recoverBoundTask(slotKey, taken.view(), type, normalizedTitle, key);
    }

    private static void requireMatchingContinuationTarget(Long boundTaskId, Long continuationTaskId) {
        if (continuationTaskId != null && ObjectUtils.notEqual(continuationTaskId, boundTaskId)) {
            throw new ConflictException(ErrorCodes.CREATE_TASK_CONFLICT,
                    "Task #" + boundTaskId + " was already created in this turn; "
                            + "the explicit continuation target #" + continuationTaskId
                            + " cannot reuse it");
        }
    }

    private CreateOutcome resolveBoundWinner(SlotView view, Task existing, String key, Long continuationTaskId) {
        requireMatchingContinuationTarget(existing.getId(), continuationTaskId);
        if (ObjectUtils.notEqual(key, view.key())) {
            throw new ConflictException(ErrorCodes.CREATE_TASK_CONFLICT,
                    "Task #" + existing.getId() + " was already created in this turn; no task was created. "
                            + "Use navigate_to to open the existing task, or start a new turn.");
        }
        log.info("create_task slot reused taskId={} continuation={}", existing.getId(),
                continuationTaskId != null);
        return new CreateOutcome(existing, true);
    }

    private CreateOutcome createOnOwnedSlot(String slotKey, String key, String target, Task.TaskType type,
                                            String normalizedTitle, Long continuationTaskId, String owner, long epoch) {
        LeaseHandle lease;
        try {
            lease = this.taskCreationStore.startLease(slotKey, owner, epoch);
        } catch (RuntimeException ex) {
            abortUnboundSafely(slotKey, owner, epoch, key, target, ex);
            throw ex;
        }
        try {
            if (continuationTaskId != null) {
                return createContinuationAttempt(slotKey, key, target, type, continuationTaskId, owner, epoch);
            }
            return createNewAttempt(slotKey, key, target, type, normalizedTitle, owner, epoch);
        } finally {
            lease.close();
        }
    }

    private CreateOutcome createNewAttempt(String slotKey, String key, String target, Task.TaskType type,
                                           String normalizedTitle, String owner, long epoch) {
        TransactionTemplate tx = newTransaction();
        java.util.concurrent.atomic.AtomicBoolean actionReturned = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            return tx.execute(status -> {
                Task task = new Task();
                task.setType(type);
                task.setTitle(normalizedTitle);
                task.setCurrentStep(TaskSteps.first(type));
                Task saved = this.taskRepository.saveAndFlush(task);
                if (!this.taskCreationStore.isTaskIdBound(slotKey, owner, epoch, saved.getId(), key)) {
                    throw new SlotOwnershipLostException();
                }
                actionReturned.set(true);
                log.info("create_task task persisted taskId={} idemKey={}", saved.getId(), key);
                return new CreateOutcome(saved, false);
            });
        } catch (SlotOwnershipLostException ex) {
            throw new SlotRetryException();
        } catch (RuntimeException ex) {
            if (!actionReturned.get()) {
                abortUnboundSafely(slotKey, owner, epoch, key, target, ex);
            }
            throw ex;
        }
    }

    private CreateOutcome createContinuationAttempt(String slotKey, String key, String target, Task.TaskType type,
                                                    Long continuationTaskId, String owner, long epoch) {
        TransactionTemplate tx = newTransaction();
        java.util.concurrent.atomic.AtomicBoolean actionReturned = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            return tx.execute(status -> {
                Task existing = lockContinuationTarget(type, continuationTaskId);
                if (!this.taskCreationStore.isTaskIdBound(slotKey, owner, epoch, continuationTaskId, key)) {
                    throw new SlotOwnershipLostException();
                }
                actionReturned.set(true);
                log.info("create_task continuation target bound taskId={} idemKey={}", existing.getId(), key);
                return new CreateOutcome(existing, true);
            });
        } catch (ConflictException ex) {
            abortUnboundSafely(slotKey, owner, epoch, key, target, ex);
            throw ex;
        } catch (SlotOwnershipLostException ex) {
            throw new SlotRetryException();
        } catch (RuntimeException ex) {
            if (!actionReturned.get()) {
                abortUnboundSafely(slotKey, owner, epoch, key, target, ex);
            }
            throw ex;
        }
    }

    private CreateOutcome recoverBoundTask(String slotKey, SlotView view, Task.TaskType type, String normalizedTitle,
                                           String key) {
        Long taskId = view.taskIdAsLong();
        if (taskId == null) {
            throw new AiStateUnavailableException("Task creation recovery slot contains an invalid taskId");
        }
        LeaseHandle lease;
        try {
            lease = this.taskCreationStore.startLease(slotKey, view.owner(), view.epoch());
        } catch (RuntimeException ex) {
            clearPendingSafely(slotKey, view.owner(), view.epoch(), ex);
            throw ex;
        }
        try {
            return recoverBoundAttempt(slotKey, view.owner(), view.epoch(), taskId, type, normalizedTitle, key);
        } finally {
            lease.close();
        }
    }

    private CreateOutcome recoverBoundAttempt(String slotKey, String owner, long epoch, long taskId,
                                              Task.TaskType type, String normalizedTitle, String key) {
        TransactionTemplate tx = newTransaction();
        java.util.concurrent.atomic.AtomicBoolean actionReturned = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            return tx.execute(status -> {
                try {
                    insertTaskWithExplicitId(taskId, type, normalizedTitle);
                } catch (RuntimeException ex) {
                    if (isUniqueViolation(ex)) {
                        throw new PrimaryKeyConflictException();
                    }
                    throw ex;
                }
                if (!this.taskCreationStore.isTaskIdBound(slotKey, owner, epoch, taskId, key)) {
                    throw new SlotOwnershipLostException();
                }
                Task task = this.taskRepository.findById(taskId)
                        .orElseThrow(() -> new IllegalStateException("Recovered task row is not visible taskId=" + taskId));
                actionReturned.set(true);
                log.info("create_task recovered taskId={} idemKey={}", taskId, key);
                return new CreateOutcome(task, false);
            });
        } catch (PrimaryKeyConflictException ex) {
            this.taskCreationStore.isPendingClearedAndReleased(slotKey, owner, epoch);
            throw new SlotRetryException();
        } catch (SlotOwnershipLostException ex) {
            this.taskCreationStore.isPendingClearedAndReleased(slotKey, owner, epoch);
            throw new SlotRetryException();
        } catch (RuntimeException ex) {
            if (!actionReturned.get()) {
                clearPendingSafely(slotKey, owner, epoch, ex);
            }
            throw ex;
        }
    }

    private void insertTaskWithExplicitId(long taskId, Task.TaskType type, String title) {
        if (this.entityManager == null) {
            throw new IllegalStateException("EntityManager is required for task recovery insert");
        }
        Query query = this.entityManager.createNativeQuery(
                "INSERT INTO tasks (id, type, title, current_step, status) OVERRIDING SYSTEM VALUE "
                        + "VALUES (?, ?, ?, ?, ?)");
        query.setParameter(1, taskId);
        query.setParameter(2, type.name());
        query.setParameter(3, title);
        query.setParameter(4, TaskSteps.first(type));
        query.setParameter(5, Task.TaskStatus.ACTIVE.name());
        query.executeUpdate();
    }

    private static boolean isUniqueViolation(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sql && Strings.CS.equals("23505", sql.getSQLState())) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && (Strings.CI.contains(message, "23505")
                    || Strings.CI.contains(message, "primary key")
                    || Strings.CI.contains(message, "unique constraint")
                    || Strings.CI.contains(message, "duplicate key"))) {
                return true;
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return false;
    }

    private void clearExpiredPendingForVisibleSlot(String slotKey, SlotView current) {
        if (current.status() != AiTaskCreationStore.Status.BOUND_EXPIRED) {
            return;
        }
        long epoch = current.epoch();
        if (StringUtils.isBlank(current.owner()) || epoch <= 0L) {
            log.warn("Task creation visible slot has stale pending without cleanable owner slotKey={} epoch={}",
                    slotKey, epoch);
            return;
        }
        try {
            boolean cleared = this.taskCreationStore.isPendingClearedAndReleased(slotKey, current.owner(), epoch);
            if (!cleared) {
                log.warn("Task creation visible slot pending cleanup did not apply slotKey={} epoch={}",
                        slotKey, epoch);
            }
        } catch (RuntimeException ex) {
            log.warn("Task creation visible slot pending cleanup failed slotKey={} epoch={}", slotKey, epoch, ex);
        }
    }

    private void abortUnboundSafely(String slotKey, String owner, long epoch, String key, String target, Throwable cause) {
        try {
            boolean aborted = this.taskCreationStore.isUnboundAborted(slotKey, owner, epoch, key, target);
            if (!aborted) {
                log.warn("Task creation unbound slot cleanup did not apply slotKey={} epoch={}",
                        slotKey, epoch, cause);
            }
        } catch (RuntimeException cleanupFailure) {
            log.warn("Task creation unbound slot cleanup failed slotKey={} epoch={}", slotKey, epoch, cleanupFailure);
            if (cleanupFailure != cause) {
                cause.addSuppressed(cleanupFailure);
            }
        }
    }

    private void clearPendingSafely(String slotKey, String owner, long epoch, Throwable cause) {
        try {
            boolean cleared = this.taskCreationStore.isPendingClearedAndReleased(slotKey, owner, epoch);
            if (!cleared) {
                log.warn("Task creation pending cleanup did not apply slotKey={} epoch={}",
                        slotKey, epoch, cause);
            }
        } catch (RuntimeException cleanupFailure) {
            log.warn("Task creation pending cleanup failed slotKey={} epoch={}", slotKey, epoch, cleanupFailure);
            if (cleanupFailure != cause) {
                cause.addSuppressed(cleanupFailure);
            }
        }
    }

    private static ConflictException continuationInvalid(Long taskId, String reason) {
        return new ConflictException(ErrorCodes.TARGET_INVALID,
                "Task #" + taskId + " " + reason + "; no task was created or continued");
    }

    /**
     * 显式续接的请求/执行共用资格：任务存在、ACTIVE、请求类型与目标任务类型一致（EXPORT 与 IMPORT 均适用）。
     */
    public static boolean isContinuationEligible(Task task, Task.TaskType type) {
        return task != null && task.getStatus() == Task.TaskStatus.ACTIVE
                && type != null && task.getType() == type;
    }

    /**
     * 配置集合的唯一归一规则（NEW / 续接 / 预检 / 上下文刷新共用）：
     * <ul>
     * <li>{@code clearDefinitions=true}：最终集合为空；</li>
     * <li>{@code requestedDefCodes == null} 或空数组且未清空：沿用任务最新条目（无修改）；</li>
     * <li>非空数组且未清空：按请求精确使用，去重保序，不做并集。</li>
     * </ul>
     * NEW 的空任务沿用空集，由选择卡按“未初始化”默认全选；只读任务当前值，不写条目。
     */
    public static List<String> effectiveDefinitionCodes(Task task, List<String> requestedDefCodes,
                                                        boolean clearDefinitions) {
        if (clearDefinitions) {
            return List.of();
        }
        if (CollectionUtils.isEmpty(requestedDefCodes)) {
            return savedDefCodes(task);
        }
        LinkedHashSet<String> finalCodes = new LinkedHashSet<>();
        for (String code : requestedDefCodes) {
            if (StringUtils.isNotBlank(code)) {
                finalCodes.add(code);
            }
        }
        return List.copyOf(finalCodes);
    }

    private static List<String> savedDefCodes(Task task) {
        if (task == null) {
            return List.of();
        }
        List<String> codes = new ArrayList<>();
        for (TaskItem item : CollectionUtils.emptyIfNull(task.getItems())) {
            if (item != null && StringUtils.isNotBlank(item.getDefCode())) {
                codes.add(item.getDefCode());
            }
        }
        return List.copyOf(codes);
    }

    public static String effectiveCreateTitle(Task.TaskType type, String title) {
        if (StringUtils.isNotBlank(title)) {
            return StringUtils.trim(title);
        }
        if (type == Task.TaskType.EXPORT) {
            return "导出任务";
        }
        if (type == Task.TaskType.IMPORT) {
            return "导入任务";
        }
        return "未命名任务";
    }

    private Map<String, Object> readSettings(Task task) {
        if (StringUtils.isBlank(task.getSettingsJson())) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> settings = AiJsonUtils.OBJECT_MAPPER.readValue(
                    task.getSettingsJson(), new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            if (settings == null) {
                throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                        "Task settings are unreadable; the task cannot be updated safely");
            }
            return settings;
        } catch (CodedIllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                    "Task settings are unreadable; the task cannot be updated safely", ex);
        }
    }

    /**
     * 幂等创建结果（{@code reused=true} = 命中已有键或续接目标，未二次创建）。
     */
    public record CreateOutcome(Task task, boolean reused) {
    }

    private static final class SlotRetryException extends RuntimeException {

        private SlotRetryException() {
            super(null, null, false, false);
        }
    }

    private static final class SlotOwnershipLostException extends RuntimeException {

        private SlotOwnershipLostException() {
            super(null, null, false, false);
        }
    }

    private static final class PrimaryKeyConflictException extends RuntimeException {

        private PrimaryKeyConflictException() {
            super(null, null, false, false);
        }
    }

    private static String normalizeCreateName(String title) {
        String normalized = RegExUtils.replaceAll(StringUtils.trimToEmpty(title), "\\s+", " ");
        return StringUtils.defaultIfEmpty(normalized, "未命名任务");
    }

    /**
     * 幂等键：name（规范化标题）+ parent（runId）+ 稳定参数（type）的 sha256。
     */
    static String createIdempotencyKey(Task.TaskType type, String normalizedTitle, String runToken) {
        String material = "create_task|name=" + normalizedTitle + "|parent=" + Objects.toString(runToken, "-")
                + "|params=" + type.name();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(StandardCharsets.UTF_8));
            return Hex.encodeHexString(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new CodedIllegalStateException(ErrorCodes.SHA256_UNAVAILABLE,
                    "SHA-256 is unavailable; cannot generate the creation idempotency key", ex);
        }
    }

    @Transactional
    public Task selectDefs(Long taskId, List<String> defCodes) {
        // 入口先取 task 行锁，与 delete 统一 task → child 的加锁顺序。
        // 若先读后写，delete 持 task 锁等 task_items、本方法持 task_items 行锁等 task 行，
        // H2 会判死锁并回滚一方（500）。lockForUpdate 返回的就是锁后读到的任务行。
        Task task = lockForUpdate(taskId);

        // 槽位/选择批：终态守卫（与 goToStep 同口径）—— CANCELLED 恒拒；
        // COMPLETED 按类型核最终作业（EXPORT→EXPORT 成功、IMPORT→PUBLISH 成功）。
        // 选择变更会回落权威步骤，终态任务上做这件事等于把已结束的任务重新拉回向导。
        // 只拦"选择变更"，不改在途作业语义（FAILED/ACTIVE 照旧）。
        assertTaskNotFinalized(task);
        assertReviewInputUnlocked(task);
        // 用户裁决：配置项至少选择一项；空集不得删除既有选择。
        if (CollectionUtils.isEmpty(defCodes)) {
            throw new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST,
                    "At least one configuration code must be selected");
        }
        // 设置不可解析时先失败：选择初始化事实必须与其他设置键同源，不能丢弃后重建。
        Map<String, Object> settings = readSettings(task);

        // 重复编码按集合幂等去重，保留首次出现顺序；不 trim、不改写编码。
        List<String> uniqueDefCodes = new ArrayList<>(new LinkedHashSet<>(defCodes));

        // Remove items not in new selection
        taskItemRepository.deleteByTaskIdAndDefCodeNotIn(taskId, uniqueDefCodes);

        // Add new items
        List<TaskItem> existing = taskItemRepository.findByTaskIdOrderBySortOrder(taskId);
        List<String> existingCodes = existing.stream().map(TaskItem::getDefCode).toList();
        for (int i = 0; i < CollectionUtils.size(uniqueDefCodes); i++) {
            String code = uniqueDefCodes.get(i);
            if (!existingCodes.contains(code)) {
                TaskItem item = new TaskItem();
                item.setTaskId(taskId);
                item.setDefCode(code);
                item.setSortOrder(i);
                taskItemRepository.save(item);
            }
        }

        // 勾选后的权威步骤回落**该类型的首步**（见 {@link TaskSteps#first}）：EXPORT=SELECT_DEFS，
        // IMPORT=UPLOAD。导入序列里没有 SELECT_DEFS；写成它会让 AI 上下文按
        // task:IMPORT/SELECT_DEFS 刷新，该步不披露任务级工具。
        task.setCurrentStep(TaskSteps.first(task.getType()));
        settings.put("selectionInitialized", true);
        try {
            task.setSettingsJson(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(settings));
        } catch (Exception ex) {
            throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                    "Could not serialize the selection initialization marker", ex);
        }
        // 保存后按库重读返回对象：EAGER 集合在方法入口已快照，bulk DELETE 不会更新它，
        // refresh 会去重读已删除的子行而抛 EntityNotFound；丢弃实例后重读即可与落库真值一致。
        task = taskRepository.saveAndFlush(task);
        entityManager.detach(task);
        return taskRepository.findById(taskId).orElseThrow();
    }

    /**
     * 步骤白名单：<b>事实源已上收到 {@link TaskSteps}</b>（步骤名/序列/首步/前后关系
     * 只有那一份；本类不再保留副本）。{@code DONE} 是两类任务通用的完成态。
     * ExportJobRunner 写 {@code EXPORT}、PublishJobRunner 写 {@code PUBLISH}，均在各自序列内。
     */
    private static final Pattern STEP_FORMAT = Pattern.compile("^[A-Z][A-Z0-9_]*$");

    @Transactional
    public Task goToStep(Long taskId, String step) {
        Task task = lockForUpdate(taskId);
        // 双守卫：①终态守卫（与 JobService.assertTaskNotFinalized / 前端 isCurrentTaskReadOnly 同口径）
        assertTaskNotFinalized(task);
        assertReviewInputUnlocked(task);
        // ②step 校验：非空 + 格式 + 按任务类型白名单（非法 → IllegalArgumentException → 400）
        if (StringUtils.isBlank(step)) {
            throw new CodedIllegalArgumentException(ErrorCodes.STEP_REQUIRED, "Target step must not be empty");
        }
        String normalized = StringUtils.trim(step);
        if (!STEP_FORMAT.matcher(normalized).matches()) {
            throw new CodedIllegalArgumentException(ErrorCodes.STEP_INVALID, "Invalid target step format: " + step
                    + "; use uppercase letters, digits, and underscores (for example, "
                    + TaskSteps.SELECT_DEFS + " or " + TaskSteps.EXPORT + ")");
        }
        if (!TaskSteps.isKnownFor(task.getType(), normalized)) {
            throw new CodedIllegalArgumentException(ErrorCodes.STEP_NOT_IN_SEQUENCE,
                    "Target step is not in the sequence for this task type: " + step
                            + " (" + task.getType() + " allows " + TaskSteps.sequence(task.getType()) + ")");
        }
        // EV2：EXPORT 是作业结果态，只能由真实作业创建/完成的既有域路径写入；
        // 通用步骤跳转（REST / 页面 / 任何入口）一律拒绝，避免"没有 Job 却已在 EXPORT"。
        if (Strings.CS.equals(TaskSteps.EXPORT, normalized)) {
            throw new CodedIllegalArgumentException(ErrorCodes.STEP_INVALID,
                    "EXPORT step is written only after a real export job is created");
        }
        if (Strings.CS.equals(TaskSteps.REVIEW, normalized) || Strings.CS.equals(TaskSteps.PUBLISH, normalized)) {
            throw new CodedIllegalArgumentException(ErrorCodes.STEP_INVALID,
                    "REVIEW and PUBLISH steps are written only by review actions");
        }
        task.setCurrentStep(normalized);
        task = taskRepository.save(task);
        return task;
    }

    /**
     * 真实导出作业创建后的 EXPORT 步写入口（仅供 {@code JobService#createAndStart} 调用）。
     *
     * <p>与通用 {@link #goToStep} 的分界：这里不做"目标步骤"校验（EXPORT 本就不接受外部跳转），
     * 调用方已在同一个任务行锁内完成终态/在途/预检守卫并真实创建了作业；本方法只负责把任务
     * 权威步骤收口到 EXPORT。任何非 Job 域调用都不得使用本方法。
     */
    @Transactional
    public void writeExportStepAfterJobLaunch(Long taskId) {
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", taskId));
        task.setCurrentStep(TaskSteps.EXPORT);
        taskRepository.save(task);
    }

    /**
     * 真实导入预检作业创建后的 PRECHECK 步写入口（仅供 {@code JobService#createAndStartPrecheck} 调用）。
     *
     * <p>与导出 {@link #writeExportStepAfterJobLaunch} 同一口径：调用方已在任务行锁内完成 UPLOAD
     * 事实复核与作业创建，本方法只把任务权威步骤收口到 {@code PRECHECK}，与作业创建处于同一事务。
     */
    @Transactional
    public void writeImportPrecheckStepAfterJobLaunch(Long taskId) {
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", taskId));
        task.setCurrentStep(TaskSteps.PRECHECK);
        taskRepository.save(task);
    }

    /**
     * 作业完成链的步骤收口（仅供 {@code JobTerminalWriter} 落写成功分支调用）。
     *
     * <p>与 {@link #goToStep} 的差别 = <b>不走终态守卫</b>：完成链里本作业刚刚落成 COMPLETED，
     * 「任务 COMPLETED + 最终作业成功」的守卫形态在此恒成立（先 finish 后联动，作业终态已先行
     * 可见——IMPORT→PUBLISH 链上任务在 IMPORT 完成时即已 COMPLETED），外部跳步守卫会把主路径
     * 误杀；完成步骤是本作业自身的收口写，属守卫的非目标面。CANCELLED 吸收态仍拒（与双入口同口径）；step 为内部常量（EXPORT/PUBLISH），不经外部输入。
     */
    @Transactional
    public void writeCompletionStep(Long taskId, String step) {
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", taskId));
        if (task.getStatus() == Task.TaskStatus.CANCELLED) {
            log.info("Task already CANCELLED (absorbing-state monotonic gate), completion step write refused taskId={} step={}",
                    taskId, step);
            return;
        }
        task.setCurrentStep(step);
        taskRepository.save(task);
    }

    /**
     * 终态守卫（goToStep 版，口径与 {@code JobService#createAndStart} 的
     * {@code assertTaskNotFinalized} 同构）：CANCELLED 恒拒；COMPLETED 按类型核最终作业
     * （IMPORT→PUBLISH 成功、EXPORT→EXPORT 成功）；FAILED 放行。预检查 0 错误即置
     * COMPLETED 的导入任务跳步是主路径，不得误杀。
     */
    private void assertTaskNotFinalized(Task task) {
        if (task.getStatus() == Task.TaskStatus.CANCELLED) {
            throw new ConflictException(ErrorCodes.TASK_FINALIZED,
                    "Task #" + task.getId() + " is CANCELLED; changing steps is forbidden (TASK_FINALIZED)");
        }
        if (task.getStatus() != Task.TaskStatus.COMPLETED) {
            return;
        }
        Job.JobType finalJobType = task.getType() == Task.TaskType.IMPORT
                ? Job.JobType.PUBLISH : Job.JobType.EXPORT;
        boolean hasFinalJob = jobRepository
                .findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(task.getId(), finalJobType,
                        Set.of(Job.JobStatus.COMPLETED))
                .isPresent();
        if (hasFinalJob) {
            throw new ConflictException(ErrorCodes.TASK_FINALIZED,
                    "Task #" + task.getId() + " is COMPLETED by a successful " + finalJobType
                            + " job; changing steps is forbidden (TASK_FINALIZED)");
        }
    }

    /**
     * 设置导入任务的导入模式：MERGE（增量合并）或 REPLACE（整体替换）。
     */
    @Transactional
    public Task setImportMode(Long taskId, String mode) {
        if (ObjectUtils.notEqual("MERGE", mode) && ObjectUtils.notEqual("REPLACE", mode)) {
            throw new CodedIllegalArgumentException(ErrorCodes.IMPORT_MODE_INVALID,
                    "Import mode must be MERGE or REPLACE");
        }
        Task task = lockForUpdate(taskId);
        assertReviewInputUnlocked(task);

        // settings 不可解析时 fail-closed：不得以空 Map 重建并丢掉 importMode/selectionInitialized 等业务设置。
        Map<String, Object> settings = readSettings(task);
        settings.put("importMode", mode);
        try {
            task.setSettingsJson(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(settings));
        } catch (Exception e) {
            throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                    "Could not serialize task settings", e);
        }
        task = taskRepository.save(task);
        return task;
    }

    /**
     * 只更新任务状态（不改步骤），供作业完成/失败时流转。
     *
     * <p>CANCELLED 为<b>吸收态</b>——COMPLETED/FAILED 不得覆写（含执行器迟到写、
     * 僵尸恢复联动等任何路径），拒绝写入并留日志；FAILED↔COMPLETED 既有流转保留
     * （{@code JobService.assertTaskNotFinalized} 的「COMPLETED 但无成功终作业」放行分支依赖它）。
     */
    @Transactional
    public void updateStatus(Long taskId, Task.TaskStatus status) {
        Task task = taskRepository.findById(taskId)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", taskId));
        if (task.getStatus() == Task.TaskStatus.CANCELLED
                && (status == Task.TaskStatus.COMPLETED || status == Task.TaskStatus.FAILED)) {
            log.info("Task already CANCELLED (absorbing-state monotonic gate), status write refused taskId={} status={}",
                    taskId, status);
            return;
        }
        task.setStatus(status);
        taskRepository.save(task);
    }

    /**
     * ⑥ 任务态机断头路补齐：作业终态联动任务态（ADR-8 修正②/Q16④）。
     *
     * <p>三处调用点：取消联动（{@link com.example.configmgr.job.service.JobService#cancel}）、
     * 作业失败联动（各作业执行器终态）、僵尸恢复联动
     * （{@link com.example.configmgr.job.service.StaleJobRecoveryRunner}）。
     * 作业 PENDING/RUNNING 不改任务态；任务不存在（已删除级联）静默跳过；
     * 目标态与当前态相同时不动库、不发事件（幂等，重复重启/重复终态回写无副作用）。
     */
    @Transactional
    public void applyJobOutcome(Long taskId, Job.JobStatus jobStatus) {
        Task.TaskStatus target = switch (jobStatus) {
            case COMPLETED -> Task.TaskStatus.COMPLETED;
            case FAILED -> Task.TaskStatus.FAILED;
            case CANCELLED -> Task.TaskStatus.CANCELLED;
            default -> null;
        };
        if (target == null) {
            return;
        }
        taskRepository.findById(taskId).ifPresent(task -> {
            if (task.getStatus() == target) {
                return;
            }
            // CANCELLED 吸收态单调闸（双入口之二）——COMPLETED/FAILED 不得覆写已取消任务
            //（覆盖 StaleJobRecoveryRunner:68 等残余无守卫联动写点）；CANCELLED→CANCELLED 已被上方幂等短路放行。
            if (task.getStatus() == Task.TaskStatus.CANCELLED
                    && (target == Task.TaskStatus.COMPLETED || target == Task.TaskStatus.FAILED)) {
                log.info("Task already CANCELLED (absorbing-state monotonic gate), outcome sync refused taskId={} target={}",
                        taskId, target);
                return;
            }
            task.setStatus(target);
            taskRepository.save(task);
        });
    }

    /**
     * 更新任务内某配置项的状态（CHECKED/IMPORTED/PUBLISHED/COMPLETED/FAILED 等）。
     */
    @Transactional
    public void updateItemStatus(Long taskId, String defCode, String status) {
        taskItemRepository.findByTaskIdAndDefCode(taskId, defCode).ifPresent(item -> {
            item.setStatus(status);
            taskItemRepository.save(item);
        });
    }

    /**
     * 任务删除级联清理（FR-4.4）。
     *
     * <p>级联范围 = 作业（jobs）+ 作业条目（job_items）+ 校验问题（validation_issues）
     * + 暂存行（config_staging_rows）+ 任务条目/文件（task_files：上传件与导出结果）
     * + 任务本体。物理文件（上传件/导出结果）在事务提交后再删盘，
     * 避免事务回滚后库里还有行、盘上文件已丢。
     *
     * <p>删除动作的操作流水（无主体操作流水，ADR-11b）：删除前落一条结构化流水行
     * （动作/对象/前值摘要/来源/时间），流水记录不含主体维度；落库的 AuditLog 表属 DC-10 的 P2。
     *
     * <p><b>runner 存活守卫</b>：存在 PENDING/RUNNING 作业时拒绝删除（409
     * {@code JOB_ALREADY_RUNNING}）；作业已 CANCELLED/FAILED/COMPLETED 但 runner 尚未退出时同样拒绝，
     * 文案为“作业正在收尾，请稍后重试”。runner 生命周期由 {@link JobHeartbeatRegistry} 的
     * {@code beginRunner/endRunner} 跟踪：作业创建事务内登记（回滚注销），{@code AsyncJobExecutor}
     * 的 finally（正常/异常/取消）注销。只有注销后才允许级联删除。
     *
     * <p><b>语义变更</b>：CANCELLED <b>不再立即可删</b>——取消只改 job 行，runner 的长事务仍可能在
     * 分片边界之后落 {@code config_staging_rows} / {@code task_files} / {@code validation_issues}。
     * 必须等 runner 自己退出（或进程重启后内存登记簿为空）才放行。
     *
     * <p><b>心跳/看门狗边界</b>：{@link JobHeartbeatRegistry#clear} 会被 {@code JobProgressService.finish}
     * 和 {@code JobWatchdog.judge} 调用；看门狗清心跳时 runner 线程可能仍活着，故删除闸门<b>不以心跳为准</b>，
     * 而以 runner 登记为准，避免把“卡死”误当成“可删”。V6 子表 FK 仍保留为二阶防线（迟到 INSERT 被拒），
     * 但不再承担主保证；物理文件（写盘成功、落行失败）仍可能残留。
     *
     * <p><b>建作业互斥</b>：本方法以任务行锁作为删除与
     * {@link com.example.configmgr.job.service.JobService#createAndStart} 的共同互斥点，
     * 锁顺序固定 task → job；先建作业则删除看到 PENDING 返回 409，先删任务则建作业 404。
     */
    @Transactional
    public void delete(Long taskId) {
        delete(taskId, null);
    }

    @Transactional
    public void delete(Long taskId, Set<Long> expectedJobIds) {
        // 先锁任务行（与 JobService.createAndStart 同一互斥点）：先建则这里看到 PENDING 返回 409；
        // 先删则建作业拿不到任务行返回 404。锁顺序固定 task → job，不反向等 job 行。
        Task task = lockForUpdate(taskId);

        List<Job> jobs = jobRepository.findByTaskId(taskId);
        assertExpectedJobSet(taskId, jobs, expectedJobIds);
        Job inFlight = IterableUtils.find(jobs, job -> job.getStatus() == Job.JobStatus.PENDING
                || job.getStatus() == Job.JobStatus.RUNNING);
        if (inFlight != null) {
            throw new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                    "Task #" + taskId + " still has unfinished job #" + inFlight.getId() + " ["
                            + inFlight.getJobType() + "] with status " + inFlight.getStatus()
                            + " (JOB_ALREADY_RUNNING); deletion would cascade through jobs, staging rows, and files. "
                            + "Wait for the job to finish or cancel it before deleting the task");
        }

        // C1：CANCELLED/FAILED 等终态也只是“状态已收”，runner 可能仍在自己的长事务里写子表。
        // 只要 runner 未退出（含看门狗清掉心跳但线程仍活着），一律拒绝级联；只有 AsyncJobExecutor
        // 的 finally 注销 runner 后才放行。心跳过期/看门狗清心跳不等于 runner 已退出。
        Job finishing;
        try {
            finishing = IterableUtils.find(jobs,
                    job -> heartbeatRegistry.isRunnerAlive(job.getId()));
        } catch (JobHeartbeatRegistry.RunnerActiveStateUnavailableException e) {
            // C1 / 多实例：Redis 不可用时不能把“查不到”当成“没有 runner”。fail-closed。
            log.warn("Task deletion refused because runner state is unavailable taskId={}", taskId, e);
            throw new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                    "Could not confirm whether jobs for task #" + taskId + " have finished because Redis is unavailable; "
                            + "deletion was refused to avoid orphan data, please retry later", e);
        }
        if (finishing != null) {
            throw new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                    "Job #" + finishing.getId() + " [" + finishing.getJobType() + "] for task #" + taskId
                            + " is still finishing with status " + finishing.getStatus()
                            + "; retry after the job runner exits");
        }

        List<TaskFile> files = taskFileRepository.findByTaskId(taskId);
        List<Long> jobIds = jobs.stream().map(Job::getId).toList();
        long stagingRows = CollectionUtils.size(stagingRowRepository.findByTaskId(taskId));

        // FR-4.4「删除动作入操作流水」本期形态：结构化日志行（动作/对象/前值摘要/来源/时间，
        // 无主体维度）。AuditLog 表尚未落库，当前只写日志。
        log.info("audit action=DELETE_TASK object=task#{} before=type={} status={} jobs={} stagingRows={} files={} source=ui/api at={}",
                taskId, task.getType(), task.getStatus(), CollectionUtils.size(jobIds), stagingRows,
                CollectionUtils.size(files), LocalDateTime.now());

        deleteTaskRecords(taskId, jobIds);

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deletePhysicalFiles(files);
                }
            });
        } else {
            deletePhysicalFiles(files);
        }
    }

    private static void assertExpectedJobSet(Long taskId, List<Job> jobs, Set<Long> expectedJobIds) {
        if (expectedJobIds == null) {
            return;
        }
        if (expectedJobIds.contains(null)) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "expectedJobIds must not contain null or duplicate job IDs");
        }
        Set<Long> actualJobIds = Set.copyOf(jobs.stream().map(Job::getId).toList());
        if (ObjectUtils.notEqual(actualJobIds, expectedJobIds)) {
            throw new ConflictException(ErrorCodes.TASK_JOB_SET_CHANGED,
                    "Task #" + taskId + " job set changed; deletion was refused");
        }
    }

    private void deleteTaskRecords(Long taskId, List<Long> jobIds) {
        if (CollectionUtils.isNotEmpty(jobIds)) {
            issueRepository.deleteByJobIdIn(jobIds);
            jobItemRepository.deleteByJobIdIn(jobIds);
        }
        jobRepository.deleteByTaskId(taskId);
        stagingRowRepository.deleteByTaskId(taskId);
        taskItemRepository.deleteByTaskId(taskId);
        taskFileRepository.deleteByTaskId(taskId);
        taskRepository.deleteById(taskId);
    }

    /**
     * Minor 6：单个文件删除失败不阻断其余文件（FileStorageService 自身吞 IOException，这里兜运行时异常）。
     */
    private void deletePhysicalFiles(List<TaskFile> files) {
        for (TaskFile file : files) {
            try {
                fileStorage.delete(file.getStoragePath());
            } catch (RuntimeException e) {
                log.warn("Failed to delete task physical file, continuing with remaining files path={}",
                        file.getStoragePath(), e);
            }
        }
    }

    public List<TaskFile> getFiles(Long taskId) {
        return taskFileRepository.findByTaskId(taskId);
    }

    /**
     * 最近一条作业（任意类型）的标量投影：单条 LIMIT 查询，按 createdAt DESC, id DESC。
     */
    public Optional<JobRepository.LatestJobRef> findLatestJob(Long taskId) {
        List<JobRepository.LatestJobRef> rows = jobRepository.findLatestRefs(taskId, PageRequest.of(0, 1));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    /**
     * 指定任务 EXPORT 文件的 defCode 列表（仅必要列、仅 EXPORT 类型）。
     */
    public List<String> findExportDefCodes(Long taskId) {
        return taskFileRepository.findDefCodesByTaskIdAndFileType(taskId, "EXPORT");
    }
}
