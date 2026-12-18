package com.example.configmgr.excel;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExcelReaderReadTest {

    private final ExcelTemplateBuilder templateBuilder = new ExcelTemplateBuilder();

    private final ExcelReader reader = new ExcelReader();

    private static ConfigField field(String code, String label) {
        ConfigField field = new ConfigField();
        field.setCode(code);
        field.setLabel(label);
        field.setFieldType(ConfigField.FieldType.STRING);
        return field;
    }

    private static ConfigDefinition definition(String code, String name, ConfigField... fields) {
        ConfigDefinition def = new ConfigDefinition();
        def.setCode(code);
        def.setName(name);
        def.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
        def.setFields(new ArrayList<>(List.of(fields)));
        return def;
    }

    private static void setRow(Sheet sheet, int rowIndex, String... values) {
        Row row = sheet.createRow(rowIndex);
        for (int c = 0; c < values.length; c++) {
            row.createCell(c).setCellValue(values[c]);
        }
    }

    private static byte[] mutate(byte[] template, String sheetName, java.util.function.Consumer<Sheet> change)
            throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(template))) {
            change.accept(wb.getSheet(sheetName));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void emptyFieldCodesFailsWithColumnMappingInvalid() throws Exception {
        ConfigDefinition currency = definition("CURRENCY", "货币字典");
        byte[] workbook;
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            wb.createSheet(currency.getName());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            workbook = out.toByteArray();
        }

        assertThatThrownBy(() -> reader.read(currency, workbook))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        e -> assertThat(e.getCode()).isEqualTo(ErrorCodes.EXCEL_COLUMN_MAPPING_INVALID));
    }

    @Test
    void emptyRowsAreSkipped() throws Exception {
        ConfigDefinition currency = definition("CURRENCY", "货币字典", field("currencyCode", "货币代码"));
        byte[] file = mutate(templateBuilder.build(currency), currency.getName(), sheet -> {
            setRow(sheet, 1, "CNY");
            setRow(sheet, 2, "   ");
            Row third = sheet.createRow(3);
            third.createCell(0).setCellValue("");
            setRow(sheet, 5, "USD");
        });

        assertThat(reader.read(currency, file))
                .containsExactly(Map.of("currencyCode", "CNY"), Map.of("currencyCode", "USD"));
    }

    @Test
    void emptyResultReturnsEmptyList() throws Exception {
        ConfigDefinition currency = definition("CURRENCY", "货币字典", field("currencyCode", "货币代码"));
        byte[] file = templateBuilder.build(currency);

        List<Map<String, Object>> rows = reader.read(currency, file);

        assertThat(rows).isEmpty();
        assertThat(rows).isEqualTo(List.of());
    }

    @Test
    void blankColumnCodeIsSkipped() throws Exception {
        ConfigDefinition currency = definition("CURRENCY", "货币字典",
                field("currencyCode", "货币代码"), field("", "空列"), field("currencyName", "货币名称"));
        byte[] file = mutate(templateBuilder.build(currency), currency.getName(),
                sheet -> setRow(sheet, 1, "CNY", "SECRET", "人民币"));

        assertThat(reader.read(currency, file))
                .containsExactly(Map.of("currencyCode", "CNY", "currencyName", "人民币"));
    }

    @Test
    void underscorePrefixedColumnCodeIsSkipped() throws Exception {
        ConfigDefinition currency = definition("CURRENCY", "货币字典",
                field("currencyCode", "货币代码"), field("_internal", "内部列"), field("currencyName", "货币名称"));
        byte[] file = mutate(templateBuilder.build(currency), currency.getName(),
                sheet -> setRow(sheet, 1, "CNY", "SECRET", "人民币"));

        assertThat(reader.read(currency, file))
                .containsExactly(Map.of("currencyCode", "CNY", "currencyName", "人民币"));
    }
}
