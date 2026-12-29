package com.example.configmgr.export.filter;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskItemRepository;
import com.example.configmgr.task.service.TaskService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExportLaunchSnapshotFailureTest {

    @Test
    void launchPropagatesSnapshotReadFailureWithoutDirectLookups() {
        IllegalStateException catalogDown = new IllegalStateException("catalog down");
        ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
        when(schemas.snapshot()).thenThrow(catalogDown);
        ExportFilterOptionService options = new ExportFilterOptionService(mock(DefinitionCatalog.class),
                mock(FormOptionSourceRegistry.class), new TaxUnitCatalog());
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemas, options);
        TaskService taskService = mock(TaskService.class);
        TaskItemRepository taskItemRepository = mock(TaskItemRepository.class);
        when(taskItemRepository.findByTaskIdOrderBySortOrder(42L))
                .thenReturn(List.of(item("CURRENCY")));
        ExportLaunchService launchService = new ExportLaunchService(validator,
                mock(ExportJobInputStore.class), taskItemRepository, mock(JobService.class), taskService);
        ExportJobInput submitted = new ExportJobInput(42L,
                List.of(new ExportJobInput.Item("CURRENCY", Map.of())), 1L, "sha256:x");

        assertThatThrownBy(() -> launchService.launch(submitted)).isSameAs(catalogDown);
        verify(schemas, never()).schemaFor(anyString());
        verify(schemas, never()).displayNameFor(anyString());
        verify(schemas, never()).levelFor(anyString());
    }

    private static TaskItem item(String defCode) {
        TaskItem item = new TaskItem();
        item.setDefCode(defCode);
        return item;
    }
}
