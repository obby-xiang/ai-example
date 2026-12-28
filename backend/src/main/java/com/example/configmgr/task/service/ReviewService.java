package com.example.configmgr.task.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.config.AppProperties;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.ReviewStatus;
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.repo.TaskRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 导入任务复核：候选人配置、复核人分配、驳回与通过并发布。
 *
 * <p>所有状态变更在任务行锁内完成，并与输入写入口共享同一把锁；通过时任务状态与 PUBLISH
 * 作业在同一事务中落库，创建失败会回滚复核结果。复核与发布只绑定最新 PRECHECK 与输入暂存快照，
 * 不再要求或读取独立 IMPORT 作业；驳回后以 {@code rejectedAt} 作为新轮次边界。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewService {

    private static final int MAX_REJECT_REASON_LENGTH = 1000;

    private final TaskService taskService;
    private final JobService jobService;
    private final TaskRepository taskRepository;
    private final JobRepository jobRepository;
    private final AppProperties appProperties;

    public List<Reviewer> listReviewers() {
        AppProperties.Review review = appProperties.getReview();
        return review == null ? List.of()
                : List.copyOf(CollectionUtils.emptyIfNull(review.getReviewers()));
    }

    /**
     * 只读判定：当前任务是否满足“提交复核分配”条件；满足时返回最新有效 PRECHECK。
     * 预期业务不满足记录 WARN（含任务号与业务异常）后返回 null；基础设施等非预期异常不伪装为不可分配，
     * 原样向上抛出。供宿主复核表单在挂起前复用与 {@link #assignReviewer(Long, Long)} 同一份判据。
     */
    public Job assignablePrecheckForReview(Long taskId) {
        if (taskId == null || taskId <= 0L) {
            return null;
        }
        Task task = taskRepository.findById(taskId).orElse(null);
        if (task == null) {
            return null;
        }
        try {
            requireImportTask(task);
            assertAssignableTaskState(task);
            Job precheck = requireAssignablePrecheck(task);
            assertSnapshotInputCurrent(taskId, precheck);
            return precheck;
        } catch (ConflictException | CodedIllegalArgumentException ex) {
            log.warn("precheck is not assignable for review assignment taskId={}", taskId, ex);
            return null;
        }
    }

    /**
     * 只读复核提交判定：区分首次可分配（READY）与同提交人、同复核人、同绑定 PRECHECK、当前轮次
     * 且输入快照未漂移的既有幂等分配（IDEMPOTENT），并返回权威任务与 PRECHECK；其他锁定、取消、
     * 已发布、旧轮次、快照漂移、非候选或自提名继续抛既有业务异常。本方法不写任务、不锁任务行。
     */
    @Transactional(readOnly = true)
    public AssignmentInspection inspectAssignment(Long taskId, Long reviewerId) {
        if (taskId == null || taskId <= 0L) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID, "Task id is required for review assignment");
        }
        long currentUserId = RequestContextUtils.getUserId();
        requireReviewerCandidate(reviewerId);
        if (Objects.equals(currentUserId, reviewerId)) {
            throw new CodedIllegalArgumentException(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED,
                    "Submitter must not assign themselves as reviewer");
        }
        Task task = taskService.findByIdRaw(taskId)
                .orElseThrow(() -> ResourceNotFoundException.of("Task", taskId));
        requireImportTask(task);
        if (isIdempotentAssignment(task, currentUserId, reviewerId)) {
            return new AssignmentInspection(AssignmentStatus.IDEMPOTENT, task, latestPrecheck(taskId));
        }
        assertAssignableTaskState(task);
        Job precheck = requireAssignablePrecheck(task);
        assertSnapshotInputCurrent(taskId, precheck);
        return new AssignmentInspection(AssignmentStatus.READY, task, precheck);
    }

    @Transactional
    public Task assignReviewer(Long taskId, Long reviewerId) {
        long currentUserId = RequestContextUtils.getUserId();
        Reviewer candidate = requireReviewerCandidate(reviewerId);
        if (Objects.equals(currentUserId, reviewerId)) {
            throw new CodedIllegalArgumentException(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED,
                    "Submitter must not assign themselves as reviewer");
        }
        Task task = taskService.lockForUpdate(taskId);
        requireImportTask(task);
        requireReviewerCandidate(reviewerId);
        if (Objects.equals(currentUserId, reviewerId)) {
            throw new CodedIllegalArgumentException(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED,
                    "Submitter must not assign themselves as reviewer");
        }
        if (isIdempotentAssignment(task, currentUserId, reviewerId)) {
            return task;
        }
        assertAssignableTaskState(task);
        Job precheck = requireAssignablePrecheck(task);
        assertSnapshotInputCurrent(taskId, precheck);
        task.setSubmitterId(currentUserId);
        task.setReviewerId(reviewerId);
        task.setReviewerName(candidate.getName());
        task.setReviewStatus(ReviewStatus.PENDING_REVIEW);
        task.setReviewedAt(null);
        task.setReviewPrecheckJobId(precheck.getId());
        task.setCurrentStep(TaskSteps.REVIEW);
        taskRepository.saveAndFlush(task);
        return task;
    }

    /**
     * 同任务、同当前提交人、同复核人、同绑定 PRECHECK 且快照未漂移时幂等返回既有成功；
     * 任务已取消或已有成功 PUBLISH 时先返回 false，交由任务状态复核抛出冲突；
     * 快照漂移时抛出真实 stale 冲突，其余 PENDING_REVIEW 差异交给锁定冲突判定。
     */
    private boolean isIdempotentAssignment(Task task, long currentUserId, Long reviewerId) {
        if (task.getStatus() == Task.TaskStatus.CANCELLED || hasSuccessfulPublish(task.getId())) {
            return false;
        }
        if (task.getReviewStatus() != ReviewStatus.PENDING_REVIEW
                || !Objects.equals(task.getSubmitterId(), currentUserId)
                || !Objects.equals(task.getReviewerId(), reviewerId)) {
            return false;
        }
        Long boundPrecheckId = task.getReviewPrecheckJobId();
        if (boundPrecheckId == null) {
            return false;
        }
        Job precheck = latestPrecheck(task.getId());
        if (!isCompletedWithoutErrors(precheck) || !Objects.equals(precheck.getId(), boundPrecheckId)
                || !isRoundCurrent(task, precheck)) {
            return false;
        }
        assertSnapshotInputCurrent(task.getId(), precheck);
        return true;
    }

    private static boolean isRoundCurrent(Task task, Job precheck) {
        LocalDateTime rejectedAt = task.getRejectedAt();
        return rejectedAt == null || isAfter(precheck, rejectedAt);
    }

    @Transactional
    public ReviewDecision<Task> reject(Long taskId, String reason) {
        if (StringUtils.length(reason) > MAX_REJECT_REASON_LENGTH) {
            throw new CodedIllegalArgumentException(ErrorCodes.REASON_TOO_LONG,
                    "Rejection reason must be at most " + MAX_REJECT_REASON_LENGTH + " characters");
        }
        long currentUserId = RequestContextUtils.getUserId();
        Task task = taskService.lockForUpdate(taskId);
        if (!isPendingReviewOwnedBy(task, currentUserId)) {
            return ReviewDecision.deny();
        }
        requireImportTask(task);
        task.setReviewStatus(ReviewStatus.REJECTED);
        task.setRejectReason(StringUtils.trimToNull(reason));
        task.setRejectedAt(LocalDateTime.now());
        task.setCurrentStep(TaskSteps.UPLOAD);
        task.setReviewerId(null);
        task.setReviewerName(null);
        task.setSubmitterId(null);
        task.setReviewedAt(null);
        task.setReviewPrecheckJobId(null);
        taskRepository.saveAndFlush(task);
        return ReviewDecision.allow(task);
    }

    @Transactional
    public ReviewDecision<Job> approve(Long taskId) {
        long currentUserId = RequestContextUtils.getUserId();
        Task task = taskService.lockForUpdate(taskId);
        if (!isPendingReviewOwnedBy(task, currentUserId)) {
            return ReviewDecision.deny();
        }
        requireImportTask(task);
        assertBoundSnapshotCurrent(task);
        task.setReviewStatus(ReviewStatus.APPROVED);
        task.setReviewedAt(LocalDateTime.now());
        task.setCurrentStep(TaskSteps.PUBLISH);
        taskRepository.saveAndFlush(task);
        return ReviewDecision.allow(jobService.createAndStart(taskId, Job.JobType.PUBLISH));
    }

    private Reviewer requireReviewerCandidate(Long reviewerId) {
        if (reviewerId == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.REVIEWER_INVALID, "reviewerId is required");
        }
        String expected = Long.toString(reviewerId);
        for (Reviewer candidate : listReviewers()) {
            if (candidate != null && Strings.CS.equals(StringUtils.trim(candidate.getId()), expected)) {
                return candidate;
            }
        }
        throw new CodedIllegalArgumentException(ErrorCodes.REVIEWER_INVALID,
                "Reviewer is not in the configured candidate list: " + reviewerId);
    }

    private static void requireImportTask(Task task) {
        if (task.getType() != Task.TaskType.IMPORT) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Task #" + task.getId() + " is not an IMPORT task");
        }
    }

    private void assertAssignableTaskState(Task task) {
        if (task.getStatus() == Task.TaskStatus.CANCELLED) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Task #" + task.getId() + " is CANCELLED");
        }
        if (task.getReviewStatus() == ReviewStatus.PENDING_REVIEW || task.getReviewStatus() == ReviewStatus.APPROVED) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Task #" + task.getId() + " is already locked for review (status=" + task.getReviewStatus() + ")");
        }
        if (hasSuccessfulPublish(task.getId())) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Task #" + task.getId() + " already has a successful PUBLISH job; review assignment is closed");
        }
    }

    private boolean hasSuccessfulPublish(Long taskId) {
        return jobRepository
                .findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(taskId, Job.JobType.PUBLISH,
                        Set.of(Job.JobStatus.COMPLETED))
                .isPresent();
    }

    private Job requireAssignablePrecheck(Task task) {
        Job precheck = latestPrecheck(task.getId());
        if (!isCompletedWithoutErrors(precheck)) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Latest PRECHECK must be COMPLETED with zero errors before review assignment");
        }
        if (!isRoundCurrent(task, precheck)) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "A rejected task requires a new PRECHECK job created after rejection");
        }
        return precheck;
    }

    private boolean isPendingReviewOwnedBy(Task task, long currentUserId) {
        if (task.getReviewStatus() != ReviewStatus.PENDING_REVIEW) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Task #" + task.getId() + " is not PENDING_REVIEW (status=" + task.getReviewStatus() + ")");
        }
        return Objects.equals(task.getReviewerId(), currentUserId);
    }

    private void assertBoundSnapshotCurrent(Task task) {
        Long boundPrecheckId = task.getReviewPrecheckJobId();
        if (boundPrecheckId == null) {
            throw stale("the task has no bound precheck snapshot");
        }
        Job precheck = latestPrecheck(task.getId());
        if (!isCompletedWithoutErrors(precheck)
                || !Objects.equals(precheck.getId(), boundPrecheckId)) {
            throw stale("latest PRECHECK is no longer the completed snapshot bound at assignment");
        }
        assertSnapshotInputCurrent(task.getId(), precheck);
    }

    private void assertSnapshotInputCurrent(Long taskId, Job precheck) {
        ConflictException conflict = jobService.reviewImportConflict(taskId, precheck);
        if (conflict != null) {
            throw conflict;
        }
    }

    private Job latestPrecheck(Long taskId) {
        return jobRepository.findTopByTaskIdAndJobTypeOrderByCreatedAtDescIdDesc(taskId, Job.JobType.PRECHECK)
                .orElse(null);
    }

    private static boolean isCompletedWithoutErrors(Job job) {
        return job != null && job.getStatus() == Job.JobStatus.COMPLETED && job.getErrorCount() == 0;
    }

    private static boolean isAfter(Job job, LocalDateTime boundary) {
        if (job == null) {
            return false;
        }
        LocalDateTime timestamp = job.getCreatedAt() != null ? job.getCreatedAt() : job.getFinishedAt();
        return timestamp != null && timestamp.isAfter(boundary);
    }

    private static ConflictException stale(String detail) {
        return new ConflictException(ErrorCodes.REVIEW_IMPORT_STALE,
                "Review snapshot is stale: " + detail + " (" + ErrorCodes.REVIEW_IMPORT_STALE + ")");
    }

    /**
     * 只读复核状态：首次可分配或同提交人同复核人同绑定预检的既有幂等分配。
     */
    public enum AssignmentStatus {
        READY,
        IDEMPOTENT
    }

    /**
     * {@link #inspectAssignment(Long, Long)} 的只读结果：权威状态、任务快照与绑定 PRECHECK。
     */
    public record AssignmentInspection(AssignmentStatus status, Task task, Job precheck) {
    }

    /**
     * 复核动作结果：非指定复核人属于预期业务拒绝（403），通过结果返回而非异常控制流。
     */
    public record ReviewDecision<T>(boolean allowed, T value) {

        public static <T> ReviewDecision<T> allow(T value) {
            return new ReviewDecision<>(true, value);
        }

        public static <T> ReviewDecision<T> deny() {
            return new ReviewDecision<>(false, null);
        }
    }
}
