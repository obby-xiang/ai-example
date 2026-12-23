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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ExcelToolGuardTest {

    private static final String STATE_ARGS = "{\"workbookId\":\"7:DEMO\"}";

    private static final String VALID_STATE_RESULT = """
            {"status":"succeeded","workbookId":"7:DEMO","activeSheet":{"sheetName":"Sheet1","sheetIndex":0},"sheets":[{"sheetName":"Sheet1","sheetIndex":0,"dataRowCount":2,"colCount":2,"registered":true}],"headerRows":[0],"dataStartRow":1,"columns":[{"col":0,"letter":"A","name":"编码","headerPath":["编码"]},{"col":1,"letter":"B","name":"名称","headerPath":["基本信息","名称"]}],"mergedRegions":[{"row":0,"col":1,"rowCount":1,"colCount":1,"text":"名称"}],"dataRowCount":2,"colCount":2,"headerStatus":"RESOLVED","truncated":true,"sample":{"range":{"row":0,"col":0,"rowCount":2,"colCount":2},"target":"VALUE","rows":[["编码","名称"],["1","甲"]],"truncated":true}}""";

    private final ExcelToolGuard guard = new ExcelToolGuard();

    @Test
    void supportsOnlyTheExcelTools() {
        assertThat(guard.canSupport("excel_navigate")).isTrue();
        assertThat(guard.canSupport("excel_state")).isTrue();
        assertThat(guard.canSupport("excel_edit")).isTrue();
        assertThat(guard.canSupport("excel_history")).isTrue();
        assertThat(guard.canSupport("excel_find")).isTrue();
        assertThat(guard.canSupport("excel_replace")).isTrue();
        assertThat(guard.canSupport("navigate_to")).isFalse();
        assertThat(guard.canSupport("excel_other")).isFalse();
    }

    @Test
    void stateToolDescriptionAndParametersUseFinalContract() throws Exception {
        assertToolDescription("excel_state",
                "仅在 excel-editor 页面读取当前活动 Workbook 与注册数据 sheet 的可信结构、表头列映射、合并区域和少量样本。workbookId 必须等于页面上下文当前活动 workbookId；sheetName 与 sheetIndex 可选且必须同时提供、共同匹配当前活动注册数据 sheet，省略时使用当前活动注册数据 sheet。只返回 registered=true 的可见数据 sheet；隐藏、下划线辅助表与评估水印表的名称和元数据均不返回。表头深度只认模板/注册 sheet 的可信元数据，缺失、冲突或合并跨越数据区时返回 UNRESOLVED，不猜列名；合并区域仅使用当前已挂载 SpreadJS 的有界 getSpans，文本取左上锚点并向下继承。可选样本使用包含表头的真实 0 基坐标（ExcelWorksheetRange）、target=VALUE/TEXT/FORMULA 只读，maxRows 默认 10、最大 20，0 返回空样本；sheets/columns/mergedRegions/range 列数/总单元格/单格文本/输出大小均有固定上限，超限返回 rejected 或显式 truncated=true，文本按 grapheme 安全截断且不截断序列化 JSON。");
        Map<String, String> state = params("excel_state");
        assertThat(state).containsExactlyInAnyOrderEntriesOf(Map.of(
                "workbookId", "目标 Workbook ID，必填；必须等于页面上下文当前活动 workbookId，格式为 <taskId>:<defCode>，不得访问其他 Workbook。",
                "sheetName", "可选目标工作表名称；必须与 sheetIndex 同时提供且共同匹配当前活动注册数据 sheet，二者均省略时使用当前活动注册数据 sheet。",
                "sheetIndex", "可选目标工作表索引，0 基；必须与 sheetName 同时提供且共同匹配当前活动注册数据 sheet，二者均省略时使用当前活动注册数据 sheet。",
                "range", "可选样本范围；使用包含表头的真实 0 基工作表坐标（ExcelWorksheetRange），row/col 为真实行名列号、rowCount/colCount 必须为正整数且不得越界；不是不含表头的数据坐标 ExcelRange，仅用于只读样本。",
                "target", "可选样本读取目标：VALUE、TEXT 或 FORMULA；默认 VALUE。FORMULA 仅用于只读样本，不表示允许写入公式。",
                "maxRows", "可选样本最大行数，默认 10，范围 0..20；0 返回空样本，超过 20 拒绝。"));
        Map<String, String> worksheetRange = new LinkedHashMap<>();
        for (Method method : AiTools.class.getDeclaredMethods()) {
            if (method.getName().equals("excelState")) {
                Class<?> type = method.getParameterTypes()[3];
                for (Parameter parameter : type.getDeclaredConstructors()[0].getParameters()) {
                    ToolParam param = parameter.getAnnotation(ToolParam.class);
                    assertThat(param).isNotNull();
                    worksheetRange.put(parameter.getName(), param.description());
                }
            }
        }
        assertThat(worksheetRange).containsExactlyInAnyOrderEntriesOf(Map.of(
                "row", "起始真实行号，0 基，包含表头行（工作表第 1 行对应 0）。",
                "col", "起始真实列号，0 基。",
                "rowCount", "区域行数，必须为正整数；row + rowCount 不得超出工作表真实行数。",
                "colCount", "区域列数，必须为正整数；col + colCount 不得超出工作表真实列数。"));
    }

    @Test
    void fourToolAnnotationsUseTheFinalDescriptionsVerbatim() throws Exception {
        assertToolDescription("excel_navigate",
                "仅在 excel-editor 页面切换当前任务条目内的 Excel 工作簿、工作表或选区。workbookId 必须取自页面上下文当前 workbookId 或任务条目 workbookId/defCode/name 列表，格式为 <taskId>:<defCode>；只允许切换到列表中的目标，不得读取或修改未挂载 Workbook。切换后 find/replace/history 绑定新的活动 Workbook，旧实例执行器、查询快照和恢复资格失效。导航不修改单元格、不进入数据撤销栈；成功返回新的 workbookId、workbookInstanceId、loadGeneration 和 activeSheet。");
        assertToolDescription("excel_history",
                "仅在 excel-editor 页面撤销或恢复当前活动 Workbook 中已确认的 AI 编辑计划。steps 是 AI 编辑计划数，不是单元格修改数；UNDO 按计划逆序、REDO 按计划正序，默认 1 步。本工具使用 AI 对话内确认卡，用户拒绝或批准，批准后才在已挂载的 Excel 页执行。每个计划必须具有本地 before/after、前后内容版本和逆操作；UNDO 仅当前值匹配 after 时恢复 before，REDO 仅当前值匹配 before 时恢复 after。执行前核对步骤数、计划身份和版本链；纯 replace/edit 计划先整组核对当前值，混合计划按顺序逐计划核对当前值与逆操作，任一计划核对或写入失败时已完成的计划保持不变并返回 partially_applied；步数不足、后续发生其他编辑、Workbook/实例/版本失效均不得强行执行，不得使用全局 undoManager 代替计划级恢复。");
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
    void acceptsValidArgumentsForAllExcelToolsIncludingEmptyReplacement() {
        assertThat(guard.inspectArguments("excel_navigate",
                "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"range\":{\"row\":0,\"col\":0,\"rowCount\":10,\"colCount\":4}}")
                .accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_history", "{\"action\":\"UNDO\",\"steps\":2}").accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_find",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"matchCase\":false,\"wholeCell\":false,\"useWildcard\":false,\"searchTarget\":\"VALUE\",\"searchOrder\":\"ROW\"}")
                .accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_replace",
                "{\"workbookId\":\"7:DEMO\",\"searchString\":\"a\",\"replacement\":\"\"}").accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_state",
                "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"range\":{\"row\":0,\"col\":0,\"rowCount\":3,\"colCount\":2},\"target\":\"TEXT\",\"maxRows\":10}")
                .accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_state", "{\"workbookId\":\"7:DEMO\",\"maxRows\":21}").accepted())
                .isFalse();
        assertThat(guard.inspectArguments("excel_state",
                "{\"workbookId\":\"7:DEMO\",\"target\":\"BAD\"}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_state",
                "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\"}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_state",
                "{\"workbookId\":\"7:DEMO\",\"expectedContentVersion\":1}").accepted()).isFalse();
        String stateArgs = "{\"workbookId\":\"7:DEMO\"}";
        assertThat(guard.inspectResult(null, null, stateArgs,
                "{\"status\":\"succeeded\",\"workbookId\":\"7:DEMO\",\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":0},\"sheets\":[{\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"dataRowCount\":2,\"colCount\":3,\"registered\":true}],\"headerRows\":[0],\"dataStartRow\":1,\"columns\":[{\"col\":0,\"letter\":\"A\",\"name\":\"编码\",\"headerPath\":[\"编码\"]}],\"mergedRegions\":[],\"dataRowCount\":2,\"colCount\":3,\"headerStatus\":\"RESOLVED\"}")
                .accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, stateArgs,
                "{\"status\":\"rejected\",\"code\":\"EXCEL_STATE_LIMIT_EXCEEDED\"}").accepted()).isTrue();
        assertThat(guard.inspectResult(null, null, "{\"workbookId\":\"7:DEMO\",\"maxRows\":5}",
                "{\"status\":\"succeeded\",\"workbookId\":\"7:DEMO\",\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":0},\"sheets\":[],\"headerRows\":[0],\"dataStartRow\":1,\"columns\":[],\"mergedRegions\":[],\"dataRowCount\":0,\"colCount\":0,\"headerStatus\":\"UNRESOLVED\",\"rawRows\":[[\"secret\"]]}")
                .accepted()).isFalse();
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
        assertThat(guard.inspectResult("run-1", "call-1", "excel_navigate", navigateArgs,
                "{\"status\":\"rejected\"}", "ok", false).accepted()).isTrue();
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

    @Test
    void excelEditArgumentsAndResultsUseExactWhitelists() {
        String valid = """
                {"workbookId":"7:DEMO","operations":[
                  {"action":"SET_VALUES","range":{"row":1,"col":1,"rowCount":1,"colCount":1},"values":[["A"]]},
                  {"action":"CLEAR_VALUES","range":{"row":1,"col":1,"rowCount":1,"colCount":1}},
                  {"action":"INSERT_ROWS","row":2,"count":2},
                  {"action":"DELETE_ROWS","row":2,"count":1},
                  {"action":"PAD","range":{"row":1,"col":1,"rowCount":1,"colCount":1},"mode":"ADD","prefix":"x","suffix":"y"},
                  {"action":"UPPER","range":{"row":1,"col":1,"rowCount":1,"colCount":1}},
                  {"action":"LOWER","range":{"row":1,"col":1,"rowCount":1,"colCount":1}},
                  {"action":"FILL_DOWN","range":{"row":1,"col":1,"rowCount":2,"colCount":1},"mode":"NUMBER_SEQUENCE","start":1,"step":1},
                  {"action":"COPY_RANGE","sourceRange":{"row":1,"col":1,"rowCount":1,"colCount":1},"targetRange":{"row":2,"col":1,"rowCount":1,"colCount":1}}
                ]}""";
        assertThat(guard.inspectArguments("excel_edit", valid).accepted()).isTrue();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"TRIM\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}}]}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"SET_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1},\"values\":[[\"=1+1\"]]}]}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"PAD\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1},\"mode\":\"ADD\",\"prefix\":\"\",\"suffix\":\"\"}]}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"PAD\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1},\"mode\":\"ADD\",\"prefix\":\"=\"}]}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"FILL_DOWN\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":2,\"colCount\":1},\"mode\":\"COPY_VALUE\",\"start\":1,\"step\":1}]}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"FILL_DOWN\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":2,\"colCount\":1},\"mode\":\"NUMBER_SEQUENCE\"}]}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"COPY_RANGE\",\"sourceRange\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1},\"targetRange\":{\"row\":2,\"col\":1,\"rowCount\":2,\"colCount\":1}}]}").accepted()).isFalse();
        assertThat(guard.inspectArguments("excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"INSERT_ROWS\",\"count\":5001}]}").accepted()).isFalse();
        String tooMany = "{\"workbookId\":\"7:DEMO\",\"operations\":[" + "{\"action\":\"CLEAR_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}},".repeat(50) + "{\"action\":\"CLEAR_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}}]}";
        assertThat(guard.inspectArguments("excel_edit", tooMany).accepted()).isFalse();
        String tooLong = "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"SET_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1},\"values\":[[\"" + "x".repeat(10001) + "\"]]}]}";
        assertThat(guard.inspectArguments("excel_edit", tooLong).accepted()).isFalse();
        assertThat(guard.inspectResult("r", "c", "excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"CLEAR_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}}]}",
                "{\"status\":\"succeeded\",\"planId\":\"p-1\",\"contentVersion\":2}", "ok", false).accepted()).isTrue();
        assertThat(guard.inspectResult("r", "c", "excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"CLEAR_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}}]}",
                "{\"status\":\"partially_applied\",\"planId\":\"p-1\",\"contentVersion\":2}", "ok", false).accepted()).isTrue();
        assertThat(guard.inspectResult("r", "c", "excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"CLEAR_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}}]}",
                "{\"status\":\"stale\"}", "ok", false).accepted()).isTrue();
        assertThat(guard.inspectResult("r", "c", "excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"CLEAR_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}}]}",
                "{\"status\":\"rejected\",\"code\":\"EXCEL_EDIT_LIMIT_EXCEEDED\"}", "ok", false).accepted()).isTrue();
        assertThat(guard.inspectResult("r", "c", "excel_edit", "{\"workbookId\":\"7:DEMO\",\"operations\":[{\"action\":\"CLEAR_VALUES\",\"range\":{\"row\":1,\"col\":1,\"rowCount\":1,\"colCount\":1}}]}",
                "{\"status\":\"succeeded\",\"planId\":\"p-1\",\"contentVersion\":2,\"values\":[[\"secret\"]]}", "ok", false).accepted()).isFalse();
    }

    @Test
    void acceptsExactNestedStateResultShapeAndZeroRowSampleRange() {
        assertThat(guard.inspectResult("run-1", "call-1", "excel_state", STATE_ARGS, VALID_STATE_RESULT, "ok", false)
                .accepted()).isTrue();
        String zeroSample = VALID_STATE_RESULT.replace(
                "\"range\":{\"row\":0,\"col\":0,\"rowCount\":2,\"colCount\":2},\"target\":\"VALUE\",\"rows\":[[\"编码\",\"名称\"],[\"1\",\"甲\"]]",
                "\"range\":{\"row\":0,\"col\":0,\"rowCount\":0,\"colCount\":2},\"target\":\"VALUE\",\"rows\":[]");
        assertThat(guard.inspectResult("run-1", "call-1", "excel_state", STATE_ARGS, zeroSample, "ok", false)
                .accepted()).isTrue();
    }

    @Test
    void rejectsUnknownFieldsAndWrongTypesInsideNestedStateResult() {
        List<String> invalidResults = List.of(
                VALID_STATE_RESULT.replace("\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":0}",
                        "\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":0,\"extra\":1}"),
                VALID_STATE_RESULT.replace("\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":0}",
                        "\"activeSheet\":{\"sheetName\":\"Sheet1\",\"sheetIndex\":\"0\"}"),
                VALID_STATE_RESULT.replace("\"registered\":true", "\"registered\":true,\"rawRows\":[[\"secret\"]]"),
                VALID_STATE_RESULT.replace("\"registered\":true", "\"registered\":false"),
                VALID_STATE_RESULT.replace("\"registered\":true", "\"registered\":\"true\""),
                VALID_STATE_RESULT.replace("\"dataRowCount\":2,\"colCount\":2,\"registered\":true",
                        "\"dataRowCount\":\"2\",\"colCount\":2,\"registered\":true"),
                VALID_STATE_RESULT.replace("\"headerRows\":[0]", "\"headerRows\":[0,\"1\"]"),
                VALID_STATE_RESULT.replace("\"columns\":[{\"col\":0,\"letter\":\"A\",\"name\":\"编码\",\"headerPath\":[\"编码\"]}",
                        "\"columns\":[{\"col\":0,\"letter\":\"A\",\"name\":\"编码\",\"headerPath\":[\"编码\"],\"payload\":{}}"),
                VALID_STATE_RESULT.replace("\"headerPath\":[\"编码\"]", "\"headerPath\":[1]"),
                VALID_STATE_RESULT.replace("\"col\":0,\"letter\":\"A\",\"name\":\"编码\"",
                        "\"col\":0,\"letter\":\"A\""),
                VALID_STATE_RESULT.replace("\"name\":\"编码\"", "\"name\":123"),
                VALID_STATE_RESULT.replace("\"letter\":\"A\"", "\"letter\":1"),
                VALID_STATE_RESULT.replace("\"text\":\"名称\"", "\"text\":\"名称\",\"raw\":[]"),
                VALID_STATE_RESULT.replace("\"rowCount\":1,\"colCount\":1,\"text\":\"名称\"",
                        "\"rowCount\":0,\"colCount\":1,\"text\":\"名称\""),
                VALID_STATE_RESULT.replace("\"rowCount\":1,\"colCount\":1,\"text\":\"名称\"",
                        "\"rowCount\":1,\"colCount\":1,\"text\":1"),
                VALID_STATE_RESULT.replace("\"sample\":{\"range\":{\"row\":0,\"col\":0,\"rowCount\":2,\"colCount\":2}",
                        "\"sample\":{\"range\":{\"row\":0,\"col\":0,\"rowCount\":2,\"colCount\":2},\"extra\":1"),
                VALID_STATE_RESULT.replace("\"sample\":{\"range\":{\"row\":0,\"col\":0,\"rowCount\":2,\"colCount\":2}",
                        "\"sample\":{\"range\":{\"row\":0,\"col\":0,\"rowCount\":-1,\"colCount\":2}"),
                VALID_STATE_RESULT.replace("\"target\":\"VALUE\"", "\"target\":\"BAD\""),
                VALID_STATE_RESULT.replace(",\"rows\":[[\"编码\",\"名称\"],[\"1\",\"甲\"]]", ""),
                VALID_STATE_RESULT.replace("[[\"编码\",\"名称\"],[\"1\",\"甲\"]]", "[[\"编码\",\"名称\"],[1,\"甲\"]]"),
                VALID_STATE_RESULT.replace(",\"truncated\":true}}", ",\"truncated\":\"yes\"}}"));
        for (String invalid : invalidResults) {
            assertThat(guard.inspectResult("run-1", "call-1", "excel_state", STATE_ARGS, invalid, "ok", false)
                    .accepted()).as("非法嵌套 state 结果必须拒绝: " + invalid).isFalse();
        }
    }

    @Test
    void explicitToolNameDisambiguatesStateAndNavigateAndLegacyAmbiguityFailsClosed() {
        String rejected = "{\"status\":\"rejected\"}";
        assertThat(guard.inspectResult("run-1", "call-1", "excel_state", STATE_ARGS, rejected, "ok", false)
                .accepted()).as("ConfirmGate 真实 toolName=excel_state 可放行合法 rejected").isTrue();
        assertThat(guard.inspectResult("run-1", "call-1", "excel_navigate", STATE_ARGS, rejected, "ok", false)
                .accepted()).as("ConfirmGate 真实 toolName=excel_navigate 可放行合法 rejected").isTrue();
        assertThat(guard.inspectResult("run-1", "call-1", "excel_state", STATE_ARGS, VALID_STATE_RESULT, "ok", true)
                .accepted()).as("取消路径仍放行").isTrue();
        assertThat(guard.inspectResult(null, null, STATE_ARGS, rejected).accepted())
                .as("旧无 toolName 路径无法区分 state/navigate 时必须 fail-closed").isFalse();
        assertThat(guard.inspectResult(null, null,
                "{\"workbookId\":\"7:DEMO\",\"sheetName\":\"Sheet1\",\"sheetIndex\":0}", rejected).accepted())
                .as("带 sheetName/sheetIndex 仍无法区分 state/navigate，必须 fail-closed").isFalse();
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
