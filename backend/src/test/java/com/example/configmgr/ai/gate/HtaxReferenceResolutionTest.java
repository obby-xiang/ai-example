package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.Reason;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.Status;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.example.configmgr.ai.slot.SlotDefinition.SlotOption;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HtaxReferenceResolutionTest {

    private static final String DEF_040 = "MERP_HTAX_SS_040";
    private static final String DEF_050 = "MERP_HTAX_SS_050";

    private final ObjectMapper mapper = new ObjectMapper();
    private final CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(catalog(), this.mapper);

    @Test
    void createTaskRejectsRemovedScopeKeysInsteadOfResolvingThem() {
        CreateTaskReferenceResolver.Resolution resolution = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040"],"conditions":{"scopeKeys":["0001"],"fields":[]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.FAILED);
        assertThat(resolution.failureCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
    }

    @Test
    void resolvesMixedExactCodeEnglishAndChineseReferencesToUniqueEnabledCodes() throws Exception {
        CreateTaskReferenceResolver.Resolution resolution = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["税制配置"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":[
                    "0001","Synthetic Tax Unit 0002","示例计税单元0001","0002"
                  ]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("defCode").isMissingNode()).isTrue();
        assertThat(field.path("value")).containsExactly(
                this.mapper.getNodeFactory().textNode("0001"), this.mapper.getNodeFactory().textNode("0002"));
    }

    @Test
    void resolvesFourDigit0021Exactly() throws Exception {
        CreateTaskReferenceResolver.Resolution exact = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"EQ","value":"0021"}
                ]}}
                """);

        assertThat(exact.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(exact.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(this.mapper.getNodeFactory().textNode("0021"));
    }

    @Test
    void normalizesCommonEqStringAndInArrayAndDropsInvalidOptionalConditions() throws Exception {
        CreateTaskReferenceResolver.Resolution scalar = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"EQ","value":"Synthetic Tax Unit 0001"}
                ]}}
                """);

        assertThat(scalar.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(scalar.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(this.mapper.getNodeFactory().textNode("0001"));
        assertThat(this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0001","示例计税单元0001","0002"]}
                ]}}
                """).status()).isEqualTo(Status.RESOLVED);
        CreateTaskReferenceResolver.Resolution contains = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"CONTAINS","value":"0001"}
                ]}}
                """);
        assertInvalidOptionalCondition(contains, "CONTAINS");
        CreateTaskReferenceResolver.Resolution numeric = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"EQ","value":1}
                ]}}
                """);
        assertInvalidOptionalCondition(numeric, "\"value\":1");
    }

    @Test
    void compositeDefinitionWithMultipleConfigurationCandidatesStaysUnresolved() {
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(() -> List.of(
                new SlotDefinition("A", "税则配置", List.of()),
                new SlotDefinition("B", "税则配置", List.of())), this.mapper);

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["0021税则配置"],"conditions":{}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(resolution.canonicalArguments()).contains("0021税则配置");
        assertThat(resolution.unresolved()).singleElement().satisfies(reference -> {
            assertThat(reference.kind()).isEqualTo(CreateTaskReferenceResolver.Kind.DEFINITION);
            assertThat(reference.reason()).isEqualTo(Reason.AMBIGUOUS);
            assertThat(reference.options()).containsExactly("A", "B");
        });
        assertThat(resolver.taxUnitCandidates("""
                {"type":"EXPORT","defCodes":["0021税则配置"],"conditions":{}}
                """)).extracting(com.example.configmgr.export.filter.TaxUnitOption::taxCalcCommunityCode)
                .containsExactly("0021");
    }

    @Test
    void compositeDefinitionWithAmbiguousTaxUnitPrefillsNothing() throws Exception {
        CreateTaskReferenceResolver.Resolution resolution = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["Synthetic Tax Unit 000税制配置"],"conditions":{}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("defCodes").get(0).asText()).isEqualTo(DEF_040);
        assertThat(read(resolution.canonicalArguments()).path("conditions").isEmpty()).isTrue();
        assertThat(resolution.resolutionAudits()).singleElement().satisfies(audit -> {
            assertThat(audit.reason()).isEqualTo("TAX_UNIT_AMBIGUOUS");
            assertThat(audit.originalReference()).isEqualTo("Synthetic Tax Unit 000税制配置");
            assertThat(audit.resolvedDefCode()).isEqualTo(DEF_040);
            assertThat(audit.condition()).isNull();
        });
    }

    @Test
    void partialMultiCandidateTaxUnitReferenceStaysUnresolvedWithoutChoosingAnyValue() throws Exception {
        String arguments = """
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["Synthetic Tax Unit 000"]}
                ]}}
                """;

        CreateTaskReferenceResolver.Resolution resolution = this.resolver.resolve(arguments);

        assertThat(resolution.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(resolution.canonicalArguments()).isEqualTo(arguments);
        assertThat(resolution.unresolved()).singleElement().satisfies(reference -> {
            assertThat(reference.kind()).isEqualTo(CreateTaskReferenceResolver.Kind.TAX_UNIT_VALUE);
            assertThat(reference.reason()).isEqualTo(Reason.AMBIGUOUS);
            assertThat(reference.isArray()).isTrue();
            assertThat(reference.resolvedValues()).isEmpty();
            assertThat(reference.options()).isNotEmpty().hasSizeLessThanOrEqualTo(20);
        });
    }

    @Test
    void multiConfigurationNullFieldUsesTargetDefinitionUniquePrimaryKey() throws Exception {
        CreateTaskReferenceResolver.Resolution resolution = this.resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040","MERP_HTAX_SS_050"],"conditions":{"fields":[
                  {"defCode":"MERP_HTAX_SS_040","fieldCode":null,"operator":"EQ","value":"TR1"}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("defCode").asText()).isEqualTo(DEF_040);
        assertThat(field.path("fieldCode").asText()).isEqualTo("taxRegimeCode");
        assertThat(field.path("value").asText()).isEqualTo("TR1");
    }

    @Test
    void toolConditionSchemaAddsOptionalDefCodeWithoutAnotherConditionModel() {
        var component = org.springframework.util.ReflectionUtils.findField(
                com.example.configmgr.ai.tools.AiTools.FieldCondition.class, "defCode");

        assertThat(component).isNotNull();
        assertThat(component.getAnnotation(com.fasterxml.jackson.annotation.JsonProperty.class).value())
                .isEqualTo("defCode");
        assertThat(component.getAnnotation(org.springframework.ai.tool.annotation.ToolParam.class).required())
                .isFalse();
    }

    @Test
    void resolvesChineseEnumLabelsAcrossConfigurationsToAuthoritativeValues() throws Exception {
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(enumCatalog(), this.mapper);

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_040","MERP_HTAX_SS_050"],"conditions":{"fields":[
                  {"defCode":"MERP_HTAX_SS_040","fieldCode":"taxSystemType","operator":"EQ","value":"间接税"},
                  {"defCode":"MERP_HTAX_SS_040","fieldCode":"enableFlag","operator":"EQ","value":"有效"},
                  {"defCode":"MERP_HTAX_SS_050","fieldCode":"enableFlag","operator":"EQ","value":"有效"},
                  {"defCode":"MERP_HTAX_SS_050","fieldCode":"taxCategoryType","operator":"EQ","value":"增值税"}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolution.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(4);
        assertThat(fields.get(0).path("defCode").asText()).isEqualTo(DEF_040);
        assertThat(fields.get(0).path("value").asText()).isEqualTo("ITX");
        assertThat(fields.get(1).path("value").asText()).isEqualTo("Y");
        assertThat(fields.get(2).path("defCode").asText()).isEqualTo(DEF_050);
        assertThat(fields.get(2).path("value").asText()).isEqualTo("Y");
        assertThat(fields.get(3).path("value").asText()).isEqualTo("VAT");
    }

    @Test
    void enumLabelResolutionRejectsAmbiguousAndUnknownValuesAndUsesExactCodePrecedence() {
        List<SlotOption> options = List.of(
                new SlotOption("shared", "重复"), new SlotOption("SHARED", "重复"),
                new SlotOption("VAT", "增值税"), new SlotOption("vat", "增值税小写"));
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(() -> List.of(
                new SlotDefinition(DEF_040, "税制配置", List.of(
                        new SlotField("taxSystemType", "税务体系类型", false,
                                List.of("shared", "SHARED", "VAT", "vat"), options)))), this.mapper);
        String template = "{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_040\"],\"conditions\":"
                + "{\"fields\":[{\"fieldCode\":\"taxSystemType\",\"operator\":\"EQ\",\"value\":\"%s\"}]}}";

        CreateTaskReferenceResolver.Resolution exact = resolver.resolve(template.formatted("SHARED"));
        CreateTaskReferenceResolver.Resolution ambiguous = resolver.resolve(template.formatted("重复"));
        CreateTaskReferenceResolver.Resolution unknown = resolver.resolve(template.formatted("不存在"));

        assertThat(exact.status()).isEqualTo(Status.RESOLVED);
        assertThat(readUnchecked(exact.canonicalArguments()).path("conditions").path("fields").get(0)
                .path("value").asText()).isEqualTo("SHARED");
        assertThat(ambiguous.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(ambiguous.unresolved()).singleElement()
                .returns(Reason.AMBIGUOUS, CreateTaskReferenceResolver.UnresolvedReference::reason);
        assertThat(unknown.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(unknown.unresolved()).singleElement()
                .returns(Reason.NOT_FOUND, CreateTaskReferenceResolver.UnresolvedReference::reason);
    }

    @Test
    void openTextSuggestionsNormalizeKnownLabelsButPreserveUnlistedGstAndRejectAmbiguity() throws Exception {
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(enumCatalog(), this.mapper);
        String template = "{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_050\"],\"conditions\":"
                + "{\"fields\":[{\"fieldCode\":\"taxCategoryType\",\"operator\":\"EQ\",\"value\":\"%s\"}]}}";

        CreateTaskReferenceResolver.Resolution suggested = resolver.resolve(template.formatted("增值税"));
        CreateTaskReferenceResolver.Resolution unlisted = resolver.resolve(template.formatted("GST"));

        assertThat(suggested.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(suggested.canonicalArguments()).path("conditions").path("fields").get(0)
                .path("value").asText()).isEqualTo("VAT");
        assertThat(unlisted.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(unlisted.canonicalArguments()).path("conditions").path("fields").get(0)
                .path("value").asText()).isEqualTo("GST");

        List<SlotOption> ambiguousOptions = List.of(new SlotOption("A", "重复"), new SlotOption("B", "重复"));
        CreateTaskReferenceResolver ambiguousResolver = new CreateTaskReferenceResolver(() -> List.of(
                new SlotDefinition(DEF_050, "税种配置", List.of(new SlotField("taxCategoryType", "税种类型", false,
                        List.of("A", "B"), ambiguousOptions, true)))), this.mapper);
        CreateTaskReferenceResolver.Resolution ambiguous = ambiguousResolver.resolve(template.formatted("重复"));
        assertThat(ambiguous.status()).isEqualTo(Status.UNRESOLVED);
        assertThat(ambiguous.unresolved()).singleElement()
                .returns(Reason.AMBIGUOUS, CreateTaskReferenceResolver.UnresolvedReference::reason);
    }

    private void assertInvalidOptionalCondition(CreateTaskReferenceResolver.Resolution resolution, String candidate) throws Exception {
        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("conditions").isEmpty()).isTrue();
        assertThat(resolution.originalConditions()).contains(candidate);
        assertThat(resolution.discardedConditions()).singleElement().satisfies(discarded -> {
            assertThat(discarded.fieldIndex()).isEqualTo(-1);
            assertThat(discarded.kind()).isEqualTo("CONDITIONS");
            assertThat(discarded.reason()).isEqualTo("INVALID_STRUCTURE");
            assertThat(discarded.originalCondition()).contains(candidate);
        });
    }

    private JsonNode readUnchecked(String json) {
        try {
            return read(json);
        }
        catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static DefinitionCatalog enumCatalog() {
        return () -> List.of(
                new SlotDefinition(DEF_040, "税制配置", List.of(
                        enumField("taxSystemType", new SlotOption("ITX", "间接税"), new SlotOption("WHT", "代扣税")),
                        enumField("enableFlag", new SlotOption("Y", "有效"), new SlotOption("N", "无效")))),
                new SlotDefinition(DEF_050, "税种配置", List.of(
                        enumField("enableFlag", new SlotOption("Y", "有效"), new SlotOption("N", "无效")),
                        openTextField("taxCategoryType", new SlotOption("VAT", "增值税"),
                                new SlotOption("Reverse Charge", "抵销税"), new SlotOption("WHT Income Tax", "代扣所得税")))));
    }

    private static SlotField openTextField(String code, SlotOption... options) {
        List<SlotOption> optionList = List.of(options);
        return new SlotField(code, code, false, optionList.stream().map(SlotOption::value).toList(), optionList, true);
    }

    private static SlotField enumField(String code, SlotOption... options) {
        List<SlotOption> optionList = List.of(options);
        return new SlotField(code, code, false, optionList.stream().map(SlotOption::value).toList(), optionList);
    }

    private JsonNode read(String json) throws Exception {
        return this.mapper.readTree(json);
    }

    private static DefinitionCatalog catalog() {
        return () -> List.of(
                new SlotDefinition(DEF_040, "税制配置", List.of(
                        new SlotField("taxRegimeCode", "税制编码", true, List.of()),
                        new SlotField("taxUnitCode", "计税单元编码", false, List.of()))),
                new SlotDefinition(DEF_050, "税种配置", List.of(
                        new SlotField("taxCategoryCode", "税种编码", true, List.of()),
                        new SlotField("taxUnitCode", "计税单元编码", false, List.of()))));
    }
}
