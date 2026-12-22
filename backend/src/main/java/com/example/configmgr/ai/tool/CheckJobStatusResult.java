package com.example.configmgr.ai.tool;

import com.example.configmgr.job.entity.Job;

/**
 * {@code check_job_status} 结果的展示文本与结构化作业状态投影。
 *
 * <p>{@link Job.JobStatus} 是真实业务状态全集（PENDING/RUNNING/COMPLETED/FAILED/CANCELLED）；
 * 部分失败仍由真实终态 FAILED + errorCount 表达，不引入布尔猜测或第二套状态枚举。
 * 状态直接取自本次真实读取到的 {@link Job}，由工具执行时写入执行上下文并持久化，
 * 不从展示文本反解。
 */
public record CheckJobStatusResult(Long jobId, Job.JobType jobType, Job.JobStatus status,
                                   int progress, int total, int errorCount) {

    /**
     * 从本次真实读取到的作业生成结果投影。
     */
    public static CheckJobStatusResult of(Job job) {
        return new CheckJobStatusResult(job.getId(), job.getJobType(), job.getStatus(),
                job.getProgress(), job.getTotal(), job.getErrorCount());
    }

    /**
     * 工具展示文本（模型/用户原文，保持既有逐字格式）。
     */
    public String displayText() {
        return String.format("作业 #%d [%s] 状态:%s 进度:%d/%d 错误:%d",
                jobId, jobType, status, progress, total, errorCount);
    }
}
