package com.example.configmgr.data.controller;

import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.definition.service.DefinitionService;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S31：/api/data/{defCode}/count 端点已删除，数据浏览只使用分页端点。
 */
class DataControllerRouteTest {

    @Test
    void unexpectedDefinitionLookupFailureBubblesInsteadOfGlobalFallback() {
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataService dataService = mock(ConfigDataService.class);
        when(definitions.findByCode("D")).thenThrow(new IllegalStateException("db down"));

        DataController controller = new DataController(rows, definitions, dataService);

        assertThatThrownBy(() -> controller.list("D", null, null, null, 0, 20))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("db down");
    }

    @Test
    void countEndpointIsNotMapped() {
        Set<String> paths = Arrays.stream(DataController.class.getDeclaredMethods())
                .flatMap(method -> Arrays.stream(method.getAnnotationsByType(GetMapping.class)))
                .flatMap(mapping -> Arrays.stream(mapping.value()))
                .collect(Collectors.toSet());

        assertThat(paths).doesNotContain("/{defCode}/count");
        assertThat(paths).contains("/{defCode}");
    }
}
