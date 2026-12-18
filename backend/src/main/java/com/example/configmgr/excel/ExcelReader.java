package com.example.configmgr.excel;

import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ExcelReader {

    /**
     * Read rows from an Excel file. Returns list of data maps keyed by field code.
     * Reads _meta sheet first to determine column mapping; falls back to header text matching.
     */
    public List<Map<String, Object>> read(ConfigDefinition def, byte[] fileBytes) throws Exception {
        List<Map<String, Object>> result;
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(fileBytes))) {
            Sheet dataSheet = findDataSheet(wb);
            if (dataSheet == null) {
                throw new CodedIllegalArgumentException(ErrorCodes.EXCEL_SHEET_NOT_FOUND, "Data worksheet not found");
            }

            // Try to find column mapping from _meta sheet
            MetaSheet meta = readMetaSheet(wb);
            List<String> fieldCodes = meta == null ? null : meta.fieldCodes();
            if (meta != null) {
                requireMetaDefCode(def, meta.defCode());
            }
            if (fieldCodes == null) {
                fieldCodes = readHeaderRow(dataSheet, def);
            }
            if (CollectionUtils.isEmpty(fieldCodes)) {
                throw new CodedIllegalArgumentException(ErrorCodes.EXCEL_COLUMN_MAPPING_INVALID,
                        "Unable to resolve file column mapping; check the file format");
            }

            FormulaEvaluator evaluator = wb.getCreationHelper().createFormulaEvaluator();
            DataFormatter formatter = new DataFormatter();
            result = readDataRows(dataSheet, fieldCodes, evaluator, formatter);
        }
        return CollectionUtils.isEmpty(result) ? List.of() : result;
    }

    private List<Map<String, Object>> readDataRows(Sheet dataSheet, List<String> fieldCodes,
                                                   FormulaEvaluator evaluator, DataFormatter formatter) {
        List<Map<String, Object>> result = new ArrayList<>();
        // Start from row 1 (skip header row 0)
        for (int r = 1; r <= dataSheet.getLastRowNum(); r++) {
            Row row = dataSheet.getRow(r);
            if (row == null || isRowEmpty(row, formatter)) {
                continue;
            }

            Map<String, Object> rowData = new LinkedHashMap<>();
            for (int c = 0; c < CollectionUtils.size(fieldCodes); c++) {
                String code = fieldCodes.get(c);
                if (StringUtils.isBlank(code) || Strings.CS.startsWith(code, "_")) {
                    continue;
                }
                Cell cell = row.getCell(c);
                Object value = getCellValue(cell, formatter, evaluator);
                if (value != null) {
                    rowData.put(code, value);
                }
            }
            if (MapUtils.isNotEmpty(rowData)) {
                result.add(rowData);
            }
        }
        return result;
    }

    /**
     * 读取 {@code _meta}：def_code（旧文件可能缺）+ 数据列映射。
     *
     * <p>R3-25：第 0 列本来就是为了"这份文件属于哪个配置定义"写的，读取端必须把它交给
     * {@link #requireMetaDefCode} 比对，而不是只跳过后静默丢掉。
     */
    private MetaSheet readMetaSheet(XSSFWorkbook wb) {
        Sheet meta = wb.getSheet("_meta");
        if (meta == null) {
            return null;
        }
        Row row = meta.getRow(1); // row 0 = headers, row 1 = values
        if (row == null) {
            return null;
        }
        DataFormatter fmt = new DataFormatter();
        // 模板第 0 列是 def_code 元信息列（row0 标签为 "def_code"），跳过以保证与数据列对齐
        Row labelRow = meta.getRow(0);
        boolean firstIsDefCode = labelRow != null
                && Strings.CS.equals("def_code", StringUtils.trim(fmt.formatCellValue(labelRow.getCell(0))));
        String defCode = firstIsDefCode ? StringUtils.trim(fmt.formatCellValue(row.getCell(0))) : null;
        List<String> codes = new ArrayList<>();
        for (int c = 0; c < row.getLastCellNum(); c++) {
            if (c == 0 && firstIsDefCode) {
                continue;
            }
            codes.add(StringUtils.trim(fmt.formatCellValue(row.getCell(c))));
        }
        return new MetaSheet(codes, defCode);
    }

    /**
     * R3-25：{@code _meta.def_code} 必须与本次读取的目标定义一致 —— A 配置的文件改名/套错模板
     * 当 B 上传时立即失败，而不是把对不上的列全丢成 {@code _unknown_*}、0 行后判成功。
     * 没有 {@code _meta} 或旧文件未写 def_code 时不做比对（沿用既有表头映射回退）。
     */
    private void requireMetaDefCode(ConfigDefinition def, String metaDefCode) {
        if (StringUtils.isBlank(metaDefCode)) {
            return;
        }
        if (ObjectUtils.notEqual(metaDefCode, def.getCode())) {
            throw new CodedIllegalArgumentException(ErrorCodes.EXCEL_COLUMN_MAPPING_INVALID,
                    "Configuration definition mismatch: file = " + metaDefCode + ", target = " + def.getCode()
                            + "; upload a file that matches the selected configuration");
        }
    }

    /**
     * {@code _meta} 的读取结果：def_code（可能缺失）+ 数据列映射。
     */
    private record MetaSheet(List<String> fieldCodes, String defCode) {
    }

    private List<String> readHeaderRow(Sheet dataSheet, ConfigDefinition def) {
        Row header = dataSheet.getRow(0);
        if (header == null) {
            return List.of();
        }

        // Build label -> code map
        Map<String, String> labelToCode = new HashMap<>();
        for (ConfigField f : def.getFields()) {
            labelToCode.put(StringUtils.trim(Strings.CS.remove(f.getLabel(), "*")), f.getCode());
            labelToCode.put(f.getCode(), f.getCode());
        }

        DataFormatter fmt = new DataFormatter();
        List<String> codes = new ArrayList<>();
        for (int c = 0; c < header.getLastCellNum(); c++) {
            String label = StringUtils.trim(Strings.CS.remove(fmt.formatCellValue(header.getCell(c)), "*"));
            codes.add(labelToCode.getOrDefault(label, "_unknown_" + c));
        }
        return CollectionUtils.isEmpty(codes) ? List.of() : codes;
    }

    private Sheet findDataSheet(XSSFWorkbook wb) {
        for (int i = 0; i < wb.getNumberOfSheets(); i++) {
            String name = wb.getSheetName(i);
            if (!Strings.CS.startsWith(name, "_") && !wb.isSheetHidden(i)) {
                return wb.getSheetAt(i);
            }
        }
        return null;
    }

    private Object getCellValue(Cell cell, DataFormatter fmt, FormulaEvaluator evaluator) {
        if (cell == null) {
            return null;
        }
        return StringUtils.trimToNull(fmt.formatCellValue(cell, evaluator));
    }

    private boolean isRowEmpty(Row row, DataFormatter fmt) {
        for (int c = row.getFirstCellNum(); c < row.getLastCellNum(); c++) {
            if (StringUtils.isNotBlank(fmt.formatCellValue(row.getCell(c)))) {
                return false;
            }
        }
        return true;
    }
}
