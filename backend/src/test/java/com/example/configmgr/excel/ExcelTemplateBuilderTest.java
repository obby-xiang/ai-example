package com.example.configmgr.excel;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.entity.ConfigField.FieldType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExcelTemplateBuilderTest {

    private final ExcelTemplateBuilder builder = new ExcelTemplateBuilder();

    @Test
    void enumDictionaryValidationAndFieldCommentsKeepTheirStructure() throws Exception {
        ConfigField field = new ConfigField();
        field.setDefCode("DOC");
        field.setCode("status");
        field.setLabel("状态");
        field.setFieldType(FieldType.ENUM);
        field.setRequired(true);
        field.setKey(true);
        field.setRefDefCode("STATUS_DICT");
        field.setRefFieldCode("statusCode");
        field.setOptionsJson("[{\"value\":\"A\",\"label\":\"启用\"},{\"value\":\"D\",\"label\":\"停用\"}]");
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("DOC");
        definition.setName("文档");
        definition.setFields(List.of(field));

        byte[] bytes = builder.build(definition);

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertThat(workbook.getSheet("_dict").getRow(0).getCell(0).getStringCellValue()).isEqualTo("status");
            assertThat(workbook.getSheet("_dict").getRow(1).getCell(0).getStringCellValue()).isEqualTo("启用");
            assertThat(workbook.getSheet("_dict").getRow(2).getCell(0).getStringCellValue()).isEqualTo("停用");
            assertThat(workbook.getSheet("文档").getRow(0).getCell(0).getCellComment().getString().getString())
                    .contains("必填: 是")
                    .contains("主键: 是")
                    .contains("引用: STATUS_DICT.statusCode");
            assertThat(workbook.getSheet("文档").getDataValidations().size()).isEqualTo(1);
        }
    }

    @Test
    void invalidOptionsJsonFailsInsteadOfGeneratingEmptyDictionary() {
        ConfigField field = new ConfigField();
        field.setDefCode("DOC");
        field.setCode("status");
        field.setLabel("状态");
        field.setFieldType(FieldType.ENUM);
        field.setOptionsJson("{\"value\":\"A\"}");
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("DOC");
        definition.setName("文档");
        definition.setFields(List.of(field));

        assertThatThrownBy(() -> builder.build(definition))
                .isInstanceOfSatisfying(CodedIllegalArgumentException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ErrorCodes.ILLEGAL_ARGUMENT));
    }

    @Test
    void emptyFieldListStillBuildsTemplate() throws Exception {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("EMPTY");
        definition.setName("空定义");
        definition.setFields(List.of());

        byte[] bytes = builder.build(definition);

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertThat(workbook.getSheet("空定义")).isNotNull();
            assertThat((Object) workbook.getSheet("空定义").getRow(0)).isNotNull();
            assertThat(workbook.getSheet("_dict")).isNotNull();
            assertThat(workbook.getSheet("_meta")).isNotNull();
            assertThat(workbook.getSheet("_meta").getRow(1).getCell(0).getStringCellValue()).isEqualTo("EMPTY");
        }
    }

    @Test
    void enumWithEmptyOptionsKeepsItsDictionaryColumnWithoutRows() throws Exception {
        ConfigField field = new ConfigField();
        field.setDefCode("DOC");
        field.setCode("status");
        field.setLabel("状态");
        field.setFieldType(FieldType.ENUM);
        field.setOptionsJson("[]");
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("DOC");
        definition.setName("文档");
        definition.setFields(List.of(field));

        byte[] bytes = builder.build(definition);

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertThat(workbook.getSheet("_dict").getRow(0).getCell(0).getStringCellValue())
                    .as("成功空集仍占一列（与不可用区分）")
                    .isEqualTo("status");
            assertThat((Object) workbook.getSheet("_dict").getRow(1)).as("空集没有数据行").isNull();
        }
    }

    @Test
    void openStringSuggestionsDoNotCreateDictionaryValidationAndAllowGst() throws Exception {
        ConfigField field = new ConfigField();
        field.setDefCode("MERP_HTAX_SS_050");
        field.setCode("taxCategoryType");
        field.setLabel("税种类型");
        field.setFieldType(FieldType.STRING);
        field.setRequired(true);
        field.setOptionsJson("[{\"value\":\"VAT\",\"label\":\"增值税\"}]");
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("MERP_HTAX_SS_050");
        definition.setName("税种");
        definition.setFields(List.of(field));

        byte[] bytes = builder.build(definition);

        try (XSSFWorkbook workbook = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            assertThat(workbook.getSheet("税种").getDataValidations().size()).isZero();
            assertThat((Object) workbook.getSheet("_dict").getRow(0)).isNull();
            assertThat(workbook.getSheet("税种").getRow(0).getCell(0).getCellComment().getString().getString())
                    .contains("类型: STRING");
            workbook.getSheet("税种").createRow(1).createCell(0).setCellValue("GST");
            assertThat(workbook.getSheet("税种").getRow(1).getCell(0).getStringCellValue()).isEqualTo("GST");
        }
    }
}
