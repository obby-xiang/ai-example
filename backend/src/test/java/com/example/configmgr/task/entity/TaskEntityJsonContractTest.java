package com.example.configmgr.task.entity;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task/TaskFile/TaskItem 的 JSON 契约：字段名与 Java 字段同名，四个敏感字段不出现在输出中。
 */
class TaskEntityJsonContractTest {

    @Test
    void taskEntitiesKeepJsonNamesAndHideSensitivePaths() throws Exception {
        TaskItem item = new TaskItem();
        item.setId(3L);
        item.setTaskId(2L);
        item.setDefCode("CURRENCY");
        item.setSortOrder(7);
        item.setStatus("CHECKED");

        TaskFile file = new TaskFile();
        file.setId(4L);
        file.setTaskId(2L);
        file.setDefCode("CURRENCY");
        file.setFileType("UPLOAD");
        file.setFileName("CURRENCY.xlsx");
        file.setRowCount(12);
        file.setVersion(5L);
        file.setStoragePath("/storage/secret.xlsx");
        file.setOriginalPath("/original/secret.xlsx");
        file.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        file.setUpdatedAt(LocalDateTime.of(2026, 1, 2, 0, 0));

        Task task = new Task();
        task.setId(2L);
        task.setType(Task.TaskType.IMPORT);
        task.setTitle("JSON 契约");
        task.setCurrentStep("UPLOAD");
        task.setStatus(Task.TaskStatus.ACTIVE);
        task.setSettingsJson("{}");
        task.setVersion(9L);
        task.setItems(List.of(item));
        task.setAiCreateRun("run-secret");
        task.setAiCreateKey("key-secret");
        task.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        task.setUpdatedAt(LocalDateTime.of(2026, 1, 2, 0, 0));

        JsonNode taskNode = AiJsonUtils.OBJECT_MAPPER.readTree(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(task));
        assertThat(fieldNames(taskNode)).containsExactlyInAnyOrder(
                "id", "type", "title", "currentStep", "status", "settingsJson", "version", "items",
                "createdAt", "updatedAt");
        assertThat(taskNode.has("aiCreateRun")).isFalse();
        assertThat(taskNode.has("aiCreateKey")).isFalse();

        JsonNode fileNode = AiJsonUtils.OBJECT_MAPPER.readTree(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(file));
        assertThat(fieldNames(fileNode)).containsExactlyInAnyOrder(
                "id", "taskId", "defCode", "fileType", "fileName", "rowCount", "version",
                "createdAt", "updatedAt");
        assertThat(fileNode.has("storagePath")).isFalse();
        assertThat(fileNode.has("originalPath")).isFalse();

        JsonNode itemNode = AiJsonUtils.OBJECT_MAPPER.readTree(
                AiJsonUtils.OBJECT_MAPPER.writeValueAsString(item));
        assertThat(fieldNames(itemNode)).containsExactlyInAnyOrder(
                "id", "taskId", "defCode", "sortOrder", "status");
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
