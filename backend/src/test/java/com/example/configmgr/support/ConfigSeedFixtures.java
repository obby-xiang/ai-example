package com.example.configmgr.support;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.repo.ConfigDefinitionRepository;
import com.example.configmgr.definition.service.DefinitionService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试自有配置夹具：只在本测试进程的内存库里补最小、合法的定义/字段/业务行。
 *
 * <p>
 * 历史背景：这些用例原先依赖已删除的 glm 种子（{@code GlmSeedService}）。产品改为 HTAX 目录后不再
 * 内置 SYS_PARAM / METRIC_DICT 等数据，故由测试自己建同形数据；<b>不恢复任何生产种子</b>，也不改
 * 生产约束。所有方法幂等（按 code / 业务键判存），可在 {@code @BeforeEach} 重复调用。
 *
 * <p>
 * 数据规模是本文件的断言口径的一部分（例如 SYS_PARAM 40 行 ⇒ CONTAINS {@code param.1} 命中 11 行），
 * 修改前请先核对对应用例。
 */
public final class ConfigSeedFixtures {

    /** 测试使用的主键业务行数（SYS_PARAM）。 */
    public static final int SYS_PARAM_ROWS = 40;

    private ConfigSeedFixtures() {
    }

    // ───────────────────────── 定义 / 字段 ─────────────────────────

    public static ConfigDefinition definition(String code, String name, ConfigField... fields) {
        return definition(code, name, ConfigDefinition.ConfigLevel.GLOBAL, fields);
    }

    public static ConfigDefinition definition(String code, String name, ConfigDefinition.ConfigLevel level,
                                              ConfigField... fields) {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode(code);
        definition.setName(name);
        definition.setLevel(level);
        definition.setFields(List.of(fields));
        return definition;
    }

    public static ConfigField string(String code, String label, boolean required, boolean key) {
        return field(code, label, ConfigField.FieldType.STRING, required, key);
    }

    public static ConfigField number(String code, String label, boolean required, boolean key) {
        return field(code, label, ConfigField.FieldType.NUMBER, required, key);
    }

    public static ConfigField date(String code, String label, boolean required, boolean key) {
        return field(code, label, ConfigField.FieldType.DATE, required, key);
    }

    public static ConfigField bool(String code, String label, boolean required, boolean key) {
        return field(code, label, ConfigField.FieldType.BOOLEAN, required, key);
    }

    public static ConfigField enumeration(String code, String label, boolean required, boolean key,
                                          String... options) {
        ConfigField field = field(code, label, ConfigField.FieldType.ENUM, required, key);
        List<Map<String, String>> values = new ArrayList<>();
        for (String option : options) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("value", option);
            item.put("label", option);
            values.add(item);
        }
        field.setOptionsJson(writeJson(values));
        return field;
    }

    public static ConfigField reference(String code, String label, boolean required, boolean key,
                                        String refDefCode, String refFieldCode) {
        ConfigField field = field(code, label, ConfigField.FieldType.REFERENCE, required, key);
        field.setRefDefCode(refDefCode);
        field.setRefFieldCode(refFieldCode);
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

    // ───────────────────────── 业务行 ─────────────────────────

    public static ConfigDataRow row(String defCode, String scopeType, String scopeKey, String rowKey,
                                    Map<String, Object> data) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode(defCode);
        row.setScopeType(scopeType);
        row.setScopeKey(scopeKey);
        row.setRowKey(rowKey);
        row.setDataJson(writeJson(data));
        return row;
    }

    public static Map<String, Object> data(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    public static String writeJson(Object value) {
        try {
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("测试夹具 JSON 序列化失败", e);
        }
    }

    // ───────────────────────── 幂等落库 ─────────────────────────

    public static void ensureDefinition(DefinitionService service, ConfigDefinitionRepository repository,
                                        ConfigDefinition definition) {
        if (!repository.existsByCode(definition.getCode())) {
            service.save(definition);
        }
    }

    public static void ensureRows(ConfigDataRowRepository repository, List<ConfigDataRow> rows) {
        for (ConfigDataRow row : rows) {
            boolean exists = repository
                    .findRow(row.getDefCode(), row.getScopeType(), row.getScopeKey(), row.getRowKey())
                    .isPresent();
            if (!exists) {
                repository.save(row);
            }
        }
    }

    // ───────────────────────── 数据集 ─────────────────────────

    /** PublishedQueryConditionTest：SYS_PARAM 40 + METRIC_DICT 30 + ROLE_DICT 8 + 地区网络/资费。 */
    public static void seedQueryDataset(DefinitionService service, ConfigDefinitionRepository definitions,
                                        ConfigDataRowRepository rows) {
        ensureDefinition(service, definitions, definition("SYS_PARAM", "系统参数",
                string("paramKey", "参数键", true, true),
                string("paramValue", "参数值", true, false),
                string("paramType", "参数类型", false, false),
                bool("editable", "可编辑", false, false)));
        ensureDefinition(service, definitions, definition("METRIC_DICT", "指标字典",
                string("metricCode", "指标编码", true, true),
                string("metricName", "指标名称", false, false),
                bool("alarmEnabled", "启用告警", false, false)));
        ensureDefinition(service, definitions, definition("ROLE_DICT", "角色字典",
                string("roleCode", "角色编码", true, true),
                string("roleName", "角色名称", false, false),
                number("permissionLevel", "权限级别", false, false),
                bool("builtin", "内置角色", false, false)));
        ensureDefinition(service, definitions, definition("REGION_NETWORK", "地区网络",
                ConfigDefinition.ConfigLevel.COUNTRY,
                string("territoryCode", "国家/地区编码", true, false),
                string("regionCode", "地区编码", true, true),
                number("bandwidthMbps", "带宽(Mbps)", true, true),
                string("gateway", "网关", false, false),
                bool("redundancy", "冗余", false, false)));
        ensureDefinition(service, definitions, definition("REGION_TARIFF", "地区资费",
                ConfigDefinition.ConfigLevel.COUNTRY,
                string("territoryCode", "国家/地区编码", true, false),
                string("regionCode", "地区编码", true, true),
                string("tariffName", "资费名称", true, true),
                enumeration("billingCycle", "计费周期", true, false, "月付", "年付")));

        ensureRows(rows, sysParamRows());
        ensureRows(rows, metricDictRows());
        ensureRows(rows, roleDictRows());
        ensureRows(rows, regionNetworkRows());
        ensureRows(rows, regionTariffRows());
    }

    /** ImportFlowJobTest：在查询数据集基础上补告警阈值/项目成员与引用关系。 */
    public static void seedImportFlowDataset(DefinitionService service, ConfigDefinitionRepository definitions,
                                             ConfigDataRowRepository rows) {
        seedQueryDatasetForImport(service, definitions, rows);
        ensureRows(rows, alarmThresholdRows());
    }

    private static void seedQueryDatasetForImport(DefinitionService service, ConfigDefinitionRepository definitions,
                                                  ConfigDataRowRepository rows) {
        ensureDefinition(service, definitions, definition("SYS_PARAM", "系统参数",
                string("paramKey", "参数键", true, true),
                string("paramValue", "参数值", true, false),
                string("paramType", "参数类型", false, false),
                bool("editable", "可编辑", false, false)));
        ensureDefinition(service, definitions, definition("METRIC_DICT", "指标字典",
                string("metricCode", "指标编码", true, true),
                string("metricName", "指标名称", false, false),
                bool("alarmEnabled", "启用告警", false, false)));
        ensureDefinition(service, definitions, definition("ROLE_DICT", "角色字典",
                string("roleCode", "角色编码", true, true),
                string("roleName", "角色名称", false, false),
                number("permissionLevel", "权限级别", false, false),
                bool("builtin", "内置角色", false, false)));
        ensureDefinition(service, definitions, definition("REGION_NETWORK", "地区网络",
                ConfigDefinition.ConfigLevel.COUNTRY,
                string("territoryCode", "国家/地区编码", true, false),
                string("regionCode", "地区编码", true, true),
                number("bandwidthMbps", "带宽(Mbps)", true, true),
                string("gateway", "网关", false, false),
                bool("redundancy", "冗余", false, false)));
        ensureDefinition(service, definitions, definition("ALARM_THRESHOLD", "告警阈值",
                string("thresholdName", "阈值规则名称", true, true),
                reference("metricCode", "指标编码", true, false, "METRIC_DICT", "metricCode"),
                number("warnThreshold", "告警阈值", true, false),
                number("criticalThreshold", "严重阈值", false, false),
                date("effectiveDate", "生效日期", false, false)));
        ensureDefinition(service, definitions, definition("PROJECT_MEMBER", "项目成员",
                string("projectCode", "项目编码", true, true),
                reference("roleCode", "角色编码", true, false, "ROLE_DICT", "roleCode")));

        ensureRows(rows, sysParamRows());
        ensureRows(rows, metricDictRows());
        ensureRows(rows, roleDictRows());
        ensureRows(rows, regionNetworkRows());
    }

    /** Publish 族：REGION_NETWORK 定义 + 四个地区的 100/150/200 已发布行。 */
    public static void seedRegionNetworkDataset(DefinitionService service, ConfigDefinitionRepository definitions,
                                                ConfigDataRowRepository rows) {
        ensureDefinition(service, definitions, definition("REGION_NETWORK", "地区网络",
                ConfigDefinition.ConfigLevel.COUNTRY,
                string("territoryCode", "国家/地区编码", true, false),
                string("regionCode", "地区编码", true, true),
                number("bandwidthMbps", "带宽(Mbps)", true, true),
                string("gateway", "网关", false, false),
                bool("redundancy", "冗余", false, false)));
        ensureRows(rows, regionNetworkRows());
    }

    private static List<ConfigDataRow> sysParamRows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        for (int i = 1; i <= SYS_PARAM_ROWS; i++) {
            String key = "param." + i;
            rows.add(row("SYS_PARAM", "GLOBAL", null, key, data(
                    "paramKey", key, "paramValue", "值" + i, "paramType", "STRING", "editable", "true")));
        }
        return rows;
    }

    private static List<ConfigDataRow> metricDictRows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        for (int i = 1; i <= 30; i++) {
            String code = String.format("metric.%03d", i);
            rows.add(row("METRIC_DICT", "GLOBAL", null, code, data(
                    "metricCode", code, "metricName", "指标" + i, "alarmEnabled", "true")));
        }
        return rows;
    }

    private static List<ConfigDataRow> roleDictRows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            String code = "R" + i;
            rows.add(row("ROLE_DICT", "GLOBAL", null, code, data(
                    "roleCode", code, "roleName", "角色" + i, "permissionLevel", String.valueOf(i),
                    "builtin", i <= 2 ? "true" : "false")));
        }
        return rows;
    }

    private static List<ConfigDataRow> regionNetworkRows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        for (String region : List.of("HE", "HS", "HB", "XN")) {
            for (String bandwidth : List.of("100", "150", "200")) {
                String rowKey = region + "|" + bandwidth;
                rows.add(row("REGION_NETWORK", "COUNTRY", region, rowKey, data(
                        "territoryCode", region, "regionCode", region, "bandwidthMbps", bandwidth,
                        "gateway", "10.0.0.1", "redundancy", "true")));
            }
        }
        return rows;
    }

    private static List<ConfigDataRow> regionTariffRows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        for (String region : List.of("HE", "HS", "HB", "XN")) {
            for (int i = 1; i <= 5; i++) {
                String rowKey = region + "|T" + i;
                rows.add(row("REGION_TARIFF", "COUNTRY", region, rowKey, data(
                        "territoryCode", region, "regionCode", region, "tariffName", "资费" + i,
                        "billingCycle", i <= 2 ? "月付" : "年付")));
            }
        }
        return rows;
    }

    private static List<ConfigDataRow> alarmThresholdRows() {
        List<ConfigDataRow> rows = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            String name = "阈值规则-00" + i;
            rows.add(row("ALARM_THRESHOLD", "GLOBAL", null, name, data(
                    "thresholdName", name, "metricCode", String.format("metric.%03d", i),
                    "warnThreshold", "90", "criticalThreshold", "95", "effectiveDate", "2026-06-01")));
        }
        return rows;
    }
}
