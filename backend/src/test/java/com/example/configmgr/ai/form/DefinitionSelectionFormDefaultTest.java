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

    @Test
    void syncedPageSelectionOverridesSlotsForPrefill() throws Exception {
        DefinitionSelectionForm form = form(List.of(
                new SlotDefinition("DEF_1", "配置 1", List.of()),
                new SlotDefinition("DEF_2", "配置 2", List.of()),
                new SlotDefinition("DEF_3", "配置 3", List.of())));
        TaskSlots slots = new TaskSlots("EXPORT", List.of("DEF_1"), false, true);

        JsonNode field = selectedField(form, slots, pageFacts(List.of("DEF_3")));

        assertThat(field.path("defaultValue")).as("页面已同步的非空选择覆盖槽位预填").hasSize(1);
        assertThat(field.path("defaultValue").get(0).asText()).isEqualTo("DEF_3");
    }

    @Test
    void syncedEmptyPageSelectionYieldsEmptyRequiredDefault() throws Exception {
        DefinitionSelectionForm form = form(List.of(
                new SlotDefinition("DEF_1", "配置 1", List.of()),
                new SlotDefinition("DEF_2", "配置 2", List.of())));
        TaskSlots slots = new TaskSlots("EXPORT", List.of("DEF_1"), false, true);

        JsonNode field = selectedField(form, slots, pageFacts(List.of()));

        assertThat(field.path("required").asBoolean()).as("显式空集仍是必填多选").isTrue();
        assertThat(field.path("defaultValue").isArray()).as("显式空集生成空数组默认").isTrue();
        assertThat(field.path("defaultValue").size()).as("不得把槽位里的 DEF_1 复活成默认值").isZero();
        assertThat(slots.defCodes()).as("页面空集只在表单预填层生效，不清空已保存槽位")
                .containsExactly("DEF_1");
    }

    @Test
    void unsyncedPageSelectionFallsBackToSlots() throws Exception {
        DefinitionSelectionForm form = form(List.of(
                new SlotDefinition("DEF_1", "配置 1", List.of()),
                new SlotDefinition("DEF_2", "配置 2", List.of())));
        TaskSlots slots = new TaskSlots("EXPORT", List.of("DEF_1"), false, true);

        JsonNode field = selectedField(form, slots, Map.of("pageId", "export", "selectionSynced", true));

        assertThat(field.path("defaultValue")).as("页面未同步时完整回落任务槽位").hasSize(1);
        assertThat(field.path("defaultValue").get(0).asText()).isEqualTo("DEF_1");
    }

    private JsonNode selectedField(DefinitionSelectionForm form, List<String> defCodes) throws Exception {
        return selectedField(form, new TaskSlots("EXPORT", defCodes));
    }

    private JsonNode selectedField(DefinitionSelectionForm form, TaskSlots slots) throws Exception {
        return selectedField(form, slots, Map.of("pageId", "export", "selectionSynced", true));
    }

    private JsonNode selectedField(DefinitionSelectionForm form, TaskSlots slots, Map<String, Object> pageFacts)
            throws Exception {
        Map<String, Object> extra = new LinkedHashMap<>(pageFacts);
        extra.put(TaskSlots.EXTRA_KEY, slots.toMap());
        AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 42L, "ACTIVE", extra);
        String arguments = form.argumentsIfDue("run-def-default", context, List.of()).orElseThrow();
        return this.mapper.readTree(arguments).path("form").path("fields").get(0);
    }

    private static Map<String, Object> pageFacts(List<String> selectedDefs) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("pageId", "export");
        facts.put("selectedDefs", selectedDefs);
        facts.put("selectionSynced", true);
        return facts;
    }

    private static DefinitionSelectionForm form(List<SlotDefinition> definitions) {
        DefinitionCatalog catalog = () -> definitions;
        RunStore store = mock(RunStore.class);
        when(store.pendingsLenient(anyString())).thenReturn(List.of());
        return new DefinitionSelectionForm(store, mock(RunRegistry.class), mock(ConfirmGate.class),
                new MessageJsonCodec(), new AiProperties(), catalog);
    }
}
