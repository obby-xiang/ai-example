package com.example.configmgr.ai.slot;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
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
}
