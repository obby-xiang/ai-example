package com.example.configmgr.job.service;

import com.example.configmgr.job.entity.Job;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * 作业异步执行器（独立 Bean）。
 * <p>
 * 注意：@Async 通过代理生效，必须放在独立组件中由外部调用；
 * 若 JobService 内部自调用 @Async 方法会绕过代理，作业会阻塞 HTTP 线程同步执行，
 * 导致"启动后无法取消、接口长时间无响应"。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AsyncJobExecutor {

    private final ExportJobRunner exportJobRunner;
    private final PrecheckJobRunner precheckJobRunner;
    private final ImportJobRunner importJobRunner;
    private final PublishJobRunner publishJobRunner;
    private final JobCancellationRegistry cancellationRegistry;
    private final JobHeartbeatRegistry heartbeatRegistry;

    @Async
    public void execute(Job job) {
        log.info("Job execution started jobId={} type={} taskId={}", job.getId(), job.getJobType(), job.getTaskId());
        try {
            switch (job.getJobType()) {
                case EXPORT -> exportJobRunner.run(job);
                case PRECHECK -> precheckJobRunner.run(job);
                case IMPORT -> importJobRunner.run(job);
                case PUBLISH -> publishJobRunner.run(job);
            }
        } catch (Exception e) {
            log.error("Job execution failed unexpectedly jobId={}", job.getId(), e);
        } finally {
            // runner 已退出（正常/异常/取消都走这里）才放开删除闸门。
            try {
                heartbeatRegistry.endRunner(job.getId());
            } catch (RuntimeException e) {
                log.warn("Job cleanup failed phase=endRunner jobId={}", job.getId(), e);
            }
            try {
                heartbeatRegistry.clear(job.getId());
            } catch (RuntimeException e) {
                log.warn("Job cleanup failed phase=clear jobId={}", job.getId(), e);
            }
            try {
                cancellationRegistry.unregister(job.getId());
            } catch (RuntimeException e) {
                log.warn("Job cleanup failed phase=unregister jobId={}", job.getId(), e);
            }
        }
    }
}
