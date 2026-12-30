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
     * 只读评估当前任务是否可提交复核：唯一判据入口，供工作区状态/预检/分配与执行前复核共用。
     * 所有阻断原因直接在评审就绪判定中形成，不解析异常文本；runner 状态未知向上抛出。
     */
    public ReviewReadiness reviewReadiness(Long taskId) {
        if (taskId == null || taskId <= 0L) {
            return ReviewReadiness.notImport();
        }
        return reviewReadiness(taskRepository.findById(taskId).orElse(null));
    }

    /**
     * 对已读取任务做同一复核就绪评估；无任务或非 IMPORT 返回 NOT_IMPORT，不伪造 READY。
     */
    public ReviewReadiness reviewReadiness(Task task) {
        if (task == null || task.getType() != Task.TaskType.IMPORT) {
            return ReviewReadiness.notImport();
        }
        ReviewBlockReason taskState = taskStateBlockReason(task);
        if (taskState != null) {
            return ReviewReadiness.blocked(taskState, ErrorCodes.REVIEW_STATE_INVALID);
        }
        Job precheck = latestPrecheck(task.getId());
        ReviewBlockReason precheckState = precheckBlockReason(task, precheck);
        if (precheckState != null) {
            return ReviewReadiness.blocked(precheckState, ErrorCodes.REVIEW_STATE_INVALID);
        }
        ConflictException drift = jobService.reviewImportConflict(task.getId(), precheck);
        if (drift != null) {
            return ReviewReadiness.blocked(ReviewBlockReason.INPUT_DRIFT, drift.getCode());
        }
        JobService.RunnerState runnerState = jobService.runnerState(task.getId());
        if (runnerState == JobService.RunnerState.UNKNOWN) {
            throw new IllegalStateException("Review readiness runner state is unavailable taskId=" + task.getId());
        }
        if (runnerState == JobService.RunnerState.ALIVE) {
            return ReviewReadiness.blocked(ReviewBlockReason.IN_FLIGHT, ErrorCodes.JOB_ALREADY_RUNNING);
        }
        return ReviewReadiness.ready(precheck);
    }

    /**
     * 只读复核提交判定：任务可首次分配时返回 READY 及权威任务与 PRECHECK；已分配（PENDING_REVIEW/
     * APPROVED）、锁定、取消、已发布、旧轮次、快照漂移抛既有冲突，非候选或自提名抛既有业务异常。
     * 本方法不写任务、不锁任务行。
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
        ReviewReadiness readiness = requireReadyAssignment(task);
        return new AssignmentInspection(AssignmentStatus.READY, task, readiness.precheck());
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
        requireReviewerCandidate(reviewerId);
        if (Objects.equals(currentUserId, reviewerId)) {
            throw new CodedIllegalArgumentException(ErrorCodes.REVIEWER_SELF_NOT_ALLOWED,
                    "Submitter must not assign themselves as reviewer");
        }
        ReviewReadiness readiness = requireReadyAssignment(task);
        task.setSubmitterId(currentUserId);
        task.setReviewerId(reviewerId);
        task.setReviewerName(candidate.getName());
        task.setReviewStatus(ReviewStatus.PENDING_REVIEW);
        task.setReviewedAt(null);
        task.setReviewPrecheckJobId(readiness.precheck().getId());
        task.setCurrentStep(TaskSteps.REVIEW);
        taskRepository.saveAndFlush(task);
        return task;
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

    private ReviewBlockReason taskStateBlockReason(Task task) {
        if (task.getStatus() == Task.TaskStatus.CANCELLED) {
            return ReviewBlockReason.CANCELLED;
        }
        if (task.getReviewStatus() == ReviewStatus.PENDING_REVIEW) {
            return ReviewBlockReason.PENDING_REVIEW;
        }
        if (hasSuccessfulPublish(task.getId())) {
            return ReviewBlockReason.PUBLISHED;
        }
        if (task.getReviewStatus() == ReviewStatus.APPROVED) {
            return ReviewBlockReason.APPROVED;
        }
        return null;
    }

    private ReviewBlockReason precheckBlockReason(Task task, Job precheck) {
        if (precheck == null) {
            return ReviewBlockReason.NO_PRECHECK;
        }
        if (precheck.getStatus() == Job.JobStatus.PENDING) {
            return ReviewBlockReason.PRECHECK_PENDING;
        }
        if (precheck.getStatus() == Job.JobStatus.RUNNING) {
            return ReviewBlockReason.PRECHECK_RUNNING;
        }
        if (precheck.getStatus() != Job.JobStatus.COMPLETED) {
            return ReviewBlockReason.PRECHECK_FAILED;
        }
        if (precheck.getErrorCount() > 0) {
            return ReviewBlockReason.PRECHECK_ERRORS;
        }
        if (!isRoundCurrent(task, precheck)) {
            return ReviewBlockReason.STALE_ROUND;
        }
        return null;
    }

    private ReviewReadiness requireReadyAssignment(Task task) {
        ReviewReadiness readiness = reviewReadiness(task);
        if (readiness.ready()) {
            return readiness;
        }
        throw new ConflictException(readiness.errorCode(),
                "Review assignment blocked taskId=" + task.getId() + " blockReason=" + readiness.blockReason());
    }

    private boolean hasSuccessfulPublish(Long taskId) {
        return jobRepository
                .findFirstByTaskIdAndJobTypeAndStatusInOrderByIdDesc(taskId, Job.JobType.PUBLISH,
                        Set.of(Job.JobStatus.COMPLETED))
                .isPresent();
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
     * 复核可提交性的通用阻塞原因（单一状态族，不包含任务号/话术特例）。
     */
    public enum ReviewBlockReason {
        READY,
        PENDING_REVIEW,
        APPROVED,
        PUBLISHED,
        CANCELLED,
        NO_PRECHECK,
        PRECHECK_PENDING,
        PRECHECK_RUNNING,
        PRECHECK_FAILED,
        PRECHECK_ERRORS,
        STALE_ROUND,
        INPUT_DRIFT,
        IN_FLIGHT,
        NOT_IMPORT
    }

    /**
     * 复核就绪只读评估结果：工作区、预检、分配与执行前复核共用同一事实。
     */
    public record ReviewReadiness(boolean ready, ReviewBlockReason blockReason, String errorCode, Job precheck) {

        public static ReviewReadiness ready(Job precheck) {
            return new ReviewReadiness(true, ReviewBlockReason.READY, null, precheck);
        }

        public static ReviewReadiness blocked(ReviewBlockReason blockReason, String errorCode) {
            return new ReviewReadiness(false, blockReason, errorCode, null);
        }

        public static ReviewReadiness notImport() {
            return blocked(ReviewBlockReason.NOT_IMPORT, ErrorCodes.REVIEW_STATE_INVALID);
        }
    }

    /**
     * 只读复核状态：任务当前可首次分配。
     */
    public enum AssignmentStatus {
        READY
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
