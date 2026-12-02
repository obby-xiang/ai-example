package com.example.configmgr.seed;

import com.example.configmgr.data.entity.ConfigDataRow;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class HtaxBusinessData {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HtaxBusinessData() {
    }

    static List<ConfigDataRow> rows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        rows.addAll(taxUnitRows());
        rows.addAll(regimeRows());
        rows.addAll(categoryRows());
        rows.addAll(natureRows());
        rows.addAll(rateRows());
        return List.copyOf(rows);
    }

    private static List<ConfigDataRow> taxUnitRows() {
        return List.of(
                taxUnit("TU0001", "0001", "CN", "CNY", "MU0001"),
                taxUnit("TU0002", "0002", "HK", "HKD", "MU0002"));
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
                row("MERP_HTAX_SS_040", "TR001", "TU0001", Map.of(
                        "taxRegimeCode", "TR001", "taxRegimeName", "示例税制TR001",
                        "taxSystemType", "ITX", "taxZoneClass", "Tax Zone", "enableFlag", "Y",
                        "taxUnitCode", "TU0001", "effectiveDate", "2026-01-01")),
                row("MERP_HTAX_SS_040", "TR002", "TU0001", Map.of(
                        "taxRegimeCode", "TR002", "taxRegimeName", "示例税制TR002",
                        "taxSystemType", "ITX", "taxZoneClass", "Tax Zone", "enableFlag", "N",
                        "taxUnitCode", "TU0001", "effectiveDate", "2026-01-01")),
                row("MERP_HTAX_SS_040", "TR003", "TU0002", Map.of(
                        "taxRegimeCode", "TR003", "taxRegimeName", "示例税制TR003",
                        "taxSystemType", "WHT", "taxZoneClass", "Tax Zone", "enableFlag", "Y",
                        "taxUnitCode", "TU0002", "effectiveDate", "2026-01-01")),
                row("MERP_HTAX_SS_040", "TR004", "TU0002", Map.of(
                        "taxRegimeCode", "TR004", "taxRegimeName", "示例税制TR004",
                        "taxSystemType", "ITX", "taxZoneClass", "Tax Zone", "enableFlag", "Y",
                        "taxUnitCode", "TU0002", "effectiveDate", "2026-01-01")));
    }

    private static List<ConfigDataRow> categoryRows() {
        return List.of(
                category("TC001", "TU0001", "TR001", "VAT", "ITX", "Y"),
                category("TC002", "TU0001", "TR002", "VAT", "ITX", "N"),
                category("TC003", "TU0002", "TR003", "VAT", "WHT", "Y"),
                category("TC004", "TU0002", "TR004", "GST", "ITX", "Y"));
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
                nature("TU0001", "TR001", "TC001"),
                nature("TU0002", "TR004", "TC004"));
    }

    private static ConfigDataRow nature(String unit, String regime, String category) {
        return row("MERP_HTAX_SS_060", "TN001", unit, Map.of(
                "taxNatureCode", "TN001", "taxNatureName", "示例税务属性" + unit,
                "taxSystemType", "ITX", "taxUnitCode", unit, "taxRegimeCode", regime,
                "taxCategoryCode", category, "defaultNatureFlag", "Y", "enableFlag", "Y"));
    }

    private static List<ConfigDataRow> rateRows() {
        return List.of(
                rate("TRC001", "TU0001", "TR001", "TC001", "Y", "0.06"),
                rate("TRC002", "TU0002", "TR004", "TC004", "N", "0"));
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

    private static ConfigDataRow row(String defCode, String rowKey, String scopeKey, Map<String, Object> values) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode(defCode);
        row.setScopeType("TAX_UNIT");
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
