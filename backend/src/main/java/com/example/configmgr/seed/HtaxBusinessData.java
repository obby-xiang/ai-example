package com.example.configmgr.seed;

import com.example.configmgr.ai.config.AiJsonUtils;

import com.example.configmgr.data.entity.ConfigDataRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class HtaxBusinessData {

    private static final ObjectMapper MAPPER = AiJsonUtils.OBJECT_MAPPER;

    private HtaxBusinessData() {
    }

    static List<ConfigDataRow> rows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        rows.addAll(factorRows());
        rows.addAll(taxUnitRows());
        rows.addAll(regimeRows());
        rows.addAll(categoryRows());
        rows.addAll(natureRows());
        rows.addAll(rateRows());
        rows.addAll(conditionRows());
        rows.addAll(ruleRows());
        return List.copyOf(rows);
    }

    private static List<ConfigDataRow> factorRows() {
        return List.of(row("MERP_HTAX_SS_020", "COUNTRY", "CN", "TRANSACTION_PARTY", Map.of(
                "taxDeterminationFactorTypeCode", "TRANSACTION_PARTY",
                "taxDeterminationFactorCode", "TRANSACTION_PARTY",
                "taxDeterminationFactorName", "示例交易方",
                "taxDeterminationFactorDescription", "脱敏虚构交易方计税要素",
                "territoryCode", "CN", "inputOrOutput", "Output")));
    }

    private static List<ConfigDataRow> taxUnitRows() {
        return List.of(
                taxUnit("0001", "0001", "CN", "CNY", "MU0001"),
                taxUnit("0002", "0002", "HK", "HKD", "MU0002"),
                taxUnit("0021", "0021", "CN", "CNY", "MU0021"));
    }

    private static ConfigDataRow taxUnit(String code, String suffix, String territory,
                                         String currency, String managementUnit) {
        return row("MERP_HTAX_SS_030", code, code, Map.of(
                "taxUnitCode", code, "taxUnitName", "Synthetic Tax Unit " + suffix,
                "taxUnitNameAlias", "示例计税单元" + suffix, "territoryCode", territory,
                "taxCurrencyCode", currency, "taxUnitEffectiveDate", "2026-01-01",
                "enableFlag", "Y", "unitCode", managementUnit, "unitCodeEffectiveDate", "2026-01-01"));
    }

    private static List<ConfigDataRow> regimeRows() {
        return List.of(
                row("MERP_HTAX_SS_040", "TR001", "0001", Map.of(
                        "taxRegimeCode", "TR001", "taxRegimeName", "示例税制TR001",
                        "taxSystemType", "ITX", "taxZoneClass", "Tax Zone", "enableFlag", "Y",
                        "taxUnitCode", "0001", "effectiveDate", "2026-01-01")),
                row("MERP_HTAX_SS_040", "TR002", "0001", Map.of(
                        "taxRegimeCode", "TR002", "taxRegimeName", "示例税制TR002",
                        "taxSystemType", "ITX", "taxZoneClass", "Tax Zone", "enableFlag", "N",
                        "taxUnitCode", "0001", "effectiveDate", "2026-01-01")),
                row("MERP_HTAX_SS_040", "TR003", "0002", Map.of(
                        "taxRegimeCode", "TR003", "taxRegimeName", "示例税制TR003",
                        "taxSystemType", "WHT", "taxZoneClass", "Tax Zone", "enableFlag", "Y",
                        "taxUnitCode", "0002", "effectiveDate", "2026-01-01")),
                row("MERP_HTAX_SS_040", "TR004", "0002", Map.of(
                        "taxRegimeCode", "TR004", "taxRegimeName", "示例税制TR004",
                        "taxSystemType", "ITX", "taxZoneClass", "Tax Zone", "enableFlag", "Y",
                        "taxUnitCode", "0002", "effectiveDate", "2026-01-01")),
                row("MERP_HTAX_SS_040", "TR005", "0021", Map.of(
                        "taxRegimeCode", "TR005", "taxRegimeName", "示例税制TR005",
                        "taxSystemType", "ITX", "taxZoneClass", "Tax Zone", "enableFlag", "Y",
                        "taxUnitCode", "0021", "effectiveDate", "2026-01-01")));
    }

    private static List<ConfigDataRow> categoryRows() {
        return List.of(
                category("TC001", "0001", "TR001", "VAT", "ITX", "Y"),
                category("TC002", "0001", "TR002", "VAT", "ITX", "N"),
                category("TC003", "0002", "TR003", "VAT", "WHT", "Y"),
                category("TC004", "0002", "TR004", "GST", "ITX", "Y"),
                category("TC005", "0021", "TR005", "Reverse Charge", "ITX", "Y"));
    }

    private static ConfigDataRow category(String code, String unit, String regime,
                                          String type, String system, String enabled) {
        return row("MERP_HTAX_SS_050", code, unit, Map.ofEntries(
                Map.entry("taxCategoryCode", code), Map.entry("taxCategoryName", "示例税种" + code),
                Map.entry("taxSystemType", system), Map.entry("taxUnitCode", unit),
                Map.entry("taxRegimeCode", regime), Map.entry("taxCategoryType", type),
                Map.entry("taxCategoryBelongingTaxZoneClass", "Tax Zone"), Map.entry("enableFlag", enabled),
                Map.entry("taxCurrencyCode", "CNY"), Map.entry("taxCurrencyPrecision", 2),
                Map.entry("taxExchangeRateType", "示例汇率"), Map.entry("roundingRuleLevel", "Line"),
                Map.entry("roundingRule", "Nearest"), Map.entry("compoundPrecedence", 1),
                Map.entry("exceptionFlag", "N"), Map.entry("offsetTaxFlag", "N"),
                Map.entry("recoverableFlag", "Y"), Map.entry("taxDeterminationDate", "Transaction Date"),
                Map.entry("taxGroupFlag", "N")));
    }

    private static List<ConfigDataRow> natureRows() {
        return List.of(
                nature("0001", "TR001", "TC001"),
                nature("0002", "TR004", "TC004"),
                nature("0021", "TR005", "TC005"));
    }

    private static ConfigDataRow nature(String unit, String regime, String category) {
        return row("MERP_HTAX_SS_060", "TN001", unit, Map.of(
                "taxNatureCode", "TN001", "taxNatureName", "示例税务属性" + unit,
                "taxSystemType", "ITX", "taxUnitCode", unit, "taxRegimeCode", regime,
                "taxCategoryCode", category, "defaultNatureFlag", "Y", "enableFlag", "Y"));
    }

    private static List<ConfigDataRow> rateRows() {
        return List.of(
                rate("TRC001", "0001", "TR001", "TC001", "Y", "0.06"),
                rate("TRC002", "0002", "TR004", "TC004", "N", "0"),
                rate("TRC003", "0021", "TR005", "TC005", "Y", "0.06"));
    }

    private static ConfigDataRow rate(String code, String unit, String regime, String category,
                                      String enabled, String rate) {
        return row("MERP_HTAX_SS_090", code, unit, Map.ofEntries(
                Map.entry("taxRateCode", code), Map.entry("taxRateCodeName", "示例税码" + code),
                Map.entry("taxSystemType", "ITX"), Map.entry("taxRegimeCode", regime),
                Map.entry("taxUnitCode", unit), Map.entry("taxCategoryCode", category),
                Map.entry("taxNatureCode", "TN001"), Map.entry("inputOrOutput", "Output"),
                Map.entry("taxPointBasis", "Invoice"), Map.entry("taxRateType", "Percentage"),
                Map.entry("inclusiveTaxFlag", "N"), Map.entry("taxLineConfigType", "Not Allow Adjust"),
                Map.entry("defaultTaxRateCodeFlag", "N"), Map.entry("taxRateCodeEnableFlag", enabled),
                Map.entry("useForTransactionFlag", "Y"), Map.entry("taxRate", new BigDecimal(rate)),
                Map.entry("taxRateEnableFlag", enabled), Map.entry("effectiveDate", "2026-01-01")));
    }

    private static List<ConfigDataRow> conditionRows() {
        return List.of(row("MERP_HTAX_SS_130", "GLOBAL", null, "TRCOND001", Map.ofEntries(
                Map.entry("taxRuleConditionCode", "TRCOND001"),
                Map.entry("taxRuleConditionName", "示例税则条件TRCOND001"),
                Map.entry("territoryCode", "CN"), Map.entry("enableFlag", "Y"),
                Map.entry("taxRuleConditionDescription", "脱敏虚构税则推导条件"),
                Map.entry("taxRuleFactorType", "交易方"), Map.entry("classQualifier", "CUSTOMER"),
                Map.entry("taxDeterminationFactorCode", "TRANSACTION_PARTY"),
                Map.entry("operator", "Equal To"), Map.entry("taxDeterminationFactorValue", "SYNTHETIC"))));
    }

    private static List<ConfigDataRow> ruleRows() {
        return List.of(
                rule("TRULE0001", "0001", "TR001", "TC001", "TRC001"),
                rule("TRULE0021", "0021", "TR005", "TC005", "TRC003"));
    }

    private static ConfigDataRow rule(String code, String unit, String regime, String category, String result) {
        return row("MERP_HTAX_SS_140", code, unit, Map.ofEntries(
                Map.entry("taxSystemType", "ITX"), Map.entry("taxUnitCode", unit),
                Map.entry("taxRegimeCode", regime), Map.entry("taxCategoryCode", category),
                Map.entry("ruleType", "Determine Tax Rate"), Map.entry("taxRuleCode", code),
                Map.entry("taxRuleName", "示例税则" + code), Map.entry("rulePrecedenceLevel", 1),
                Map.entry("inputOrOutput", "Output"), Map.entry("taxNature", "TN001"),
                Map.entry("taxRuleDescription", "脱敏虚构税率税则"), Map.entry("taxRuleEnableFlag", "Y"),
                Map.entry("taxRuleEffectiveDate", "2026-01-01"), Map.entry("taxRuleConditionCode", "TRCOND001"),
                Map.entry("resultPrecedenceLevel", 1), Map.entry("taxRuleResult", result),
                Map.entry("taxRuleResultDescription", "脱敏虚构税则结果"), Map.entry("resultEnableFlag", "Y"),
                Map.entry("resultEffectiveDate", "2026-01-01")));
    }

    private static ConfigDataRow row(String defCode, String rowKey, String scopeKey, Map<String, Object> values) {
        return row(defCode, "TAX_UNIT", scopeKey, rowKey, values);
    }

    private static ConfigDataRow row(String defCode, String scopeType, String scopeKey, String rowKey,
                                     Map<String, Object> values) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode(defCode);
        row.setScopeType(scopeType);
        row.setScopeKey(scopeKey);
        row.setRowKey(rowKey);
        try {
            row.setDataJson(MAPPER.writeValueAsString(values));
            return row;
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize HTAX example data", exception);
        }
    }
}
