package com.example.configmgr.task.service;

import com.example.configmgr.task.entity.Task;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TaskStepsTest {

    @Test
    void sequencesAndFirstRemainUnchanged() {
        assertThat(TaskSteps.sequence(Task.TaskType.EXPORT))
                .containsExactly(TaskSteps.SELECT_DEFS, TaskSteps.EXPORT);
        assertThat(TaskSteps.sequence(Task.TaskType.IMPORT))
                .containsExactly(TaskSteps.UPLOAD, TaskSteps.PRECHECK, TaskSteps.IMPORT, TaskSteps.PUBLISH);
        assertThat(TaskSteps.first(Task.TaskType.EXPORT)).isEqualTo(TaskSteps.SELECT_DEFS);
        assertThat(TaskSteps.first(Task.TaskType.IMPORT)).isEqualTo(TaskSteps.UPLOAD);
        assertThat(TaskSteps.sequence(null)).isEqualTo(List.of());
        assertThat(TaskSteps.first(null)).isEqualTo(TaskSteps.SELECT_DEFS);
        assertThat(TaskSteps.isKnownFor(Task.TaskType.EXPORT, TaskSteps.DONE)).isTrue();
        assertThat(TaskSteps.isKnownFor(Task.TaskType.EXPORT, "QUERY_COND")).isFalse();
    }
}
