package com.example.configmgr.task.service;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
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
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.IterableUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.RegExUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.dao.DataIntegrityViolationException;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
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

    public List<Task> findAll() {
        TenantUser owner = RequestContextUtils.require();
        return taskRepository.findAllByTenantIdAndUserIdOrderByUpdatedAtDescIdDesc(
                owner.tenantId(), owner.userId());
    }

    /**
     * 当前 owner 最近的至多 {@code limit} 条任务，按记录更新时间倒序、id 兜底；
     * {@code limit <= 0} 直接返回空列表。
     */
    public List<Task> findRecent(int limit) {
        TenantUser owner = RequestContextUtils.require();
        if (limit <= 0) {
            return List.of();
        }
        return taskRepository.findByTenantIdAndUserIdOrderByUpdatedAtDescIdDesc(
                owner.tenantId(), owner.userId(), PageRequest.of(0, limit)).getContent();
    }

    /**
     * 当前 owner 的任务总数；与 {@link #findRecent(int)} 配套，避免分页查询重复 count。
     */
    public long countOwned() {
        TenantUser owner = RequestContextUtils.require();
        return taskRepository.countByTenantIdAndUserId(owner.tenantId(), owner.userId());
    }

    /**
     * 历史任务检索（任务中心列表）：只检索当前 owner 的任务。
     *
     * <p>关键词里的 LIKE 通配符在此转义（Q16②）：调换 {@code \} 在前，避免二次转义；
     * 转义后的 {@code %} / {@code _} 只作字面量匹配，配合查询里的 {@code ESCAPE '\'}。
     */
    public Page<Task> search(Task.TaskType type, Task.TaskStatus status, String keyword, Pageable pageable) {
        TenantUser owner = RequestContextUtils.require();
        return taskRepository.search(owner.tenantId(), owner.userId(), type, status,
                escapeLike(keyword), pageable);
    }

    static String escapeLike(String keyword) {
        return StringUtils.replaceEach(keyword,
                new String[]{"\\", "%", "_"}, new String[]{"\\\\", "\\%", "\\_"});
    }

    /**
     * 当前 owner 的任务读取；他人任务与不存在统一 404。
     */
    public Task findById(Long id) {
        Task task = requireOwnedTask(id);
        task.setItems(taskItemRepository.findByTaskIdOrderBySortOrder(id));
        return task;
    }

    /**
     * 当前 owner 的任务读取，不水合 items；他人任务与不存在统一 404。
     */
    public Task requireOwnedTask(Long id) {
        return requireOwnedTaskRaw(id);
    }

    /**
     * 当前 owner 的任务读取，不水合 items；他人任务、不存在及历史 NULL owner 统一 404。
     *
     * <p>用户面（REST/AI 工具/运行上下文刷新）只允许走本方法或 {@link #findOwnedTaskRaw(Long)}；
     * {@link #findByIdRaw(Long)} 仅供已确认的后台作业恢复与终态写入。
     */
    public Task requireOwnedTaskRaw(Long id) {
        TenantUser owner = RequestContextUtils.require();
        return taskRepository.findByIdAndTenantIdAndUserId(id, owner.tenantId(), owner.userId())
                .orElseThrow(() -> ResourceNotFoundException.of("Task", id));
    }

    /**
     * 当前 owner 的任务读取（不水合 items，找不到即 empty）；他人任务与历史 NULL owner 不可见。
     */
    public Optional<Task> findOwnedTaskRaw(Long id) {
        TenantUser owner = RequestContextUtils.require();
        return taskRepository.findByIdAndTenantIdAndUserId(id, owner.tenantId(), owner.userId());
    }

    /**
     * 事务内锁任务行（{@code SELECT ... FOR UPDATE}），并校验当前 owner。
     *
     * <p>删除与建作业共用此锁，调用方必须已处于事务中。锁只覆盖任务行，作业状态写入走各自的
     * 短事务/条件 UPDATE，不反向往等待任务行，故不形成 job → task 的反向锁环。
     *
     * @throws ResourceNotFoundException 任务不存在或不属于当前身份
     */
    public Task lockForUpdate(Long id) {
        TenantUser owner = RequestContextUtils.require();
        Task task = taskRepository.findByIdForUpdate(id)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", id));
        assertOwned(task, owner);
        return task;
    }

    private static void assertOwned(Task task, TenantUser owner) {
        if (!Objects.equals(task.getTenantId(), owner.tenantId())
                || !Objects.equals(task.getUserId(), owner.userId())) {
            throw ResourceNotFoundException.of("Task", task.getId());
        }
    }

    /**
     * 启动作业恢复等“任务可能已被删除”的路径：锁不到任务行时返回 empty，不抛 404。
     */
    public Optional<Task> tryLockForUpdate(Long id) {
        return taskRepository.findByIdForUpdate(id);
    }

    /**
     * 后台作业恢复/终态写入的裸取（不水合 items，<b>不带 owner 过滤</b>）。
     *
     * <p>用户面读取必须使用 {@link #requireOwnedTaskRaw(Long)} / {@link #findOwnedTaskRaw(Long)}；
     * 本方法只保留给已确认的后台恢复与终态写入路径。
     */
    public Optional<Task> findByIdRaw(Long id) {
        return taskRepository.findById(id);
    }

    @Transactional
    public Task create(Task.TaskType type, String title) {
        TenantUser owner = RequestContextUtils.require();
        Task task = new Task();
        task.setTenantId(owner.tenantId());
        task.setUserId(owner.userId());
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
     * <b>不以标题为唯一依据</b>。同一轮同一键 ⇒ 复用已有任务（{@code reused=true}，绝不二次创建）；
     * 同一轮不同键 ⇒ 明确冲突（{@code CREATE_TASK_CONFLICT}，本轮只允许创建一次）。
     *
     * <p>幂等标记落既有的 {@code settings_json}（{@code aiCreateKey}/{@code aiCreateRun}；
     * 跨 run 继续另记 {@code aiCreateRuns}）：不改变业务规格，跨进程重启仍可判定；
     * 其它设置（如 {@code importMode}）原样保留。首轮创建的同值可索引副本写
     * {@code tasks.ai_create_run} / {@code tasks.ai_create_key}（唯一约束，见 V12）。
     *
     * <h2>锁与事务边界（L-1）</h2>
     * <b>不再</b>用 {@code @Transactional} 包住 {@code synchronized}：那样锁在方法体结束时释放，
     * 事务却要等代理返回后才提交，第二个调用者进监视器后读不到未提交的插入，仍会重复建任务。
     * 现在锁<b>在事务之外</b>持有，事务由 {@link TransactionTemplate} 以
     * {@link TransactionDefinition#PROPAGATION_REQUIRES_NEW}（独立短事务）显式开启并提交 ——
     * 模板返回（已提交、事务资源已清理）之后才离开同步块。独立事务意味着调用方事务回滚
     * <b>不会</b>撤销已创建的任务（幂等记忆与任务行必须同生共死，否则会退化成"可重复创建"）。
     *
     * <p>跨实例不依赖这把 JVM 锁：唯一约束是权威兜底。并发插入被拒时事务已回滚，随后在新事务里
     * 回查赢家，按同一幂等口径返回复用或冲突（因此"重复创建"在任何实例组合下都收敛为至多一个）。
     * 回查不到赢家（冲突来自别处）时<b>原样上抛</b>完整性错误，不包装成"可重试的创建冲突"。
     */
    public CreateOutcome createIdempotent(Task.TaskType type, String title, String runId) {
        return createIdempotent(type, title, runId, null);
    }

    /**
     * 带显式续接目标的创建：{@code continuationTaskId} 非空才复用当前 EXPORT 任务。
     * 续接资格只认“任务存在、仍是 ACTIVE、同类型 EXPORT”；标题不参与身份判断。
     * 目标不成立时抛 {@link ConflictException}（{@code TARGET_INVALID}），绝不回退成新建。
     *
     * <p>续跑 run→key 记录在原任务 {@code settings_json.aiCreateRuns}，每个 run 独立比较 key；
     * 不改写原始 {@code ai_create_run}/{@code ai_create_key}。任务行锁让跨实例的同槽位续跑串行。
     */
    public CreateOutcome createIdempotent(Task.TaskType type, String title, String runId, Long continuationTaskId) {
        TenantUser owner = RequestContextUtils.require();
        String normalizedTitle = normalizeCreateName(title);
        String runToken = StringUtils.isBlank(runId) ? null : StringUtils.trim(runId);
        String key = createIdempotencyKey(type, normalizedTitle, runToken);
        Object lock = createLock(runToken == null ? "key:" + key : "run:" + runToken);
        synchronized (lock) {
            // 独立短事务（REQUIRES_NEW）：提交与锁释放都在本方法内完成，不并入调用方事务
            // （并入的话提交会晚于解锁，回到 L-1 的老问题）。
            TransactionTemplate tx = new TransactionTemplate(this.transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            try {
                return tx.execute(status -> createChecked(type, normalizedTitle, runToken, key,
                        continuationTaskId, owner));
            } catch (DataIntegrityViolationException conflict) {
                // 另一个实例（或另一线程）先落库：查重快照看不到未提交插入，由唯一约束拒绝。
                // 冲突事务已回滚，另开事务回查赢家 —— 同键复用、同轮不同键明确冲突。
                return resolveCreateConflict(runToken, key, conflict, owner);
            }
        }
    }

    /**
     * {@link #createIdempotent} 的事务体：查重 → 续跑复用/插入。
     */
    private CreateOutcome createChecked(Task.TaskType type, String normalizedTitle, String runToken, String key,
                                        Long continuationTaskId, TenantUser owner) {
        if (runToken != null) {
            Optional<Task> inRun = this.taskRepository
                    .findFirstByTenantIdAndUserIdAndAiCreateRunOrderByIdAsc(
                            owner.tenantId(), owner.userId(), runToken);
            if (inRun.isPresent()) {
                if (continuationTaskId != null && !inRun.get().getId().equals(continuationTaskId)) {
                    throw new ConflictException(ErrorCodes.CREATE_TASK_CONFLICT,
                            "Task #" + inRun.get().getId() + " was already created in this turn; "
                                    + "the explicit continuation target #" + continuationTaskId
                                    + " cannot reuse it");
                }
                return reuseOrConflict(inRun.get(), key, runToken);
            }
        }
        if (continuationTaskId != null) {
            return continueCurrentTask(type, runToken, key, continuationTaskId, owner);
        }
        if (runToken == null) {
            Optional<Task> sameKey = this.taskRepository
                    .findFirstByTenantIdAndUserIdAndAiCreateKeyOrderByIdAsc(
                            owner.tenantId(), owner.userId(), key);
            if (sameKey.isPresent()) {
                Task existing = sameKey.get();
                log.info("create_task idempotency key hit, task reused taskId={}", existing.getId());
                return new CreateOutcome(existing, true);
            }
        }

        Task task = newIdempotentTask(type, normalizedTitle, runToken, key, owner);
        // flush 而非 save：让唯一约束在本事务内立即裁决（冲突在锁内收敛，不留到提交时才发现）
        Task saved = this.taskRepository.saveAndFlush(task);
        log.info("create_task task persisted taskId={} idemKey={} runId={}", saved.getId(), key, runToken);
        return new CreateOutcome(saved, false);
    }

    private static Task newIdempotentTask(Task.TaskType type, String normalizedTitle, String runToken,
                                          String key, TenantUser owner) {
        Task task = new Task();
        task.setTenantId(owner.tenantId());
        task.setUserId(owner.userId());
        task.setType(type);
        task.setTitle(normalizedTitle);
        task.setCurrentStep(TaskSteps.first(type));
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("aiCreateKey", key);
        if (runToken != null) {
            settings.put("aiCreateRun", runToken);
        }
        try {
            task.setSettingsJson(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(settings));
        } catch (Exception ex) {
            throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                    "Could not serialize task settings", ex);
        }
        task.setAiCreateKey(key);
        task.setAiCreateRun(runToken);
        return task;
    }

    private CreateOutcome continueCurrentTask(Task.TaskType type, String runToken, String key,
                                              Long continuationTaskId, TenantUser owner) {
        Optional<Task> found = this.taskRepository.findByIdForUpdate(continuationTaskId);
        if (found.isEmpty()) {
            throw continuationInvalid(continuationTaskId, "does not exist");
        }
        Task existing = found.get();
        assertOwned(existing, owner);
        if (!isContinuationEligible(existing, type)) {
            throw continuationInvalid(continuationTaskId,
                    existing.getStatus() != Task.TaskStatus.ACTIVE
                            ? "is " + existing.getStatus()
                            : "is not an ACTIVE EXPORT task");
        }
        if (runToken == null) {
            return new CreateOutcome(existing, true);
        }
        Map<String, Object> settings = readSettings(existing);
        Map<String, String> runKeys = continuationRunKeys(settings, existing.getId());
        String priorKey = runKeys.get(runToken);
        if (priorKey != null) {
            if (priorKey.equals(key)) {
                log.info("create_task continuation same-run key hit taskId={} runId={}", existing.getId(), runToken);
                return new CreateOutcome(existing, true);
            }
            throw new ConflictException(ErrorCodes.CREATE_TASK_CONFLICT,
                    "Task #" + existing.getId() + " was already continued in this turn with a different key; "
                            + "no task was created or continued");
        }
        runKeys.put(runToken, key);
        settings.put("aiCreateRuns", runKeys);
        try {
            existing.setSettingsJson(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(settings));
        } catch (Exception ex) {
            throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                    "Could not serialize the task continuation marker", ex);
        }
        existing = this.taskRepository.saveAndFlush(existing);
        log.info("create_task continuation target reused taskId={} runId={}", existing.getId(), runToken);
        return new CreateOutcome(existing, true);
    }

    private static ConflictException continuationInvalid(Long taskId, String reason) {
        return new ConflictException(ErrorCodes.TARGET_INVALID,
                "Task #" + taskId + " " + reason + "; no task was created or continued");
    }

    /**
     * 显式续接的请求/执行共用资格：任务存在、ACTIVE、同类型 EXPORT。
     */
    public static boolean isContinuationEligible(Task task, Task.TaskType type) {
        return task != null && task.getStatus() == Task.TaskStatus.ACTIVE
                && task.getType() == Task.TaskType.EXPORT
                && type == Task.TaskType.EXPORT;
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
     * {@code aiCreateRuns} 的 run→key 映射：同一任务跨多个 run 续接时，每个 run 各自记住本次 key。
     * 不用旧 list 格式兼容；旧格式视为不可读，避免“只比较最后一次 key”。
     */
    private static Map<String, String> continuationRunKeys(Map<String, Object> settings, Long taskId) {
        Object raw = settings.get("aiCreateRuns");
        if (raw == null) {
            return new LinkedHashMap<>();
        }
        if (!(raw instanceof Map<?, ?> values)) {
            throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                    "Task #" + taskId + " has a non-object aiCreateRuns value; "
                            + "the creation slot cannot be reused safely");
        }
        Map<String, String> runKeys = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String run) || run.isBlank()
                    || !(entry.getValue() instanceof String key) || key.isBlank()) {
                throw new CodedIllegalStateException(ErrorCodes.TASK_SETTINGS_UNREADABLE,
                        "Task #" + taskId + " has an invalid aiCreateRuns entry; "
                                + "the creation slot cannot be reused safely");
            }
            runKeys.put(run, key);
        }
        return runKeys;
    }

    /**
     * 同轮已有任务：同键复用，不同键 = 本轮已创建过（单轮上限 1）。
     */
    private CreateOutcome reuseOrConflict(Task existing, String key, String runToken) {
        if (key.equals(existing.getAiCreateKey())) {
            log.info("create_task same-run idempotency key hit, task reused taskId={} runId={}",
                    existing.getId(), runToken);
            return new CreateOutcome(existing, true);
        }
        throw new ConflictException(ErrorCodes.CREATE_TASK_CONFLICT,
                "Task #" + existing.getId() + " was already created in this turn; no task was created. "
                        + "Use navigate_to to open the existing task, or start a new turn.");
    }

    /**
     * 唯一约束冲突后的收敛：在<b>新事务</b>里回查赢家（冲突事务已回滚，不能复用其快照）。
     *
     * <p><b>回查不到赢家时不改写原因</b>：那说明冲突并非来自这两条幂等约束（或赢家已不可见），
     * 本轮没有创建任何任务，但把它包装成 {@code CREATE_TASK_CONFLICT}「请稍后重试」会把
     * "莫名的完整性错误"误导成"可重试的业务冲突"。这里保留原始 {@link DataIntegrityViolationException}
     * 上抛（由全局异常处理按 500 + 原文记录），fail-closed 且原因可追。
     */
    private CreateOutcome resolveCreateConflict(String runToken, String key,
                                                DataIntegrityViolationException conflict, TenantUser owner) {
        log.info("create_task unique constraint hit on concurrent create, re-querying runId={}", runToken);
        TransactionTemplate readTx = new TransactionTemplate(this.transactionManager);
        readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        readTx.setReadOnly(true);
        CreateOutcome resolved;
        try {
            resolved = readTx.execute(status -> {
                if (runToken != null) {
                    return this.taskRepository
                            .findFirstByTenantIdAndUserIdAndAiCreateRunOrderByIdAsc(
                                    owner.tenantId(), owner.userId(), runToken)
                            .map(existing -> reuseOrConflict(existing, key, runToken))
                            .orElse(null);
                }
                return this.taskRepository
                        .findFirstByTenantIdAndUserIdAndAiCreateKeyOrderByIdAsc(
                                owner.tenantId(), owner.userId(), key)
                        .map(existing -> new CreateOutcome(existing, true))
                        .orElse(null);
            });
        } catch (ConflictException e) {
            // 回查到了赢家且判定"本轮已创建过"：这是权威业务结论，不是回查失败
            throw e;
        } catch (RuntimeException requeryFailure) {
            // 回查自身失败：不改写成"可重试冲突"，保留原始完整性错误并附带回查失败
            log.error("create_task re-query failed after unique conflict idemKey={} runId={}",
                    key, runToken, requeryFailure);
            conflict.addSuppressed(requeryFailure);
            throw conflict;
        }
        if (resolved != null) {
            return resolved;
        }
        log.error("create_task no existing task found after unique conflict, rethrowing original error idemKey={} runId={}",
                key, runToken, conflict);
        throw conflict;
    }

    /**
     * 幂等创建结果（{@code reused=true} = 命中已有键，未二次创建）。
     */
    public record CreateOutcome(Task task, boolean reused) {
    }

    /**
     * 分片锁：按 run/key 串行化同进程内的并发创建。
     * <b>不是正确性来源</b>：跨实例（以及同进程并发提交）由 {@code tasks.ai_create_run} /
     * {@code tasks.ai_create_key} 的唯一约束兜底，见 {@link #createIdempotent}。
     */
    private static final Object[] CREATE_LOCKS = createLocks();

    private static Object[] createLocks() {
        Object[] locks = new Object[64];
        Arrays.setAll(locks, index -> new Object());
        return locks;
    }

    private static Object createLock(String scope) {
        return CREATE_LOCKS[Math.floorMod(scope.hashCode(), ArrayUtils.getLength(CREATE_LOCKS))];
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
     * R-137（T4）步骤白名单：<b>事实源已上收到 {@link TaskSteps}</b>（步骤名/序列/首步/前后关系
     * 只有那一份；本类不再保留副本）。{@code DONE} 是两类任务通用的完成态。
     * ExportJobRunner 写 {@code EXPORT}、PublishJobRunner 写 {@code PUBLISH}，均在各自序列内。
     */
    private static final Pattern STEP_FORMAT = Pattern.compile("^[A-Z][A-Z0-9_]*$");

    @Transactional
    public Task goToStep(Long taskId, String step) {
        Task task = requireOwnedTask(taskId);
        // R-137 双守卫：①终态守卫（与 JobService.assertTaskNotFinalized / 前端 isCurrentTaskReadOnly 同口径）
        assertTaskNotFinalized(task);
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
        if (TaskSteps.EXPORT.equals(normalized)) {
            throw new CodedIllegalArgumentException(ErrorCodes.STEP_INVALID,
                    "EXPORT step is written only after a real export job is created");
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
     * R-137 终态守卫（goToStep 版，口径与 {@code JobService#createAndStart} 的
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
        if (!"MERGE".equals(mode) && !"REPLACE".equals(mode)) {
            throw new CodedIllegalArgumentException(ErrorCodes.IMPORT_MODE_INVALID,
                    "Import mode must be MERGE or REPLACE");
        }
        Task task = requireOwnedTask(taskId);

        // settings 不可解析时 fail-closed：不得以空 Map 重建并丢掉 aiCreateKey/aiCreateRun 等幂等标记。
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
            throw new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                    "Could not confirm whether jobs for task #" + taskId + " have finished because Redis is unavailable; "
                            + "deletion was refused to avoid orphan data, please retry later");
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
        if (!actualJobIds.equals(expectedJobIds)) {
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
        requireOwnedTask(taskId);
        return taskFileRepository.findByTaskId(taskId);
    }
}
