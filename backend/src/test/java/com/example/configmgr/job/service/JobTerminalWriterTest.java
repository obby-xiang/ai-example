package com.example.configmgr.job.service;

import com.example.configmgr.job.entity.Job;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * R-152（取消/迟到终态写竞态）：{@link JobTerminalWriter} 仅在 {@link JobProgressService#isFinished}
 * 实际落写终态时才联动任务态与完成步骤 —— 迟到终态写被先到者胜守卫拦下（返回 false）时，
 * 不得调用 {@link TaskService#applyJobOutcome}，否则任务行会被执行器迟到的 COMPLETED 翻回、
 * 破坏取消语义（CI E2E MAJOR-2 四连红根因）。
 *
 * <p>纯 Mockito：事务管理器直通（{@link SimpleTransactionStatus}），聚焦"finish 返回值 → 联动"
 * 的条件分派，不重复测 finish 自身的终态守卫（由 {@link JobProgressServiceTerminalGuardTest} 覆盖）。
 */
class JobTerminalWriterTest {

    private final JobProgressService progressService = mock(JobProgressService.class);
    private final TaskService taskService = mock(TaskService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);

    private JobTerminalWriter writer;

    @BeforeEach
    void passThroughTransaction() {
        when(this.transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(this.taskService.tryLockForUpdate(anyLong())).thenReturn(Optional.of(new Task()));
        this.writer = new JobTerminalWriter(this.progressService, this.taskService, this.transactionManager);
    }

    @Test
    void discardedFinishDoesNotLinkTaskOutcome() {
        Job job = new Job();
        job.setId(1L);
        job.setTaskId(10L);
        when(this.progressService.isFinished(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(false);

        this.writer.complete(job, Job.JobStatus.COMPLETED, 0, 0, 10, 10);

        verify(this.taskService, never()).applyJobOutcome(anyLong(), any());
        verify(this.taskService, never()).writeCompletionStep(anyLong(), anyString());
    }

    @Test
    void writtenFinishLinksTaskOutcomeExactlyOnce() {
        Job job = new Job();
        job.setId(2L);
        job.setTaskId(20L);
        when(this.progressService.isFinished(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(true);

        this.writer.complete(job, Job.JobStatus.COMPLETED, 0, 0, 10, 10);

        verify(this.taskService).applyJobOutcome(20L, Job.JobStatus.COMPLETED);
        verify(this.taskService, never()).writeCompletionStep(anyLong(), anyString());
    }

    // ── R-153 B1/H-2 回归锚（三条）──

    /** 锚 1（成功态 step 仍落）：EXPORT 成功 ⇒ 完成步骤 writeCompletionStep("EXPORT") 在落写成功分支内仍生效。 */
    @Test
    void writtenCompletedStillLinksSuccessStepExactlyOnce() {
        Job job = new Job();
        job.setId(3L);
        job.setTaskId(30L);
        when(this.progressService.isFinished(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(true);

        this.writer.complete(job, Job.JobStatus.COMPLETED, 0, 0, 10, 10, "EXPORT");

        verify(this.taskService).applyJobOutcome(30L, Job.JobStatus.COMPLETED);
        verify(this.taskService, times(1)).writeCompletionStep(30L, "EXPORT");
    }

    /** 锚 2（取消态 step 不动）：非 COMPLETED 终态（CANCELLED/FAILED）即使落写也不得触碰完成步骤写。 */
    @Test
    void nonCompletedOutcomeNeverTouchesSuccessStep() {
        Job job = new Job();
        job.setId(4L);
        job.setTaskId(40L);
        when(this.progressService.isFinished(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(true);

        this.writer.complete(job, Job.JobStatus.CANCELLED, 0, 0, 10, 10, "EXPORT");

        verify(this.taskService).applyJobOutcome(40L, Job.JobStatus.CANCELLED);
        verify(this.taskService, never()).writeCompletionStep(anyLong(), anyString());
    }

    /** 锚 3（历史形态保持）：无 successStep 的重载（Import/Precheck/Watchdog 路径）行为与 B1 前一致。 */
    @Test
    void deletedTaskSkipsTaskLinkageAfterTerminalWrite() {
        Job job = new Job();
        job.setId(6L);
        job.setTaskId(60L);
        when(this.progressService.isFinished(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(true);
        when(this.taskService.tryLockForUpdate(60L)).thenReturn(Optional.empty());

        this.writer.complete(job, Job.JobStatus.COMPLETED, 0, 0, 10, 10, "EXPORT");

        verify(this.taskService, never()).writeCompletionStep(anyLong(), anyString());
        verify(this.taskService, never()).applyJobOutcome(anyLong(), any());
    }

    @Test
    void legacyOverloadWithoutStepKeepsOldShape() {
        Job job = new Job();
        job.setId(5L);
        job.setTaskId(50L);
        when(this.progressService.isFinished(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(true);

        this.writer.complete(job, Job.JobStatus.COMPLETED, 0, 0, 10, 10);

        verify(this.taskService).applyJobOutcome(50L, Job.JobStatus.COMPLETED);
        verify(this.taskService, never()).writeCompletionStep(anyLong(), anyString());
    }

    /**
     * 任务联动失败：保留一次联动补偿；正常补偿路径不变。
     */
    @Test
    void taskLinkageFailureGetsOneCompensation() {
        Job job = new Job();
        job.setId(8L);
        job.setTaskId(80L);
        when(this.progressService.isFinished(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt()))
                .thenReturn(true);
        doThrow(new IllegalStateException("task sync failed"))
                .doNothing()
                .when(this.taskService).applyJobOutcome(80L, Job.JobStatus.COMPLETED);

        this.writer.complete(job, Job.JobStatus.COMPLETED, 0, 0, 10, 10);

        verify(this.taskService, times(2)).applyJobOutcome(80L, Job.JobStatus.COMPLETED);
    }
}
