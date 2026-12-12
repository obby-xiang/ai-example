package com.example.configmgr.excel;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFClientAnchor;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.apache.poi.xssf.usermodel.XSSFDataValidation;
import org.apache.poi.xssf.usermodel.XSSFDataValidationConstraint;
import org.apache.poi.xssf.usermodel.XSSFDataValidationHelper;
import org.apache.poi.xssf.usermodel.XSSFDrawing;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Service
public class ExcelTemplateBuilder {

    /**
     * Generate a template xlsx for a config definition.
     * Includes header row, data validation, _meta hidden sheet, _dict hidden sheet.
     */
    public byte[] build(ConfigDefinition def) throws Exception {
        List<ConfigField> fields = def.getFields();
        if (fields == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "Definition fields must not be null");
        }
        List<Optional<List<Map<String, String>>>> enumOptions = parseEnumOptions(fields);
        try (XSSFWorkbook wb = new XSSFWorkbook()) {
            XSSFSheet dataSheet = wb.createSheet(def.getName());

            // Header row
            XSSFRow header = dataSheet.createRow(0);
            CellStyle headerStyle = createHeaderStyle(wb);
            for (int c = 0; c < CollectionUtils.size(fields); c++) {
                ConfigField f = fields.get(c);
                XSSFCell cell = header.createCell(c);
                cell.setCellValue((f.isRequired() ? "*" : "") + f.getLabel());
                cell.setCellStyle(headerStyle);
                dataSheet.setColumnWidth(c, 20 * 256);

                // Add comment with field description
                String comment = buildComment(f);
                if (StringUtils.isNotBlank(comment)) {
                    XSSFDrawing drawing = dataSheet.createDrawingPatriarch();
                    XSSFClientAnchor anchor = drawing.createAnchor(0, 0, 0, 0, c, 0, c + 2, 4);
                    XSSFComment xcomment = drawing.createCellComment(anchor);
                    xcomment.setString(wb.getCreationHelper().createRichTextString(comment));
                    xcomment.setAuthor("系统");
                    cell.setCellComment(xcomment);
                }
            }

            // Add _dict sheet for ENUM options (hidden)
            addDictSheet(wb, fields, enumOptions);

            // Data validation for ENUM fields
            addDataValidations(wb, dataSheet, enumOptions);

            // Add _meta sheet (hidden)
            addMetaSheet(wb, fields, def.getCode());

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    private void addDictSheet(XSSFWorkbook wb, List<ConfigField> fields,
                              List<Optional<List<Map<String, String>>>> enumOptions) {
        XSSFSheet dict = wb.createSheet("_dict");
        wb.setSheetHidden(wb.getSheetIndex("_dict"), true);
        int col = 0;
        for (int fieldIndex = 0; fieldIndex < CollectionUtils.size(fields); fieldIndex++) {
            Optional<List<Map<String, String>>> maybeOptions = enumOptions.get(fieldIndex);
            if (maybeOptions.isEmpty()) {
                continue;
            }
            List<Map<String, String>> opts = maybeOptions.get();
            ConfigField f = fields.get(fieldIndex);
            XSSFRow labelRow = dict.getRow(0);
            if (labelRow == null) {
                labelRow = dict.createRow(0);
            }
            labelRow.createCell(col).setCellValue(f.getCode());
            for (int i = 0; i < CollectionUtils.size(opts); i++) {
                XSSFRow row = dict.getRow(i + 1);
                if (row == null) {
                    row = dict.createRow(i + 1);
                }
                Map<String, String> option = opts.get(i);
                Object val = ObjectUtils.getIfNull(option.get("label"), () -> option.get("value"));
                row.createCell(col).setCellValue(Objects.toString(val, ""));
            }
            col++;
        }
    }

    private void addDataValidations(XSSFWorkbook wb, XSSFSheet dataSheet,
                                    List<Optional<List<Map<String, String>>>> enumOptions) {
        XSSFSheet dict = wb.getSheet("_dict");
        if (dict == null) {
            return;
        }
        XSSFDataValidationHelper dvHelper = new XSSFDataValidationHelper(dataSheet);

        int dictCol = 0;
        for (int c = 0; c < CollectionUtils.size(enumOptions); c++) {
            Optional<List<Map<String, String>>> maybeOptions = enumOptions.get(c);
            if (maybeOptions.isEmpty()) {
                continue;
            }
            List<Map<String, String>> opts = maybeOptions.get();
            int optCount = CollectionUtils.size(opts);
            String dictSheetName = "_dict";
            String formula = "'" + dictSheetName + "'!$" + CellReference.convertNumToColString(dictCol)
                    + "$2:$" + CellReference.convertNumToColString(dictCol) + "$" + (optCount + 1);

            CellRangeAddressList addressList = new CellRangeAddressList(1, 1000, c, c);
            XSSFDataValidationConstraint constraint = (XSSFDataValidationConstraint)
                    dvHelper.createFormulaListConstraint(formula);
            XSSFDataValidation dv = (XSSFDataValidation) dvHelper.createValidation(constraint, addressList);
            dv.setSuppressDropDownArrow(false);
            dv.setShowErrorBox(true);
            dv.createErrorBox("无效值", "请从下拉列表中选择有效值");
            dataSheet.addValidationData(dv);
            dictCol++;
        }
    }

    private static List<Optional<List<Map<String, String>>>> parseEnumOptions(List<ConfigField> fields) {
        List<Optional<List<Map<String, String>>>> parsed = new ArrayList<>(CollectionUtils.size(fields));
        for (ConfigField field : fields) {
            parsed.add(parseEnumOptions(field));
        }
        return parsed;
    }

    /**
     * 解析一次 ENUM 的 optionsJson，供 _dict 与 validation 共用；empty = 非 ENUM 或未配置，
     * 空列表 = ENUM 已配置但没有任何选项。
     */
    private static Optional<List<Map<String, String>>> parseEnumOptions(ConfigField field) {
        if (field.getFieldType() != ConfigField.FieldType.ENUM || field.getOptionsJson() == null) {
            return Optional.empty();
        }
        try {
            List<Map<String, String>> options = AiJsonUtils.OBJECT_MAPPER.readValue(field.getOptionsJson(),
                    new TypeReference<List<Map<String, String>>>() {
                    });
            if (options == null || options.contains(null)) {
                throw invalidOptions(field, null);
            }
            return Optional.of(options);
        } catch (JsonProcessingException ex) {
            throw invalidOptions(field, ex);
        }
    }

    private static CodedIllegalArgumentException invalidOptions(ConfigField field, Throwable cause) {
        String message = "optionsJson must be a JSON array of objects: " + field.getCode();
        return cause == null
                ? new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT, message)
                : new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT, message, cause);
    }

    private void addMetaSheet(XSSFWorkbook wb, List<ConfigField> fields, String defCode) {
        XSSFSheet meta = wb.createSheet("_meta");
        wb.setSheetHidden(wb.getSheetIndex("_meta"), true);
        XSSFRow labelRow = meta.createRow(0);
        XSSFRow codeRow = meta.createRow(1);
        labelRow.createCell(0).setCellValue("def_code");
        codeRow.createCell(0).setCellValue(defCode);
        for (int i = 0; i < CollectionUtils.size(fields); i++) {
            labelRow.createCell(i + 1).setCellValue(fields.get(i).getLabel());
            codeRow.createCell(i + 1).setCellValue(fields.get(i).getCode());
        }
    }

    private CellStyle createHeaderStyle(XSSFWorkbook wb) {
        CellStyle style = wb.createCellStyle();
        Font font = wb.createFont();
        font.setBold(true);
        style.setFont(font);
        style.setFillForegroundColor(IndexedColors.LIGHT_CORNFLOWER_BLUE.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return style;
    }

    private String buildComment(ConfigField f) {
        StringBuilder sb = new StringBuilder();
        sb.append("类型: ").append(f.getFieldType().name());
        if (f.isRequired()) {
            sb.append("\n必填: 是");
        }
        if (f.isKey()) {
            sb.append("\n主键: 是");
        }
        if (f.getRefDefCode() != null) {
            sb.append("\n引用: ").append(f.getRefDefCode()).append(".").append(f.getRefFieldCode());
        }
        return sb.toString();
    }

}
