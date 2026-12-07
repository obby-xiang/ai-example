package com.example.configmgr.excel;

import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExcelWriterTest {

    @Test
    void writesRelativeFileNameWithoutParentAndCanBeReopened() throws Exception {
        String fileName = "excel-writer-relative-" + System.nanoTime() + ".xlsx";
        Path file = Path.of(fileName);
        try {
            new ExcelWriter().write(definition(), List.of(), fileName);

            assertThat(file).exists();
            try (InputStream in = Files.newInputStream(file);
                 XSSFWorkbook workbook = new XSSFWorkbook(in)) {
                assertThat(workbook.getSheet("空定义")).isNotNull();
                assertThat(workbook.getSheet("空定义").getLastRowNum()).isZero();
                Row header = workbook.getSheet("空定义").getRow(0);
                assertThat(header.getCell(0).getStringCellValue()).isEqualTo("*金额");
                assertThat(workbook.getSheet("_meta").getRow(1).getCell(0).getStringCellValue())
                        .isEqualTo("EMPTY");
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static ConfigDefinition definition() {
        ConfigDefinition definition = new ConfigDefinition();
        definition.setCode("EMPTY");
        definition.setName("空定义");
        ConfigField field = new ConfigField();
        field.setDefCode("EMPTY");
        field.setCode("amount");
        field.setLabel("金额");
        field.setFieldType(ConfigField.FieldType.NUMBER);
        field.setRequired(true);
        definition.setFields(new ArrayList<>(List.of(field)));
        return definition;
    }
}
