package com.example.configmgr.ai.excel;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.form.FormIssue;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * AI Excel 工具的参数与结果白名单守卫（下发前 + 回灌前）。
 *
 * <p>这些工具只在 excel-editor 页面披露和执行；这里的校验只按工具名/字段白名单判定，
 * 不信任模型给前端的内容。成功结果只允许规格字段，禁止任何 D3/D4 嵌套内容。
 */
@Slf4j
@Component
public class ExcelToolGuard implements FrontendToolGuard {

    public static final String ARGUMENTS_REJECTED = "EXCEL_TOOL_ARGUMENTS_REJECTED";

    public static final String RESULT_REJECTED = "EXCEL_TOOL_RESULT_REJECTED";

    private static final Set<String> EXCEL_TOOLS = Set.of(AiToolNames.EXCEL_NAVIGATE, AiToolNames.EXCEL_STATE,
            AiToolNames.EXCEL_EDIT, AiToolNames.EXCEL_HISTORY, AiToolNames.EXCEL_FIND, AiToolNames.EXCEL_REPLACE);

    private static final Set<String> NAVIGATE_ARGS = Set.of("workbookId", "sheetName", "sheetIndex", "range");

    private static final Set<String> STATE_ARGS = Set.of("workbookId", "sheetName", "sheetIndex", "range", "target",
            "maxRows");

    private static final Set<String> EDIT_ARGS = Set.of("workbookId", "sheetName", "sheetIndex", "operations");

    private static final Set<String> EDIT_ACTIONS = Set.of("SET_VALUES", "CLEAR_VALUES", "INSERT_ROWS",
            "DELETE_ROWS", "PAD", "UPPER", "LOWER", "FILL_DOWN", "COPY_RANGE");

    private static final Set<String> HISTORY_ARGS = Set.of("action", "steps");

    private static final Set<String> FIND_ARGS = Set.of("workbookId", "sheetName", "sheetIndex", "range",
            "searchString", "matchCase", "wholeCell", "useWildcard", "searchTarget", "searchOrder");

    private static final Set<String> REPLACE_ARGS = Set.of("workbookId", "sheetName", "sheetIndex", "range",
            "searchString", "matchCase", "wholeCell", "useWildcard", "searchTarget", "searchOrder", "replacement");

    private static final Set<String> RANGE_KEYS = Set.of("row", "col", "rowCount", "colCount");

    private static final Set<String> SEARCH_TARGETS = Set.of("VALUE", "TEXT", "FORMULA");

    private static final Set<String> SEARCH_ORDERS = Set.of("ROW", "COLUMN");

    private static final Set<String> REJECTED_CODES = Set.of("EXCEL_FIND_PAGE_LIMIT_EXCEEDED",
            "EXCEL_REPLACE_CELL_LIMIT_EXCEEDED", "EXCEL_REPLACE_UPDATE_LIMIT_EXCEEDED",
            "EXCEL_HISTORY_CAPACITY_EXHAUSTED", "EXCEL_STATE_LIMIT_EXCEEDED", "EXCEL_EDIT_LIMIT_EXCEEDED");

    private static final Set<String> STATE_RESULT_KEYS = Set.of("status", "workbookId", "activeSheet", "sheets",
            "headerRows", "dataStartRow", "columns", "mergedRegions", "dataRowCount", "colCount", "headerStatus",
            "truncated", "sample");

    private static final Set<String> STATE_REQUIRED_KEYS = Set.of("status", "workbookId", "activeSheet", "sheets",
            "headerRows", "dataStartRow", "columns", "mergedRegions", "dataRowCount", "colCount", "headerStatus");

    private static final Set<String> STATE_SHEET_KEYS = Set.of("sheetName", "sheetIndex", "dataRowCount", "colCount",
            "registered");

    private static final Set<String> STATE_COLUMN_KEYS = Set.of("col", "letter", "name", "headerPath");

    private static final Set<String> STATE_MERGED_KEYS = Set.of("row", "col", "rowCount", "colCount", "text");

    private static final Set<String> STATE_SAMPLE_KEYS = Set.of("range", "target", "rows", "truncated");

    private static final Set<String> STATE_SAMPLE_REQUIRED_KEYS = Set.of("range", "target", "rows");

    private static final Set<String> HEADER_STATUSES = Set.of("RESOLVED", "UNRESOLVED");

    @Override
    public boolean canSupport(String toolName) {
        return toolName != null && EXCEL_TOOLS.contains(toolName);
    }

    @Override
    public Verdict inspectArguments(String argumentsJson) {
        return Verdict.reject(ARGUMENTS_REJECTED, "缺少工具名，无法复核 Excel 工具入参。",
                List.of("必须显式提供工具名"));
    }

    @Override
    public Verdict inspectArguments(String toolName, String argumentsJson) {
        if (!canSupport(toolName)) {
            return Verdict.reject(ARGUMENTS_REJECTED, "非 Excel 工具，未复核。", List.of("工具名不在白名单"));
        }
        JsonNode args = parseObject(argumentsJson, toolName, "arguments");
        if (args == null) {
            return rejectArgs(List.of("工具参数无法解析为 JSON 对象"));
        }
        List<String> issues = new ArrayList<>();
        requireKnownKeys(args, allowedArguments(toolName), issues);
        switch (toolName) {
            case AiToolNames.EXCEL_NAVIGATE -> validateNavigate(args, issues);
            case AiToolNames.EXCEL_STATE -> validateState(args, issues);
            case AiToolNames.EXCEL_EDIT -> validateEdit(args, issues);
            case AiToolNames.EXCEL_HISTORY -> validateHistory(args, issues);
            case AiToolNames.EXCEL_FIND -> validateFindLike(args, issues, false);
            case AiToolNames.EXCEL_REPLACE -> validateFindLike(args, issues, true);
            default -> issues.add("未知的 Excel 工具");
        }
        return issues.isEmpty() ? Verdict.accept() : rejectArgs(issues);
    }

    private static Set<String> allowedArguments(String toolName) {
        return switch (toolName) {
            case AiToolNames.EXCEL_NAVIGATE -> NAVIGATE_ARGS;
            case AiToolNames.EXCEL_STATE -> STATE_ARGS;
            case AiToolNames.EXCEL_EDIT -> EDIT_ARGS;
            case AiToolNames.EXCEL_HISTORY -> HISTORY_ARGS;
            case AiToolNames.EXCEL_FIND -> FIND_ARGS;
            case AiToolNames.EXCEL_REPLACE -> REPLACE_ARGS;
            default -> Set.of();
        };
    }

    private static void validateState(JsonNode args, List<String> issues) {
        requireText(args, "workbookId", issues);
        boolean hasName = hasNonNull(args, "sheetName");
        boolean hasIndex = hasNonNull(args, "sheetIndex");
        if (hasName != hasIndex) {
            issues.add("sheetName 与 sheetIndex 必须同时提供或同时省略");
        }
        if (hasName || hasIndex) {
            validateSheet(args, issues);
        }
        validateOptionalRange(args, issues);
        if (hasNonNull(args, "target")) {
            JsonNode target = args.get("target");
            if (!target.isTextual() || !SEARCH_TARGETS.contains(target.asText())) {
                issues.add("target 仅允许 VALUE、TEXT 或 FORMULA");
            }
        }
        if (hasNonNull(args, "maxRows")) {
            JsonNode maxRows = args.get("maxRows");
            if (!isIntegerValue(maxRows) || maxRows.asInt() < 0 || maxRows.asInt() > 20) {
                issues.add("maxRows 必须为 0 到 20 的整数");
            }
        }
    }

    private static void validateNavigate(JsonNode args, List<String> issues) {
        requireText(args, "workbookId", issues);
        if (hasAny(args, "sheetName", "sheetIndex")) {
            validateSheet(args, issues);
        }
        validateOptionalRange(args, issues);
    }

    private static void validateHistory(JsonNode args, List<String> issues) {
        String action = requireText(args, "action", issues);
        if (action != null && !"UNDO".equals(action) && !"REDO".equals(action)) {
            issues.add("action 仅允许 UNDO 或 REDO");
        }
        if (args.has("steps") && !args.get("steps").isNull()) {
            if (!isIntegerValue(args.get("steps")) || args.get("steps").asInt() < 1) {
                issues.add("steps 必须为正整数");
            }
        }
    }

    private static void validateFindLike(JsonNode args, List<String> issues, boolean replace) {
        requireText(args, "workbookId", issues);
        requireText(args, "searchString", issues);
        if (replace) {
            JsonNode replacement = args.get("replacement");
            if (replacement == null || replacement.isNull() || !replacement.isTextual()) {
                issues.add("replacement 必填且必须为字符串（允许空字符串）");
            }
        }
        boolean hasName = hasNonNull(args, "sheetName");
        boolean hasIndex = hasNonNull(args, "sheetIndex");
        if (hasName != hasIndex) {
            issues.add("sheetName 与 sheetIndex 必须同时提供或同时省略");
        }
        if (hasName || hasIndex) {
            validateSheet(args, issues);
        }
        validateOptionalRange(args, issues);
        validateOptionalBoolean(args, "matchCase", issues);
        validateOptionalBoolean(args, "wholeCell", issues);
        validateOptionalBoolean(args, "useWildcard", issues);
        if (hasNonNull(args, "searchTarget")) {
            JsonNode target = args.get("searchTarget");
            if (!target.isTextual() || !SEARCH_TARGETS.contains(target.asText())) {
                issues.add("searchTarget 仅允许 VALUE、TEXT 或 FORMULA");
            }
        }
        if (hasNonNull(args, "searchOrder")) {
            JsonNode order = args.get("searchOrder");
            if (!order.isTextual() || !SEARCH_ORDERS.contains(order.asText())) {
                issues.add("searchOrder 仅允许 ROW 或 COLUMN");
            }
        }
    }

    private static void validateSheet(JsonNode args, List<String> issues) {
        if (hasNonNull(args, "sheetName")) {
            JsonNode name = args.get("sheetName");
            if (!name.isTextual() || StringUtils.isBlank(name.asText())) {
                issues.add("sheetName 必须为非空字符串");
            }
        }
        if (hasNonNull(args, "sheetIndex")) {
            JsonNode index = args.get("sheetIndex");
            if (!isIntegerValue(index) || index.asInt() < 0) {
                issues.add("sheetIndex 必须为 0 基非负整数");
            }
        }
    }

    private static void validateOptionalRange(JsonNode args, List<String> issues) {
        if (!hasNonNull(args, "range")) {
            return;
        }
        JsonNode range = args.get("range");
        if (!range.isObject()) {
            issues.add("range 必须为对象");
            return;
        }
        requireKnownKeys(range, RANGE_KEYS, issues);
        requireIntegerAtLeast(range, "row", 0, issues);
        requireIntegerAtLeast(range, "col", 0, issues);
        requireIntegerAtLeast(range, "rowCount", 1, issues);
        requireIntegerAtLeast(range, "colCount", 1, issues);
    }

    private static void requireIntegerAtLeast(JsonNode node, String key, int min, List<String> issues) {
        JsonNode value = node.get(key);
        if (value == null || !isIntegerValue(value) || value.asInt() < min) {
            issues.add("range." + key + " 必须为" + (min == 0 ? "非负整数" : "正整数"));
        }
    }

    private static void validateOptionalBoolean(JsonNode args, String key, List<String> issues) {
        if (hasNonNull(args, key) && !args.get(key).isBoolean()) {
            issues.add(key + " 必须为布尔值");
        }
    }

    private static String requireText(JsonNode args, String key, List<String> issues) {
        JsonNode value = args.get(key);
        if (value == null || !value.isTextual() || StringUtils.isBlank(value.asText())) {
            issues.add(key + " 必填且必须为非空字符串");
            return null;
        }
        return value.asText();
    }

    private static boolean hasAny(JsonNode args, String... keys) {
        for (String key : keys) {
            if (hasNonNull(args, key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonNull(JsonNode args, String key) {
        return args.has(key) && !args.get(key).isNull();
    }

    private static boolean isIntegerValue(JsonNode node) {
        return node != null && node.isIntegralNumber() && node.canConvertToInt();
    }

    private static void requireKnownKeys(JsonNode node, Set<String> allowed, List<String> issues) {
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                issues.add("不允许的字段：" + name);
            }
        }
    }

    private static Verdict rejectArgs(List<String> issues) {
        List<FormIssue> formIssues = issues.stream().map(message -> FormIssue.field("", ARGUMENTS_REJECTED, message))
                .toList();
        return Verdict.rejectIssues(ARGUMENTS_REJECTED, "Excel 工具入参不符合白名单，未下发、未执行。", formIssues);
    }

    @Override
    public Verdict inspectResult(String argumentsJson, String resultJson) {
        return inspectResult(null, null, argumentsJson, resultJson);
    }

    @Override
    public Verdict inspectResult(String runId, String toolCallId, String argumentsJson, String resultJson) {
        return inspectResultWithToolName(null, argumentsJson, resultJson);
    }

    @Override
    public Verdict inspectResult(String runId, String toolCallId, String toolName, String argumentsJson,
                                 String resultJson, String outcome, boolean cancelled) {
        if (cancelled) {
            return Verdict.accept();
        }
        return inspectResultWithToolName(toolName, argumentsJson, resultJson);
    }

    private Verdict inspectResultWithToolName(String explicitToolName, String argumentsJson, String resultJson) {
        JsonNode args = parseObject(argumentsJson, "excel_tool", "arguments(toolNameOf)");
        String preliminary = explicitToolName != null ? explicitToolName : toolNameOf(args, null);
        JsonNode result = parseObject(resultJson, preliminary != null ? preliminary : "excel_tool", "result");
        String toolName = explicitToolName != null ? explicitToolName : toolNameOf(args, result);
        if (!canSupport(toolName)) {
            return Verdict.reject(RESULT_REJECTED, "非 Excel 工具结果，未复核。", List.of("工具名不在白名单"));
        }
        if (result == null) {
            return rejectResult(List.of("工具结果无法解析为 JSON 对象"));
        }
        JsonNode statusNode = result.get("status");
        if (statusNode == null || !statusNode.isTextual()) {
            return rejectResult(List.of("status 必填且必须为字符串"));
        }
        String status = statusNode.asText();
        List<String> issues = new ArrayList<>();
        switch (toolName) {
            case AiToolNames.EXCEL_NAVIGATE -> validateNavigateResult(result, status, issues);
            case AiToolNames.EXCEL_STATE -> validateStateResult(result, status, issues);
            case AiToolNames.EXCEL_EDIT -> validateEditResult(result, status, issues);
            case AiToolNames.EXCEL_HISTORY -> validateHistoryResult(result, status, issues);
            case AiToolNames.EXCEL_FIND -> validateFindResult(result, status, issues);
            case AiToolNames.EXCEL_REPLACE -> validateReplaceResult(result, status, issues);
            default -> issues.add("未知的 Excel 工具");
        }
        return issues.isEmpty() ? Verdict.accept() : rejectResult(issues);
    }

    /**
     * 回灌复核接口不带工具名；按入参/结果形状确定工具（excel_state 与 excel_navigate 同为 workbookId 入口时
     * 以 state 专属入参或结果字段区分）。
     */
    private static String toolNameOf(JsonNode args, JsonNode result) {
        if (args == null) {
            return null;
        }
        if (args.has("action")) {
            return AiToolNames.EXCEL_HISTORY;
        }
        if (args.has("replacement")) {
            return AiToolNames.EXCEL_REPLACE;
        }
        if (args.has("searchString")) {
            return AiToolNames.EXCEL_FIND;
        }
        if (args.has("operations")) {
            return AiToolNames.EXCEL_EDIT;
        }
        if (args.has("target") || args.has("maxRows")) {
            return AiToolNames.EXCEL_STATE;
        }
        if (result != null && (result.has("headerStatus") || result.has("sheets") || result.has("columns")
                || "EXCEL_STATE_LIMIT_EXCEEDED".equals(result.path("code").asText()))) {
            return AiToolNames.EXCEL_STATE;
        }
        if (result != null && (result.has("workbookInstanceId") || result.has("loadGeneration"))) {
            return AiToolNames.EXCEL_NAVIGATE;
        }
        return null;
    }

    private static void validateEdit(JsonNode args, List<String> issues) {
        requireText(args, "workbookId", issues);
        boolean hasName = hasNonNull(args, "sheetName");
        boolean hasIndex = hasNonNull(args, "sheetIndex");
        if (hasName != hasIndex) {
            issues.add("sheetName 与 sheetIndex 必须同时提供或同时省略");
        }
        if (hasName || hasIndex) {
            validateSheet(args, issues);
        }
        JsonNode operations = args.get("operations");
        if (operations == null || !operations.isArray() || operations.isEmpty() || operations.size() > 50) {
            issues.add("operations 必须为 1 到 50 个操作的数组");
            return;
        }
        for (JsonNode operation : operations) {
            validateEditOperation(operation, issues);
        }
    }

    private static void validateEditOperation(JsonNode operation, List<String> issues) {
        if (operation == null || !operation.isObject()) {
            issues.add("operations 元素必须为对象");
            return;
        }
        JsonNode actionNode = operation.get("action");
        if (actionNode == null || !actionNode.isTextual()) {
            issues.add("operation.action 必填且必须为字符串");
            return;
        }
        String action = actionNode.asText();
        Set<String> allowed = editOperationKeys(action);
        if (allowed.isEmpty()) {
            issues.add("operation.action 仅允许支持的编辑操作");
            return;
        }
        requireKnownKeys(operation, allowed, issues);
        switch (action) {
            case "SET_VALUES" -> validateEditSetValues(operation, issues);
            case "CLEAR_VALUES", "UPPER", "LOWER" -> requireEditRange(operation, "range", issues);
            case "INSERT_ROWS", "DELETE_ROWS" -> validateEditRows(operation, action, issues);
            case "PAD" -> validateEditPad(operation, issues);
            case "FILL_DOWN" -> validateEditFillDown(operation, issues);
            case "COPY_RANGE" -> validateEditCopyRange(operation, issues);
            default -> issues.add("未知的编辑操作");
        }
    }

    private static Set<String> editOperationKeys(String action) {
        return switch (action) {
            case "SET_VALUES" -> Set.of("action", "range", "values");
            case "CLEAR_VALUES", "UPPER", "LOWER" -> Set.of("action", "range");
            case "INSERT_ROWS", "DELETE_ROWS" -> Set.of("action", "row", "count");
            case "PAD" -> Set.of("action", "range", "mode", "prefix", "suffix");
            case "FILL_DOWN" -> Set.of("action", "range", "mode", "start", "step");
            case "COPY_RANGE" -> Set.of("action", "sourceRange", "targetRange");
            default -> Set.of();
        };
    }

    private static JsonNode requireEditRange(JsonNode operation, String key, List<String> issues) {
        JsonNode range = operation.get(key);
        if (range == null || !range.isObject()) {
            issues.add(key + " 必须为对象");
            return null;
        }
        requireKnownKeys(range, RANGE_KEYS, issues);
        requireIntegerAtLeast(range, "row", 0, issues);
        requireIntegerAtLeast(range, "col", 0, issues);
        requireIntegerAtLeast(range, "rowCount", 1, issues);
        requireIntegerAtLeast(range, "colCount", 1, issues);
        return range;
    }

    private static void validateEditSetValues(JsonNode operation, List<String> issues) {
        JsonNode range = requireEditRange(operation, "range", issues);
        JsonNode values = operation.get("values");
        if (values == null || !values.isArray() || values.isEmpty()) {
            issues.add("values 必须为非空字符串二维数组");
            return;
        }
        validateEditValuesRows(range, values, issues);
    }

    private static void validateEditValuesRows(JsonNode range, JsonNode values, List<String> issues) {
        int expectedRows = editRangeDimension(range, "rowCount");
        int expectedCols = editRangeDimension(range, "colCount");
        if (expectedRows >= 0 && values.size() != expectedRows) {
            issues.add("values 行数必须与 range.rowCount 一致");
        }
        for (JsonNode row : values) {
            validateEditValuesRow(row, expectedCols, issues);
        }
    }

    private static int editRangeDimension(JsonNode range, String field) {
        return range != null && range.path(field).isIntegralNumber() ? range.path(field).asInt() : -1;
    }

    private static void validateEditValuesRow(JsonNode row, int expectedCols, List<String> issues) {
        if (row == null || !row.isArray() || row.isEmpty()) {
            issues.add("values 每行必须为非空字符串数组");
            return;
        }
        if (expectedCols >= 0 && row.size() != expectedCols) {
            issues.add("values 列数必须与 range.colCount 一致");
        }
        for (JsonNode cell : row) {
            if (!isValidEditText(cell)) {
                issues.add("values 单元格必须为不超过 10000 字符的非公式字符串");
            }
        }
    }

    private static boolean isValidEditText(JsonNode cell) {
        return cell != null && cell.isTextual() && cell.asText().length() <= 10000
                && !cell.asText().startsWith("=");
    }

    private static void validateEditRows(JsonNode operation, String action, List<String> issues) {
        JsonNode row = operation.get("row");
        boolean hasRow = row != null && !row.isNull();
        if (hasRow && (!isIntegerValue(row) || row.asInt() < 0)) {
            issues.add("row 必须为非负整数");
        }
        if ("DELETE_ROWS".equals(action) && !hasRow) {
            issues.add("DELETE_ROWS 的 row 必填");
        }
        JsonNode count = operation.get("count");
        if (count != null && !count.isNull()
                && (!isIntegerValue(count) || count.asInt() < 1 || count.asInt() > 5000)) {
            issues.add("count 必须为 1 到 5000 的整数");
        }
    }

    private static String editAffix(JsonNode operation, String key, List<String> issues) {
        JsonNode value = operation.get(key);
        if (value == null || value.isNull()) {
            return "";
        }
        if (!value.isTextual()) {
            issues.add(key + " 必须为字符串");
            return "";
        }
        String text = value.asText();
        if (text.length() > 10000) {
            issues.add(key + " 长度不得超过 10000");
            return "";
        }
        return text;
    }

    private static void validateEditPad(JsonNode operation, List<String> issues) {
        requireEditRange(operation, "range", issues);
        JsonNode mode = operation.get("mode");
        if (mode == null || !mode.isTextual() || (!"ADD".equals(mode.asText()) && !"REMOVE".equals(mode.asText()))) {
            issues.add("PAD mode 仅允许 ADD 或 REMOVE");
        }
        String prefix = editAffix(operation, "prefix", issues);
        String suffix = editAffix(operation, "suffix", issues);
        if (prefix.isEmpty() && suffix.isEmpty()) {
            issues.add("PAD prefix 与 suffix 至少一个非空");
        }
        if (prefix.startsWith("=")) {
            issues.add("PAD prefix 不得以 = 开头");
        }
    }

    private static void validateEditFillDown(JsonNode operation, List<String> issues) {
        JsonNode range = requireEditRange(operation, "range", issues);
        if (range != null && range.path("rowCount").isIntegralNumber() && range.path("rowCount").asInt() < 2) {
            issues.add("FILL_DOWN range.rowCount 必须至少为 2");
        }
        JsonNode mode = operation.get("mode");
        boolean copyValue = isEditMode(mode, "COPY_VALUE");
        boolean sequence = isEditMode(mode, "NUMBER_SEQUENCE");
        if (!copyValue && !sequence) {
            issues.add("FILL_DOWN mode 仅允许 COPY_VALUE 或 NUMBER_SEQUENCE");
            return;
        }
        if (copyValue) {
            if (operation.hasNonNull("start") || operation.hasNonNull("step")) {
                issues.add("FILL_DOWN COPY_VALUE 不得携带 start 或 step");
            }
            return;
        }
        validateEditFillDownSequence(operation, issues);
    }

    private static boolean isEditMode(JsonNode mode, String expected) {
        return mode != null && mode.isTextual() && expected.equals(mode.asText());
    }

    private static void validateEditFillDownSequence(JsonNode operation, List<String> issues) {
        JsonNode start = operation.get("start");
        JsonNode step = operation.get("step");
        if (start == null || !start.isNumber() || !Double.isFinite(start.asDouble())) {
            issues.add("NUMBER_SEQUENCE 的 start 必须为有限数值");
        }
        if (step == null || !step.isNumber() || !Double.isFinite(step.asDouble())) {
            issues.add("NUMBER_SEQUENCE 的 step 必须为有限数值");
        }
    }

    private static void validateEditCopyRange(JsonNode operation, List<String> issues) {
        JsonNode source = requireEditRange(operation, "sourceRange", issues);
        JsonNode target = requireEditRange(operation, "targetRange", issues);
        if (source != null && target != null
                && source.path("rowCount").isIntegralNumber() && source.path("colCount").isIntegralNumber()
                && target.path("rowCount").isIntegralNumber() && target.path("colCount").isIntegralNumber()
                && (source.path("rowCount").asInt() != target.path("rowCount").asInt()
                || source.path("colCount").asInt() != target.path("colCount").asInt())) {
            issues.add("COPY_RANGE sourceRange 与 targetRange 行列数必须一致");
        }
    }

    private static void validateEditResult(JsonNode result, String status, List<String> issues) {
        if ("rejected".equals(status)) {
            requireRejectedOrCode(result, issues);
            return;
        }
        if ("stale".equals(status)) {
            requireExactKeys(result, Set.of("status"), issues);
            return;
        }
        if (!"succeeded".equals(status) && !"partially_applied".equals(status)) {
            issues.add("edit 结果 status 仅允许 succeeded、partially_applied、stale 或 rejected");
            return;
        }
        requireExactKeys(result, Set.of("status", "planId", "contentVersion"), issues);
        requireResultText(result, "planId", issues);
        requireResultInteger(result, "contentVersion", 1, issues);
    }

    private static void validateNavigateResult(JsonNode result, String status, List<String> issues) {
        if ("rejected".equals(status)) {
            requireExactKeys(result, Set.of("status"), issues);
            return;
        }
        if (!"succeeded".equals(status)) {
            issues.add("navigate 结果 status 仅允许 succeeded 或 rejected");
            return;
        }
        requireExactKeys(result, Set.of("status", "workbookId", "workbookInstanceId", "loadGeneration",
                "activeSheet"), issues);
        requireResultText(result, "workbookId", issues);
        requireResultText(result, "workbookInstanceId", issues);
        requireResultInteger(result, "loadGeneration", 0, issues);
        JsonNode activeSheet = result.get("activeSheet");
        if (activeSheet == null || !activeSheet.isObject()) {
            issues.add("activeSheet 必须为对象");
            return;
        }
        requireExactKeys(activeSheet, Set.of("sheetName", "sheetIndex"), issues);
        requireResultText(activeSheet, "sheetName", issues);
        requireResultInteger(activeSheet, "sheetIndex", 0, issues);
    }

    private static void validateStateResult(JsonNode result, String status, List<String> issues) {
        if ("rejected".equals(status)) {
            requireRejectedOrCode(result, issues);
            return;
        }
        if (!"succeeded".equals(status)) {
            issues.add("state 结果 status 仅允许 succeeded 或 rejected");
            return;
        }
        requireKnownKeys(result, STATE_RESULT_KEYS, issues);
        requireKeys(result, STATE_REQUIRED_KEYS, issues);
        requireResultText(result, "workbookId", issues);
        validateStateActiveSheet(result.get("activeSheet"), issues);
        validateStateSheets(result.get("sheets"), issues);
        validateStateHeaderRows(result.get("headerRows"), issues);
        validateStateColumns(result.get("columns"), issues);
        validateStateMergedRegions(result.get("mergedRegions"), issues);
        validateStateDataStartRow(result, issues);
        requireResultInteger(result, "dataRowCount", 0, issues);
        requireResultInteger(result, "colCount", 0, issues);
        validateStateHeaderStatus(result, issues);
        if (result.has("truncated") && !result.get("truncated").isBoolean()) {
            issues.add("truncated 必须为布尔值");
        }
        if (result.has("sample")) {
            validateStateSample(result.get("sample"), issues);
        }
    }

    private static void validateStateActiveSheet(JsonNode activeSheet, List<String> issues) {
        if (activeSheet == null || !activeSheet.isObject()) {
            issues.add("activeSheet 必须为对象");
            return;
        }
        requireExactKeys(activeSheet, Set.of("sheetName", "sheetIndex"), issues);
        requireResultText(activeSheet, "sheetName", issues);
        requireResultInteger(activeSheet, "sheetIndex", 0, issues);
    }

    private static void validateStateSheets(JsonNode sheets, List<String> issues) {
        if (sheets == null || !sheets.isArray()) {
            issues.add("sheets 必须为数组");
            return;
        }
        for (JsonNode sheet : sheets) {
            if (sheet == null || !sheet.isObject()) {
                issues.add("sheets 元素必须为对象");
                continue;
            }
            requireExactKeys(sheet, STATE_SHEET_KEYS, issues);
            requireResultText(sheet, "sheetName", issues);
            requireResultInteger(sheet, "sheetIndex", 0, issues);
            requireResultInteger(sheet, "dataRowCount", 0, issues);
            requireResultInteger(sheet, "colCount", 0, issues);
            JsonNode registered = sheet.get("registered");
            if (registered == null || !registered.isBoolean() || !registered.asBoolean()) {
                issues.add("sheets.registered 必须为 true");
            }
        }
    }

    private static void validateStateHeaderRows(JsonNode headerRows, List<String> issues) {
        if (headerRows == null || !headerRows.isArray()) {
            issues.add("headerRows 必须为数组");
            return;
        }
        for (JsonNode row : headerRows) {
            if (row == null || !isIntegerValue(row) || row.asInt() < 0) {
                issues.add("headerRows 元素必须为非负整数");
                return;
            }
        }
    }

    private static void validateStateColumns(JsonNode columns, List<String> issues) {
        if (columns == null || !columns.isArray()) {
            issues.add("columns 必须为数组");
            return;
        }
        for (JsonNode column : columns) {
            if (column == null || !column.isObject()) {
                issues.add("columns 元素必须为对象");
                continue;
            }
            requireExactKeys(column, STATE_COLUMN_KEYS, issues);
            requireResultInteger(column, "col", 0, issues);
            requireResultText(column, "letter", issues);
            requireResultString(column, "name", issues);
            requireStringArray(column.get("headerPath"), "columns.headerPath", issues);
        }
    }

    private static void validateStateMergedRegions(JsonNode mergedRegions, List<String> issues) {
        if (mergedRegions == null || !mergedRegions.isArray()) {
            issues.add("mergedRegions 必须为数组");
            return;
        }
        for (JsonNode region : mergedRegions) {
            if (region == null || !region.isObject()) {
                issues.add("mergedRegions 元素必须为对象");
                continue;
            }
            requireExactKeys(region, STATE_MERGED_KEYS, issues);
            requireResultInteger(region, "row", 0, issues);
            requireResultInteger(region, "col", 0, issues);
            requireResultInteger(region, "rowCount", 1, issues);
            requireResultInteger(region, "colCount", 1, issues);
            requireResultString(region, "text", issues);
        }
    }

    private static void validateStateDataStartRow(JsonNode result, List<String> issues) {
        JsonNode value = result.get("dataStartRow");
        if (value == null || value.isNull()) {
            return;
        }
        if (!isIntegerValue(value) || value.asInt() < 0) {
            issues.add("dataStartRow 必须为非负整数或 null");
        }
    }

    private static void validateStateHeaderStatus(JsonNode result, List<String> issues) {
        JsonNode headerStatus = result.get("headerStatus");
        if (headerStatus == null || !headerStatus.isTextual() || !HEADER_STATUSES.contains(headerStatus.asText())) {
            issues.add("headerStatus 仅允许 RESOLVED 或 UNRESOLVED");
        }
    }

    private static void validateStateSample(JsonNode sample, List<String> issues) {
        if (sample == null || !sample.isObject()) {
            issues.add("sample 必须为对象");
            return;
        }
        requireKnownKeys(sample, STATE_SAMPLE_KEYS, issues);
        requireKeys(sample, STATE_SAMPLE_REQUIRED_KEYS, issues);
        validateStateSampleRange(sample.get("range"), issues);
        JsonNode target = sample.get("target");
        if (target == null || !target.isTextual() || !SEARCH_TARGETS.contains(target.asText())) {
            issues.add("sample.target 仅允许 VALUE、TEXT 或 FORMULA");
        }
        validateStateSampleRows(sample.get("rows"), issues);
        if (sample.has("truncated") && (sample.get("truncated") == null
                || !sample.get("truncated").isBoolean())) {
            issues.add("sample.truncated 必须为布尔值");
        }
    }

    private static void validateStateSampleRange(JsonNode range, List<String> issues) {
        if (range == null || !range.isObject()) {
            issues.add("sample.range 必须为对象");
            return;
        }
        requireExactKeys(range, RANGE_KEYS, issues);
        requireResultInteger(range, "row", 0, issues);
        requireResultInteger(range, "col", 0, issues);
        requireResultInteger(range, "rowCount", 0, issues);
        requireResultInteger(range, "colCount", 1, issues);
    }

    private static void validateStateSampleRows(JsonNode rows, List<String> issues) {
        if (rows == null || !rows.isArray()) {
            issues.add("sample.rows 必须为数组");
            return;
        }
        for (JsonNode row : rows) {
            if (row == null || !row.isArray()) {
                issues.add("sample.rows 元素必须为数组");
                continue;
            }
            for (JsonNode cell : row) {
                if (cell == null || !cell.isTextual()) {
                    issues.add("sample.rows 单元格必须为字符串");
                    return;
                }
            }
        }
    }

    private static void validateHistoryResult(JsonNode result, String status, List<String> issues) {
        if (!Set.of("undone", "redone", "stale", "rejected", "partially_applied").contains(status)) {
            issues.add("history 结果 status 仅允许 undone、redone、partially_applied、stale 或 rejected");
            return;
        }
        Set<String> keys = "rejected".equals(status) && result.has("code")
                ? Set.of("status", "appliedSteps", "contentVersion", "canUndo", "canRedo", "code")
                : Set.of("status", "appliedSteps", "contentVersion", "canUndo", "canRedo");
        requireExactKeys(result, keys, issues);
        if (result.has("code")) {
            requireRejectedCode(result, issues);
        }
        int minSteps = "undone".equals(status) || "redone".equals(status) ? 1 : 0;
        requireResultInteger(result, "appliedSteps", minSteps, issues);
        requireResultInteger(result, "contentVersion", 1, issues);
        requireResultBoolean(result, "canUndo", issues);
        requireResultBoolean(result, "canRedo", issues);
    }

    private static void validateFindResult(JsonNode result, String status, List<String> issues) {
        if ("completed".equals(status)) {
            requireExactKeys(result, Set.of("status", "localQueryId"), issues);
            requireResultText(result, "localQueryId", issues);
            return;
        }
        if ("rejected".equals(status)) {
            requireRejectedOrCode(result, issues);
            return;
        }
        if ("stale".equals(status)) {
            requireExactKeys(result, Set.of("status"), issues);
            return;
        }
        issues.add("find 结果 status 仅允许 completed、rejected 或 stale");
    }

    private static void validateReplaceResult(JsonNode result, String status, List<String> issues) {
        if ("rejected".equals(status)) {
            requireRejectedOrCode(result, issues);
            return;
        }
        if ("stale".equals(status)) {
            requireExactKeys(result, Set.of("status"), issues);
            return;
        }
        if (!"succeeded".equals(status) && !"partially_applied".equals(status)) {
            issues.add("replace 结果 status 仅允许 succeeded、stale、rejected 或 partially_applied");
            return;
        }
        requireExactKeys(result, Set.of("status", "planId", "contentVersion"), issues);
        requireResultText(result, "planId", issues);
        requireResultInteger(result, "contentVersion", 1, issues);
    }

    private static void requireRejectedOrCode(JsonNode result, List<String> issues) {
        if (result.has("code")) {
            requireExactKeys(result, Set.of("status", "code"), issues);
            requireRejectedCode(result, issues);
        } else {
            requireExactKeys(result, Set.of("status"), issues);
        }
    }

    private static void requireRejectedCode(JsonNode result, List<String> issues) {
        JsonNode code = result.get("code");
        if (code == null || !code.isTextual() || !REJECTED_CODES.contains(code.asText())) {
            issues.add("code 仅允许 Excel 容量拒绝错误码");
        }
    }

    private static void requireExactKeys(JsonNode node, Set<String> allowed, List<String> issues) {
        Iterator<String> names = node.fieldNames();
        List<String> seen = new ArrayList<>();
        while (names.hasNext()) {
            String name = names.next();
            seen.add(name);
            if (!allowed.contains(name)) {
                issues.add("不允许的结果字段：" + name);
            }
        }
        for (String required : allowed) {
            if (!node.has(required)) {
                issues.add("缺少结果字段：" + required);
            }
        }
    }

    private static void requireKeys(JsonNode node, Set<String> required, List<String> issues) {
        for (String key : required) {
            if (!node.has(key)) {
                issues.add("缺少结果字段：" + key);
            }
        }
    }

    private static void requireStringArray(JsonNode array, String label, List<String> issues) {
        if (array == null || !array.isArray()) {
            issues.add(label + " 必须为数组");
            return;
        }
        for (JsonNode element : array) {
            if (element == null || !element.isTextual()) {
                issues.add(label + " 元素必须为字符串");
                return;
            }
        }
    }

    private static void requireResultString(JsonNode node, String key, List<String> issues) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual()) {
            issues.add(key + " 必须为字符串");
        }
    }

    private static void requireResultText(JsonNode node, String key, List<String> issues) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual() || StringUtils.isBlank(value.asText())) {
            issues.add(key + " 必须为非空字符串");
        }
    }

    private static void requireResultInteger(JsonNode node, String key, int min, List<String> issues) {
        JsonNode value = node.get(key);
        if (value == null || !isIntegerValue(value) || value.asInt() < min) {
            issues.add(key + " 必须为" + (min == 0 ? "非负整数" : "不小于 " + min + " 的整数"));
        }
    }

    private static void requireResultBoolean(JsonNode node, String key, List<String> issues) {
        JsonNode value = node.get(key);
        if (value == null || !value.isBoolean()) {
            issues.add(key + " 必须为布尔值");
        }
    }

    private static Verdict rejectResult(List<String> issues) {
        List<FormIssue> formIssues = issues.stream().map(message -> FormIssue.field("", RESULT_REJECTED, message))
                .toList();
        return Verdict.rejectIssues(RESULT_REJECTED, "Excel 工具结果不符合白名单，未采用。", formIssues);
    }

    private static JsonNode parseObject(String json, String toolName, String context) {
        if (StringUtils.isBlank(json)) {
            return null;
        }
        try {
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(json);
            return node != null && node.isObject() ? node : null;
        } catch (Exception notJson) {
            log.warn("Excel tool JSON parse failed; rejecting (fail-closed) tool={} context={}", toolName, context,
                    notJson);
            return null;
        }
    }

}
