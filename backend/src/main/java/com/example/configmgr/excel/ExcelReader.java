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
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.apache.poi.xssf.model.SharedStrings;
import org.apache.poi.xssf.model.Styles;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.springframework.stereotype.Service;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ExcelReader {

    @FunctionalInterface
    public interface RowConsumer {
        void accept(int sourceRowIndex, Map<String, Object> row) throws Exception;
    }

    /**
     * 从磁盘存储键直接打开 OPC 包（不把整个 xlsx 读成 byte[]），单次事件式解析并逐行回调；
     * sourceRowIndex 为 1-based 源 Excel 行号（表头第 1 行，首数据行第 2 行）。
     */
    public void read(ConfigDefinition def, Path file, RowConsumer consumer) throws Exception {
        try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ)) {
            readPackage(def, pkg, consumer);
        }
    }

    private void readPackage(ConfigDefinition def, OPCPackage pkg, RowConsumer consumer) throws Exception {
        XSSFReader reader = new XSSFReader(pkg);
        reader.setUseReadOnlySharedStringsTable(true);
        SharedStrings strings = reader.getSharedStringsTable();
        Styles styles = reader.getStylesTable();
        DataFormatter formatter = new DataFormatter();
        SheetIndex index = readWorkbookSheets(reader);
        if (!index.dataFound()) {
            throw new CodedIllegalArgumentException(ErrorCodes.EXCEL_SHEET_NOT_FOUND, "Data worksheet not found");
        }
        MetaSheet meta = index.metaFound()
                ? readMetaSheet(reader, index.metaRelId(), strings, styles, formatter) : null;
        List<String> fieldCodes = meta == null ? null : meta.fieldCodes();
        if (meta != null) {
            requireMetaDefCode(def, meta.defCode());
        }
        DataSheetHandler handler = new DataSheetHandler(def, fieldCodes, consumer);
        try {
            try (InputStream in = reader.getSheet(index.dataRelId())) {
                parseSheet(in, styles, strings, formatter, handler);
            }
        } catch (RowConsumerException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
        if (CollectionUtils.isEmpty(handler.fieldCodes())) {
            throw new CodedIllegalArgumentException(ErrorCodes.EXCEL_COLUMN_MAPPING_INVALID,
                    "Unable to resolve file column mapping; check the file format");
        }
    }

    private SheetIndex readWorkbookSheets(XSSFReader reader) throws Exception {
        WorkbookSheetHandler handler = new WorkbookSheetHandler();
        XMLReader parser = XMLHelper.newXMLReader();
        parser.setContentHandler(handler);
        try (InputStream in = reader.getWorkbookData()) {
            parser.parse(new InputSource(in));
        }
        return new SheetIndex(handler.metaFound, handler.metaRelId, handler.dataFound, handler.dataRelId);
    }

    private MetaSheet readMetaSheet(XSSFReader reader, String relId, SharedStrings strings,
                                    Styles styles, DataFormatter formatter) throws Exception {
        MetaHandler handler = new MetaHandler();
        try (InputStream in = reader.getSheet(relId)) {
            parseSheet(in, styles, strings, formatter, handler);
        }
        if (!handler.row1Seen) {
            return null;
        }
        boolean firstIsDefCode = Strings.CS.equals("def_code",
                StringUtils.trim(handler.row0.getOrDefault(0, "")));
        String defCode = firstIsDefCode ? StringUtils.trim(handler.row1.getOrDefault(0, "")) : null;
        List<String> codes = new ArrayList<>();
        for (int c = 0; c <= handler.row1MaxCol; c++) {
            if (c == 0 && firstIsDefCode) {
                continue;
            }
            codes.add(StringUtils.trim(handler.row1.getOrDefault(c, "")));
        }
        return new MetaSheet(codes, defCode);
    }

    private void parseSheet(InputStream in, Styles styles, SharedStrings strings,
                            DataFormatter formatter, XSSFSheetXMLHandler.SheetContentsHandler handler)
            throws Exception {
        XMLReader parser = XMLHelper.newXMLReader();
        parser.setContentHandler(new XSSFSheetXMLHandler(styles, strings, handler, formatter, false));
        parser.parse(new InputSource(in));
    }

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

    private static List<String> headerCodes(ConfigDefinition def, Map<Integer, String> cells) {
        if (MapUtils.isEmpty(cells)) {
            return List.of();
        }
        int maxCol = cells.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
        Map<String, String> labelToCode = new HashMap<>();
        for (ConfigField f : def.getFields()) {
            labelToCode.put(StringUtils.trim(Strings.CS.remove(f.getLabel(), "*")), f.getCode());
            labelToCode.put(f.getCode(), f.getCode());
        }
        List<String> codes = new ArrayList<>();
        for (int c = 0; c <= maxCol; c++) {
            String label = StringUtils.trim(Strings.CS.remove(cells.getOrDefault(c, ""), "*"));
            codes.add(labelToCode.getOrDefault(label, "_unknown_" + c));
        }
        return CollectionUtils.isEmpty(codes) ? List.of() : codes;
    }

    private static String localName(String localName, String qName) {
        if (StringUtils.isNotEmpty(localName)) {
            return localName;
        }
        int colon = qName == null ? -1 : qName.indexOf(':');
        return colon >= 0 ? qName.substring(colon + 1) : qName;
    }

    private static String attribute(Attributes attrs, String wanted) {
        for (int i = 0; i < attrs.getLength(); i++) {
            String name = localName(attrs.getLocalName(i), attrs.getQName(i));
            if (Strings.CS.equals(wanted, name)) {
                return attrs.getValue(i);
            }
        }
        return null;
    }

    private static int columnIndex(String reference) {
        if (StringUtils.isEmpty(reference)) {
            return -1;
        }
        int col = 0;
        int i = 0;
        while (i < reference.length()) {
            char ch = reference.charAt(i);
            if (ch == '$') {
                i++;
                continue;
            }
            if (!Character.isLetter(ch)) {
                break;
            }
            col = col * 26 + (Character.toUpperCase(ch) - 'A' + 1);
            i++;
        }
        return col == 0 ? -1 : col - 1;
    }

    private static void invoke(RowConsumer consumer, int sourceRowIndex, Map<String, Object> row) {
        try {
            consumer.accept(sourceRowIndex, row);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RowConsumerException(e);
        }
    }

    private record MetaSheet(List<String> fieldCodes, String defCode) {
    }

    private record SheetIndex(boolean metaFound, String metaRelId, boolean dataFound, String dataRelId) {
    }

    private static final class RowConsumerException extends RuntimeException {
        RowConsumerException(Throwable cause) {
            super(cause);
        }
    }

    private static final class WorkbookSheetHandler extends DefaultHandler {
        private boolean metaFound;
        private String metaRelId;
        private boolean dataFound;
        private String dataRelId;

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attrs) {
            if (!"sheet".equals(localName(localName, qName))) {
                return;
            }
            String name = attribute(attrs, "name");
            String state = attribute(attrs, "state");
            String relId = attribute(attrs, "id");
            if (StringUtils.isBlank(name) || StringUtils.isBlank(relId)) {
                return;
            }
            if ("_meta".equals(name) && !metaFound) {
                metaFound = true;
                metaRelId = relId;
                return;
            }
            boolean visible = StringUtils.isBlank(state) || Strings.CI.equals("visible", state);
            if (!dataFound && visible && !Strings.CS.startsWith(name, "_")) {
                dataFound = true;
                dataRelId = relId;
            }
        }
    }

    private static final class MetaHandler implements XSSFSheetXMLHandler.SheetContentsHandler {
        private final Map<Integer, String> row0 = new HashMap<>();
        private final Map<Integer, String> row1 = new HashMap<>();
        private boolean row1Seen;
        private int row1MaxCol = -1;
        private int currentRow = -1;

        @Override
        public void startRow(int rowNum) {
            currentRow = rowNum;
        }

        @Override
        public void endRow(int rowNum) {
            if (rowNum == 1) {
                row1Seen = true;
            }
        }

        @Override
        public void cell(String cellReference, String formattedValue, XSSFComment comment) {
            int col = columnIndex(cellReference);
            if (col < 0) {
                return;
            }
            String value = formattedValue == null ? "" : formattedValue;
            if (currentRow == 0) {
                row0.put(col, value);
            } else if (currentRow == 1) {
                row1.put(col, value);
                row1MaxCol = Math.max(row1MaxCol, col);
            }
        }
    }

    private static final class DataSheetHandler implements XSSFSheetXMLHandler.SheetContentsHandler {
        private final ConfigDefinition def;
        private final RowConsumer consumer;
        private List<String> fieldCodes;
        private final Map<Integer, String> cells = new LinkedHashMap<>();
        private int currentRow = -1;

        DataSheetHandler(ConfigDefinition def, List<String> fieldCodes, RowConsumer consumer) {
            this.def = def;
            this.fieldCodes = fieldCodes;
            this.consumer = consumer;
        }

        List<String> fieldCodes() {
            return fieldCodes;
        }

        @Override
        public void startRow(int rowNum) {
            currentRow = rowNum;
            cells.clear();
        }

        @Override
        public void endRow(int rowNum) {
            if (rowNum == 0) {
                if (fieldCodes == null) {
                    fieldCodes = headerCodes(def, cells);
                }
                return;
            }
            if (CollectionUtils.isEmpty(fieldCodes)) {
                return;
            }
            Map<String, Object> rowData = rowData(fieldCodes);
            if (MapUtils.isNotEmpty(rowData)) {
                invoke(consumer, rowNum + 1, rowData);
            }
        }

        private Map<String, Object> rowData(List<String> codes) {
            Map<String, Object> rowData = new LinkedHashMap<>();
            for (int c = 0; c < CollectionUtils.size(codes); c++) {
                String code = codes.get(c);
                if (StringUtils.isBlank(code) || Strings.CS.startsWith(code, "_")) {
                    continue;
                }
                String value = StringUtils.trimToNull(cells.get(c));
                if (value != null) {
                    rowData.put(code, value);
                }
            }
            return rowData;
        }

        @Override
        public void cell(String cellReference, String formattedValue, XSSFComment comment) {
            int col = columnIndex(cellReference);
            if (col >= 0) {
                cells.put(col, formattedValue == null ? "" : formattedValue);
            }
        }
    }
}
