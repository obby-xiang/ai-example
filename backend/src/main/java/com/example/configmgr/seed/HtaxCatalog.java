package com.example.configmgr.seed;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.Strings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class HtaxCatalog {


    private HtaxCatalog() {
    }

    static List<ConfigDefinition> definitions() {
        return List.of(
                definition010(),
                definition020(),
                definition030(),
                definition040(),
                definition050(),
                definition060(),
                definition070(),
                definition080(),
                definition090(),
                definition100(),
                definition110(),
                definition115(),
                definition120(),
                definition130(),
                definition140(),
                definition150(),
                definition180(),
                definition190(),
                definition200(),
                definition210(),
                definition220(),
                definition230(),
                definition240(),
                definition250(),
                definition260(),
                definition160(),
                definition170());
    }

    private static ConfigDefinition definition010() {
        return def("MERP_HTAX_SS_010", "计税交易事件类型配置", "用于设置交易计税能够识别的税务交易事件类型，且控制不同类型对应的地址取值来源", 10, ConfigDefinition.ConfigLevel.GLOBAL, null, "交易事件,事件类型,交易类型",
                s("transactionEventTypeCode", "税务交易事件类型编码", true, true),
                s("transactionEventTypeName", "税务交易事件类型名称", true, false),
                s("addressValueSource", "地址取值来源", true, false),
                s("description", "描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition020() {
        return def("MERP_HTAX_SS_020", "计税要素配置", "用于设置税则匹配时需要使用的计税要素类型以及计税要素值", 20, ConfigDefinition.ConfigLevel.COUNTRY, null, "计税要素,要素类型,要素值,交易方,行政区划,税区",
                s("taxDeterminationFactorTypeCode", "计税要素类型编码", true, true),
                s("taxDeterminationFactorCode", "计税要素编码", true, true),
                s("taxDeterminationFactorName", "计税要素名称", true, false),
                s("taxDeterminationFactorDescription", "计税要素描述", false, false),
                s("territoryCode", "国家地区编码", false, false),
                e("inputOrOutput", "进销项", false, "Input", "Output"));
    }

    private static ConfigDefinition definition030() {
        return def("MERP_HTAX_SS_030", "计税单元配置", "适用相同税法规则、相同注册地、相同配置信息、相同税务资质的管理单元组合", 30, ConfigDefinition.ConfigLevel.TAX_UNIT, null, "计税单元,管理单元,税务单元,TU,公司,实体",
                s("taxUnitCode", "计税单元编码", true, true),
                s("taxUnitName", "计税单元名称", true, false),
                s("taxUnitNameAlias", "计税单元别名", false, false),
                s("territoryCode", "国家地区编码", true, false),
                s("taxCurrencyCode", "税币", true, false),
                d("taxUnitEffectiveDate", "计税单元生效日期", true),
                d("taxUnitDisableDate", "计税单元失效日期", false),
                e("enableFlag", "有效标识", true, "Y", "N"),
                s("unitCode", "分配管理单元编码", true, false),
                d("unitCodeEffectiveDate", "分配管理单元生效日期", true),
                d("unitCodeDisableDate", "分配管理单元失效日期", false));
    }

    private static ConfigDefinition definition040() {
        return def("MERP_HTAX_SS_040", "税制配置", "税制是国家以法律或法令形式确定的各种课税办法的总和", 40, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_030", "税制,税务制度,tax regime,课税办法",
                s("taxRegimeCode", "税制编码", true, true),
                s("taxRegimeName", "税制名称", true, false),
                e("taxSystemType", "税务体系类型", true, "ITX", "WHT"),
                e("taxZoneClass", "税区分类", true, "Admin Division", "Tax Zone"),
                s("territoryCode", "国家地区编码", false, false),
                s("taxZoneTypeCode", "税区类型编码", false, false),
                s("taxZoneCode", "税区编码", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"),
                s("taxUnitCode", "计税单元编码", true, false),
                d("effectiveDate", "计税单元生效日期", true),
                d("disableDate", "计税单元失效日期", false));
    }

    private static ConfigDefinition definition050() {
        return def("MERP_HTAX_SS_050", "税种配置", "税种分类名称，是指对一个法定税种的进一步细分", 50, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_040", "税种,税收种类,tax category,VAT,GST,增值税,消费税",
                s("taxCategoryCode", "税种编码", true, true),
                s("taxCategoryName", "税种名称", true, false),
                e("taxSystemType", "税务体系类型", true, "ITX", "WHT"),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                r("taxRegimeCode", "税制编码", true, "MERP_HTAX_SS_040", "taxRegimeCode"),
                openText("taxCategoryType", "税种类型", true,
                        new String[]{"VAT", "增值税"},
                        new String[]{"Reverse Charge", "抵销税"},
                        new String[]{"WHT Income Tax", "代扣所得税"}),
                e("taxCategoryBelongingTaxZoneClass", "税种所属区域类型", true, "Admin Division", "Tax Zone"),
                e("adminDivisionCategory", "行政区划类别", false, "Territory", "State|Province", "City", "County", "Street"),
                e("parentAdminDivisionCategory", "父级行政区划类别", false, "Territory", "State|Province", "City", "County", "Street"),
                s("parentAdminDivisionCode", "父级行政区划编码", false, false),
                r("taxZoneType", "税区类型编码", false, "MERP_HTAX_SS_180", "taxZoneType"),
                e("enableFlag", "有效标识", true, "Y", "N"),
                s("taxCurrencyCode", "税币", true, false),
                n("taxCurrencyPrecision", "税币精度", true),
                s("taxExchangeRateType", "税币汇率类型", true, false),
                e("roundingRuleLevel", "计税舍入层级", true, "Header", "Line"),
                e("roundingRule", "计税舍入规则", true, "Nearest", "Up", "Down"),
                n("compoundPrecedence", "复合计税优先级", true),
                e("exceptionFlag", "例外税率标识", true, "Y", "N"),
                e("offsetTaxFlag", "抵销税标识", true, "Y", "N"),
                e("recoverableFlag", "可抵扣标识", true, "Y", "N"),
                e("taxDeterminationDate", "计税日期", true, "Transaction Date", "Sign Date", "Invoice Received Date", "Accounting Date", "Deliver Date"),
                e("thresholdControlLevel", "阈值控制层级", false, "NA"),
                e("taxGroupFlag", "税组标识", true, "Y", "N"),
                e("taxIncludedInPriceFlag", "价内税标识", false, "Y", "N"),
                e("applicabilityRuleFlag", "税适用性标识", false, "Y", "N"),
                s("taxableControl", "税基税控", false, false),
                r("taxControl", "税金税控", false, "MERP_HTAX_SS_110", "taxFormulaCode"));
    }

    private static ConfigDefinition definition060() {
        return def("MERP_HTAX_SS_060", "税务属性配置", "税务属性指对税率的分类，例如：高税率、标准税率、低税率", 60, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_050", "税务属性,税率属性,高税率,标准税率,低税率,税率分类",
                s("taxNatureCode", "税务属性编码", true, true),
                s("taxNatureName", "税务属性名称", true, false),
                s("taxSystemType", "税务体系类型", true, false),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                r("taxRegimeCode", "税制编码", true, "MERP_HTAX_SS_040", "taxRegimeCode"),
                r("taxCategoryCode", "税种编码", true, "MERP_HTAX_SS_050", "taxCategoryCode"),
                e("defaultNatureFlag", "默认税务属性标识", true, "Y", "N"),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition070() {
        return def("MERP_HTAX_SS_070", "税务管辖区配置", "税务管辖区是指征税机关有权受理纳税的辖区范围", 70, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_050", "税务管辖区,管辖区,jurisdiction,征税辖区",
                s("taxJurisdictionCode", "税务管辖区编码", true, true),
                s("taxJurisdictionName", "税务管辖区名称", true, false),
                s("taxSystemType", "税务体系类型", true, false),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                r("taxRegimeCode", "税制编码", true, "MERP_HTAX_SS_040", "taxRegimeCode"),
                r("taxCategoryCode", "税种编码", true, "MERP_HTAX_SS_050", "taxCategoryCode"),
                e("taxJurisdictionBelongingTaxZoneClass", "税务管辖区所属区域类型", true, "Admin Division", "Tax Zone"),
                s("adminDivisionCode", "行政区划编码", false, false),
                s("taxZoneCode", "税区编码", false, false),
                e("defaultJurisdictionFlag", "默认税务管辖区标识", true, "Y", "N"),
                n("precedenceLevel", "优先级", true),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition080() {
        return def("MERP_HTAX_SS_080", "抵扣税码配置", "代表进项税额可抵扣的比率", 80, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_050", "抵扣税码,可抵扣,进项税,recoverable,抵扣比率,进项抵扣",
                s("recoverableTaxRateCode", "抵扣税码编码", true, true),
                s("recoverableTaxRateCodeName", "抵扣税码名称", true, false),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                r("taxRegimeCode", "税制编码", true, "MERP_HTAX_SS_040", "taxRegimeCode"),
                s("taxCategoryCode", "税种编码", true, false),
                e("defaultRecoverableFlag", "默认抵扣税码标识", true, "Y", "N"),
                e("recoverableTaxRateCodeEnableFlag", "抵扣税码有效标识", true, "Y", "N"),
                n("recoverableRate", "抵扣比率", true),
                e("recoverableRateEnableFlag", "抵扣率有效标识", true, "Y", "N"),
                d("effectiveDate", "生效日期", true),
                d("disableDate", "失效日期", false),
                s("recoverableRateDescription", "抵扣比率描述", false, false));
    }

    private static ConfigDefinition definition090() {
        return def("MERP_HTAX_SS_090", "税码配置", "税码指用于识别特定国家特定业务场景下适用税率的唯一编码", 90, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_070", "税码,税率码,tax code,税率,业务税率",
                s("taxRateCode", "税码编码", true, true),
                s("taxRateCodeName", "税码名称", true, false),
                e("taxSystemType", "税务体系类型", true, "ITX", "WHT"),
                r("taxRegimeCode", "税制编码", true, "MERP_HTAX_SS_040", "taxRegimeCode"),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                r("taxCategoryCode", "税种编码", true, "MERP_HTAX_SS_050", "taxCategoryCode"),
                r("taxNatureCode", "税务属性编码", true, "MERP_HTAX_SS_060", "taxNatureCode"),
                r("taxJurisdictionCode", "税务管辖区编码", false, "MERP_HTAX_SS_070", "taxJurisdictionCode"),
                e("inputOrOutput", "进销项", true, "Input", "Output"),
                e("taxPointBasis", "计税时点", true, "Invoice", "Payment"),
                e("taxRateType", "税率类型", true, "Percentage"),
                e("inclusiveTaxFlag", "价内税标识", true, "Y", "N"),
                e("taxLineConfigType", "税码行配置类型", true, "Allow Tax Rate Adjust", "Allow Tax Basis Adjust", "Not Allow Adjust"),
                s("defaultRecoverableTaxRateCode", "默认抵扣税码编码", false, false),
                s("offsetTaxCategoryCode", "抵销税种编码", false, false),
                s("offsetTaxRateCode", "抵销税码编码", false, false),
                e("defaultTaxRateCodeFlag", "默认税码标识", true, "Y", "N"),
                e("taxRateCodeEnableFlag", "税码有效标识", true, "Y", "N"),
                e("useForTransactionFlag", "交易适用标识", true, "Y", "N"),
                s("scheduleBasisType", "分期依据类型", false, false),
                r("taxCalendarCode", "税务日历编码", false, "MERP_HTAX_SS_230", "taxCalendarCode"),
                e("applySingleRateOnTotalTaxableBasis", "总税基适用单一税率标识", false, "Y", "N"),
                e("automaticallyCreateTaxDeterminationCode", "自动创建税决定码标识", false, "Y", "N"),
                n("taxRate", "税率", true),
                e("taxRateEnableFlag", "税率有效标识", true, "Y", "N"),
                d("effectiveDate", "生效日期", true),
                d("disableDate", "失效日期", false),
                s("taxRateDescription", "税率描述", false, false));
    }

    private static ConfigDefinition definition100() {
        return def("MERP_HTAX_SS_100", "税决定码配置", "税决定码作为计税要素的其中一种特殊的要素，基于单个税码或多个税码维护税决定码", 100, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_030", "税决定码,决定码,determination code,税码组合",
                s("taxDeterminationCode", "税决定码编码", true, true),
                s("taxDeterminationCodeName", "税决定码名称", true, false),
                s("taxSystemType", "税务体系类型", true, false),
                s("taxDeterminationCodeDescription", "税决定码描述", false, false),
                s("territory", "国家地区编码", false, false),
                e("inputOrOutput", "进销项", false, "Input", "Output"),
                e("taxPointBasis", "计税时点", true, "Invoice", "Payment"),
                e("enableFlag", "有效标识", true, "Y", "N"),
                s("taxUnitCode", "计税单元编码", false, false),
                d("effectiveDate", "有效日期", false),
                d("disableDate", "失效日期", false));
    }

    private static ConfigDefinition definition110() {
        return def("MERP_HTAX_SS_110", "计税公式配置", "计税公式用于设定税额计算过程中的方法或公式", 110, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_030", "计税公式,计算公式,formula,税额计算,计算方法",
                s("taxFormulaCode", "计税公式编码", true, true),
                s("taxFormulaName", "计税公式名称", true, false),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                s("formulaExpression", "公式表达式", true, false),
                s("taxFormulaDescription", "计税公式描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition115() {
        return def("MERP_HTAX_SS_115", "值集配置", "自定义值集，用于映射集配置时可通过选定值集限制映射来源或目标值的范围", 115, ConfigDefinition.ConfigLevel.GLOBAL, null, "值集,自定义值集,value set,映射范围",
                s("valueSetCode", "值集编码", true, true),
                s("valueSetName", "值集名称", true, false),
                s("valueSetDescription", "值集描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition120() {
        return def("MERP_HTAX_SS_120", "映射集配置", "映射集可用于设定计税要素转换规则", 120, ConfigDefinition.ConfigLevel.GLOBAL, "MERP_HTAX_SS_020", "映射集,mapping set,映射,要素转换,值映射",
                s("mappingSetCode", "计税要素映射集编码", true, true),
                s("mappingSetName", "计税要素映射集名称", true, false),
                e("taxDfMappingCodeAutoFlag", "自动生成映射信息编码标识", true, "Y", "N"),
                e("taxDfMappingCodePrefixType", "前缀类型", false, "USER_DEFINITION", "PROPERTIES"),
                s("taxDfMappingCodePrefix", "前缀", false, false),
                n("taxDfMappingCodeSuffixLen", "序列长度", false),
                e("mappingSetEnableFlag", "映射集有效标识", true, "Y", "N"),
                s("mappingSetDescription", "计税要素映射集描述", false, false),
                e("elementSourceType", "要素来源类型", true, "SOURCE_ELEMENT", "TAX_DETERMINATION_FACTOR"),
                s("elementValueListName", "要素字段", true, false),
                n("elementSequenceNumber", "要素序号", true),
                s("elementCode", "要素编码", true, false),
                s("elementName", "要素名称", true, false),
                s("elementNameAlias", "要素别名", false, false),
                e("valueListType", "值集类型", true, "TAX_DETERMINATION_FACTOR", "LOOKUP_TYPE", "TEXT", "VALUE_SET"),
                r("valueList", "值列表", true, "MERP_HTAX_SS_115", "valueSetCode"),
                e("elementEnableFlag", "要素有效标识", true, "Y", "N"),
                e("nullFlag", "字段必填", true, "Y", "N"),
                e("keyFlag", "业务主键", true, "Y", "N"),
                e("searchableFlag", "查询条件", true, "Y", "N"));
    }

    private static ConfigDefinition definition130() {
        return def("MERP_HTAX_SS_130", "税则推导条件配置", "推导条件是税则配置的前提，可以设定各类计税要素的匹配条件", 130, ConfigDefinition.ConfigLevel.GLOBAL, "MERP_HTAX_SS_020", "推导条件,税则条件,condition,匹配条件,计税要素条件",
                s("taxRuleConditionCode", "计税推导条件编码", true, true),
                s("taxRuleConditionName", "计税推导条件名称", true, false),
                s("territoryCode", "国家地区编码", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"),
                s("taxRuleConditionDescription", "计税推导条件描述", false, false),
                e("andOr", "且/或", false, "AND", "OR"),
                s("leftParenthesis", "(", false, false),
                s("taxRuleFactorType", "计税要素类型", true, false),
                s("classQualifier", "限定词", false, false),
                r("taxDeterminationFactorCode", "计税要素编码", true, "MERP_HTAX_SS_020", "taxDeterminationFactorCode"),
                e("operator", "条件", true, "Equal To", "Greater Than", "Greater Than Or Equal To", "Is Not Null", "Is Null"),
                s("taxDeterminationFactorValue", "计税要素值", true, false),
                s("rightParenthesis", ")", false, false));
    }

    private static ConfigDefinition definition140() {
        return def("MERP_HTAX_SS_140", "税则配置", "税则是指依照标准计税引擎的计税规则，推导税码或计算税金的通用规则", 140, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_130", "税则,tax rule,推导规则,税码推导,税金计算",
                s("taxSystemType", "税务体系类型", true, false),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                r("taxRegimeCode", "税制编码", true, "MERP_HTAX_SS_040", "taxRegimeCode"),
                r("taxCategoryCode", "税种编码", true, "MERP_HTAX_SS_050", "taxCategoryCode"),
                e("ruleType", "税则类型", true, "Determine Tax Rate", "Determine Place of Supply", "Determine Tax Applicability", "Determine Taxable Basis", "Determine Tax Amount"),
                s("taxRuleCode", "税则编码", true, false),
                s("taxRuleName", "税则名称", true, false),
                n("rulePrecedenceLevel", "税则优先级", true),
                s("inputOrOutput", "进销项", false, false),
                r("taxTransactionType", "税务交易事件类型", false, "MERP_HTAX_SS_010", "transactionEventTypeCode"),
                r("taxNature", "税务属性编码", false, "MERP_HTAX_SS_060", "taxNatureCode"),
                s("taxRuleDescription", "税则描述", false, false),
                e("taxRuleEnableFlag", "有效标识", true, "Y", "N"),
                d("taxRuleEffectiveDate", "税则生效时间", true),
                d("taxRuleDisableDate", "税则失效时间", false),
                r("taxRuleConditionCode", "税则结果推导条件编码", true, "MERP_HTAX_SS_130", "taxRuleConditionCode"),
                n("resultPrecedenceLevel", "税则结果优先级", true),
                s("taxRuleResult", "税则推导结果", true, false),
                s("taxRuleResultDescription", "税则结果推导描述", false, false),
                e("resultEnableFlag", "税则结果有效标识", true, "Y", "N"),
                d("resultEffectiveDate", "税则结果生效时间", true),
                d("resultDisableDate", "税则结果失效时间", false));
    }

    private static ConfigDefinition definition150() {
        return def("MERP_HTAX_SS_150", "例外税率配置", "例外税率通常指在特定条件下适用的特殊税率", 150, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_090", "例外税率,特殊税率,exception rate,特殊场景税率",
                s("exceptionRateCode", "例外税率编码", true, true),
                s("exceptionRateName", "例外税率名称", true, false),
                r("taxRateCode", "税码编码", true, "MERP_HTAX_SS_090", "taxRateCode"),
                s("applicableConditionDescription", "适用条件说明", false, false),
                n("exceptionRate", "例外税率", true),
                d("effectiveDate", "生效日期", true),
                d("disableDate", "失效日期", false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition180() {
        return def("MERP_HTAX_SS_180", "税区类型配置", "税制所属的区域类型，类型包括国家地区、税务区域", 160, ConfigDefinition.ConfigLevel.GLOBAL, null, "税区类型,行政区划,税区,区域类型",
                s("taxZoneType", "税区类型", true, true),
                s("taxZoneTypeName", "税区类型名称", true, false),
                e("adminDivisionLevel", "行政区划层级", true, "Territory", "State|Province", "City", "County", "Street"),
                s("adminDivisionCode", "行政区划编码", false, false));
    }

    private static ConfigDefinition definition190() {
        return def("MERP_HTAX_SS_190", "税区配置", "在税区类型下配置具体的行政区划地址", 170, ConfigDefinition.ConfigLevel.GLOBAL, "MERP_HTAX_SS_180", "税区,tax zone,区域,行政区划地址",
                r("taxZoneType", "税区类型", true, "MERP_HTAX_SS_180", "taxZoneType"),
                rk("taxZoneCode", "税区编码", true, "MERP_HTAX_SS_190", "taxZoneCode"),
                s("taxZoneName", "税区名称", true, false),
                s("taxZoneNameAlias", "税区别名", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"),
                s("addressDetail", "地址明细", true, false),
                d("effectiveDate", "地址明细生效日期", true),
                d("disableDate", "地址明细失效日期", false));
    }

    private static ConfigDefinition definition200() {
        return def("MERP_HTAX_SS_200", "涉税要素结构配置", "用户自定义涉税要素是指可以为不同计税单元自定义统一的进项或销项涉税要素结构", 180, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_030", "涉税要素,进项,销项,进项要素,销项要素",
                s("taxElementStructureCode", "涉税要素结构编码", true, true),
                s("taxElementStructureName", "涉税要素结构名称", true, false),
                r("taxUnitCode", "计税单元编码", true, "MERP_HTAX_SS_030", "taxUnitCode"),
                e("inputOrOutput", "进销项", true, "Input", "Output"),
                s("structureDescription", "结构描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition210() {
        return def("MERP_HTAX_SS_210", "税务扩展类型配置", "用于设定纳税人向税务机关提交的、用于计算和缴纳应纳税款相关资料需要使用的信息", 190, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_050", "税务扩展,纳税申报,attribute,申报信息,税务信息",
                s("taxAttributeTypeCode", "纳税申报类型编码", true, true),
                s("taxAttributeTypeName", "纳税申报类型名称", true, false),
                r("taxRegimeCode", "税制编码", false, "MERP_HTAX_SS_040", "taxRegimeCode"),
                r("taxCategoryCode", "税种编码", false, "MERP_HTAX_SS_050", "taxCategoryCode"),
                s("taxAttributeTypeSetCode", "纳税申报类型定义编码", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition220() {
        return def("MERP_HTAX_SS_220", "税务地址别名配置", "地址别名是指对某个地址的约定俗成的替代名称或简化称呼", 200, ConfigDefinition.ConfigLevel.GLOBAL, null, "地址别名,税务地址,address alias,地址简称",
                s("addressAliasCode", "地址别名编码", true, true),
                s("addressAliasName", "地址别名名称", true, false),
                s("originalAddress", "原地址", true, false),
                s("addressAliasDescription", "地址别名描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition230() {
        return def("MERP_HTAX_SS_230", "税务日历配置", "记录与税务申报相关的重要日期期间，用于累进税率", 210, ConfigDefinition.ConfigLevel.GLOBAL, null, "税务日历,申报周期,calendar,申报日期,期间",
                s("taxCalendarCode", "税务日历编码", true, true),
                s("taxCalendarName", "税务日历名称", true, false),
                s("taxCalendarDescription", "税务日历描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition240() {
        return def("MERP_HTAX_SS_240", "通用要素原子服务配置", "对于无法通过映射集转换的场景，可以通过通用要素转换服务进行更灵活的转换", 220, ConfigDefinition.ConfigLevel.GLOBAL, null, "原子服务,通用要素服务,atomic service,灵活转换",
                s("atomicServiceCode", "原子服务编码", true, true),
                s("atomicServiceName", "原子服务名称", true, false),
                s("serviceAddress", "服务地址或实现标识", true, false),
                s("atomicServiceDescription", "原子服务描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition250() {
        return def("MERP_HTAX_SS_250", "通用要素转换服务出入口配置", "用于设定一种类型的通用要素转换服务参数，可灵活定义服务出入口", 230, ConfigDefinition.ConfigLevel.GLOBAL, null, "转换服务,服务出入口,service entry,服务参数",
                s("serviceEntryCode", "服务出入口编码", true, true),
                s("serviceEntryName", "服务出入口名称", true, false),
                r("atomicServiceCode", "原子服务编码", true, "MERP_HTAX_SS_240", "atomicServiceCode"),
                e("entryDirection", "出入方向", true, "INPUT", "OUTPUT"),
                s("parameterCode", "参数编码", true, false),
                s("parameterName", "参数名称", true, false),
                s("dataType", "数据类型", true, false),
                e("mandatoryFlag", "必填标识", true, "Y", "N"),
                s("parameterDescription", "参数描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition260() {
        return def("MERP_HTAX_SS_260", "通用要素转换服务规则配置", "通用要素转换服务中可配置一个或多个转换规则", 240, ConfigDefinition.ConfigLevel.GLOBAL, null, "转换规则,服务规则,conversion rule,服务转换",
                s("conversionServiceRuleCode", "转换服务规则编码", true, true),
                s("conversionServiceRuleName", "转换服务规则名称", true, false),
                r("atomicServiceCode", "原子服务编码", true, "MERP_HTAX_SS_240", "atomicServiceCode"),
                s("conversionRuleExpression", "转换规则表达式", true, false),
                s("conversionServiceRuleDescription", "转换服务规则描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition160() {
        return def("MERP_HTAX_SS_160", "计税要素转换规则配置", "计税要素转换规则通常指在税务计算中，将不同形式的计税要素进行转换或调整", 250, ConfigDefinition.ConfigLevel.GLOBAL, "MERP_HTAX_SS_260", "转换规则,要素转换,转换调整",
                s("transformRuleCode", "转换规则编码", true, true),
                s("transformRuleName", "转换规则名称", true, false),
                r("conversionServiceRuleCode", "转换服务规则编码", true, "MERP_HTAX_SS_260", "conversionServiceRuleCode"),
                r("sourceTaxDeterminationFactorCode", "来源计税要素编码", true, "MERP_HTAX_SS_020", "taxDeterminationFactorCode"),
                r("targetTaxDeterminationFactorCode", "目标计税要素编码", true, "MERP_HTAX_SS_020", "taxDeterminationFactorCode"),
                s("transformRuleDescription", "转换规则描述", false, false),
                e("enableFlag", "有效标识", true, "Y", "N"));
    }

    private static ConfigDefinition definition170() {
        return def("MERP_HTAX_SS_170", "计税要素转换场景配置", "一类特殊计税要素转换规则的集合", 260, ConfigDefinition.ConfigLevel.TAX_UNIT, "MERP_HTAX_SS_160", "转换场景,要素转换场景,场景配置",
                s("transformScenarioCode", "转换场景编码", true, true),
                s("transformScenarioName", "转换场景名称", true, false),
                e("inputOrOutput", "进销项", true, "Input", "Output"),
                e("source", "来源", false, "HPO", "HAP", "HSO", "HAR"),
                e("enableFlag", "有效标识", true, "Y", "N"),
                e("taxCalculationModeCode", "计税模式编码", true, "Tax Rule Derivation", "Tax Line Derivation", "Payment WHT Derivation"),
                s("transformScenarioDescription", "转换场景描述", false, false),
                s("entryCriteria", "准入条件", false, false));
    }

    private static ConfigDefinition def(String code, String name, String description, int order,
                                        ConfigDefinition.ConfigLevel level, String deps, String keyword,
                                        ConfigField... fields) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName(name);
        definition.setDescription(description);
        definition.setSortOrder(order);
        definition.setLevel(level);
        definition.setDeps(deps);
        definition.setKeyword(keyword);
        List<ConfigField> assigned = new ArrayList<>();
        for (int index = 0; index < ArrayUtils.getLength(fields); index++) {
            ConfigField field = fields[index];
            field.setDefCode(code);
            field.setSortOrder(index);
            assigned.add(field);
        }
        definition.setFields(assigned);
        return definition;
    }

    private static ConfigField s(String code, String label, boolean required, boolean key) {
        return field(code, label, ConfigField.FieldType.STRING, required, key);
    }

    private static ConfigField n(String code, String label, boolean required) {
        return field(code, label, ConfigField.FieldType.NUMBER, required, false);
    }

    private static ConfigField d(String code, String label, boolean required) {
        return field(code, label, ConfigField.FieldType.DATE, required, false);
    }

    private static ConfigField e(String code, String label, boolean required, String... values) {
        List<Map<String, String>> options = new ArrayList<>();
        for (String value : values) {
            options.add(Map.of("value", value, "label", enumLabel(code, value)));
        }
        return enumField(code, label, required, options);
    }

    private static String enumLabel(String code, String value) {
        if (Strings.CS.equals("taxSystemType", code)) {
            return switch (value) {
                case "ITX" -> "间接税";
                case "WHT" -> "代扣税";
                default -> value;
            };
        }
        if (Strings.CS.equals("enableFlag", code) || Strings.CS.endsWith(code, "EnableFlag")) {
            return flagLabel(value, "有效", "无效");
        }
        if (Strings.CS.endsWith(code, "Flag")) {
            return flagLabel(value, "是", "否");
        }
        return value;
    }

    private static String flagLabel(String value, String yes, String no) {
        return switch (value) {
            case "Y" -> yes;
            case "N" -> no;
            default -> value;
        };
    }

    private static ConfigField openText(String code, String label, boolean required, String[]... valuesAndLabels) {
        List<Map<String, String>> options = new ArrayList<>();
        for (String[] valueAndLabel : valuesAndLabels) {
            options.add(Map.of("value", valueAndLabel[0], "label", valueAndLabel[1]));
        }
        return withOptions(field(code, label, ConfigField.FieldType.STRING, required, false), options);
    }

    private static ConfigField enumField(String code, String label, boolean required,
                                         List<Map<String, String>> options) {
        return withOptions(field(code, label, ConfigField.FieldType.ENUM, required, false), options);
    }

    private static ConfigField withOptions(ConfigField field, List<Map<String, String>> options) {
        try {
            field.setOptionsJson(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(options));
        } catch (Exception ex) {
            throw new IllegalStateException("Could not serialize HTAX field options", ex);
        }
        return field;
    }

    private static ConfigField r(String code, String label, boolean required, String refDef, String refField) {
        return reference(code, label, required, false, refDef, refField);
    }

    private static ConfigField rk(String code, String label, boolean required, String refDef, String refField) {
        return reference(code, label, required, true, refDef, refField);
    }

    private static ConfigField reference(String code, String label, boolean required, boolean key,
                                         String refDef, String refField) {
        ConfigField field = field(code, label, ConfigField.FieldType.REFERENCE, required, key);
        field.setRefDefCode(refDef);
        field.setRefFieldCode(refField);
        return field;
    }

    private static ConfigField field(String code, String label, ConfigField.FieldType type,
                                     boolean required, boolean key) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(type);
        field.setRequired(required);
        field.setKey(key);
        return field;
    }
}
