package com.example.configmgr.task.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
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

/**
 * 导入任务复核：候选人配置、复核人分配、驳回与通过并发布。
 *
 * <p>所有状态变更在任务行锁内完成，并与输入写入口共享同一把锁；通过时任务状态与 PUBLISH
 * 作业在同一事务中落库，创建失败会回滚复核结果。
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
        if (task.getReviewStatus() == ReviewStatus.PENDING_REVIEW || task.getReviewStatus() == ReviewStatus.APPROVED) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Task #" + taskId + " is already locked for review (status=" + task.getReviewStatus() + ")");
        }
        if (task.getStatus() == Task.TaskStatus.CANCELLED) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID, "Task #" + taskId + " is CANCELLED");
        }
        Job precheck = latestJob(taskId, Job.JobType.PRECHECK);
        Job imported = latestJob(taskId, Job.JobType.IMPORT);
        assertAssignableRound(task, precheck, imported);
        assertSnapshotInputCurrent(taskId, precheck);
        task.setSubmitterId(currentUserId);
        task.setReviewerId(reviewerId);
        task.setReviewerName(candidate.getName());
        task.setReviewStatus(ReviewStatus.PENDING_REVIEW);
        task.setReviewedAt(null);
        task.setReviewPrecheckJobId(precheck.getId());
        task.setReviewImportJobId(imported.getId());
        task.setCurrentStep(TaskSteps.REVIEW);
        taskRepository.saveAndFlush(task);
        return task;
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
        task.setRejectedImportJobId(task.getReviewImportJobId());
        task.setCurrentStep(TaskSteps.UPLOAD);
        task.setReviewerId(null);
        task.setReviewerName(null);
        task.setSubmitterId(null);
        task.setReviewedAt(null);
        task.setReviewPrecheckJobId(null);
        task.setReviewImportJobId(null);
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

    private void assertAssignableRound(Task task, Job precheck, Job imported) {
        if (!isCompletedWithoutErrors(precheck) || !isCompletedWithoutErrors(imported)) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Latest PRECHECK and IMPORT must both be COMPLETED with zero errors before review assignment");
        }
        if (!isBefore(precheck, imported)) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Latest PRECHECK must precede the latest IMPORT in the same round");
        }
        LocalDateTime rejectedAt = task.getRejectedAt();
        if (rejectedAt == null) {
            return;
        }
        boolean freshPrecheck = isAfter(precheck, rejectedAt);
        boolean freshImport = isAfter(imported, rejectedAt);
        boolean reusedRejectedImport = Objects.equals(imported.getId(), task.getRejectedImportJobId());
        if (!freshPrecheck || !freshImport || reusedRejectedImport) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "A rejected task requires new PRECHECK and IMPORT jobs created after rejection; "
                            + "the rejected IMPORT job cannot be reused");
        }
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
        Long boundImportId = task.getReviewImportJobId();
        if (boundPrecheckId == null || boundImportId == null) {
            throw stale("the task has no bound precheck/import snapshot");
        }
        Job precheck = latestJob(task.getId(), Job.JobType.PRECHECK);
        Job imported = latestJob(task.getId(), Job.JobType.IMPORT);
        if (!isCompletedWithoutErrors(precheck) || !isCompletedWithoutErrors(imported)
                || !Objects.equals(precheck.getId(), boundPrecheckId)
                || !Objects.equals(imported.getId(), boundImportId)) {
            throw stale("latest PRECHECK/IMPORT is no longer the completed snapshot bound at assignment");
        }
        if (!isBefore(precheck, imported)) {
            throw stale("the bound PRECHECK no longer precedes the bound IMPORT");
        }
        assertSnapshotInputCurrent(task.getId(), precheck);
    }

    private void assertSnapshotInputCurrent(Long taskId, Job precheck) {
        ConflictException conflict = jobService.reviewImportConflict(taskId, precheck);
        if (conflict != null) {
            throw conflict;
        }
    }

    private Job latestJob(Long taskId, Job.JobType type) {
        return jobRepository.findTopByTaskIdAndJobTypeOrderByCreatedAtDescIdDesc(taskId, type).orElse(null);
    }

    private static boolean isCompletedWithoutErrors(Job job) {
        return job != null && job.getStatus() == Job.JobStatus.COMPLETED && job.getErrorCount() == 0;
    }

    private static boolean isBefore(Job earlier, Job later) {
        if (earlier == null || later == null) {
            return false;
        }
        LocalDateTime earlierCreatedAt = earlier.getCreatedAt();
        LocalDateTime laterCreatedAt = later.getCreatedAt();
        if (earlierCreatedAt != null && laterCreatedAt != null) {
            int compared = earlierCreatedAt.compareTo(laterCreatedAt);
            if (compared != 0) {
                return compared < 0;
            }
        }
        return earlier.getId() != null && later.getId() != null && earlier.getId() < later.getId();
    }

    private static boolean isAfter(Job job, LocalDateTime boundary) {
        return job != null && job.getCreatedAt() != null && job.getCreatedAt().isAfter(boundary);
    }

    private static ConflictException stale(String detail) {
        return new ConflictException(ErrorCodes.REVIEW_IMPORT_STALE,
                "Review snapshot is stale: " + detail + " (" + ErrorCodes.REVIEW_IMPORT_STALE + ")");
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
