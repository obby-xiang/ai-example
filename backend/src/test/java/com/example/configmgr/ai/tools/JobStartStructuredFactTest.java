package com.example.configmgr.ai.tools;

import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportLaunchService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JobStartStructuredFactTest {

    @Test
    void startExportWritesRealJobIdIntoToolContext() {
        Job job = new Job();
        job.setId(101L);
        job.setTaskId(7L);
        job.setJobType(Job.JobType.EXPORT);
        ExportLaunchService exportLaunchService = mock(ExportLaunchService.class);
        when(exportLaunchService.launch(any())).thenReturn(job);
        AiTools tools = new AiTools(mock(DefinitionService.class), mock(TaskService.class),
                mock(JobService.class));
        tools.setExportLaunchService(exportLaunchService);
        ToolCallback callback = java.util.Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(tools).build()
                .getToolCallbacks())
                .filter(candidate -> "start_export".equals(candidate.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();
        AtomicReference<Long> createdJobId = new AtomicReference<>();
        Map<String, Object> context = new HashMap<>();
        context.put("createdJobId", createdJobId);

        String receipt = callback.call(
                "{\"taskId\":7,\"items\":[{\"defCode\":\"CURRENCY\",\"conditions\":{}}],\"revision\":1,"
                        + "\"fingerprint\":\"fp\"}",
                new ToolContext(context));

        assertThat(createdJobId.get()).as("真实 Job.id 必须进入结构化执行事实，而不是只留在回执文本").isEqualTo(101L);
        assertThat(receipt).contains("作业 #101");
    }
}
