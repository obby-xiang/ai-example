package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.Status;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import com.example.configmgr.ai.slot.SlotDefinition.SlotOption;
import com.example.configmgr.ai.tools.AiTools;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigDefinition.ConfigLevel;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.example.configmgr.export.filter.TaxUnitOption;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class CreateTaskReferenceResolverTest {

    private final ObjectMapper mapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;

    @Test
    void resolvesDefinitionNamesAndKeepsExplicitKeyField() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution byName = resolver.resolve("""
                {"type":"EXPORT","defCodes":[" 货币字典 "],"conditions":{"fields":[{"fieldCode":"code","operator":"EQ","value":"CNY"}]}}
                """);
        assertThat(byName.status()).isEqualTo(Status.RESOLVED);
        JsonNode canonical = read(byName.canonicalArguments());
        assertThat(canonical.path("defCodes")).containsExactly(json("CURRENCY"));
        assertThat(canonical.path("conditions").path("fields").get(0).path("fieldCode").asText()).isEqualTo("code");
        assertThat(byName.failureCode()).isNull();

        CreateTaskReferenceResolver.Resolution byCode = resolver.resolve("""
                {"type":"EXPORT","defCodes":["currency"],"conditions":{}}
                """);
        assertThat(byCode.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(byCode.canonicalArguments()).path("defCodes").get(0).asText()).isEqualTo("CURRENCY");
    }

    @Test
    void canonicalArgumentsPreserveExactDecimalScaleLongAndJsonNull() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":[],"conditions":{},"free":{"amount":1.2300,"big":9007199254740993,"nil":null}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(resolution.canonicalArguments()).contains("\"amount\":1.2300");
        assertThat(resolution.canonicalArguments()).contains("\"big\":9007199254740993");
        assertThat(resolution.canonicalArguments()).contains("\"nil\":null");
        assertThat(resolution.canonicalArguments()).doesNotContain("\"big\":\"9007199254740993\"");
    }

    @Test
    void normalizesFullwidthAndCaseVariantsToCatalogCanonicalCodes() {
        SlotDefinition tax = new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                List.of(new SlotField("code", "编码", true, List.of())));
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(tax));

        for (String reference : List.of("ＭＥＲＰ＿ＨＴＡＸ＿ＳＳ＿１４０", "ｍｅｒｐ_ｈｔａｘ_ｓｓ_１４０",
                "merp_htax_ss_140", "MERP_HTAX_SS_140")) {
            CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                    "{\"type\":\"EXPORT\",\"defCodes\":[\"" + reference + "\"],\"conditions\":{}}");

            assertThat(resolution.status()).as(reference).isEqualTo(Status.RESOLVED);
            assertThat(read(resolution.canonicalArguments()).path("defCodes"))
                    .as(reference).containsExactly(json("MERP_HTAX_SS_140"));
            assertThat(resolution.resolutionAudits()).as(reference).isEmpty();
        }
    }

    @Test
    void normalizesFullwidthConditionDefCodeOwnerThroughSharedMatching() {
        SlotDefinition tax = new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                List.of(new SlotField("code", "编码", true, List.of())));
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(tax, currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["ｍｅｒｐ_ｈｔａｘ_ｓｓ_１４０","currency"],
                 "conditions":{"fields":[{"defCode":"ＭＥＲＰ＿ＨＴＡＸ＿ＳＳ＿１４０","fieldCode":"code","operator":"EQ","value":"CNY"}]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode canonical = read(resolution.canonicalArguments());
        assertThat(canonical.path("defCodes")).containsExactly(json("MERP_HTAX_SS_140"), json("CURRENCY"));
        JsonNode field = canonical.path("conditions").path("fields").get(0);
        assertThat(field.path("defCode").asText()).isEqualTo("MERP_HTAX_SS_140");
        assertThat(field.path("fieldCode").asText()).isEqualTo("code");
        assertThat(field.path("value").asText()).isEqualTo("CNY");
        assertThat(resolution.resolutionAudits()).isEmpty();
        assertThat(resolution.discardedConditions()).isEmpty();
    }

    @Test
    void unknownFullwidthVariantIsDroppedWithoutFabricatingCatalogCode() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));
        String reference = "ｃｕｒｒｅｎｃｙ_ｅｘｔｒａ";

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"" + reference + "\"],\"conditions\":{}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("defCodes")).isEmpty();
        assertThat(resolution.canonicalArguments()).doesNotContain("CURRENCY");
        assertThat(resolution.resolutionAudits()).singleElement().satisfies(audit -> {
            assertThat(audit.kind()).isEqualTo("DEFINITION");
            assertThat(audit.reason()).isEqualTo("DROPPED_NOT_FOUND");
            assertThat(audit.originalReference()).isEqualTo(reference);
            assertThat(audit.resolvedDefCode()).isNull();
        });
    }

    @Test
    void normalizedReferenceMatchingMultipleCatalogCodesRemainsAmbiguous() {
        SlotDefinition ascii = new SlotDefinition("AB", "配置一", List.of());
        SlotDefinition fullwidth = new SlotDefinition("ＡＢ", "配置二", List.of());
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(ascii, fullwidth));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"ａｂ\"],\"conditions\":{}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("defCodes")).isEmpty();
        assertThat(resolution.resolutionAudits()).singleElement().satisfies(audit -> {
            assertThat(audit.kind()).isEqualTo("DEFINITION");
            assertThat(audit.reason()).isEqualTo("AMBIGUOUS");
            assertThat(audit.originalReference()).isEqualTo("ａｂ");
            assertThat(audit.resolvedDefCode()).isNull();
        });
    }

    @Test
    void preservesNonEnumValueAndCanonicalizesEnumOnlyOnUniqueMatch() {
        SlotDefinition definition = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of("CNY", "USD")),
                new SlotField("note", "备注", false, List.of())));
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(definition));

        CreateTaskReferenceResolver.Resolution resolved = resolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[{"fieldCode":" 货币代码 ","operator":"EQ","value":"cny"},{"fieldCode":"note","operator":"EQ","value":"  cNy  "}]}}
                """);
        assertThat(resolved.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolved.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo("code");
        assertThat(fields.get(0).path("value").asText()).isEqualTo("CNY");
        assertThat(fields.get(1).path("value").asText()).isEqualTo("  cNy  ");

        SlotDefinition ambiguousOptions = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of("CNY", "cny"))));
        CreateTaskReferenceResolver.Resolution discarded = resolver(() -> List.of(ambiguousOptions)).resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[{"fieldCode":"code","operator":"EQ","value":"CnY"}]}}
                """);
        assertThat(discarded.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(discarded.canonicalArguments()).path("conditions").path("fields")).isEmpty();
    }

    @Test
    void resolvesMixedCaseInArrayElements() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution resolved = resolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[{"fieldCode":"code","operator":"IN","value":["cny","Usd"]}]}}
                """);

        assertThat(resolved.status()).isEqualTo(Status.RESOLVED);
        JsonNode value = read(resolved.canonicalArguments()).path("conditions").path("fields").get(0).path("value");
        assertThat(value.isArray()).isTrue();
        assertThat(value).containsExactly(json("CNY"), json("USD"));
    }

    @Test
    void enumInArrayKeepsValidValuesDropsUnknownAndMarksDropped() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"IN","value":["cny","BAD","usd","CNY"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(resolution.hasDroppedConditions()).isTrue();
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo("code");
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(json("CNY"), json("USD"));
        assertThat(resolution.canonicalArguments()).doesNotContain("BAD");
        assertThat(resolution.originalConditions()).contains("BAD");
        assertThat(resolution.discardedConditions()).singleElement().satisfies(discarded -> {
            assertThat(discarded.kind()).isEqualTo("ENUM_VALUE");
            assertThat(discarded.reason()).isEqualTo("NOT_FOUND");
            assertThat(discarded.originalCondition()).contains("BAD");
        });
    }

    @Test
    void allInvalidEnumInArrayDropsFieldAndClearsConditions() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"IN","value":["BAD","NOPE"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(resolution.hasDroppedConditions()).isTrue();
        assertThat(read(resolution.canonicalArguments()).path("conditions").isEmpty()).isTrue();
        assertThat(resolution.discardedConditions()).singleElement().satisfies(discarded -> {
            assertThat(discarded.kind()).isEqualTo("ENUM_VALUE");
            assertThat(discarded.reason()).isEqualTo("NOT_FOUND");
        });
        assertThat(resolution.originalConditions()).contains("BAD", "NOPE");
    }

    @Test
    void enumInArrayDeduplicatesResolvedValuesInOriginalOrder() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"IN","value":["usd","CNY","usd","cny","USD"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(resolution.hasDroppedConditions()).isFalse();
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(json("USD"), json("CNY"));
        assertThat(resolution.discardedConditions()).isEmpty();
    }

    @Test
    void enumInArrayDropsAmbiguousValuesButKeepsExactHits() {
        List<SlotOption> options = List.of(
                new SlotOption("CNY", "人民币"),
                new SlotOption("USD", "美元"),
                new SlotOption("A", "重复"),
                new SlotOption("B", "重复"));
        SlotDefinition definition = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of("CNY", "USD", "A", "B"), options)));
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(definition));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[
                  {"fieldCode":"code","operator":"IN","value":["人民币","重复","美元"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(resolution.hasDroppedConditions()).isTrue();
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(json("CNY"), json("USD"));
        assertThat(resolution.discardedConditions()).singleElement().satisfies(discarded -> {
            assertThat(discarded.kind()).isEqualTo("ENUM_VALUE");
            assertThat(discarded.reason()).isEqualTo("AMBIGUOUS");
        });
    }

    @Test
    void nonInArrayIsNotResolvedAsEnumValues() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":[\"cny\"]}]}}";

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(arguments);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("conditions").path("fields")).isEmpty();
    }

    @Test
    void pureTaxUnitReferenceBecomesConditionAndLeavesDefCodesEmpty() {
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(
                () -> List.of(new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                        List.of(new SlotField("taxCalcCommunityCode", "计税单元", false, List.of())))));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"0021\"],\"conditions\":{}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode canonical = read(resolution.canonicalArguments());
        assertThat(canonical.path("defCodes")).isEmpty();
        JsonNode field = canonical.path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo("taxCalcCommunityCode");
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(json("0021"));
    }

    @Test
    void resolvesTaxUnitCodesWithLettersAndUnderscores() throws Exception {
        TaxUnitCatalog taxUnitCatalog = mock(TaxUnitCatalog.class);
        when(taxUnitCatalog.enabledUnits()).thenReturn(List.of(
                new TaxUnitOption("CN_TAX_UNIT", "中国计税单元", "中国", "CN", "Y", "2026-01-01", null),
                new TaxUnitOption("UITEST_UNIT_0629_001", "界面测试单元", "界面测试", "CN", "Y", "2026-01-01", null)));
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(
                () -> List.of(new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                        List.of(new SlotField("taxCalcCommunityCode", "计税单元", false, List.of())))),
                null, null, taxUnitCatalog);

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["CN_TAX_UNIT","UITEST_UNIT_0629_001"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode canonical = read(resolution.canonicalArguments());
        assertThat(canonical.path("defCodes")).containsExactly(json("MERP_HTAX_SS_140"));
        JsonNode field = canonical.path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo("taxCalcCommunityCode");
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(json("CN_TAX_UNIT"), json("UITEST_UNIT_0629_001"));
    }

    @Test
    void fuzzyTaxUnitMatchToleratesNullCodeNameAndAlias() {
        List<TaxUnitOption> nullFieldOptions = List.of(
                taxUnit(null, "名称甲", "别名甲"),
                taxUnit("CODE_B", null, "别名乙"),
                taxUnit("CODE_C", "名称丙", null));

        for (TaxUnitOption option : nullFieldOptions) {
            TaxUnitCatalog taxUnitCatalog = mock(TaxUnitCatalog.class);
            when(taxUnitCatalog.enabledUnits()).thenReturn(List.of(option));
            CreateTaskReferenceResolver.Resolution resolution = taxUnitResolver(taxUnitCatalog).resolve("""
                    {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[
                      {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["完全不存在"]}
                    ]}}
                    """);

            assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
            assertThat(resolution.failureCode()).isNull();
            assertThat(read(resolution.canonicalArguments()).path("conditions").path("fields")).isEmpty();
            assertThat(resolution.discardedConditions()).singleElement()
                    .satisfies(discarded -> assertThat(discarded.reason()).isEqualTo("NOT_FOUND"));
        }
    }

    @Test
    void fuzzyTaxUnitMatchMatchesRemainingFieldsWhenAnotherFieldIsNull() throws Exception {
        TaxUnitOption nullCode = taxUnit(null, "名称甲", "别名甲");
        TaxUnitOption nullName = taxUnit("CODE_B", null, "别名乙");
        TaxUnitOption nullAlias = taxUnit("CODE_C", "名称丙", null);

        assertThat(fuzzyCandidates(nullCode, "名称")).containsExactly(nullCode);
        assertThat(fuzzyCandidates(nullCode, "别名")).containsExactly(nullCode);
        assertThat(fuzzyCandidates(nullName, "code_b")).containsExactly(nullName);
        assertThat(fuzzyCandidates(nullName, "别名")).containsExactly(nullName);
        assertThat(fuzzyCandidates(nullAlias, "code_c")).containsExactly(nullAlias);
        assertThat(fuzzyCandidates(nullAlias, "名称")).containsExactly(nullAlias);
        assertThat(fuzzyCandidates(nullCode, "完全不存在")).isEmpty();
        assertThat(fuzzyCandidates(nullName, "完全不存在")).isEmpty();
        assertThat(fuzzyCandidates(nullAlias, "完全不存在")).isEmpty();
    }

    @Test
    void fuzzyTaxUnitMatchKeepsAliasCaseSensitiveAndCodeNameCaseInsensitive() throws Exception {
        TaxUnitOption first = taxUnit("CN_UNIT_1", "中国单元一", "AliasOne");
        TaxUnitOption second = taxUnit("CN_UNIT_2", "China Unit Two", "aliasTwo");
        TaxUnitCatalog taxUnitCatalog = mock(TaxUnitCatalog.class);
        when(taxUnitCatalog.enabledUnits()).thenReturn(List.of(first, second));
        CreateTaskReferenceResolver resolver = taxUnitResolver(taxUnitCatalog);

        assertThat(taxUnitList(resolver, "aliasone", "candidates")).isEmpty();
        assertThat(taxUnitList(resolver, "Alias", "candidates")).containsExactly(first);
        assertThat(taxUnitList(resolver, "cn_unit_1", "exact")).isEmpty();
        assertThat(taxUnitList(resolver, "cn_unit_1", "candidates")).containsExactly(first);
        assertThat(taxUnitList(resolver, "china unit", "candidates")).containsExactly(second);
        assertThat(taxUnitList(resolver, "UNIT_", "candidates")).containsExactly(first, second);
        assertThat(taxUnitReason(resolver, "UNIT_")).isEqualTo("AMBIGUOUS");
    }

    @Test
    void taxUnitExactFuzzyAmbiguousOrderAndDedupStayUnchanged() throws Exception {
        TaxUnitCatalog taxUnitCatalog = mock(TaxUnitCatalog.class);
        when(taxUnitCatalog.enabledUnits()).thenReturn(List.of(
                taxUnit("CN_UNIT_1", "中国单元一", "别名一"),
                taxUnit("CN_UNIT_2", "中国单元二", "别名二")));
        CreateTaskReferenceResolver resolver = taxUnitResolver(taxUnitCatalog);

        CreateTaskReferenceResolver.Resolution exact = resolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["别名一","中国单元二","别名一"]}
                ]}}
                """);
        assertThat(exact.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(exact.canonicalArguments()).path("conditions").path("fields").get(0).path("value"))
                .containsExactly(json("CN_UNIT_1"), json("CN_UNIT_2"));
        assertThat(taxUnitList(resolver, "别名一", "exact")).extracting(TaxUnitOption::taxCalcCommunityCode)
                .containsExactly("CN_UNIT_1");
        assertThat(taxUnitList(resolver, "中国", "candidates")).extracting(TaxUnitOption::taxCalcCommunityCode)
                .containsExactly("CN_UNIT_1", "CN_UNIT_2");
        assertThat(taxUnitReason(resolver, "中国")).isEqualTo("AMBIGUOUS");
        assertThat(taxUnitList(resolver, "单元二", "candidates")).extracting(TaxUnitOption::taxCalcCommunityCode)
                .containsExactly("CN_UNIT_2");
        assertThat(taxUnitReason(resolver, "单元二")).isEqualTo("NOT_FOUND");
    }

    @Test
    void missingDefCodesIsTreatedAsEmptyWithoutBlockingCreation() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency()));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"conditions\":{}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("defCodes")).isEmpty();
    }

    @Test
    void unknownDefinitionReferenceIsDroppedWithoutBlockingCreation() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency()));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"不存在\"],\"conditions\":{}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("defCodes")).isEmpty();
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void zeroMatchFieldIsDroppedWithoutBlockingCreation() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":[{\"fieldCode\":\"缺失\",\"operator\":\"EQ\",\"value\":\"x\"}]}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("conditions").path("fields")).isEmpty();
    }

    @Test
    void multipleMatchesHaveAmbiguousReason() {
        SlotDefinition sharedOne = new SlotDefinition("ONE", "共享", List.of(
                new SlotField("code", "代码", true, List.of())));
        SlotDefinition sharedTwo = new SlotDefinition("TWO", "共享", List.of(
                new SlotField("code", "代码", true, List.of())));
        SlotDefinition fields = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("first", "重复", true, List.of()),
                new SlotField("second", "重复", true, List.of())));
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(sharedOne, sharedTwo, fields));

        CreateTaskReferenceResolver.Resolution ambiguous = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"共享\"],\"conditions\":{}}");
        assertThat(ambiguous.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(ambiguous.canonicalArguments()).path("defCodes")).isEmpty();
        assertThat(ambiguous.resolutionAudits())
                .anySatisfy(audit -> assertThat(audit.reason()).isEqualTo("AMBIGUOUS"));
        CreateTaskReferenceResolver.Resolution fieldResolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":[{\"fieldCode\":\"重复\",\"operator\":\"EQ\",\"value\":\"x\"}]}}");
        assertThat(fieldResolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(fieldResolution.canonicalArguments()).path("conditions").path("fields")).isEmpty();
    }

    @Test
    void unknownAmbiguousAndCompositeReferencesAreDroppedWithoutBlockingCreation() {
        SlotDefinition sharedOne = new SlotDefinition("ONE", "共享", List.of(
                new SlotField("code", "代码", true, List.of())));
        SlotDefinition sharedTwo = new SlotDefinition("TWO", "共享", List.of(
                new SlotField("code", "代码", true, List.of())));
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(sharedOne, sharedTwo, currency()));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"不存在\",\"共享\",\"cny货币字典\"],\"conditions\":{}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(resolution.failureCode()).isNull();
        assertThat(read(resolution.canonicalArguments()).path("defCodes")).isEmpty();
        assertThat(resolution.resolutionAudits())
                .anySatisfy(audit -> assertThat(audit.reason()).isEqualTo("AMBIGUOUS"))
                .anySatisfy(audit -> assertThat(audit.reason()).isEqualTo("DROPPED_NOT_FOUND"));
    }

    @Test
    void blankAndNullReferencesAreDroppedAsUnspecified() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));
        String blank = "{\"type\":\"EXPORT\",\"defCodes\":[\"  \"],\"conditions\":{}}";
        String nullRef = "{\"type\":\"EXPORT\",\"defCodes\":[null],\"conditions\":{}}";

        CreateTaskReferenceResolver.Resolution blankResult = resolver.resolve(blank);
        assertThat(blankResult.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(blankResult.canonicalArguments()).path("defCodes")).isEmpty();

        CreateTaskReferenceResolver.Resolution nullResult = resolver.resolve(nullRef);
        assertThat(nullResult.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(nullResult.canonicalArguments()).path("defCodes")).isEmpty();
    }

    @Test
    void explicitNullFieldDefaultsToCommonTaxUnit() {
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(
                () -> List.of(new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                        List.of(new SlotField("taxCalcCommunityCode", "计税单元", false, List.of())))));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],"
                        + "\"conditions\":{\"fields\":[{\"fieldCode\":null,\"operator\":\"IN\",\"value\":[\"0021\"]}]}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo(TaxUnitCatalog.COMMON_FIELD_CODE);
        assertThat(field.path("value")).containsExactly(json("0021"));
    }

    @Test
    void canonicalizesUniquePrimaryKeyFromBoundedCaseCandidates() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        when(definitions.findByCode("CURRENCY")).thenReturn(definition(ConfigLevel.GLOBAL));
        when(rows.findRow("CURRENCY", "GLOBAL", null, "cNy")).thenReturn(Optional.empty());
        when(rows.findRow("CURRENCY", "GLOBAL", null, "CNY"))
                .thenReturn(Optional.of(row(ConfigLevel.GLOBAL, null, "CNY")));
        when(rows.findRow("CURRENCY", "GLOBAL", null, "cny")).thenReturn(Optional.empty());

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[{"fieldCode":"code","operator":"EQ","value":"cNy"}]}}
                """);

        assertThat(result.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(result.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo("code");
        assertThat(field.path("value").asText()).isEqualTo("CNY");
        verify(rows).findRow("CURRENCY", "GLOBAL", null, "cNy");
        verify(rows).findRow("CURRENCY", "GLOBAL", null, "CNY");
        verify(rows).findRow("CURRENCY", "GLOBAL", null, "cny");
        verifyNoMoreInteractions(rows);
    }

    @Test
    void zeroPrimaryKeyRowsPreserveOriginalValue() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        when(definitions.findByCode("CURRENCY")).thenReturn(definition(ConfigLevel.GLOBAL));
        when(rows.findRow("CURRENCY", "GLOBAL", null, "cny")).thenReturn(Optional.empty());
        when(rows.findRow("CURRENCY", "GLOBAL", null, "CNY")).thenReturn(Optional.empty());
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verify(rows).findRow("CURRENCY", "GLOBAL", null, "cny");
        verify(rows).findRow("CURRENCY", "GLOBAL", null, "CNY");
        verifyNoMoreInteractions(rows);
    }

    @Test
    void multiplePrimaryKeyRowsPreserveOriginalValueWithoutChoosingCase() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        when(definitions.findByCode("CURRENCY")).thenReturn(definition(ConfigLevel.GLOBAL));
        when(rows.findRow("CURRENCY", "GLOBAL", null, "cNy")).thenReturn(Optional.empty());
        when(rows.findRow("CURRENCY", "GLOBAL", null, "CNY"))
                .thenReturn(Optional.of(row(ConfigLevel.GLOBAL, null, "CNY")));
        when(rows.findRow("CURRENCY", "GLOBAL", null, "cny"))
                .thenReturn(Optional.of(row(ConfigLevel.GLOBAL, null, "cny")));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cNy\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
    }

    @Test
    void compositePrimaryKeyPreservesOriginalValueWithoutQueries() {
        SlotDefinition composite = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of()),
                new SlotField("region", "地区", true, List.of())));
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(composite, definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void numericPrimaryKeyPreservesOriginalValueWithoutQueries() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":1}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void primaryKeyWithMissingRepositoriesPreservesOriginalValue() {
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = resolver(() -> List.of(currency())).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
    }

    @Test
    void nullConditionFieldsProduceADiscardedStructureWithoutNpe() throws Exception {
        ObjectNode root = this.mapper.createObjectNode();
        Method method = CreateTaskReferenceResolver.class.getDeclaredMethod("discardInvalidFields",
                ObjectNode.class, List.class);
        method.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<CreateTaskReferenceResolver.DiscardedCondition> discarded =
                (List<CreateTaskReferenceResolver.DiscardedCondition>) method.invoke(
                        new CreateTaskReferenceResolver(() -> List.of()), root, List.of());

        assertThat(discarded).hasSize(1);
        assertThat(discarded.getFirst().originalCondition()).isEqualTo("null");
    }

    @Test
    void nonGlobalPrimaryKeyWithoutScopePreservesOriginalValue() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        when(definitions.findByCode("CURRENCY")).thenReturn(definition(ConfigLevel.COUNTRY));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verify(definitions).findByCode("CURRENCY");
        verifyNoInteractions(rows);
    }

    @Test
    void nonGlobalPrimaryKeyRejectsRemovedScopeKey() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"scopeKeys":["R1"],"fields":[{"fieldCode":"code","operator":"EQ","value":"cny"}]}}
                """);

        assertThat(result.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(result.canonicalArguments()).path("conditions").isEmpty()).isTrue();
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void nonEqPrimaryKeyPreservesOriginalValueWithoutQueries() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"NE\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void nonEnumInArrayPreservesOriginalValuesWithoutQueries() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"IN\",\"value\":[\"cny\",\"Usd\"]}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void explicitNullPrimaryKeyValuePreservesOriginalWithoutQueries() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":null}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void booleanPrimaryKeyPreservesOriginalValueWithoutQueries() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":true}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void multipleNonGlobalScopesAreRejectedWithoutRowQueries() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"scopeKeys\":[\"R1\",\"R2\"],\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertThat(result.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(result.canonicalArguments()).path("conditions").isEmpty()).isTrue();
        verifyNoInteractions(definitions, rows);
    }

    @Test
    void exactOriginalPrimaryKeyRowSkipsCaseCandidates() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        when(definitions.findByCode("CURRENCY")).thenReturn(definition(ConfigLevel.GLOBAL));
        when(rows.findRow("CURRENCY", "GLOBAL", null, "cny"))
                .thenReturn(Optional.of(row(ConfigLevel.GLOBAL, null, "cny")));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
        verify(rows).findRow("CURRENCY", "GLOBAL", null, "cny");
        verifyNoMoreInteractions(rows);
    }

    @Test
    void explicitKeyFieldStillResolvesWithoutVerificationDependencies() {
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = resolver(() -> List.of(currency())).resolve(arguments);

        assertThat(result.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(result.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo("code");
        assertThat(field.path("value").asText()).isEqualTo("cny");
    }

    @Test
    void primaryKeyRepositoryExceptionFailsClosed() {
        DefinitionService definitions = mock(DefinitionService.class);
        ConfigDataRowRepository rows = mock(ConfigDataRowRepository.class);
        when(definitions.findByCode("CURRENCY")).thenReturn(definition(ConfigLevel.GLOBAL));
        when(rows.findRow("CURRENCY", "GLOBAL", null, "cny")).thenThrow(new IllegalStateException("row store unavailable"));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = verifiedResolver(currency(), definitions, rows).resolve(arguments);

        assertFailedUnchanged(result, arguments);
        verify(rows).findRow("CURRENCY", "GLOBAL", null, "cny");
        verifyNoMoreInteractions(rows);
    }

    @Test
    void missingRowVerificationDependenciesPreserveOriginalValue() {
        SlotDefinition definition = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of())));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"cny\"}]}}";

        CreateTaskReferenceResolver.Resolution result = resolver(() -> List.of(definition)).resolve(arguments);

        assertResolvedUnchanged(result, arguments);
    }

    @Test
    void catalogFailureStaysFailed() {
        String original = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}";

        CreateTaskReferenceResolver.Resolution failed = resolver(() -> {
            throw new IllegalStateException("catalog unavailable");
        }).resolve(original);

        assertThat(failed.status()).isEqualTo(Status.FAILED);
        assertThat(failed.failureCode()).isEqualTo("CREATE_TASK_REFERENCE_RESOLUTION_FAILED");
        assertThat(failed.canonicalArguments()).isEqualTo(original);
    }

    @Test
    void preservesMultiConfigEmptyConditionsAndRejectsScopeKeys() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD"),
                new SlotDefinition("FX_RATE", "汇率", List.of())));
        String multi = "{\"type\":\"EXPORT\",\"defCodes\":[\"货币字典\",\"fx_rate\"],\"conditions\":{}}";

        CreateTaskReferenceResolver.Resolution resolvedMulti = resolver.resolve(multi);
        assertThat(resolvedMulti.status()).isEqualTo(Status.RESOLVED);
        JsonNode multiJson = read(resolvedMulti.canonicalArguments());
        assertThat(multiJson.path("defCodes")).containsExactly(json("CURRENCY"), json("FX_RATE"));
        assertThat(multiJson.path("conditions").isObject()).isTrue();
        assertThat(multiJson.path("conditions").isEmpty()).isTrue();

        String scoped = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"scopeKeys\":[\" REGION_A \"],\"fields\":[]}}";
        CreateTaskReferenceResolver.Resolution resolvedScoped = resolver.resolve(scoped);
        assertThat(resolvedScoped.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolvedScoped.canonicalArguments()).path("conditions").isEmpty()).isTrue();
    }

    @Test
    void ownerlessFieldsAreDroppedWithoutBlockingCreation() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));
        String withoutDefinition = "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":{\"fields\":[{\"fieldCode\":\"货币代码\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(withoutDefinition);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("conditions").path("fields")).isEmpty();
    }

    @Test
    void mixedPublicTaxUnitAndOwnerlessFieldsKeepPublicConditionWithoutDefinitions() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]},"
                + "{\"fieldCode\":\"货币代码\",\"operator\":\"EQ\",\"value\":\"CNY\"},"
                + "{\"defCode\":\"CURRENCY\",\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(arguments);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolution.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo(TaxUnitCatalog.COMMON_FIELD_CODE);
        assertThat(fields.get(0).path("operator").asText()).isEqualTo("IN");
        assertThat(fields.get(0).path("value")).containsExactly(json("0021"));
        assertThat(resolution.discardedConditions()).hasSize(2)
                .allSatisfy(discarded -> {
                    assertThat(discarded.kind()).isEqualTo("FIELD");
                    assertThat(discarded.reason()).isEqualTo("NO_UNIQUE_OWNER");
                });
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void explicitNullDefCodeOnPublicConditionKeepsOtherConditionsForSingleDefinition() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD")));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
                + "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"],\"defCode\":null},"
                + "{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(arguments);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolution.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(2);
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo(TaxUnitCatalog.COMMON_FIELD_CODE);
        assertThat(fields.get(0).path("operator").asText()).isEqualTo("IN");
        assertThat(fields.get(0).path("value")).containsExactly(json("0021"));
        assertThat(fields.get(1).path("fieldCode").asText()).isEqualTo("code");
        assertThat(fields.get(1).path("value").asText()).isEqualTo("CNY");
        assertThat(resolution.discardedConditions()).isEmpty();
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void explicitNullDefCodeOnSharedTaxUnitIsRetainedAcrossDefinitions() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD"),
                new SlotDefinition("FX_RATE", "汇率", List.of())));
        String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\",\"FX_RATE\"],"
                + "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\","
                + "\"value\":[\"0021\"],\"defCode\":null}]}}";

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(arguments);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode canonical = read(resolution.canonicalArguments());
        assertThat(canonical.path("defCodes")).containsExactly(json("CURRENCY"), json("FX_RATE"));
        JsonNode fields = canonical.path("conditions").path("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo(TaxUnitCatalog.COMMON_FIELD_CODE);
        assertThat(fields.get(0).path("operator").asText()).isEqualTo("IN");
        assertThat(fields.get(0).path("value")).containsExactly(json("0021"));
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void ownerlessFieldsAcrossMultipleDefinitionsAreDroppedWithoutBlockingCreation() {
        CreateTaskReferenceResolver resolver = resolver(() -> List.of(currency("CNY", "USD"),
                new SlotDefinition("FX_RATE", "汇率", List.of())));
        String multipleDefinitions = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\",\"FX_RATE\"],\"conditions\":{\"fields\":[{\"fieldCode\":\"货币代码\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}";

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(multipleDefinitions);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(resolution.canonicalArguments()).path("conditions").path("fields")).isEmpty();
    }

    @Test
    void nonObjectConditionsAreDroppedWithoutBlockingCreation() {
        CreateTaskReferenceResolver resolver = resolver(List::of);
        String array = "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":[]}";
        String scalar = "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":\"invalid\"}";

        for (String arguments : List.of(array, scalar)) {
            CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(arguments);
            assertThat(resolution.status()).as(arguments).isEqualTo(Status.RESOLVED);
            assertThat(read(resolution.canonicalArguments()).path("conditions"))
                    .isEqualTo(read("{}"));
            }
    }

    @Test
    void missingAndNullDefCodesResolveAsUnspecified() {
        CreateTaskReferenceResolver resolver = resolver(List::of);
        String missing = "{\"type\":\"EXPORT\",\"conditions\":{}}";
        String explicitNull = "{\"type\":\"EXPORT\",\"defCodes\":null,\"conditions\":{}}";
        String explicitEmpty = "{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":{}}";

        for (String arguments : List.of(missing, explicitNull, explicitEmpty)) {
            CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(arguments);
            assertThat(resolution.status()).as(arguments).isEqualTo(Status.RESOLVED);
            assertThat(read(resolution.canonicalArguments()).path("defCodes")).isEmpty();
            }
    }

    @Test
    void createTaskRequiresDefCodesArrayInToolContract() throws NoSuchMethodException {
        var method = AiTools.class.getDeclaredMethod("createTask", String.class, String.class, String[].class,
                AiTools.CreateTaskFieldQueryCondition.class, Boolean.class, Boolean.class, ToolContext.class);
        ToolParam defCodes = method.getParameters()[2].getAnnotation(ToolParam.class);
        Tool tool = method.getAnnotation(Tool.class);

        assertThat(defCodes.required()).isTrue();
        assertThat(defCodes.description()).contains("必传").doesNotContain("可选");
        assertThat(tool.description()).contains("必传 defCodes 数组").doesNotContain("可选 defCodes");
    }

    @Test
    void unspecifiedFieldDefaultsToCommonTaxUnit() {
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(
                () -> List.of(new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                        List.of(new SlotField("taxCalcCommunityCode", "计税单元", false, List.of())))));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],"
                        + "\"conditions\":{\"fields\":[{\"operator\":\"IN\",\"value\":[\"0021\"]}]}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo(TaxUnitCatalog.COMMON_FIELD_CODE);
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(json("0021"));
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void specifiedDefinitionMatchesOnlyFixedSchemaFields() {
        SlotDefinition currency = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of()),
                new SlotField("note", "备注", false, List.of())));
        CreateTaskReferenceResolver resolver = fixedSchemaResolver(currency, List.of("code"));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
                        + "{\"defCode\":\"CURRENCY\",\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode field = read(resolution.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("defCode").asText()).isEqualTo("CURRENCY");
        assertThat(field.path("fieldCode").asText()).isEqualTo("code");
        assertThat(field.path("value").asText()).isEqualTo("CNY");
        assertThat(resolution.discardedConditions()).isEmpty();
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void fieldsOutsideTheFixedSchemaAreDropped() {
        SlotDefinition currency = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of()),
                new SlotField("note", "备注", false, List.of())));
        CreateTaskReferenceResolver resolver = fixedSchemaResolver(currency, List.of("code"));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
                        + "{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"},"
                        + "{\"fieldCode\":\"note\",\"operator\":\"EQ\",\"value\":\"x\"}]}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolution.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo("code");
        assertThat(resolution.discardedConditions())
                .anySatisfy(discarded -> {
                    assertThat(discarded.kind()).isEqualTo("EXPORT_FILTER");
                    assertThat(discarded.reason()).isEqualTo("NOT_IN_FIXED_SCHEMA");
                });
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void unparseableConditionsBecomeEmptyWithoutBlocking() {
        CreateTaskReferenceResolver resolver = fixedSchemaResolver(currency("CNY"), List.of("code"));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                        + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\","
                        + "\"value\":{\"a\":1}}]}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode conditions = read(resolution.canonicalArguments()).path("conditions");
        assertThat(conditions.isObject()).isTrue();
        assertThat(conditions.isEmpty()).isTrue();
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void unrecognizedConditionsNeverProduceTheCreateEntryClarificationCode() {
        CreateTaskReferenceResolver resolver = fixedSchemaResolver(currency("CNY"), List.of("code"));

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve(
                "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
                        + "\"conditions\":{\"fields\":[{\"fieldCode\":\"missing\",\"operator\":\"EQ\","
                        + "\"value\":\"x\"}]}}");

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        assertThat(resolution.failureCode()).isNull();
    }

    @Test
    void hasDroppedConditionsTracksDiscardedConditionsAcrossResolverPaths() {
        CreateTaskReferenceResolver currencyResolver = resolver(() -> List.of(currency("CNY", "USD")));

        CreateTaskReferenceResolver.Resolution valid = currencyResolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[{"fieldCode":"code","operator":"EQ","value":"CNY"}]}}
                """);
        assertThat(valid.status()).isEqualTo(Status.RESOLVED);
        assertThat(valid.discardedConditions()).isEmpty();
        assertThat(valid.hasDroppedConditions()).isFalse();

        CreateTaskReferenceResolver.Resolution invalidStructure = currencyResolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":[]}
                """);
        assertThat(invalidStructure.status()).isEqualTo(Status.RESOLVED);
        assertThat(invalidStructure.discardedConditions())
                .extracting(discarded -> discarded.reason())
                .containsExactly("INVALID_STRUCTURE");
        assertThat(invalidStructure.hasDroppedConditions()).isTrue();

        CreateTaskReferenceResolver.Resolution nullFields = currencyResolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":null}}
                """);
        assertThat(nullFields.discardedConditions()).isEmpty();
        assertThat(nullFields.hasDroppedConditions()).isFalse();

        CreateTaskReferenceResolver.Resolution emptyFields = currencyResolver.resolve("""
                {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[]}}
                """);
        assertThat(emptyFields.discardedConditions()).isEmpty();
        assertThat(emptyFields.hasDroppedConditions()).isFalse();

        SlotDefinition currency = new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of()),
                new SlotField("note", "备注", false, List.of())));
        CreateTaskReferenceResolver.Resolution outsideFixedSchema =
                fixedSchemaResolver(currency, List.of("code")).resolve("""
                        {"type":"EXPORT","defCodes":["CURRENCY"],"conditions":{"fields":[
                        {"fieldCode":"code","operator":"EQ","value":"CNY"},
                        {"fieldCode":"note","operator":"EQ","value":"x"}]}}
                        """);
        assertThat(outsideFixedSchema.status()).isEqualTo(Status.RESOLVED);
        assertThat(outsideFixedSchema.discardedConditions())
                .anySatisfy(discarded -> {
                    assertThat(discarded.kind()).isEqualTo("EXPORT_FILTER");
                    assertThat(discarded.reason()).isEqualTo("NOT_IN_FIXED_SCHEMA");
                });
        assertThat(outsideFixedSchema.hasDroppedConditions()).isTrue();
    }

    @Test
    void hasDroppedConditionsIgnoresNormalizationAndInferenceOnlyAudits() {
        CreateTaskReferenceResolver taxResolver = new CreateTaskReferenceResolver(
                () -> List.of(new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                        List.of(new SlotField("taxCalcCommunityCode", "计税单元", false, List.of())))));

        CreateTaskReferenceResolver.Resolution normalized = taxResolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[{"operator":"EQ","value":"0021"}]}}
                """);
        assertThat(normalized.status()).isEqualTo(Status.RESOLVED);
        assertThat(normalized.discardedConditions()).isEmpty();
        assertThat(normalized.hasDroppedConditions()).isFalse();
        JsonNode field = read(normalized.canonicalArguments()).path("conditions").path("fields").get(0);
        assertThat(field.path("fieldCode").asText()).isEqualTo(TaxUnitCatalog.COMMON_FIELD_CODE);
        assertThat(field.path("operator").asText()).isEqualTo("IN");
        assertThat(field.path("value")).containsExactly(json("0021"));

        CreateTaskReferenceResolver.Resolution deduped = taxResolver.resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[{"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021","0021"]}]}}
                """);
        assertThat(deduped.status()).isEqualTo(Status.RESOLVED);
        assertThat(read(deduped.canonicalArguments()).path("conditions").path("fields").get(0).path("value"))
                .containsExactly(json("0021"));
        assertThat(deduped.discardedConditions()).isEmpty();
        assertThat(deduped.hasDroppedConditions()).isFalse();

        CreateTaskReferenceResolver.Resolution inferred = taxResolver.resolve("""
                {"type":"EXPORT","defCodes":["0021"],"conditions":{}}
                """);
        assertThat(inferred.status()).isEqualTo(Status.RESOLVED);
        assertThat(inferred.resolutionAudits()).isNotEmpty();
        assertThat(inferred.discardedConditions()).isEmpty();
        assertThat(inferred.hasDroppedConditions()).isFalse();
    }

    @Test
    void deduplicatesFullyEquivalentCanonicalEntriesKeepingFirstOccurrence() {
        CreateTaskReferenceResolver.Resolution resolution = taxUnitResolver(new TaxUnitCatalog()).resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[
                  {"operator":"IN","value":["0021","0021","0031"]},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021","0031"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolution.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("fieldCode").asText()).isEqualTo(TaxUnitCatalog.COMMON_FIELD_CODE);
        assertThat(fields.get(0).path("operator").asText()).isEqualTo("IN");
        assertThat(fields.get(0).path("value")).containsExactly(json("0021"), json("0031"));
        assertThat(resolution.discardedConditions()).isEmpty();
        assertThat(resolution.hasDroppedConditions()).isFalse();
        assertThat(resolution.originalConditions()).isNull();
    }

    @Test
    void deduplicatesOnlyEquivalentCanonicalEntriesAndKeepsDistinctEntriesInOrder() {
        SlotDefinition first = new SlotDefinition("A", "配置A", List.of(
                new SlotField("taxCalcCommunityCode", "计税单元A", false, List.of()),
                new SlotField("code", "编码", false, List.of())));
        SlotDefinition second = new SlotDefinition("B", "配置B", List.of(
                new SlotField("taxCalcCommunityCode", "计税单元B", false, List.of()),
                new SlotField("code", "编码", false, List.of())));
        CreateTaskReferenceResolver resolver = new CreateTaskReferenceResolver(() -> List.of(first, second),
                null, null, new TaxUnitCatalog());

        CreateTaskReferenceResolver.Resolution resolution = resolver.resolve("""
                {"type":"EXPORT","defCodes":["A","B"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"EQ","value":"0021"},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0031"]},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021"]},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021","0031"]},
                  {"defCode":"A","fieldCode":"code","operator":"EQ","value":"CNY"},
                  {"defCode":"A","fieldCode":"code","operator":"CONTAINS","value":"CNY"},
                  {"defCode":"A","fieldCode":"code","operator":"EQ","value":"CNY"},
                  {"defCode":"B","fieldCode":"code","operator":"EQ","value":"CNY"}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolution.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(6);
        assertThat(fields.get(0).path("value")).containsExactly(json("0021"));
        assertThat(fields.get(1).path("value")).containsExactly(json("0031"));
        assertThat(fields.get(2).path("value")).containsExactly(json("0021"), json("0031"));
        assertThat(fields.get(3).path("defCode").asText()).isEqualTo("A");
        assertThat(fields.get(3).path("fieldCode").asText()).isEqualTo("code");
        assertThat(fields.get(3).path("operator").asText()).isEqualTo("EQ");
        assertThat(fields.get(3).path("value").asText()).isEqualTo("CNY");
        assertThat(fields.get(4).path("defCode").asText()).isEqualTo("A");
        assertThat(fields.get(4).path("operator").asText()).isEqualTo("CONTAINS");
        assertThat(fields.get(4).path("value").asText()).isEqualTo("CNY");
        assertThat(fields.get(5).path("defCode").asText()).isEqualTo("B");
        assertThat(fields.get(5).path("fieldCode").asText()).isEqualTo("code");
        assertThat(fields.get(5).path("operator").asText()).isEqualTo("EQ");
        assertThat(fields.get(5).path("value").asText()).isEqualTo("CNY");
        assertThat(resolution.discardedConditions()).isEmpty();
        assertThat(resolution.hasDroppedConditions()).isFalse();
        assertThat(resolution.originalConditions()).isNull();
    }

    @Test
    void deduplicationPreservesOriginalAuditAndDiscardedFieldIndexes() {
        CreateTaskReferenceResolver.Resolution resolution = taxUnitResolver(new TaxUnitCatalog()).resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021","8848"]},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["0021","8848"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode fields = read(resolution.canonicalArguments()).path("conditions").path("fields");
        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).path("value")).containsExactly(json("0021"));
        assertThat(resolution.originalConditions()).contains("8848");
        assertThat(resolution.originalConditions().split("8848", -1)).hasSize(3);
        assertThat(resolution.discardedConditions()).hasSize(2);
        assertThat(resolution.discardedConditions())
                .extracting(CreateTaskReferenceResolver.DiscardedCondition::fieldIndex)
                .containsExactly(0, 1);
        assertThat(resolution.discardedConditions())
                .extracting(CreateTaskReferenceResolver.DiscardedCondition::kind)
                .containsOnly("TAX_UNIT_VALUE");
        assertThat(resolution.discardedConditions())
                .extracting(CreateTaskReferenceResolver.DiscardedCondition::reason)
                .containsOnly("NOT_FOUND");
        assertThat(resolution.hasDroppedConditions()).isTrue();
    }

    @Test
    void allInvalidDuplicateEntriesStillClearConditionsAndKeepEveryAuditEntry() {
        CreateTaskReferenceResolver.Resolution resolution = taxUnitResolver(new TaxUnitCatalog()).resolve("""
                {"type":"EXPORT","defCodes":["MERP_HTAX_SS_140"],"conditions":{"fields":[
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["8848","9999"]},
                  {"fieldCode":"taxCalcCommunityCode","operator":"IN","value":["8848","9999"]}
                ]}}
                """);

        assertThat(resolution.status()).isEqualTo(Status.RESOLVED);
        JsonNode conditions = read(resolution.canonicalArguments()).path("conditions");
        assertThat(conditions.isObject()).isTrue();
        assertThat(conditions.isEmpty()).isTrue();
        assertThat(resolution.originalConditions()).contains("8848", "9999");
        assertThat(resolution.originalConditions().split("8848", -1)).hasSize(3);
        assertThat(resolution.discardedConditions()).hasSize(2);
        assertThat(resolution.discardedConditions())
                .extracting(CreateTaskReferenceResolver.DiscardedCondition::fieldIndex)
                .containsExactly(0, 1);
        assertThat(resolution.discardedConditions())
                .extracting(CreateTaskReferenceResolver.DiscardedCondition::kind)
                .containsOnly("TAX_UNIT_VALUE");
        assertThat(resolution.discardedConditions())
                .extracting(CreateTaskReferenceResolver.DiscardedCondition::reason)
                .containsOnly("NOT_FOUND");
        assertThat(resolution.hasDroppedConditions()).isTrue();
    }

    private CreateTaskReferenceResolver fixedSchemaResolver(SlotDefinition definition, List<String> fixedKeys) {
        ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
        when(schemas.schemaFor(any(), eq(definition.code()))).thenReturn(fixedKeys.stream()
                .map(key -> new ExportFilterDefinition(key, key, ExportFilterControl.EXACT_TEXT, null, false))
                .toList());
        ExportFilterConditionValidator validator = new ExportFilterConditionValidator(schemas,
                mock(ExportFilterOptionService.class));
        return new CreateTaskReferenceResolver(() -> List.of(definition), null, null, new TaxUnitCatalog(), validator);
    }

    private CreateTaskReferenceResolver resolver(DefinitionCatalog catalog) {
        return new CreateTaskReferenceResolver(catalog);
    }

    private CreateTaskReferenceResolver taxUnitResolver(TaxUnitCatalog taxUnitCatalog) {
        return new CreateTaskReferenceResolver(
                () -> List.of(new SlotDefinition("MERP_HTAX_SS_140", "税则配置",
                        List.of(new SlotField("taxCalcCommunityCode", "计税单元", false, List.of())))),
                null, null, taxUnitCatalog);
    }

    private static TaxUnitOption taxUnit(String code, String name, String alias) {
        return new TaxUnitOption(code, name, alias, "CN", "Y", "2026-01-01", null);
    }

    private List<TaxUnitOption> fuzzyCandidates(TaxUnitOption option, String reference) throws Exception {
        TaxUnitCatalog taxUnitCatalog = mock(TaxUnitCatalog.class);
        when(taxUnitCatalog.enabledUnits()).thenReturn(List.of(option));
        return taxUnitList(taxUnitResolver(taxUnitCatalog), reference, "candidates");
    }

    @SuppressWarnings("unchecked")
    private static List<TaxUnitOption> taxUnitList(CreateTaskReferenceResolver resolver, String reference,
                                                  String accessor) throws Exception {
        Object match = invokeTaxUnitMatch(resolver, reference);
        Method method = match.getClass().getDeclaredMethod(accessor);
        method.setAccessible(true);
        return (List<TaxUnitOption>) method.invoke(match);
    }

    private static String taxUnitReason(CreateTaskReferenceResolver resolver, String reference) throws Exception {
        Object match = invokeTaxUnitMatch(resolver, reference);
        Method method = match.getClass().getDeclaredMethod("reason");
        method.setAccessible(true);
        return String.valueOf(method.invoke(match));
    }

    private static Object invokeTaxUnitMatch(CreateTaskReferenceResolver resolver, String reference)
            throws Exception {
        Method method = CreateTaskReferenceResolver.class.getDeclaredMethod("taxUnitMatch", String.class);
        method.setAccessible(true);
        return method.invoke(resolver, reference);
    }

    private CreateTaskReferenceResolver verifiedResolver(SlotDefinition definition, DefinitionService definitions,
            ConfigDataRowRepository rows) {
        return new CreateTaskReferenceResolver(() -> List.of(definition), definitions, rows);
    }

    private void assertResolvedUnchanged(CreateTaskReferenceResolver.Resolution result, String arguments) {
        assertThat(result.status()).isEqualTo(Status.RESOLVED);
        assertThat(result.failureCode()).isNull();
        assertThat(result.canonicalArguments()).isEqualTo(arguments);
    }

    private void assertFailedUnchanged(CreateTaskReferenceResolver.Resolution result, String arguments) {
        assertThat(result.status()).isEqualTo(Status.FAILED);
        assertThat(result.failureCode()).isEqualTo(CreateTaskReferenceResolver.FAILED_CODE);
        assertThat(result.canonicalArguments()).isEqualTo(arguments);
    }

    private static ConfigDefinition definition(ConfigLevel level) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("CURRENCY");
        definition.setName("货币字典");
        definition.setLevel(level);
        return definition;
    }

    private static ConfigDataRow row(ConfigLevel level, String scopeKey, String rowKey) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode("CURRENCY");
        row.setScopeType(level.name());
        row.setScopeKey(scopeKey);
        row.setRowKey(rowKey);
        row.setDataJson("{\"code\":\"" + rowKey + "\"}");
        return row;
    }

    private static SlotDefinition currency(String... options) {
        return new SlotDefinition("CURRENCY", "货币字典", List.of(
                new SlotField("code", "货币代码", true, List.of(options))));
    }

    private JsonNode read(String json) {
        try {
            return this.mapper.readTree(json);
        }
        catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private JsonNode json(String value) {
        return this.mapper.getNodeFactory().textNode(value);
    }
}
