package com.example.configmgr.definition.service;

import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.task.repo.TaskRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:htax-catalog;DB_CLOSE_DELAY=-1")
class HtaxSeedCatalogTest {

    private static final List<String> CODES = List.of(
            "MERP_HTAX_SS_010", "MERP_HTAX_SS_020", "MERP_HTAX_SS_030", "MERP_HTAX_SS_040",
            "MERP_HTAX_SS_050", "MERP_HTAX_SS_060", "MERP_HTAX_SS_070", "MERP_HTAX_SS_080",
            "MERP_HTAX_SS_090", "MERP_HTAX_SS_100", "MERP_HTAX_SS_110", "MERP_HTAX_SS_115",
            "MERP_HTAX_SS_120", "MERP_HTAX_SS_130", "MERP_HTAX_SS_140", "MERP_HTAX_SS_150",
            "MERP_HTAX_SS_180", "MERP_HTAX_SS_190", "MERP_HTAX_SS_200", "MERP_HTAX_SS_210",
            "MERP_HTAX_SS_220", "MERP_HTAX_SS_230", "MERP_HTAX_SS_240", "MERP_HTAX_SS_250",
            "MERP_HTAX_SS_260", "MERP_HTAX_SS_160", "MERP_HTAX_SS_170");

    private static final Map<String, Integer> MAIN_FIELD_COUNTS = Map.ofEntries(
            Map.entry("MERP_HTAX_SS_010", 5), Map.entry("MERP_HTAX_SS_020", 6),
            Map.entry("MERP_HTAX_SS_030", 11), Map.entry("MERP_HTAX_SS_040", 11),
            Map.entry("MERP_HTAX_SS_050", 28), Map.entry("MERP_HTAX_SS_060", 8),
            Map.entry("MERP_HTAX_SS_070", 12), Map.entry("MERP_HTAX_SS_080", 12),
            Map.entry("MERP_HTAX_SS_090", 28), Map.entry("MERP_HTAX_SS_100", 11),
            Map.entry("MERP_HTAX_SS_110", 6), Map.entry("MERP_HTAX_SS_115", 4),
            Map.entry("MERP_HTAX_SS_120", 20), Map.entry("MERP_HTAX_SS_130", 13),
            Map.entry("MERP_HTAX_SS_140", 22), Map.entry("MERP_HTAX_SS_150", 8),
            Map.entry("MERP_HTAX_SS_180", 4), Map.entry("MERP_HTAX_SS_190", 8),
            Map.entry("MERP_HTAX_SS_200", 6), Map.entry("MERP_HTAX_SS_210", 6),
            Map.entry("MERP_HTAX_SS_220", 5), Map.entry("MERP_HTAX_SS_230", 4),
            Map.entry("MERP_HTAX_SS_240", 5), Map.entry("MERP_HTAX_SS_250", 10),
            Map.entry("MERP_HTAX_SS_260", 6), Map.entry("MERP_HTAX_SS_160", 7),
            Map.entry("MERP_HTAX_SS_170", 8));

    @Autowired
    private DefinitionService definitionService;

    @Autowired
    private ConfigDataRowRepository dataRowRepository;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CreateTaskReferenceResolver referenceResolver;

    @Autowired
    private ToolPreflightService preflightService;

    @Autowired
    private TaskRepository taskRepository;

    private ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Autowired
    private DefinitionSlotCatalog slotCatalog;

    @Test
    void optionsExposeClosedEnumsAndOpenTextSuggestionsToResolverAndCorrection() throws Exception {
        ConfigDefinition regime = this.definitionService.findByCode("MERP_HTAX_SS_040");
        ConfigDefinition category = this.definitionService.findByCode("MERP_HTAX_SS_050");

        assertOptions(field(regime, "taxSystemType"), ConfigField.FieldType.ENUM, "ITX", "间接税", "WHT", "代扣税");
        assertOptions(field(regime, "enableFlag"), ConfigField.FieldType.ENUM, "Y", "有效", "N", "无效");
        assertOptions(field(category, "taxCategoryType"), ConfigField.FieldType.STRING, "VAT", "增值税",
                "Reverse Charge", "抵销税", "WHT Income Tax", "代扣所得税");
        List<SlotDefinition> slots = this.slotCatalog.list();
        assertThat(slotField(slots, "MERP_HTAX_SS_040", "taxSystemType").openText()).isFalse();
        assertThat(slotField(slots, "MERP_HTAX_SS_040", "taxSystemType").options()).containsExactly(
                new SlotDefinition.SlotOption("ITX", "间接税"), new SlotDefinition.SlotOption("WHT", "代扣税"));
        assertThat(slotField(slots, "MERP_HTAX_SS_050", "taxCategoryType").openText()).isTrue();
        assertThat(slotField(slots, "MERP_HTAX_SS_050", "taxCategoryType").options()).containsExactly(
                new SlotDefinition.SlotOption("VAT", "增值税"),
                new SlotDefinition.SlotOption("Reverse Charge", "抵销税"),
                new SlotDefinition.SlotOption("WHT Income Tax", "代扣所得税"));
        CreateTaskReferenceResolver.Resolution gst = this.referenceResolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_050"],"conditions":{"fields":[
                  {"fieldCode":"taxCategoryType","operator":"EQ","value":"GST"}
                ]}}
                """);
        assertThat(gst.status()).isEqualTo(CreateTaskReferenceResolver.Status.RESOLVED);
        JsonNode canonical = this.mapper.readTree(gst.canonicalArguments());
        assertThat(canonical.path("conditions").isObject()).isTrue();
        assertThat(canonical.path("conditions").size()).isZero();
        assertThat(gst.discardedConditions()).hasSize(1);
        CreateTaskReferenceResolver.DiscardedCondition discarded = gst.discardedConditions().getFirst();
        assertThat(discarded.fieldIndex()).isEqualTo(0);
        assertThat(discarded.kind()).isEqualTo("EXPORT_FILTER");
        assertThat(discarded.reason()).isEqualTo("NOT_IN_FIXED_SCHEMA");
        assertThat(discarded.originalCondition()).contains("GST");
    }

    private void assertOptions(ConfigField field, ConfigField.FieldType type, String... valuesAndLabels) {
        assertThat(field.getFieldType()).isEqualTo(type);
        List<Map<String, String>> expected = new ArrayList<>();
        for (int index = 0; index < valuesAndLabels.length; index += 2) {
            expected.add(Map.of("value", valuesAndLabels[index], "label", valuesAndLabels[index + 1]));
        }
        try {
            assertThat(this.mapper.readTree(field.getOptionsJson()))
                    .isEqualTo(this.mapper.valueToTree(expected));
        }
        catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static SlotDefinition.SlotField slotField(List<SlotDefinition> definitions, String defCode, String fieldCode) {
        return definitions.stream().filter(definition -> defCode.equals(definition.code())).findFirst().orElseThrow()
                .fields().stream().filter(field -> fieldCode.equals(field.code())).findFirst().orElseThrow();
    }

    @Test
    void everySeededRowSatisfiesRequiredKeyScopeAndReferenceTargets() throws Exception {
        List<SeededRow> rows = new ArrayList<>();
        for (ConfigDataRow row : this.dataRowRepository.findAll()) {
            ConfigDefinition definition = this.definitionService.findByCode(row.getDefCode());
            rows.add(new SeededRow(row, definition, data(row)));
        }
        for (SeededRow row : rows) {
            assertRequiredKeyAndScope(row);
            for (ConfigField field : row.definition().getFields()) {
                if (field.getFieldType() == ConfigField.FieldType.REFERENCE) {
                    assertReferenceTarget(row, field, rows);
                }
                if (field.getFieldType() == ConfigField.FieldType.ENUM && row.data().get(field.getCode()) != null) {
                    assertThat(field.getOptionsJson()).as(row.row().getDefCode() + "/" + row.row().getRowKey()
                            + " declared enum options").contains("\"value\":\"" + row.data().get(field.getCode()) + "\"");
                }
            }
        }
    }

    @Test
    void seedProvidesExactHtaxCatalogAndMainSections() throws Exception {
        List<ConfigDefinition> definitions = this.definitionService.findAll();
        assertThat(definitions).extracting(ConfigDefinition::getCode).containsExactlyElementsOf(CODES);
        assertThat(definitions).filteredOn(definition -> "GLOBAL".equals(definition.getLevel().name())).hasSize(12);
        assertThat(definitions).filteredOn(definition -> "COUNTRY".equals(definition.getLevel().name())).hasSize(1);
        assertThat(definitions).filteredOn(definition -> "TAX_UNIT".equals(definition.getLevel().name())).hasSize(14);
        assertThat(this.dataRowRepository.count()).isEqualTo(23);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_020")).hasSize(1);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_030")).hasSize(3);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_040")).hasSize(5);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_050")).hasSize(5);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_060")).hasSize(3);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_090")).hasSize(3);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_130")).hasSize(1);
        assertThat(this.dataRowRepository.findByDefCodeOrderByRowKey("MERP_HTAX_SS_140")).hasSize(2);
        assertThat(definitions).filteredOn(definition -> !Set.of("MERP_HTAX_SS_020", "MERP_HTAX_SS_030",
                "MERP_HTAX_SS_040", "MERP_HTAX_SS_050", "MERP_HTAX_SS_060", "MERP_HTAX_SS_090",
                "MERP_HTAX_SS_130", "MERP_HTAX_SS_140").contains(definition.getCode())).allSatisfy(definition ->
                assertThat(this.dataRowRepository.countByDefCode(definition.getCode())).isZero());

        for (ConfigDefinition definition : definitions) {
            assertThat(definition.getFields()).as(definition.getCode()).hasSize(MAIN_FIELD_COUNTS.get(definition.getCode()));
            assertThat(definition.getFields()).extracting(ConfigField::getCode).doesNotHaveDuplicates();
        }
        ConfigDefinition taxRule = this.definitionService.findByCode("MERP_HTAX_SS_140");
        assertThat(taxRule.getFields()).noneMatch(ConfigField::isKey);
        ConfigField regimeReference = field(this.definitionService.findByCode("MERP_HTAX_SS_090"), "taxRegimeCode");
        assertThat(regimeReference.getFieldType()).isEqualTo(ConfigField.FieldType.REFERENCE);
        assertThat(regimeReference.getRefDefCode()).isEqualTo("MERP_HTAX_SS_040");
        assertThat(regimeReference.getRefFieldCode()).isEqualTo("taxRegimeCode");

        this.mockMvc.perform(get("/api/definitions/MERP_HTAX_SS_040"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.level").value("TAX_UNIT"))
                .andExpect(jsonPath("$.data.sortOrder").value(40))
                .andExpect(jsonPath("$.data.deps").value("MERP_HTAX_SS_030"))
                .andExpect(jsonPath("$.data.keyword").value("税制,税务制度,tax regime,课税办法"));
    }

    @Test
    void removedCurrencyDictionaryIsDroppedAndRawArgumentsStillFailPreflight() {
        String arguments = "{\"type\":\"EXPORT\",\"title\":\"导出货币字典\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";
        long tasksBefore = this.taskRepository.count();

        CreateTaskReferenceResolver.Resolution resolution = this.referenceResolver.resolve(arguments);
        ToolPreflightService.PreflightReport report = this.preflightService.inspect("create_task", arguments,
                AiContext.empty());

        assertThat(resolution.status()).isEqualTo(CreateTaskReferenceResolver.Status.RESOLVED);
        assertThat(resolution.failureCode()).isNull();
        assertThat(resolution.canonicalArguments()).contains("\"defCodes\":[]");
        assertThat(resolution.resolutionAudits())
                .anySatisfy(audit -> assertThat(audit.reason()).isEqualTo("DROPPED_NOT_FOUND"));
        assertThat(report.pass()).isFalse();
        assertThat(this.taskRepository.count()).isEqualTo(tasksBefore);
    }

    @Test
    void definitionRejectsUnknownDependency() throws Exception {
        this.mockMvc.perform(post("/api/definitions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"HTAX_DEP_TEST\",\"name\":\"依赖校验\",\"level\":\"GLOBAL\","
                                + "\"deps\":\"MISSING_DEP\",\"keyword\":\"依赖\","
                                + "\"fields\":[{\"code\":\"code\",\"label\":\"编码\",\"fieldType\":\"STRING\","
                                + "\"required\":true,\"key\":true}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("DEFINITION_DEPENDENCY_NOT_FOUND"));
    }

    private void assertRequiredKeyAndScope(SeededRow row) {
        ConfigDataRow entity = row.row();
        String location = entity.getDefCode() + "/" + entity.getRowKey();
        assertThat(entity.getScopeType()).as(location + " scopeType")
                .isEqualTo(row.definition().getLevel().name());
        if (row.definition().getLevel() == ConfigDefinition.ConfigLevel.TAX_UNIT) {
            assertThat(entity.getScopeKey()).as(location + " scopeKey").isNotBlank();
            assertThat(row.data().get("taxUnitCode")).as(location + " scope field")
                    .isEqualTo(entity.getScopeKey());
        }
        for (ConfigField field : row.definition().getFields()) {
            Object value = row.data().get(field.getCode());
            if (field.isRequired()) {
                assertThat(value).as(location + " required " + field.getCode()).isNotNull();
                assertThat(String.valueOf(value)).as(location + " required " + field.getCode()).isNotBlank();
            }
            if (field.isKey()) {
                assertThat(String.valueOf(value)).as(location + " key " + field.getCode())
                        .isEqualTo(entity.getRowKey());
            }
        }
    }

    private void assertReferenceTarget(SeededRow source, ConfigField field, List<SeededRow> rows) throws Exception {
        Object value = source.data().get(field.getCode());
        if (value == null || String.valueOf(value).isBlank()) {
            return;
        }
        String location = source.row().getDefCode() + "/" + source.row().getRowKey() + "." + field.getCode();
        boolean found = false;
        for (ConfigDataRow candidate : this.dataRowRepository.findByDefCodeOrderByRowKey(field.getRefDefCode())) {
            Map<String, Object> target = data(candidate);
            boolean sameScope = candidate.getScopeType().equals("GLOBAL")
                    || java.util.Objects.equals(source.row().getScopeKey(), candidate.getScopeKey())
                    || source.row().getScopeType().equals("GLOBAL") && candidate.getScopeType().equals("COUNTRY")
                    && candidate.getScopeKey().equals(source.data().get("territoryCode"));
            if (sameScope && String.valueOf(value).equals(String.valueOf(target.get(field.getRefFieldCode())))) {
                found = true;
                break;
            }
        }
        assertThat(found).as(location + " -> " + field.getRefDefCode() + "." + field.getRefFieldCode()
                + "=" + value + ", rows=" + rows.size()).isTrue();
    }

    private Map<String, Object> data(ConfigDataRow row) throws Exception {
        return this.mapper.readValue(row.getDataJson(), new TypeReference<>() {
        });
    }

    private record SeededRow(ConfigDataRow row, ConfigDefinition definition, Map<String, Object> data) {
    }

    private static ConfigField field(ConfigDefinition definition, String code) {
        return definition.getFields().stream().filter(field -> code.equals(field.getCode())).findFirst().orElseThrow();
    }
}
