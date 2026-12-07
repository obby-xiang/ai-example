package com.example.configmgr.task.controller;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.task.entity.Task;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TaskSummaryJsonTest {

    @Test
    void taskSummaryJsonNamesRemainUnchanged() throws Exception {
        Task task = new Task();
        task.setId(7L);
        Job job = new Job();
        job.setId(11L);

        String json = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(new TaskSummary(task, 3, 2, job));
        JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(json);

        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactly("task", "itemCount", "fileCount", "latestJob");
        assertThat(node.get("task").get("id").asText()).isEqualTo("7");
        assertThat(node.get("itemCount").asInt()).isEqualTo(3);
        assertThat(node.get("fileCount").asInt()).isEqualTo(2);
        assertThat(node.get("latestJob").get("id").asText()).isEqualTo("11");
    }
}
