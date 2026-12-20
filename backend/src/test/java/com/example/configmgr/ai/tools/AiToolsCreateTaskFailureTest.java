package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AiToolsCreateTaskFailureTest {

    private TaskService taskService;

    private AiTools aiTools;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
        this.taskService = mock(TaskService.class);
        this.aiTools = new AiTools(mock(DefinitionService.class), this.taskService, mock(JobService.class));
    }

    @AfterEach
    void tearDown() {
        if (this.identity != null) {
            this.identity.close();
        }
    }

    @Test
    void aiStateUnavailableSurfacesAiRedisUnavailableInsteadOfToolExecutionFailed() {
        when(this.taskService.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-unavailable"))
                .thenThrow(new AiStateUnavailableException("redis unavailable"));

        assertThatThrownBy(() -> this.aiTools.createTask(null, null, null, null, null, null, null,
                new ToolContext(Map.of("runId", "run-unavailable"))))
                .isInstanceOfSatisfying(AiStateUnavailableException.class, ex ->
                        assertThat(ex.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE));
    }

    @Test
    void otherCreateTaskFailuresStillWrapAsToolExecutionFailed() {
        when(this.taskService.createIdempotent(Task.TaskType.EXPORT, "导出任务", "run-other-failure"))
                .thenThrow(new IllegalStateException("database unavailable"));

        assertThatThrownBy(() -> this.aiTools.createTask(null, null, null, null, null, null, null,
                new ToolContext(Map.of("runId", "run-other-failure"))))
                .isInstanceOfSatisfying(CodedIllegalStateException.class, ex ->
                        assertThat(ex.getCode()).isEqualTo(ErrorCodes.TOOL_EXECUTION_FAILED))
                .hasCauseInstanceOf(IllegalStateException.class);
    }
}
