package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DefinitionSelectionFormDefaultTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Test
    void defaultsToWholeCatalogOnlyWhenCreateTaskDidNotSpecifyDefinitions() throws Exception {
        List<SlotDefinition> definitions = new ArrayList<>();
        for (int index = 1; index <= 27; index++) {
            definitions.add(new SlotDefinition("DEF_" + index, "配置 " + index, List.of()));
        }
        DefinitionCatalog catalog = () -> definitions;
        RunStore store = mock(RunStore.class);
        when(store.pendingsLenient(anyString())).thenReturn(List.of());
        DefinitionSelectionForm form = new DefinitionSelectionForm(store, mock(RunRegistry.class), mock(ConfirmGate.class),
                new MessageJsonCodec(), new AiProperties(), catalog);

        JsonNode unspecified = selectedField(form, List.of());
        assertThat(unspecified.path("options")).hasSize(27);
        assertThat(unspecified.path("defaultValue")).hasSize(27);
        for (int index = 1; index <= 27; index++) {
            assertThat(unspecified.path("defaultValue").get(index - 1).asText()).isEqualTo("DEF_" + index);
        }

        JsonNode specified = selectedField(form, List.of("DEF_4"));
        assertThat(specified.path("defaultValue")).hasSize(1);
        assertThat(specified.path("defaultValue").get(0).asText()).isEqualTo("DEF_4");
        assertThat(specified.path("type").asText()).isEqualTo("multi_select");
    }

    @Test
    void buildingOneSelectionCardReadsCatalogOnce() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        DefinitionCatalog catalog = () -> {
            reads.incrementAndGet();
            return List.of(
                    new SlotDefinition("DEF_1", "配置 1", List.of()),
                    new SlotDefinition("DEF_2", "配置 2", List.of()));
        };
        RunStore store = mock(RunStore.class);
        when(store.pendingsLenient(anyString())).thenReturn(List.of());
        DefinitionSelectionForm form = new DefinitionSelectionForm(store, mock(RunRegistry.class), mock(ConfirmGate.class),
                new MessageJsonCodec(), new AiProperties(), catalog);

        selectedField(form, List.of("DEF_1"));

        assertThat(reads).hasValue(1);
    }

    @Test
    void persistedExplicitEmptySelectionYieldsEmptyDefault() throws Exception {
        DefinitionCatalog catalog = () -> List.of(
                new SlotDefinition("DEF_1", "配置 1", List.of()),
                new SlotDefinition("DEF_2", "配置 2", List.of()));
        RunStore store = mock(RunStore.class);
        when(store.pendingsLenient(anyString())).thenReturn(List.of());
        DefinitionSelectionForm form = new DefinitionSelectionForm(store, mock(RunRegistry.class), mock(ConfirmGate.class),
                new MessageJsonCodec(), new AiProperties(), catalog);

        JsonNode field = selectedField(form, new TaskSlots("EXPORT", List.of(), false, true));

        assertThat(field.path("options")).hasSize(2);
        assertThat(field.path("defaultValue")).as("an explicitly cleared selection must stay empty").isEmpty();
    }

    private JsonNode selectedField(DefinitionSelectionForm form, List<String> defCodes) throws Exception {
        return selectedField(form, new TaskSlots("EXPORT", defCodes));
    }

    private JsonNode selectedField(DefinitionSelectionForm form, TaskSlots slots) throws Exception {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(TaskSlots.EXTRA_KEY, slots.toMap());
        extra.put("pageId", "export");
        extra.put("selectionSynced", true);
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE", extra);
        String arguments = form.argumentsIfDue("run-def-default", context, List.of()).orElseThrow();
        return this.mapper.readTree(arguments).path("form").path("fields").get(0);
    }
}
