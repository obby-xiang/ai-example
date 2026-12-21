package com.example.configmgr.job.service;

import com.example.configmgr.config.AppProperties;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.service.QueryCondition;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.job.entity.Job;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 导出执行器的过滤路径必须使用配置定义字段类型（S20/S21）。
 *
 * <p>直接驱动 {@link ExportJobRunner#filterRows}（私有方法经反射）：不启动作业、不写文件，
 * 只验证“定义字段类型 → NUMBER BigDecimal / DATE LocalDate → 命中行”这一条链。
 */
class ExportJobRunnerTypedFilterTest {

    @Test
    void exportFilterMatchesNumberAndDateUsingDefinitionTypes() throws Exception {
        ConfigDefinition definition = definition();
        QueryCondition condition = new QueryCondition();
        condition.setFields(List.of(field("amount", "EQ", "10.0"), field("bizDate", "EQ", "2026-10-01")));
        List<ConfigDataRow> rows = List.of(
                row("r1", "{\"amount\":\"10\",\"bizDate\":\"2026/10/1\"}"),
                row("r2", "{\"amount\":\"20\",\"bizDate\":\"2026/10/2\"}"));

        List<Map<String, Object>> matched = filter(definition, condition, rows);

        assertThat(matched).as("NUMBER 10=10.0 且 DATE Excel 文本=ISO").hasSize(1);
        assertThat(matched.getFirst()).containsEntry("amount", "10").containsEntry("bizDate", "2026/10/1");
    }

    @Test
    void exportFilterSkipsLiteralNullJsonRowAndKeepsMatchingObjectRow() throws Exception {
        ConfigDefinition definition = definition();
        QueryCondition condition = new QueryCondition();
        condition.setFields(List.of(field("amount", "EQ", "10.0")));
        List<ConfigDataRow> rows = List.of(
                row("null-json", "null"),
                row("r1", "{\"amount\":\"10\",\"bizDate\":\"2026/10/1\"}"),
                row("r2", "{\"amount\":\"20\",\"bizDate\":\"2026/10/2\"}"));

        List<Map<String, Object>> matched = filter(definition, condition, rows);

        assertThat(matched).singleElement()
                .satisfies(data -> assertThat(data).containsEntry("amount", "10"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> filter(ConfigDefinition definition, QueryCondition condition,
                                                    List<ConfigDataRow> rows) throws Exception {
        Constructor<?> runnerConstructor = ExportJobRunner.class.getDeclaredConstructors()[0];
        Object[] dependencies = new Object[runnerConstructor.getParameterCount()];
        Class<?>[] parameterTypes = runnerConstructor.getParameterTypes();
        for (int index = 0; index < parameterTypes.length; index++) {
            if (parameterTypes[index] == AppProperties.class) {
                dependencies[index] = new AppProperties();
            }
        }
        ExportJobRunner runner = (ExportJobRunner) runnerConstructor.newInstance(dependencies);

        Class<?> itemState = Class.forName(ExportJobRunner.class.getName() + "$ItemState");
        Constructor<?> itemConstructor = itemState.getDeclaredConstructor();
        itemConstructor.setAccessible(true);
        Object item = itemConstructor.newInstance();

        Method filterRows = ExportJobRunner.class.getDeclaredMethod("filterRows", Job.class, ConfigDefinition.class,
                QueryCondition.class, List.class, Long.class,
                Class.forName(ExportJobRunner.class.getName() + "$RunState"), itemState, List.class);
        filterRows.setAccessible(true);
        return (List<Map<String, Object>>) filterRows.invoke(runner, new Job(), definition, condition, rows, 1L,
                null, item, new ArrayList<Map<String, Object>>());
    }

    private static ConfigDefinition definition() {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("E_TYPED");
        definition.setName("E_TYPED");
        definition.setFields(List.of(
                fieldType("amount", ConfigField.FieldType.NUMBER),
                fieldType("bizDate", ConfigField.FieldType.DATE)));
        return definition;
    }

    private static ConfigField fieldType(String code, ConfigField.FieldType type) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(code);
        field.setFieldType(type);
        return field;
    }

    private static QueryCondition.FieldCondition field(String code, String operator, Object value) {
        QueryCondition.FieldCondition field = new QueryCondition.FieldCondition();
        field.setFieldCode(code);
        field.setOperator(operator);
        field.setValue(value);
        return field;
    }

    private static ConfigDataRow row(String key, String json) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode("E_TYPED");
        row.setScopeType("GLOBAL");
        row.setRowKey(key);
        row.setDataJson(json);
        return row;
    }
}
