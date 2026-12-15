package com.example.configmgr.data.controller;

import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
    void pageSizeTwoHundredIsAllowed() {
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataService dataService = mock(ConfigDataService.class);
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("D");
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        when(definitions.findByCode("D")).thenReturn(definition);
        Page<ConfigDataRow> page = new PageImpl<>(List.of(), PageRequest.of(0, 200), 0);
        when(rows.findRowsInScopePaged(eq("D"), eq("GLOBAL"), isNull(), any(Pageable.class))).thenReturn(page);

        DataController controller = new DataController(rows, definitions, dataService);
        ApiResponse<Page<ConfigDataRow>> response = controller.list("D", null, null, null, 0, 200);

        assertThat(response.isSuccess()).isTrue();
        ArgumentCaptor<Pageable> pageable = ArgumentCaptor.forClass(Pageable.class);
        verify(rows).findRowsInScopePaged(eq("D"), eq("GLOBAL"), isNull(), pageable.capture());
        assertThat(pageable.getValue().getPageSize()).isEqualTo(200);
    }

    @Test
    void pageSizeTwoHundredOneIsRejectedBeforeAnyRead() {
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataService dataService = mock(ConfigDataService.class);
        DataController controller = new DataController(rows, definitions, dataService);

        assertThatThrownBy(() -> controller.list("D", null, null, null, 0, 201))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("200");
        verifyNoInteractions(rows, definitions, dataService);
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
