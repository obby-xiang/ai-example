package com.example.configmgr.ai.excel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.ai.tools.AiTools;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ExcelToolGuardTest {

    private final ExcelToolGuard guard = new ExcelToolGuard();

    @Test
    void supportsOnlyTheFourExcelTools() {
        assertThat(guard.canSupport("excel_navigate")).isTrue();
        assertThat(guard.canSupport("excel_history")).isTrue();
        assertThat(guard.canSupport("excel_find")).isTrue();
        assertThat(guard.canSupport("excel_replace")).isTrue();
        assertThat(guard.canSupport("navigate_to")).isFalse();
        assertThat(guard.canSupport("excel_other")).isFalse();
    }

    @Test
    void fourToolAnnotationsUseTheFinalDescriptionsVerbatim() throws Exception {
        assertToolDescription("excel_navigate",
                "仅在 excel-editor 页面切换当前任务条目内的 Excel 工作簿、工作表或选区。workbookId 必须取自页面上下文当前 workbookId 或任务条目 workbookId/defCode/name 列表，格式为 <taskId>:<defCode>；只允许切换到列表中的目标，不得读取或修改未挂载 Workbook。切换后 find/replace/history 绑定新的活动 Workbook，旧实例执行器、查询快照和恢复资格失效。导航不修改单元格、不进入数据撤销栈；成功返回新的 workbookId、workbookInstanceId、loadGeneration 和 activeSheet。");
        assertToolDescription("excel_history",
                "仅在 excel-editor 页面撤销或恢复当前活动 Workbook 中已确认的 AI 替换计划。steps 是 AI 编辑计划数，不是单元格修改数；UNDO 按计划逆序、REDO 按计划正序，默认 1 步。本工具使用 AI 对话内确认卡，用户拒绝或批准，批准后才在已挂载的 Excel 页执行。每个计划必须具有本地 before/after、前后内容版本和逆操作；UNDO 仅当前值匹配 after 时恢复 before，REDO 仅当前值匹配 before 时恢复 after。执行前整组校验；步数不足、后续发生其他编辑、Workbook/实例/版本失效均不得强行执行，不得使用全局 undoManager 代替计划级恢复。");
        assertToolDescription("excel_find",
                "仅在 excel-editor 页面的当前挂载 Workbook 内查找。workbookId 必须等于页面上下文当前 workbookId；可限定同一 Workbook 的工作表或 Range，不得跨 Workbook 查找。匹配文本、坐标、数量、0 匹配和分页结果只在本地展示；成功结果仅包含 completed 和 localQueryId，失败仅返回 rejected 或 stale，不向模型返回任何内容依赖布尔答案。");
        assertToolDescription("excel_replace",
                "使用与 excel_find 完全相同的查找条件并额外提供 replacement。本工具使用 AI 对话内确认卡，用户拒绝或批准，批准后才进入已挂载的 Excel 页执行；不要求先调用 excel_find，不接受 localQueryId、匹配坐标或 expectedContentVersion。仅允许替换当前活动注册数据 sheet 中既有非空记录的值，且替换后每条记录仍须非空；不得写公式、样式、行列结构、其他 sheet 或其他 Workbook。匹配数量、坐标和替换前后文本仅用于本地结果展示；快照、实例或版本变化返回 stale，已有部分真实落笔时返回 partially_applied，不得宣称全部成功。");
    }

    @Test
    void toolParametersUseTheFinalDescriptionsAndNeverExposeExpectedContentVersion() {
        Map<String, String> navigate = params("excel_navigate");
        assertThat(navigate).containsExactlyInAnyOrderEntriesOf(Map.of(
                "workbookId", "目标 Workbook ID，必填；必须原样取自页面上下文当前 workbookId 或任务条目列表，格式为 <taskId>:<defCode>，不得自行编造。",
                "sheetName", "可选目标工作表名称；与 sheetIndex 同时提供时，二者必须指向同一工作表。",
                "sheetIndex", "可选目标工作表索引，0 基；与 sheetName 同时提供时，二者必须指向同一工作表。",
                "range", "可选目标选区；使用 0 基数据行列坐标且不包含表头，rowCount/colCount 必须为正整数，范围不得越界。Excel 含表头的 A1:D2（第 1 行表头 + 第 2 行一行数据）对应 {row:0,rowCount:1,col:0,colCount:4}；rowCount=2 表示两行数据，不包含表头。"));

        Map<String, String> history = params("excel_history");
        assertThat(history).containsExactlyInAnyOrderEntriesOf(Map.of(
                "action", "必填操作：UNDO 表示撤销已确认的 AI 编辑计划，REDO 表示恢复已撤销的 AI 编辑计划。",
                "steps", "可选正整数，默认 1；每一项对应一个已确认的 AI 编辑计划，不按单元格计数；可用计划不足时整组拒绝。"));

        Map<String, String> find = params("excel_find");
        assertThat(find).containsEntry("workbookId",
                        "目标 Workbook ID，必填；必须等于页面上下文当前活动 workbookId，格式为 <taskId>:<defCode>，不得访问其他 Workbook。")
                .containsEntry("sheetName",
                        "可选工作表名称；限定工作表时必须与 sheetIndex 同时提供且共同匹配，二者均省略时查找整个当前 Workbook。")
                .containsEntry("sheetIndex",
                        "可选工作表索引，0 基；限定工作表时必须与 sheetName 同时提供且共同匹配，二者均省略时查找整个当前 Workbook。")
                .containsEntry("range",
                        "可选查找范围；使用 0 基数据行列坐标且不包含表头，rowCount/colCount 必须为正整数，范围不得越界。")
                .containsEntry("searchString",
                        "必填非空查找字符串；按 searchTarget 在值、显示文本或公式中查找，仅用于本地搜索，不作为匹配结果回传。")
                .containsEntry("matchCase", "可选，是否区分大小写；默认 false。")
                .containsEntry("wholeCell", "可选，是否要求整个单元格匹配；默认 false。")
                .containsEntry("useWildcard", "可选，是否使用 Spread.Sheets 通配符规则；默认 false，不开放正则表达式。")
                .containsEntry("searchTarget",
                        "可选搜索目标：VALUE、TEXT 或 FORMULA；默认 VALUE。FORMULA 仅用于本地查找，不表示允许写入公式。")
                .containsEntry("searchOrder", "可选搜索顺序：ROW 按行、COLUMN 按列；默认 ROW。");

        Map<String, String> replace = params("excel_replace");
        assertThat(replace).containsEntry("workbookId",
                        "目标 Workbook ID，必填；必须等于页面上下文当前活动 workbookId，格式为 <taskId>:<defCode>，不得访问其他 Workbook。")
                .containsEntry("sheetName",
                        "可选目标工作表名称；必须与 sheetIndex 同时提供且共同对应当前活动注册数据 sheet，二者均省略时仅使用当前活动注册数据 sheet。")
                .containsEntry("sheetIndex",
                        "可选目标工作表索引，0 基；必须与 sheetName 同时提供且共同对应当前活动注册数据 sheet，二者均省略时仅使用当前活动注册数据 sheet。")
                .containsEntry("range",
                        "可选替换范围；使用 0 基数据行列坐标且不包含表头，rowCount/colCount 必须为正整数，范围必须位于当前活动注册数据 sheet 内。")
                .containsEntry("searchString",
                        "必填非空查找字符串；按 searchTarget 在值、显示文本或公式中查找，仅用于本地搜索，不作为匹配结果回传。")
                .containsEntry("matchCase", "可选，是否区分大小写；默认 false。")
                .containsEntry("wholeCell", "可选，是否要求整个单元格匹配；默认 false。")
                .containsEntry("useWildcard", "可选，是否使用 Spread.Sheets 通配符规则；默认 false，不开放正则表达式。")
                .containsEntry("searchTarget",
                        "可选搜索目标：VALUE、TEXT 或 FORMULA；默认 VALUE。FORMULA 仅用于本地查找，不表示允许写入公式。")
                .containsEntry("searchOrder", "可选搜索顺序：ROW 按行、COLUMN 按列；默认 ROW。")
                .containsEntry("replacement", "必填替换文本，允许空字符串以删除匹配内容；不得使任何受影响记录变为全空。");

        for (String tool : new String[]{"excel_navigate", "excel_history", "excel_find", "excel_replace"}) {
            assertThat(params(tool)).as(tool + " 不暴露 expectedContentVersion")
                    .doesNotContainKey("expectedContentVersion");
            assertThat(params(tool)).as(tool + " 不暴露 localQueryId").doesNotContainKey("localQueryId");
        }
    }

    @Test
    void rangeRecordUsesTheFinalFieldDescriptions() throws Exception {
        Map<String, String> range = new LinkedHashMap<>();
        for (Method method : AiTools.class.getDeclaredMethods()) {
            if (method.getName().equals("excelFind")) {
                Class<?> type = method.getParameterTypes()[3];
                for (Parameter parameter : type.getDeclaredConstructors()[0].getParameters()) {
                    ToolParam param = parameter.getAnnotation(ToolParam.class);
                    assertThat(param).isNotNull();
                    range.put(parameter.getName(), param.description());
                }
            }
        }
        assertThat(range).containsExactlyInAnyOrderEntriesOf(Map.of(
                "row", "起始行，0 基数据行索引，不包含表头。",
                "col", "起始列，0 基数据列索引。",
                "rowCount", "区域行数，必须为正整数；row + rowCount 不得超出目标数据范围。",
                "colCount", "区域列数，必须为正整数；col + colCount 不得超出目标数据范围。"));
    }

    @Test
    void invalidJsonIsRejectedWithWarnLogCarryingToolNameAndThrowable() {
        Logger logger = (Logger) LoggerFactory.getLogger(ExcelToolGuard.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(guard.inspectArguments("excel_find", "{bad").accepted()).isFalse();
            assertThat(guard.inspectResult(null, null,
                    "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\"}", "{bad").accepted()).isFalse();
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list).as("非法 JSON 必须 WARN 记录而不是静默吞掉").isNotEmpty();
        assertThat(appender.list).allSatisfy(event -> {
            assertThat(event.getFormattedMessage())
                    .as("固定英文技术消息，保留工具与场景上下文")
                    .contains("Excel tool JSON parse failed")
                    .contains("tool=excel_find")
                    .contains("context=")
                    .doesNotContain("工具")
                    .doesNotContain("失败");
            assertThat(event.getThrowableProxy()).as("保留 Throwable").isNotNull();
        });
    }

    @Test
    void acceptsValidArgumentsForAllFourToolsIncludingEmptyReplacement() {
        assertThat(guard.inspectArguments("excel_navigate",
                "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"range\":{\"row\":0,\"col\":0,\"rowCount\":10,\"colCount\":4}}")
                .accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_history", "{\"action\":\"UNDO\",\"steps\":2}").accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_find",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"matchCase\":false,\"wholeCell\":false,\"useWildcard\":false,\"searchTarget\":\"VALUE\",\"searchOrder\":\"ROW\"}")
                .accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_replace",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"replacement\":\"\"}").accepted()).isTrue();
    }

    @Test
    void rejectsExpectedContentVersionUnknownFieldsAndInvalidValues() {
        assertThat(guard.inspectArguments("excel_find",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"expectedContentVersion\":3}").accepted())
                .isFalse();
        assertThat(guard.inspectArguments("excel_find",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"localQueryId\":\"q\"}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_replace",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\"}").accepted()).as("replacement 必填").isFalse();
        assertThat(guard.inspectArguments("excel_history", "{\"action\":\"UNDO\",\"steps\":0}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_history", "{\"action\":\"DO\"}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_navigate",
                "{\"workbookId\":\"7:DEMO\",\"range\":{\"row\":-1,\"col\":0,\"rowCount\":1,\"colCount\":1}}").accepted())
                .isFalse();
        assertThat(guard.inspectArguments("excel_navigate",
                "{\"workbookId\":\"7:DEMO\",\"range\":{\"row\":0,\"col\":0,\"rowCount\":0,\"colCount\":1}}").accepted())
                .isFalse();
        assertThat(guard.inspectArguments("excel_find", "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"sheetName\":\"S\"}")
                .accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_find",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"searchTarget\":\"REGEX\"}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_find", "{\"workbookId\":\"7:DEMO\",\"searchString\":\"  \"}")
                .accepted()).isFalse();
    }

    @Test
    void acceptsOnlyWhitelistedResultShapesPerToolAndStatus() {
        String historyArgs = "{\"action\":\"UNDO\"}";
        String findArgs = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\"}";
        String replaceArgs = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"replacement\":\"b\"}";
        String navigateArgs = "{\"workbookId\":\"7:DEMO\"}";

        assertThat(guard.inspectResult(null, null, navigateArgs,
                "{\"status\":\"succeeded\",\"workbookId\":\"7:DEMO\",\"workbookInstanceId\":\"wb-1\",\"loadGeneration\":2,\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":0}}")
                .accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, navigateArgs, "{\"status\":\"rejected\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, findArgs, "{\"status\":\"completed\",\"localQueryId\":\"q-1\"}")
                .accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, findArgs, "{\"status\":\"stale\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"succeeded\",\"planId\":\"p-1\",\"contentVersion\":4}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"partially_applied\",\"planId\":\"p-1\",\"contentVersion\":5}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, replaceArgs, "{\"status\":\"rejected\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"rejected\",\"code\":\"EXCEL_REPLACE_CELL_LIMIT_EXCEEDED\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"rejected\",\"code\":\"EXCEL_REPLACE_UPDATE_LIMIT_EXCEEDED\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"rejected\",\"code\":\"EXCEL_HISTORY_CAPACITY_EXHAUSTED\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, findArgs,
                "{\"status\":\"rejected\",\"code\":\"EXCEL_FIND_PAGE_LIMIT_EXCEEDED\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, historyArgs,
                "{\"status\":\"rejected\",\"appliedSteps\":0,\"contentVersion\":4,\"canUndo\":false,\"canRedo\":false,\"code\":\"EXCEL_HISTORY_CAPACITY_EXHAUSTED\"}")
                .accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, historyArgs,
                "{\"status\":\"undone\",\"appliedSteps\":1,\"contentVersion\":4,\"canUndo\":true,\"canRedo\":true}")
                .accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, historyArgs,
                "{\"status\":\"rejected\",\"appliedSteps\":0,\"contentVersion\":4,\"canUndo\":false,\"canRedo\":false}")
                .accepted()).isTrue();
    }

    @Test
    void rejectsUnknownFieldsNestedD3D4ContentAndUnexpectedStatusesInResults() {
        String findArgs = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\"}";
        String replaceArgs = "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"replacement\":\"b\"}";
        String historyArgs = "{\"action\":\"UNDO\"}";
        String navigateArgs = "{\"workbookId\":\"7:DEMO\"}";

        assertThat(guard.inspectResult(null, null, findArgs,
                "{\"status\":\"completed\",\"localQueryId\":\"q-1\",\"matchCount\":2}").accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, findArgs,
                "{\"status\":\"completed\",\"localQueryId\":\"q-1\",\"matches\":[{\"row\":0,\"col\":0}]}").accepted())
                .isFalse();
        assertThat(guard.inspectResult(null, null, findArgs,
                "{\"status\":\"completed\",\"localQueryId\":\"q-1\",\"found\":true}").accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, findArgs, "{\"status\":\"rejected\",\"matchCount\":0}").accepted())
                .isFalse();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"rejected\",\"code\":\"EXCEL_UNKNOWN_CODE\"}").accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"rejected\",\"code\":\"EXCEL_REPLACE_CELL_LIMIT_EXCEEDED\",\"before\":[\"a\"]}")
                .accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, findArgs,
                "{\"status\":\"completed\",\"localQueryId\":\"q-1\",\"code\":\"EXCEL_FIND_PAGE_LIMIT_EXCEEDED\"}")
                .accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, replaceArgs,
                "{\"status\":\"succeeded\",\"planId\":\"p-1\",\"contentVersion\":4,\"before\":[\"a\"]}").accepted())
                .isFalse();
        assertThat(guard.inspectResult(null, null, historyArgs,
                "{\"status\":\"undone\",\"appliedSteps\":0,\"contentVersion\":4,\"canUndo\":true,\"canRedo\":true}")
                .accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, historyArgs,
                "{\"status\":\"undone\",\"appliedSteps\":1,\"contentVersion\":4,\"canUndo\":true}").accepted())
                .isFalse();
        assertThat(guard.inspectResult(null, null, navigateArgs,
                "{\"status\":\"succeeded\",\"workbookId\":\"7:DEMO\",\"workbookInstanceId\":\"wb-1\",\"loadGeneration\":2,\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"extra\":1}}")
                .accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, navigateArgs, "{\"status\":\"stale\"}").accepted()).isFalse();
        assertThat(guard.inspectResult(null, null, findArgs, "{\"status\":\"succeeded\",\"localQueryId\":\"q-1\"}")
                .accepted()).isFalse();
    }

    private static void assertToolDescription(String toolName, String expected) {
        Tool tool = toolMethod(toolName).getAnnotation(Tool.class);
        assertThat(tool.description()).as(toolName + " @Tool description 必须与定稿逐字一致").isEqualTo(expected);
    }

    private static Map<String, String> params(String toolName) {
        Method method = toolMethod(toolName);
        Map<String, String> out = new LinkedHashMap<>();
        for (Parameter parameter : method.getParameters()) {
            ToolParam param = parameter.getAnnotation(ToolParam.class);
            assertThat(param).as(toolName + " 参数均须有 @ToolParam：" + parameter.getName()).isNotNull();
            out.put(parameter.getName(), param.description());
        }
        return out;
    }

    private static Method toolMethod(String toolName) {
        for (Method method : AiTools.class.getDeclaredMethods()) {
            Tool tool = method.getAnnotation(Tool.class);
            if (tool != null && toolName.equals(tool.name())) {
                return method;
            }
        }
        throw new AssertionError("找不到工具 " + toolName);
    }
}
