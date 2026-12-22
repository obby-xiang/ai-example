package com.example.configmgr.ai.tools;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AiToolsCheckJobStatusTest {

    private final JobService jobService = mock(JobService.class);

    private final AiTools aiTools = new AiTools(mock(DefinitionService.class), mock(TaskService.class),
            this.jobService);

    @Test
    void nullJobIdIsRejectedBeforeRepositoryLookup() {
        assertThatThrownBy(() -> this.aiTools.checkJobStatus(null, null))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.ILLEGAL_ARGUMENT))
                .hasMessageContaining("ILLEGAL_ARGUMENT：jobId 必填");
        verifyNoInteractions(this.jobService);
    }

    @Test
    void validJobIdKeepsExistingFormat() {
        Job job = new Job();
        job.setId(9L);
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.RUNNING);
        job.setProgress(3);
        job.setTotal(10);
        job.setErrorCount(2);
        when(this.jobService.findById(9L)).thenReturn(job);

        assertThat(this.aiTools.checkJobStatus(9L, null))
                .isEqualTo("作业 #9 [EXPORT] 状态:RUNNING 进度:3/10 错误:2");
    }
}
