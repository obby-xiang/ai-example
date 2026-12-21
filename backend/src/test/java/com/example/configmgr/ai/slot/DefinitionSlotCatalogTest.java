package com.example.configmgr.ai.slot;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DefinitionSlotCatalogTest {

    @Test
    void nullFieldsProduceEmptyFieldSnapshot() {
        DefinitionService service = mock(DefinitionService.class);
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("DOC");
        definition.setName("文档");
        definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        definition.setFields(null);
        when(service.findAll()).thenReturn(List.of(definition));

        DefinitionSlotCatalog catalog = new DefinitionSlotCatalog(service);

        assertThat(catalog.list()).singleElement().satisfies(slot -> {
            assertThat(slot.code()).isEqualTo("DOC");
            assertThat(slot.fields()).isEmpty();
        });
    }

    @Test
    void snapshotReadsDefinitionsOnceAndServesRepeatedLookups() {
        DefinitionService service = mock(DefinitionService.class);
        ConfigDefinition definition = definition("DOC", "文档", ConfigDefinition.ConfigLevel.GLOBAL);
        when(service.findAll()).thenReturn(List.of(definition));

        DefinitionSlotCatalog catalog = new DefinitionSlotCatalog(service);
        DefinitionSlotCatalog.Snapshot snapshot = catalog.snapshot();

        assertThat(snapshot.definitionFor("DOC")).isNotNull();
        assertThat(snapshot.displayNameFor("DOC")).isEqualTo("文档");
        assertThat(snapshot.levelFor("DOC")).isEqualTo("GLOBAL");
        assertThat(snapshot.displayNameFor("UNKNOWN")).isEqualTo("UNKNOWN");
        assertThat(snapshot.levelFor("UNKNOWN")).isNull();
        verify(service, times(1)).findAll();
    }

    @Test
    void eachSnapshotReadsLatestCatalogWithoutCrossOperationCache() {
        DefinitionService service = mock(DefinitionService.class);
        when(service.findAll())
                .thenReturn(List.of(definition("DOC", "旧名称", ConfigDefinition.ConfigLevel.GLOBAL)))
                .thenReturn(List.of(definition("DOC", "新名称", ConfigDefinition.ConfigLevel.COUNTRY)));

        DefinitionSlotCatalog catalog = new DefinitionSlotCatalog(service);
        DefinitionSlotCatalog.Snapshot first = catalog.snapshot();
        DefinitionSlotCatalog.Snapshot second = catalog.snapshot();

        assertThat(first.displayNameFor("DOC")).isEqualTo("旧名称");
        assertThat(second.displayNameFor("DOC")).isEqualTo("新名称");
        assertThat(second.levelFor("DOC")).isEqualTo("COUNTRY");
        verify(service, times(2)).findAll();
    }

    private static ConfigDefinition definition(String code, String name, ConfigDefinition.ConfigLevel level) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName(name);
        definition.setLevel(level);
        definition.setFields(List.of());
        return definition;
    }
}
