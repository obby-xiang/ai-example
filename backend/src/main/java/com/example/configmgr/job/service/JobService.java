package com.example.configmgr.job.service;

import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.entity.ValidationIssue;
import com.example.configmgr.job.repo.JobItemRepository;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.repo.ValidationIssueRepository;
import com.example.configmgr.task.entity.ReviewStatus;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import com.fasterxml.jackson.databind.JsonNode;
import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.gate.ImportPrecheckFacts;
import com.fasterxml.jackson.databind.node.MissingNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongConsumer;

@Slf4j
@Service
@RequiredArgsConstructor
public class JobService {

    /**
     * "在途"作业状态：用于同类互斥、取消与启动失败收敛；runner 存活守卫独立扫描全部旧作业。
     */
    private static final List<Job.JobStatus> IN_FLIGHT =
            List.of(Job.JobStatus.PENDING, Job.JobStatus.RUNNING);

    /**
     * 导入侧暂存只来自 UPLOAD（预检对 EXPORT 回退文件不写暂存），故指纹比对一律对 UPLOAD 项取值
     * （预检查侧可能记的是 EXPORT 回退项 —— 那属于"UPLOAD 指纹缺失"，按从严口径走
     * {@code PRECHECK_STALE}，绝不拿 EXPORT 指纹比 UPLOAD）。
     */
    private static final String IMPORT_FILE_TYPE = "UPLOAD";

    /**
     * 新增机器可读码（A5）：预检查文件指纹缺失或与当前 UPLOAD 件不一致 —— 视同"未预检查"。
     */
    public static final String PRECHECK_STALE_CODE = ErrorCodes.PRECHECK_STALE;

    /**
     * 任务终态守卫：任务已"真正结束"时拒绝新建作业（409 {@code TASK_FINALIZED}）。
     *
     * <p><b>终态判据与真实作业一致</b>：CANCELLED 恒拒；其余任务状态仅作展示，
     * 最终作业按任务类型核对 —— IMPORT 须存在 PUBLISH 成功作业、EXPORT 须存在 EXPORT 成功作业。
     * 预检查成功不构成最终作业，因此人工 PRECHECK 仍可按既有作业口径继续；
     * 任务联动写失败导致 ACTIVE/FAILED 残留时，已有成功最终作业同样拒绝重复创建。
     *
     * <p>与 {@link #assertNoJobInFlight} 同在落库之前抛出（被拒请求不留 PENDING 行）。
     * 观察项 O-a：守卫检查与落库之间的 TOCTOU 窗口与既有两守卫同风险基线，登记不改。
     */
    private static final Set<Job.JobStatus> FINAL_JOB_STATUSES = Set.of(Job.JobStatus.COMPLETED);

    private void assertTaskNotFinalized(Task lockedTask, Job.JobType jobType) {
        ConflictException conflict = finalizedConflict(lockedTask, jobType);
        if (conflict != null) {
            throw conflict;
        }
    }

    /**
     * 任务终态判据的<b>只读口径</b>（执行路径与 AI 预检共用同一份判据，见 {@code gate/ToolPreflightService}）：
     *
     * @return 冲突（非 null 即"已终态、禁止新建作业"）；{@code null} 表示通过
     * @throws ResourceNotFoundException 任务不存在（与执行路径同一口径，不吞成"通过"）
     */
    public ConflictException finalizedConflict(Long taskId, Job.JobType jobType) {
        return finalizedConflict(task(taskId), jobType);
    }

    /**
     * 使用已读取任务判定终态，避免同一预检/启动操作重复加载任务行。
     */
    public ConflictException finalizedConflict(Task task, Job.JobType jobType) {
        Long taskId = task.getId();
        if (task.getStatus() == Task.TaskStatus.CANCELLED) {
            return new ConflictException(ErrorCodes.TASK_FINALIZED,
                    "Task #" + taskId + " is CANCELLED; new jobs are forbidden (TASK_FINALIZED). "
                            + "Create a new task if you want to start again");
        }
        // 以真实成功作业为准，任务状态只作展示：联动写失败时即使仍为 ACTIVE/FAILED 也不得重复创建。
        // IMPORT 的最终作业是 PUBLISH；预检查成功本身不构成终态，仍可继续预检/发布。
        Job.JobType finalJobType = task.getType() == Task.TaskType.IMPORT
                ? Job.JobType.PUBLISH : Job.JobType.EXPORT;
        boolean hasFinalJob = jobRepository
                .findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(taskId, finalJobType, FINAL_JOB_STATUSES)
                .isPresent();
        if (hasFinalJob) {
            return new ConflictException(ErrorCodes.TASK_FINALIZED,
                    "Task #" + taskId + " already has a successful " + finalJobType
                            + " job; duplicate jobs are forbidden (TASK_FINALIZED)");
        }
        return null;
    }

    /**
     * 任务原始记录（AI 预检要读标题/类型/状态做目标摘要；找不到即 empty）。
     */
    public Optional<Task> findTask(Long taskId) {
        return taskId == null ? Optional.empty() : taskService.findByIdRaw(taskId);
    }

    /**
     * 复核就绪只读检查的 runner 存活状态：存活、无存活或状态未知（Redis/读失败）。
     */
    public enum RunnerState {
        ALIVE,
        NONE,
        UNKNOWN
    }

    /**
     * 只读查询任务是否存在存活 runner；Redis/读失败不伪装成无存活，返回 UNKNOWN 由调用方上抛失败关闭。
     */
    public RunnerState runnerState(Long taskId) {
        if (taskId == null) {
            return RunnerState.NONE;
        }
        for (Job existing : jobRepository.findByTaskId(taskId)) {
            try {
                if (heartbeatRegistry.isRunnerAlive(existing.getId())) {
                    return RunnerState.ALIVE;
                }
            } catch (JobHeartbeatRegistry.RunnerActiveStateUnavailableException e) {
                log.warn("Runner state is unavailable for review readiness taskId={} jobId={}", taskId, existing.getId(), e);
                return RunnerState.UNKNOWN;
            }
        }
        return RunnerState.NONE;
    }

    /**
     * 旧 runner 仍存活时的只读冲突口径（AI 预检与执行前复核共用；无冲突返回 {@code null}）。
     */
    public ConflictException runnerConflict(Long taskId) {
        for (Job existing : jobRepository.findByTaskId(taskId)) {
            boolean alive;
            try {
                alive = heartbeatRegistry.isRunnerAlive(existing.getId());
            } catch (JobHeartbeatRegistry.RunnerActiveStateUnavailableException e) {
                log.warn("Runner state is unavailable for precheck taskId={}", taskId, e);
                return new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                        "Could not confirm whether the previous job for task #" + taskId
                                + " has finished because Redis is unavailable; please retry later");
            }
            if (alive) {
                return new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                        "Previous job #" + existing.getId() + " [" + existing.getJobType() + "] for task #"
                                + taskId + " is still finishing");
            }
        }
        return null;
    }

    private Task task(Long taskId) {
        return taskService.findByIdRaw(taskId)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", taskId));
    }

    private final JobRepository jobRepository;
    private final ValidationIssueRepository issueRepository;
    private final JobCancellationRegistry cancellationRegistry;
    private final JobHeartbeatRegistry heartbeatRegistry;
    private final JobTerminalWriter terminalWriter;
    private final AsyncJobExecutor asyncJobExecutor;
    private final TaskService taskService;
    private final TaskItemRepository taskItemRepository;
    private final ConfigStagingRowRepository stagingRowRepository;
    private final JobItemRepository jobItemRepository;
    private final TaskFileRepository taskFileRepository;
    private final FileStorageService fileStorageService;
    private final PlatformTransactionManager transactionManager;

    /**
     * 建作业并异步执行（REST {@code POST /api/tasks/{id}/jobs} 与 AI 工具的同一入口）。
     *
     * <h2>两道入口守卫</h2>
     * <ol>
     * <li><b>同类互斥 → 409 {@code JOB_ALREADY_RUNNING}</b>（{@link #assertNoJobInFlight}）：
     *     同任务 + 同类型已有 PENDING/RUNNING 作业时拒绝新建 —— 否则两个导出并发写同一
     *     {@code task_files(task, def, EXPORT)} 行（后发者覆盖），进度也互不感知；</li>
     * <li><b>预检查阻断 → 409 {@code PRECHECK_NOT_PASSED}</b>（{@link #assertPrecheckPassed}）：
     *     PUBLISH 前必须存在一次<b>通过</b>的 PRECHECK —— 否则未通过校验的数据可直接写暂存并发布。</li>
     * </ol>
     *
     * <p>两者都在<b>作业落库之前</b>抛出，故被拒的请求不会留下 PENDING 作业行（不会反过来把互斥守卫钉死）。
     * 与 DC-11 的 409 串行化风格一致：{@link ConflictException#getCode()} 为机器可读码，由
     * {@code GlobalExceptionHandler} 转成 409 + {@code code}。
     */
    @Transactional
    public Job createAndStart(Long taskId, Job.JobType jobType) {
        if (jobType == Job.JobType.IMPORT) {
            throw new ConflictException(ErrorCodes.JOB_TYPE_RETIRED,
                    "Standalone IMPORT jobs are retired; precheck consumes staging silently");
        }
        return createAndStart(taskId, jobType, ignored -> {
        });
    }

    @Transactional
    public Job createAndStartExport(Long taskId, LongConsumer freezeInput) {
        return createAndStart(taskId, Job.JobType.EXPORT, freezeInput);
    }

    /**
     * 导入准备卡提交域的原子启动：同一任务行锁与事务内复核准备前置、重算并比对批准时
     * {@code launchFactsHash}（文件缺失/重复/替换/版本/存储键/digest/size 变化即 {@code PRECHECK_STALE}
     * 失败关闭不创建），一致后才创建 PRECHECK 作业并同事务写 {@code PRECHECK} 步；作业行创建时把精确
     * jobId 回报调用方（宿主执行态记录 createdJobId，超时仅按该 ID 对账）。
     */
    @Transactional
    public Job createAndStartPrecheck(Long taskId, String approvedLaunchFactsHash, LongConsumer createdJobIdCallback) {
        Task lockedTask = taskService.lockForUpdate(taskId);
        assertImportUploadReady(lockedTask);
        verifyApprovedLaunchFacts(lockedTask, approvedLaunchFactsHash);
        Job job = createAndStartLocked(taskId, lockedTask, Job.JobType.PRECHECK, jobId -> {
            if (createdJobIdCallback != null) {
                createdJobIdCallback.accept(jobId);
            }
        });
        taskService.writeImportPrecheckStepAfterJobLaunch(taskId);
        return job;
    }

    private void assertImportUploadReady(Task task) {
        if (task.getType() != Task.TaskType.IMPORT) {
            throw new ConflictException(ErrorCodes.TASK_TYPE_INVALID,
                    "Task #" + task.getId() + " is not an IMPORT task; precheck launch is refused");
        }
        assertTaskNotFinalized(task, Job.JobType.PRECHECK);
        if (!TaskSteps.UPLOAD.equals(task.getCurrentStep())) {
            throw new ConflictException(ErrorCodes.STEP_NOT_IN_SEQUENCE,
                    "Task #" + task.getId() + " is not at the UPLOAD step; precheck launch is refused");
        }
        List<TaskItem> items = ObjectUtils.getIfNull(task.getItems(), List::of);
        if (items.isEmpty()) {
            throw new ConflictException(ErrorCodes.STEP_NOT_IN_SEQUENCE,
                    "Task #" + task.getId() + " has no selected configurations; precheck launch is refused");
        }
    }

    private void verifyApprovedLaunchFacts(Task task, String approvedLaunchFactsHash) {
        List<TaskFile> uploads = this.taskFileRepository.findByTaskIdAndFileType(task.getId(), IMPORT_FILE_TYPE);
        ImportPrecheckFacts.LaunchSnapshot snapshot = ImportPrecheckFacts.launch(task.getId(),
                ImportPrecheckFacts.sortedSelection(task), uploads, this.fileStorageService);
        if (!snapshot.isComplete() || StringUtils.isBlank(approvedLaunchFactsHash)
                || ObjectUtils.notEqual(approvedLaunchFactsHash, ImportPrecheckFacts.launchFactsHash(snapshot))) {
            log.warn("Approved upload launch facts changed before precheck job creation; refusing taskId={} complete={}",
                    task.getId(), snapshot.isComplete());
            throw new ConflictException(ErrorCodes.PRECHECK_STALE,
                    "Approved upload facts changed before precheck launch; confirmation must be refreshed");
        }
    }

    private Job createAndStart(Long taskId, Job.JobType jobType, LongConsumer beforeStart) {
        // 与 TaskService.delete 共用任务行锁，锁顺序固定 task → job。
        // 删除先提交时这里拿不到任务行 → 404；建作业先提交时删除看到 PENDING → 409。
        Task lockedTask = taskService.lockForUpdate(taskId);
        return createAndStartLocked(taskId, lockedTask, jobType, beforeStart);
    }

    private Job createAndStartLocked(Long taskId, Task lockedTask, Job.JobType jobType, LongConsumer beforeStart) {
        if (jobType == Job.JobType.IMPORT) {
            throw new ConflictException(ErrorCodes.JOB_TYPE_RETIRED,
                    "Standalone IMPORT jobs are retired; precheck consumes staging silently");
        }
        assertTaskNotFinalized(lockedTask, jobType);
        assertNoJobInFlight(taskId, jobType);
        // 同任务在途（非终态）作业的 runner 未退出时仍是写者；新建任何类型作业前都查共享 runner 存活。
        assertNoRunnerInFlight(taskId);
        assertReviewAllowed(lockedTask, jobType);
        assertPrecheckPassed(taskId, jobType);

        Job job = new Job();
        job.setTaskId(taskId);
        job.setJobType(jobType);
        job.setStatus(Job.JobStatus.PENDING);
        job = jobRepository.save(job);
        beforeStart.accept(job.getId());
        if (jobType == Job.JobType.EXPORT) {
            // select-defs 会回落到首步；作业已真实创建后由本域路径恢复权威 EXPORT 步，
            // 通用 goToStep 不再接受 EXPORT 目标。
            taskService.writeExportStepAfterJobLaunch(taskId);
        }
        cancellationRegistry.register(job.getId());

        // runner 登记必须在创建事务内、commit 之前完成，task 行锁覆盖“提交→登记”全窗口。
        // 回滚时由 afterCompletion 注销本地/Redis 登记，避免键泄漏。
        final Job savedJob = job;
        boolean synchronizationActive = TransactionSynchronizationManager.isSynchronizationActive();
        if (synchronizationActive) {
            registerRunnerStartSynchronization(savedJob);
        }
        startRunner(savedJob, synchronizationActive);

        if (!synchronizationActive) {
            executeJob(savedJob);
        }
        return job;
    }

    /**
     * 复核与发布门禁：PRECHECK 在复核锁定态禁止新建；PUBLISH 仅允许 IMPORT 任务在
     * APPROVED 且最新 PRECHECK 仍等于绑定快照时创建。
     */
    private void assertReviewAllowed(Task lockedTask, Job.JobType jobType) {
        if (jobType == Job.JobType.EXPORT) {
            return;
        }
        if (jobType == Job.JobType.PRECHECK) {
            taskService.assertReviewInputUnlocked(lockedTask);
            return;
        }
        if (lockedTask.getType() != Task.TaskType.IMPORT
                || lockedTask.getReviewStatus() != ReviewStatus.APPROVED) {
            throw new ConflictException(ErrorCodes.REVIEW_NOT_APPROVED,
                    "Task #" + lockedTask.getId() + " must be approved by review before PUBLISH "
                            + "(" + ErrorCodes.REVIEW_NOT_APPROVED + ")");
        }
        assertPublishSnapshotCurrent(lockedTask);
    }

    private void assertPublishSnapshotCurrent(Task task) {
        Long boundPrecheckId = task.getReviewPrecheckJobId();
        if (boundPrecheckId == null) {
            throw reviewStale(task.getId(), "the approved task has no bound precheck snapshot");
        }
        Job precheck = latestPrecheck(task.getId()).orElse(null);
        if (!isCompletedWithoutReviewErrors(precheck)
                || !Objects.equals(precheck.getId(), boundPrecheckId)) {
            throw reviewStale(task.getId(), "latest PRECHECK no longer matches the approved snapshot");
        }
        ConflictException drift = reviewImportConflict(task.getId(), precheck);
        if (drift != null) {
            throw drift;
        }
    }

    private static boolean isCompletedWithoutReviewErrors(Job job) {
        return job != null && job.getStatus() == Job.JobStatus.COMPLETED && job.getErrorCount() == 0;
    }

    private static ConflictException reviewStale(Long taskId, String detail) {
        return new ConflictException(ErrorCodes.REVIEW_IMPORT_STALE,
                "Task #" + taskId + " review snapshot is stale: " + detail
                        + " (" + ErrorCodes.REVIEW_IMPORT_STALE + ")");
    }

    /**
     * 复核/发布输入漂移校验：当前 task_items 的 defCode 集合与该轮 PRECHECK 指纹摘要一致，
     * 当前各 UPLOAD 文件的 sha256+size+@Version+不可变存储键与预检快照一致，且暂存行不引用
     * 当前任务项之外的配置；漂移返回 409 {@code REVIEW_IMPORT_STALE}。
     */
    public ConflictException reviewImportConflict(Long taskId, Job precheck) {
        SnapshotProblem problem = findSnapshotProblem(taskId, precheck);
        if (problem == null) {
            return null;
        }
        return new ConflictException(ErrorCodes.REVIEW_IMPORT_STALE,
                "Task #" + taskId + " review snapshot is stale: " + problem.detail()
                        + " (" + ErrorCodes.REVIEW_IMPORT_STALE + ")");
    }

    private ConflictException importFingerprintConflict(Long taskId, Job precheck) {
        SnapshotProblem problem = findSnapshotProblem(taskId, precheck);
        return problem == null ? null : stale(problem.defCode(), problem.detail());
    }

    private SnapshotProblem findSnapshotProblem(Long taskId, Job precheck) {
        if (precheck == null) {
            return new SnapshotProblem("-", "no precheck job");
        }
        JsonNode summary = parseFingerprintSummary(precheck.getResultJson());
        Set<String> roundCodes = new LinkedHashSet<>();
        summary.fieldNames().forEachRemaining(roundCodes::add);
        Set<String> currentCodes = new LinkedHashSet<>();
        for (TaskItem item : taskItemRepository.findByTaskIdOrderBySortOrder(taskId)) {
            currentCodes.add(item.getDefCode());
        }
        if (currentCodes.isEmpty() || !Objects.equals(currentCodes, roundCodes)) {
            return new SnapshotProblem("-", "current task_items " + currentCodes
                    + " differ from the precheck round " + roundCodes);
        }
        SnapshotProblem fingerprint = findImportFingerprintProblem(taskId, precheck, summary);
        if (fingerprint != null) {
            return fingerprint;
        }
        return findStagingProblem(taskId, currentCodes);
    }

    private SnapshotProblem findImportFingerprintProblem(Long taskId, Job precheck, JsonNode summary) {
        for (TaskItem item : taskItemRepository.findByTaskIdOrderBySortOrder(taskId)) {
            String defCode = item.getDefCode();
            JsonNode recorded = summary.path(defCode).path(IMPORT_FILE_TYPE);
            if (!recorded.isObject()) {
                return new SnapshotProblem(defCode, "definition " + defCode + " has no " + IMPORT_FILE_TYPE
                        + " file fingerprint in the latest successful precheck job #" + precheck.getId()
                        + " (it is a historical precheck or recorded another fileType)");
            }
            TaskFile file = taskFileRepository
                    .findByTaskIdAndDefCodeAndFileType(taskId, defCode, IMPORT_FILE_TYPE)
                    .orElse(null);
            if (file == null) {
                return new SnapshotProblem(defCode,
                        "definition " + defCode + " has no current " + IMPORT_FILE_TYPE + " file");
            }
            SnapshotProblem metadata = checkRecordedMetadata(recorded, precheck);
            if (metadata != null) {
                metadata = new SnapshotProblem(defCode, "definition " + defCode + " " + metadata.detail());
                return metadata;
            }
            SnapshotProblem drift = checkCurrentFile(taskId, defCode, precheck, file, recorded);
            if (drift != null) {
                return drift;
            }
            SnapshotProblem staging = checkRecordedStagingCount(taskId, defCode, precheck, recorded);
            if (staging != null) {
                return staging;
            }
        }
        return null;
    }

    private SnapshotProblem checkRecordedStagingCount(Long taskId, String defCode, Job precheck, JsonNode recorded) {
        String gateContext = "precheckGate jobId=" + precheck.getId() + " taskId=" + taskId + " defCode=" + defCode;
        Long expectedRows = longValue(recorded, "stagingRowCount", gateContext);
        if (expectedRows == null) {
            return new SnapshotProblem(defCode, "definition " + defCode
                    + " has missing or invalid stagingRowCount metadata in the precheck fingerprint");
        }
        if (expectedRows < 0) {
            return new SnapshotProblem(defCode, "definition " + defCode
                    + " has negative stagingRowCount metadata in the precheck fingerprint");
        }
        long actual = stagingRowRepository.countByTaskIdAndDefCode(taskId, defCode);
        if (actual != expectedRows) {
            return new SnapshotProblem(defCode, "definition " + defCode
                    + " staging rows changed since precheck (precheck rows=" + expectedRows
                    + "; current rows=" + actual + ")");
        }
        return null;
    }

    private SnapshotProblem checkRecordedMetadata(JsonNode recorded, Job precheck) {
        String gateContext = "precheckGate jobId=" + precheck.getId() + " metadata";
        String expectedSha = textValue(recorded, "sha256");
        Long expectedSize = longValue(recorded, "size", gateContext);
        Long expectedVersion = longValue(recorded, "version", gateContext);
        String expectedKey = textValue(recorded, "storageKey");
        if (StringUtils.isBlank(expectedSha) || expectedSize == null || expectedSize < 0
                || expectedVersion == null || StringUtils.isBlank(expectedKey)) {
            return new SnapshotProblem("-", "the latest successful precheck job #" + precheck.getId()
                    + " has incomplete " + IMPORT_FILE_TYPE
                    + " file fingerprint metadata (sha256/size/version/storageKey required)");
        }
        return null;
    }

    private SnapshotProblem checkCurrentFile(Long taskId, String defCode, Job precheck,
                                             TaskFile file, JsonNode recorded) {
        String gateContext = "precheckGate jobId=" + precheck.getId() + " taskId=" + taskId
                + " defCode=" + defCode + " currentFile";
        String expectedSha = textValue(recorded, "sha256");
        Long expectedSize = longValue(recorded, "size", gateContext);
        Long expectedVersion = longValue(recorded, "version", gateContext);
        String expectedKey = textValue(recorded, "storageKey");
        Long currentVersion = file.getVersion();
        if (currentVersion == null || expectedVersion == null || !currentVersion.equals(expectedVersion)) {
            return new SnapshotProblem(defCode, "definition " + defCode + " " + IMPORT_FILE_TYPE
                    + " file version changed (precheck version=" + expectedVersion
                    + "; current version=" + currentVersion + ")");
        }
        String currentKey = file.getStoragePath();
        if (StringUtils.isBlank(currentKey) || !Objects.equals(expectedKey, currentKey)) {
            return new SnapshotProblem(defCode, "definition " + defCode + " " + IMPORT_FILE_TYPE
                    + " file storage key changed (precheck key=" + expectedKey + "; current key=" + currentKey + ")");
        }
        FileStorageService.FileDigest current;
        try {
            current = fileStorageService.digest(currentKey);
        } catch (IOException e) {
            log.warn("Current upload fingerprint could not be read taskId={} defCode={}", taskId, defCode, e);
            return new SnapshotProblem(defCode, "definition " + defCode + " the current "
                    + IMPORT_FILE_TYPE + " file is unreadable");
        }
        if (StringUtils.isBlank(expectedSha) || expectedSize == null
                || ObjectUtils.notEqual(expectedSha, current.sha256()) || expectedSize != current.size()) {
            return new SnapshotProblem(defCode, "definition " + defCode + " " + IMPORT_FILE_TYPE
                    + " file was replaced (precheck sha256=" + StringUtils.left(expectedSha, 12)
                    + " size=" + expectedSize + "; current sha256="
                    + StringUtils.left(current.sha256(), 12) + " size=" + current.size() + ")");
        }
        return null;
    }

    private SnapshotProblem findStagingProblem(Long taskId, Set<String> currentCodes) {
        List<String> stagedDefs = stagingRowRepository.findDistinctDefCodesByTaskId(taskId);
        if (stagedDefs == null) {
            return new SnapshotProblem("-", "staging rows could not be verified");
        }
        for (String defCode : stagedDefs) {
            if (!currentCodes.contains(defCode)) {
                return new SnapshotProblem(defCode, "definition " + defCode
                        + " has stale staging rows outside the current task_items");
            }
        }
        return null;
    }

    private static String textValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText(null);
    }

    /**
     * 预检摘要里的整数可能被安全 JSON 序列化为字符串（如 "size":"4018"）；两种形态都接受，
     * 但小数/非法数字一律记录 WARN 并返回 null 让门禁失败。
     */
    private static Long longValue(JsonNode node, String field, String gateContext) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            if (!value.isIntegralNumber() || !value.canConvertToLong()) {
                NumberFormatException error = new NumberFormatException(
                        "Non-integer metadata value: " + value.asText());
                log.warn("Invalid integer metadata field={} gate={}", field, gateContext, error);
                return null;
            }
            return value.asLong();
        }
        if (!value.isTextual()) {
            NumberFormatException error = new NumberFormatException(
                    "Unsupported metadata value type: " + value.getNodeType());
            log.warn("Invalid integer metadata field={} gate={}", field, gateContext, error);
            return null;
        }
        String text = value.textValue();
        if (StringUtils.isBlank(text)) {
            return null;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            log.warn("Invalid integer metadata field={} gate={}", field, gateContext, e);
            return null;
        }
    }

    private record SnapshotProblem(String defCode, String detail) {
    }

    private void registerRunnerStartSynchronization(Job savedJob) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status != TransactionSynchronization.STATUS_COMMITTED) {
                    heartbeatRegistry.endRunner(savedJob.getId());
                    cancellationRegistry.unregister(savedJob.getId());
                }
            }

            @Override
            public void afterCommit() {
                executeJob(savedJob);
            }
        });
    }

    private void startRunner(Job savedJob, boolean synchronizationActive) {
        final boolean runnerStarted;
        try {
            runnerStarted = heartbeatRegistry.isRunnerBegun(savedJob.getId());
        } catch (JobHeartbeatRegistry.JobStateUnavailableException ex) {
            log.warn("Job start failed because job state is unavailable jobId={}", savedJob.getId(), ex);
            heartbeatRegistry.endRunner(savedJob.getId());
            if (!synchronizationActive) {
                cancellationRegistry.unregister(savedJob.getId());
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Job state is temporarily unavailable; the job was not started", ex);
        } catch (JobHeartbeatRegistry.JobNotInFlightException ex) {
            log.warn("Job start rejected because job is not in flight jobId={}", savedJob.getId(), ex);
            heartbeatRegistry.endRunner(savedJob.getId());
            if (!synchronizationActive) {
                cancellationRegistry.unregister(savedJob.getId());
            }
            throw new ConflictException(ErrorCodes.JOB_ALREADY_FINAL,
                    "Job #" + savedJob.getId() + " is already terminal or no longer exists", ex);
        }
        if (!runnerStarted) {
            heartbeatRegistry.endRunner(savedJob.getId());
            if (!synchronizationActive) {
                cancellationRegistry.unregister(savedJob.getId());
            }
            throw new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                    "Could not register an active runner for job #" + savedJob.getId()
                            + " because Redis is unavailable; the job was not created, please retry later");
        }
    }

    private void executeJob(Job savedJob) {
        try {
            asyncJobExecutor.execute(savedJob);
        } catch (RuntimeException e) {
            log.error("Failed to start async job execution jobId={}", savedJob.getId(), e);
            cleanupRunnerRegistrations(savedJob, e);
            compensateAfterRunnerStartFailure(savedJob, e);
        }
    }

    /**
     * 启动失败后的三步登记清理；每步独立 catch，异常挂到原始失败链并记录。
     */
    private void cleanupRunnerRegistrations(Job savedJob, RuntimeException failure) {
        try {
            heartbeatRegistry.endRunner(savedJob.getId());
        } catch (RuntimeException cleanup) {
            if (cleanup != failure) {
                failure.addSuppressed(cleanup);
            }
            log.error("Runner-start cleanup failed: endRunner jobId={}", savedJob.getId(), cleanup);
        }
        try {
            heartbeatRegistry.clear(savedJob.getId());
        } catch (RuntimeException cleanup) {
            if (cleanup != failure) {
                failure.addSuppressed(cleanup);
            }
            log.error("Runner-start cleanup failed: clear heartbeat jobId={}", savedJob.getId(), cleanup);
        }
        try {
            cancellationRegistry.unregister(savedJob.getId());
        } catch (RuntimeException cleanup) {
            if (cleanup != failure) {
                failure.addSuppressed(cleanup);
            }
            log.error("Runner-start cleanup failed: unregister cancellation jobId={}", savedJob.getId(), cleanup);
        }
    }

    /**
     * 启动失败后的终态补偿与状态回读；顺序与异常抑制语义保持不变。
     */
    private void compensateAfterRunnerStartFailure(Job savedJob, RuntimeException failure) {
        RunnerStartFailureCheck check = readRunnerStartFailure(savedJob);
        if (shouldCompensateRunnerStartFailure(check)) {
            compensateRunnerStartFailure(savedJob, failure, check.readFailure());
            Job persisted = null;
            try {
                persisted = jobRepository.findById(savedJob.getId()).orElse(null);
            } catch (RuntimeException reRead) {
                if (reRead != failure) {
                    failure.addSuppressed(reRead);
                }
                log.error("Runner-start failure state re-read failed jobId={}", savedJob.getId(), reRead);
            }
            if (persisted != null) {
                savedJob.setStatus(persisted.getStatus());
                savedJob.setFinishedAt(persisted.getFinishedAt());
                savedJob.setErrorCount(persisted.getErrorCount());
                if (persisted.getStatus() == Job.JobStatus.PENDING) {
                    log.warn("Runner-start failure convergence left job PENDING, job watchdog will converge jobId={}",
                            savedJob.getId());
                }
            }
        } else {
            Job current = check.current();
            log.info("Job left in-flight state, runner-start failure convergence skipped jobId={} state={}",
                    savedJob.getId(), current == null ? "DELETED" : current.getStatus());
        }
        if (ArrayUtils.isNotEmpty(failure.getSuppressed())) {
            log.error("Runner-start failure convergence had secondary failures jobId={}", savedJob.getId(), failure);
        }
    }

    /**
     * 读取当前作业行供判定；不写日志、不改 suppressed 链。
     */
    private RunnerStartFailureCheck readRunnerStartFailure(Job job) {
        try {
            return new RunnerStartFailureCheck(jobRepository.findById(job.getId()).orElse(null), null);
        } catch (RuntimeException e) {
            return new RunnerStartFailureCheck(null, e);
        }
    }

    /**
     * 纯判定：预读失败（状态未知）或作业仍在途时需要收敛；作业已删除/已终态时跳过。
     */
    private static boolean shouldCompensateRunnerStartFailure(RunnerStartFailureCheck check) {
        return check.readFailure() != null
                || (check.current() != null && IN_FLIGHT.contains(check.current().getStatus()));
    }

    private record RunnerStartFailureCheck(Job current, RuntimeException readFailure) {
    }

    /**
     * 写入启动失败 issue 并收敛作业终态；二级失败不阻断后续步骤，异常挂到原始失败链。
     */
    private void compensateRunnerStartFailure(Job job, RuntimeException failure, RuntimeException readFailure) {
        Long jobId = job.getId();
        if (readFailure != null) {
            if (readFailure != failure) {
                failure.addSuppressed(readFailure);
            }
            log.error("Runner-start failure pre-read failed jobId={}", jobId, readFailure);
        }
        try {
            ValidationIssue issue = new ValidationIssue();
            issue.setJobId(jobId);
            issue.setDefCode("-");
            issue.setSeverity(ValidationIssue.Severity.ERROR);
            issue.setMessage("作业异步启动失败，作业未执行，处理结果以作业当前状态为准");
            // afterCommit 里不能复用已完成的旧事务；issue 必须显式 REQUIRES_NEW 才真正落库。
            TransactionTemplate issueTx = new TransactionTemplate(transactionManager);
            issueTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            issueTx.executeWithoutResult(status -> issueRepository.save(issue));
        } catch (Exception e) {
            if (e != failure) {
                failure.addSuppressed(e);
            }
            log.error("Runner-start failure issue write failed jobId={}", jobId, e);
        }
        try {
            terminalWriter.completeNow(job, Job.JobStatus.FAILED, 1, 0, 0, 0);
        } catch (RuntimeException e) {
            if (e != failure) {
                failure.addSuppressed(e);
            }
            log.error("Runner-start failure terminal write unconfirmed jobId={}", jobId, e);
        }
    }

    public Job findById(Long jobId) {
        return jobRepository.findById(jobId)
                .orElseThrow(() -> ResourceNotFoundException.of("Job", jobId));
    }

    /**
     * 同类互斥守卫（409 {@code JOB_ALREADY_RUNNING}）：同任务 + 同类型已有在途（PENDING/RUNNING）作业 → 拒绝。
     *
     * <p>到终态即可再发起；确实需要打断在途作业时走取消通路
     * （{@link #cancel}，PENDING/RUNNING 均可取消），故不会把任务钉死。
     */
    private void assertNoJobInFlight(Long taskId, Job.JobType jobType) {
        ConflictException conflict = inFlightConflict(taskId, jobType);
        if (conflict != null) {
            throw conflict;
        }
    }

    /**
     * 同任务旧 runner 存活守卫（不区分作业类型或作业状态）。
     *
     * <p>看门狗或取消通路可能先把作业写成终态，而旧 runner 尚未退出；只要 runner 仍存活，
     * 就继续沿用 {@code JOB_ALREADY_RUNNING} 收尾冲突，禁止第二个写者。
     *
     * <p>Redis 读失败仍 fail-closed 409，绝不把“查不到”当“没有 runner”；调用点保持在
     * task 行锁内（{@link #createAndStart}）。
     */
    private void assertNoRunnerInFlight(Long taskId) {
        for (Job existing : jobRepository.findByTaskId(taskId)) {
            boolean alive;
            try {
                alive = heartbeatRegistry.isRunnerAlive(existing.getId());
            } catch (JobHeartbeatRegistry.RunnerActiveStateUnavailableException e) {
                log.warn("Job creation refused because runner state is unavailable taskId={}", taskId, e);
                throw new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                        "Could not confirm whether the previous job for task #" + taskId
                                + " has finished because Redis is unavailable; "
                                + "new jobs are refused to prevent concurrent writers, please retry later", e);
            }
            if (alive) {
                throw new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                        "Previous job #" + existing.getId() + " [" + existing.getJobType() + "] for task #"
                                + taskId + " is still finishing with status " + existing.getStatus()
                                + "; retry after its runner exits");
            }
        }
    }

    /**
     * 同类互斥判据的<b>只读口径</b>（执行路径与 AI 预检共用）。
     *
     * @return 冲突（非 null 即"已有同类作业在途"）；{@code null} 表示通过
     */
    public ConflictException inFlightConflict(Long taskId, Job.JobType jobType) {
        return jobRepository.findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(taskId, jobType, IN_FLIGHT)
                .map(job -> new ConflictException(ErrorCodes.JOB_ALREADY_RUNNING,
                        "Task #" + taskId + " already has job #" + job.getId() + " [" + jobType
                                + "] in flight with status " + job.getStatus()
                                + " (JOB_ALREADY_RUNNING). Concurrent jobs could overwrite the same files "
                                + "or staging rows; wait for it to finish or cancel it before retrying"))
                .orElse(null);
    }

    /**
     * 预检查阻断守卫（409 {@code PRECHECK_NOT_PASSED}）：{@code PUBLISH} 前必须有一次
     * <b>COMPLETED 且 errorCount==0</b> 的 PRECHECK。
     *
     * <p><b>从严口径</b>：
     * 该任务没有 PRECHECK 记录、最近一次 PRECHECK 未结束（PENDING/RUNNING）、被取消，
     * 或已结束但有错误 → 一律拒绝。即"预检查通过"是发布的前置条件，而不是提示。
     *
     * <p>EXPORT/PRECHECK 不受本守卫约束（导出读已发布数据、预检查本身即该守卫的前置动作）。
     *
     * <p><b>第二道判据（PUBLISH）</b>：状态是"最近一次通过"也不再充分 ——
     * 上传件在预检查通过后被替换/重新保存（sha256、size、{@code @Version} 或不可变存储键变化）、
     * 任务项集合漂移或暂存出现当前任务项之外的旧配置/数量变化时，旧的一次通过<b>不应</b>再放行。
     * PUBLISH 追加 {@link #importFingerprintConflict} 的同轮快照比对
     * （409 {@code PRECHECK_STALE}），并由复核门禁的绑定快照校验
     * （{@link #assertPublishSnapshotCurrent}）兜底。
     */
    private void assertPrecheckPassed(Long taskId, Job.JobType jobType) {
        ConflictException conflict = precheckConflict(taskId, jobType);
        if (conflict != null) {
            throw conflict;
        }
    }

    /**
     * 预检查阻断判据的<b>只读口径</b>（执行路径与 AI 预检共用）：
     *
     * @return 冲突（非 null 即"预检查未通过/已失效"）；{@code null} 表示通过
     */
    public ConflictException precheckConflict(Long taskId, Job.JobType jobType) {
        if (jobType != Job.JobType.PUBLISH) {
            return null;
        }
        Job precheck = latestPrecheck(taskId).orElse(null);
        if (precheck == null) {
            return new ConflictException(ErrorCodes.PRECHECK_NOT_PASSED,
                    "Task #" + taskId + " has no precheck record; " + jobType
                            + " is forbidden (PRECHECK_NOT_PASSED). Upload data files and pass precheck first");
        }
        if (precheck.getStatus() != Job.JobStatus.COMPLETED || precheck.getErrorCount() > 0) {
            return new ConflictException(ErrorCodes.PRECHECK_NOT_PASSED,
                    "The latest precheck for task #" + taskId + " did not pass: job #" + precheck.getId()
                            + " has status " + precheck.getStatus() + " and " + precheck.getErrorCount()
                            + " errors (PRECHECK_NOT_PASSED). Fix the data and pass precheck before starting "
                            + jobType);
        }
        return importFingerprintConflict(taskId, precheck);
    }

    /**
     * 最近一次预检查作业（AI 预检据此给出"预检指纹"的可读依据；找不到即 empty）。
     */
    public Optional<Job> latestPrecheck(Long taskId) {
        return jobRepository.findTopByTaskIdAndJobTypeOrderByCreatedAtDescIdDesc(taskId, Job.JobType.PRECHECK);
    }

    /**
     * 解析指纹摘要；任何形态异常（缺失/非 JSON/非对象）都回落为空对象 —— 从严分支由此触发。
     */
    private JsonNode parseFingerprintSummary(String resultJson) {
        if (StringUtils.isBlank(resultJson)) {
            return MissingNode.getInstance();
        }
        try {
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(resultJson);
            return node != null && node.isObject() ? node
                    : MissingNode.getInstance();
        } catch (Exception e) {
            log.warn("Precheck fingerprint summary unparseable, treated as missing", e);
            return MissingNode.getInstance();
        }
    }

    private ConflictException stale(String defCode, String detail) {
        return new ConflictException(PRECHECK_STALE_CODE,
                "The precheck result for definition " + defCode + " is stale: " + detail
                        + " (" + PRECHECK_STALE_CODE + "). Reupload the data file for this definition "
                        + "and pass precheck again before importing");
    }

    public List<Job> findByTaskId(Long taskId) {
        return jobRepository.findByTaskIdOrderByCreatedAtDescIdDesc(taskId);
    }

    public Page<ValidationIssue> findIssues(Long jobId, int page, int size) {
        return issueRepository.findByJobIdOrderByIdAsc(jobId, PageRequest.of(page, size));
    }

    /**
     * 取消作业（ADR-8 修正③④ + Q16④）。
     *
     * <ul>
     * <li><b>④ 已终态 → 409 JOB_ALREADY_FINAL</b>：不再静默 200；
     *     终态（COMPLETED/FAILED/CANCELLED）作业的取消请求没有语义，返回冲突码让调用方明确失败；</li>
     * <li><b>③ DB 保存权威取消状态与版本</b>：{@code job:cancel:{jobId}} 只镜像该版本，
     *     执行边界在 Redis 未命中或失败时回查 DB；进程内直通知同样仅是加速。</li>
     * <li><b>⑥ 任务态联动</b>：作业取消 → 任务 CANCELLED。</li>
     * </ul>
     *
     * <p><b>R1-12 / I-1 事务边界</b>：事务里只做状态 CAS（条件 UPDATE，影响行数判胜负）与任务态联动；
     * Redis 写与心跳 fence 放在<b>事务模板返回之后</b>执行 —— 此时提交、事务资源解绑与
     * EntityManager/连接清理都已完成，不再占着 Hikari 连接等网络。仍是调用线程同步执行
     * （不是 fire-and-forget）；旁路失败只记日志/降级，不回滚已提交的取消，
     * 响应字段（{@code redisWritten}/{@code wokeInProcess}）语义不变。
     *
     * <p><b>任务不存在语义</b>：先读 job 再锁 task；若任务已被并发删除（或历史孤儿 job），
     * 抛 {@link ResourceNotFoundException}（404），不返回 {@code JOB_ALREADY_FINAL}——前者是“对象没了”，
     * 后者是“作业已是终态”，不可混淆。
     *
     * @return 取消落地形态（供端点/验证取证）
     */
    public JobCancellationRegistry.CancelResult cancel(Long jobId, String requestedBy) {
        // 显式 REQUIRES_NEW：模板返回 = 已提交且已完成事务清理；之后才做 Redis/心跳 fence 旁路。
        TransactionTemplate tx = new TransactionTemplate(this.transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.executeWithoutResult(status -> {
            Job job = findById(jobId);
            if (!IN_FLIGHT.contains(job.getStatus())) {
                throw finalConflict(jobId, job.getStatus());
            }
            // R1-13：任务态写路径统一先锁 task（再写 job），与删除的 task → job 顺序一致。
            // 删除先发生时这里拿不到任务行；随后 updateStatus 影响 0 行或任务态联动静默跳过。
            taskService.lockForUpdate(job.getTaskId());

            // 条件 UPDATE：读-判-写跨进程不成立；影响 0 行 = 另一个写者已先收终态
            int updated = jobRepository.updateStatusIfInFlight(jobId, Job.JobStatus.CANCELLED, IN_FLIGHT);
            if (updated == 0) {
                Job current = findById(jobId);
                throw finalConflict(jobId, current.getStatus());
            }
            taskService.applyJobOutcome(job.getTaskId(), Job.JobStatus.CANCELLED);
            // 取消也要收敛"未收终态"的条目：执行器可能已被 kill（SIGKILL 后不再有任何 finishItem），
            // 只写作业行会让条目永久停在 RUNNING（作业详情/任务中心与终态自相矛盾）。
            // 放在取消事务内（而不是 JobProgressService#finish）：取消语义下"条目记 CANCELLED"由取消方
            // 负责，事务原子提交 ⇒ 不会出现"作业 CANCELLED、条目还在 RUNNING"的中间态；条件 UPDATE
            // 只匹配 PENDING/RUNNING，已 COMPLETED 的条目一律不动（不覆盖成功终态）。
            int convergedItems = this.jobItemRepository.convergeOpenItems(jobId, "CANCELLED");
            if (convergedItems > 0) {
                log.info("Job cancelled, open items converged to CANCELLED jobId={} items={}",
                        jobId, convergedItems);
            }
        });
        return publishCancellationSideEffects(jobId, requestedBy);
    }

    private ConflictException finalConflict(Long jobId, Job.JobStatus status) {
        return new ConflictException(ErrorCodes.JOB_ALREADY_FINAL,
                "Job #" + jobId + " is already terminal with status " + status + " and cannot be cancelled");
    }

    /**
     * 取消提交后的同步旁路：写 Redis 加速镜像与心跳 fence。
     *
     * <p>I-1：调用点已保证事务模板返回（提交 + 连接/EntityManager 清理完成），
     * 因此这里不再使用 {@code afterCommit}/{@code isSynchronizationActive} 判断；
     * 两段失败只归因到旁路本身，不回滚取消、不改变端点响应形态。
     */
    private JobCancellationRegistry.CancelResult publishCancellationSideEffects(
            Long jobId, String requestedBy) {
        JobCancellationRegistry.CancelResult result;
        try {
            result = cancellationRegistry.cancel(jobId, requestedBy);
        } catch (Exception e) {
            log.error("Cancel committed but shared cancel flag write failed jobId={}", jobId, e);
            result = new JobCancellationRegistry.CancelResult(
                    false, false, jobId, cancellationRegistry.keyFor(jobId));
        }
        if (!result.redisWritten()) {
            log.warn("Cancel acceleration mirror not written; runner boundaries will recheck DB jobId={}", jobId);
        }
        heartbeatRegistry.fenceCancelledRunner(jobId);
        return result;
    }
}
