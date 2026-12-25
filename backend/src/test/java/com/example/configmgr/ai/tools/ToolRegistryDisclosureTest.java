package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S4.4d 用例（S4.4e 扩充）：工具元数据与渐进披露（FR-5.2 三重防线的防线①）。
 *
 * <p>覆盖三类容易在改动中悄悄失守的事：
 * <ol>
 * <li><b>通道与风险（S4.4d；工具安全边界批修订）</b>：现存向导动作必须是 {@code FRONTEND} 通道
 * （后端只挂起、不执行副作用）；{@code navigate_to} 保持 {@code READ}（只改路由/任务绑定，可逆且无持久写）；
 * <b>不得</b>升级成 DANGER —— FRONTEND 通道优先，且真正的数据出口由 {@code start_export} 确认门兜底；</li>
 * <li><b>披露边界</b>：导出能力按<b>能成功的步骤</b>披露；非向导页面（配置定义/数据浏览）
 * 与空上下文不披露；导入任务不再披露任何 AI 启动工具，并显式登记 S4.4d 放宽的
 * {@code start_export}（增加 {@code page:tasks}）；</li>
 * <li><b>S4.4e + AR-03 三项</b>：{@code create_task} 的披露范围（任务中心 + 两类向导页，其余页面不披露）
 * 与风险（{@code DANGER}，进确认门）；启动类四个工具一律 {@code DANGER}（确认门，FR-5.3）；
 * 任务 COMPLETED 不再单独收窄 {@code start_export}（是否已有成功作业由预检/域层裁决）。</li>
 * </ol>
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:s44d-tool-disclosure;DB_CLOSE_DELAY=-1"
})
class ToolRegistryDisclosureTest {

    /**
     * 受页面/任务类型约束的 3 个向导动作（{@code navigate_to} 是任意页面的导航入口，
     * 披露范围为 {@code *}，不参与"非向导页面不披露"的断言）。
     */
    private static final List<String> SCOPED_WIZARD_TOOLS = List.of();

    /** 前端通道工具（download_export_files / navigate_to + DC-15 的 generative_form）。 */
    private static final List<String> FRONTEND_TOOLS = List.of("download_export_files",
            "navigate_to", com.example.configmgr.ai.form.GenerativeFormRules.TOOL_NAME);

    /** S4.4e 裁决⑥：必须经确认门的启动类工具（FR-5.3；导入三类已退出 AI 注册）。 */
    private static final List<String> GATED_START_TOOLS = List.of("start_export");

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private AiTools aiTools;

    /** 会落服务端的向导动作（已退出 AI 注册）。 */
    private static final List<String> WIZARD_WRITE_TOOLS = List.of();

    @Test
    void wizardToolsUseFrontendChannelAndHonestRisk() {
        for (String name : FRONTEND_TOOLS) {
            assertThat(toolRegistry.channelOf(name))
                    .as("%s 的执行通道", name)
                    .isEqualTo(ToolMeta.Channel.FRONTEND);
            ToolMeta.RiskLevel expected = WIZARD_WRITE_TOOLS.contains(name)
                    ? ToolMeta.RiskLevel.WRITE
                    : ToolMeta.RiskLevel.READ;
            assertThat(toolRegistry.riskOf(name))
                    .as("%s 的风险等级（三个向导动作都会落服务端：条件 PUT / 勾选 / 步骤推进；"
                            + "FRONTEND 通道优先，风险档只用于如实披露，不新增确认门）", name)
                    .isEqualTo(expected);
            assertThat(toolRegistry.getMeta(name)).as("%s 已注册元数据", name).isNotNull();
        }
    }

    /**
     * 确认边界（用户 2026-10-25 裁决）：三个向导动作的"实际后果"不足以进确认门，但**必须**
     * 走 {@code FRONTEND} 挂起（等前端回执），而不是被风险档误判成后端确认卡；
     * DANGER 只留给四个 {@code start_*}（后端执行、可造成业务数据落库/发布）。
     */
    @Test
    void wizardWritesAreNeverDanger() {
        for (String name : WIZARD_WRITE_TOOLS) {
            assertThat(toolRegistry.riskOf(name)).as(name).isEqualTo(ToolMeta.RiskLevel.WRITE);
        }
        for (String name : GATED_START_TOOLS) {
            assertThat(toolRegistry.riskOf(name)).as(name).isEqualTo(ToolMeta.RiskLevel.DANGER);
        }
    }

    /**
    /**
     * B3-3：AI 在线编辑器与 9 个表格工具不再注册、不再披露；人工下载与业务主链工具保留。
     */
    @Test
    void sheetToolsAndEditorAreNotDisclosed() {
        List<String> removed = List.of("open_export_file_editor", "read_sheet_summary", "aggregate_sheet",
                "inspect_columns", "review_cells", "find_rows", "normalize_column", "replace_values", "update_rows",
                "undo_last_sheet_edit");
        List<String> disclosed = namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of()));
        for (String name : removed) {
            assertThat(toolRegistry.getMeta(name)).as("%s 不应注册元数据", name).isNull();
            assertThat(toolRegistry.getCallback(name)).as("%s 不应注册回调", name).isNull();
            assertThat(com.example.configmgr.ai.tool.AiToolNames.ALL).as("%s 不应在唯一注册表", name)
                    .doesNotContain(name);
            assertThat(disclosed).as("%s 不应被披露", name).doesNotContain(name);
        }
        assertThat(disclosed).as("人工下载与业务主链保留")
                .contains("download_export_files", "navigate_to", "create_task",
                        com.example.configmgr.ai.form.GenerativeFormRules.TOOL_NAME);
        assertThat(toolRegistry.getMeta("download_export_files")).isNotNull();
    }

    /**
     * 任务中心（向导入口页）只披露<b>入口动作</b>：{@code navigate_to}（任意页面进向导）与
     * {@code create_task}（没有任务时建任务）。
     *
     * <p>步骤级向导动作在任务中心不披露：任务中心没有「当前步骤」这个事实，模型必须先
     * {@code navigate_to} 进向导、再按披露面逐步走（见 {@link #wizardToolDisclosureIsStepScoped}）。
     */
    @Test
    void taskCenterDisclosesEntryActionsButNotStepScopedWizardActions() {
        List<String> names = namesFor(AiContext.of("tasks", null, null, null, null));
        assertThat(names).contains("navigate_to", "create_task");
        assertThat(names).doesNotContain("select_definitions", "confirm_step");
    }

    @Test
    void wizardToolsAreNotDisclosedWithoutWorkspaceContext() {
        List<String> names = namesFor(AiContext.empty());
        assertThat(names).doesNotContainAnyElementsOf(SCOPED_WIZARD_TOOLS);
        assertThat(names).doesNotContain("create_task");
        assertThat(names).contains("list_config_defs", "list_tasks", "navigate_to");
    }

    @Test
    void wizardToolsAreNotDisclosedOnNonWizardPages() {
        for (String page : List.of("definitions", "data")) {
            List<String> names = namesFor(AiContext.of(page, null, null, null, null));
            assertThat(names).as("页面 %s 不得披露向导动作", page)
                    .doesNotContainAnyElementsOf(SCOPED_WIZARD_TOOLS);
            // 创建任务同理：只在任务中心/向导披露（S4.4e 裁决②）
            assertThat(names).as("页面 %s 不得披露 create_task", page).doesNotContain("create_task");
            // 导航动作是任意页面进入向导的入口，披露范围最宽
            assertThat(names).contains("navigate_to");
        }
    }

    /**
     * 向导动作按能成功的步骤披露，与前端动作表同源：配置选择只在 SELECT_DEFS/UPLOAD，
     * 步骤推进在整个任务内，导出启动只在 EXPORT。
     */
    @Test
    void wizardToolDisclosureIsStepScoped() {
        List<String> atSelectDefs = namesFor(AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of()));
        assertThat(atSelectDefs).as("EXPORT/SELECT_DEFS：只剩导航入口，启动工具不可见")
                .contains("navigate_to")
                .doesNotContain("start_export", "select_definitions", "confirm_step");

        List<String> atExport = namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of()));
        assertThat(atExport).as("EXPORT/EXPORT：只剩导航与作业入口")
                .contains("navigate_to", "start_export")
                .doesNotContain("select_definitions", "confirm_step");

        // 导入：AI 已不再驱动导入向导，任何步骤都只保留通用导航入口
        for (String step : List.of("UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            assertThat(namesFor(AiContext.of("import", "IMPORT", step, 1L, Map.of()))).as("IMPORT/%s", step)
                    .contains("navigate_to")
                    .doesNotContain("select_definitions", "confirm_step", "start_precheck", "start_import",
                            "start_publish");
        }
    }

    @Test
    void backendToolDisclosureIsUnchanged() {
        // 后端作业类工具的披露口径：只在对应任务类型的具体步骤出现
        assertThat(namesFor(AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of())))
                .doesNotContain("start_export");
        assertThat(namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of())))
                .contains("start_export");
        // 导入三类启动工具已退出 AI 注册：任何导入步骤都不披露
        for (String step : List.of("UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            assertThat(namesFor(AiContext.of("import", "IMPORT", step, 1L, Map.of()))).as("IMPORT/%s", step)
                    .doesNotContain("start_precheck", "start_import", "start_publish");
        }
        // S4.4d 既有工具披露调整①：任务中心（向导入口）也披露 start_export，
        // 使"在任务中心一句话驱动导出"能在同一轮内跑到启动作业（理由见 AiTools#startExport）
        assertThat(namesFor(AiContext.of("tasks", null, null, null, null))).contains("start_export");
        // 导入启动工具不放宽：任务中心不披露
        assertThat(namesFor(AiContext.of("tasks", null, null, null, null)))
                .doesNotContain("start_precheck", "start_import", "start_publish");
    }

    @Test
    void wizardToolBodiesAreSentinelStubs() {
        // 后端桩体永不执行：任何直接调用都只能拿到哨兵文本，绝不产生副作用
        assertThat(aiTools.navigateTo("export", 1L)).isEqualTo(AiTools.FRONTEND_STUB);
        assertThat(aiTools.downloadExportFiles("1", new String[] { "CURRENCY" }))
                .isEqualTo(AiTools.FRONTEND_STUB);
    }

    // ── S4.4e 裁决②：create_task 的披露范围与风险 ───────────────────────────────

    @Test
    void createTaskIsDisclosedAtTaskCenterAndWizardPages() {
        assertThat(namesFor(AiContext.of("tasks", null, null, null, null))).contains("create_task");
        assertThat(namesFor(AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of()))).contains("create_task");
        assertThat(namesFor(AiContext.of("import", "IMPORT", "UPLOAD", 1L, Map.of()))).contains("create_task");
        // 非向导页面与空上下文不披露：创建任务只在"任务现场"（任务中心/向导）有意义
        assertThat(namesFor(AiContext.of("definitions", null, null, null, null))).doesNotContain("create_task");
        assertThat(namesFor(AiContext.of("data", null, null, null, null))).doesNotContain("create_task");
        assertThat(namesFor(AiContext.empty())).doesNotContain("create_task");
        // 风险 DANGER（AR-03）：创建占任务号/进列表/可被引用，进确认门；执行通道仍是后端
        assertThat(toolRegistry.riskOf("create_task")).isEqualTo(ToolMeta.RiskLevel.DANGER);
        assertThat(toolRegistry.channelOf("create_task")).isEqualTo(ToolMeta.Channel.BACKEND);
    }

    @Test
    void completedExportTaskKeepsStartExportAvailableForJobFactChecks() {
        AiContext completed = AiContext.of("export", "EXPORT", "EXPORT", 1L, "COMPLETED", Map.of());
        AiContext active = AiContext.of("export", "EXPORT", "EXPORT", 1L, "ACTIVE", Map.of());

        assertThat(namesFor(completed)).as("任务 COMPLETED 不等于已有成功 EXPORT 作业，披露面不做状态特判")
                .contains("start_export");
        assertThat(toolRegistry.isContextMatched("start_export", completed))
            .as("披露面与执行面同判据；是否有成功作业由预检和 JobService 裁决").isTrue();
        assertThat(namesFor(completed)).as("下载/查看已有结果的入口必须保留").contains("download_export_files");
        assertThat(namesFor(active)).as("ACTIVE 任务照旧披露").contains("start_export");
        assertThat(toolRegistry.isContextMatched("start_export", active)).isTrue();
        // 导入任务的任何状态都不披露 AI 启动工具（人工导入不受影响）
        AiContext completedImport = AiContext.of("import", "IMPORT", "IMPORT", 2L, "COMPLETED", Map.of());
        assertThat(namesFor(completedImport)).doesNotContain("start_precheck", "start_import", "start_publish");
    }

    @Test
    void everyRegisteredCallbackHasMetadataAndScope() {
        java.util.Map<String, ToolCallback> byName = new java.util.LinkedHashMap<>();
        for (ToolCallback callback : toolRegistry.forContext(
                AiContext.of("tasks", "EXPORT", "EXPORT", 1L, Map.of()))) {
            byName.putIfAbsent(callback.getToolDefinition().name(), callback);
        }
        for (ToolCallback callback : toolRegistry.forContext(
                AiContext.of("excel-editor", "EXPORT", "EXPORT", 1L, Map.of()))) {
            byName.putIfAbsent(callback.getToolDefinition().name(), callback);
        }
        for (ToolCallback callback : toolRegistry.forContext(
                AiContext.of("import", "IMPORT", "PRECHECK", 1L, Map.of()))) {
            byName.putIfAbsent(callback.getToolDefinition().name(), callback);
        }
        List<ToolCallback> callbacks = new java.util.ArrayList<>(byName.values());
        assertThat(callbacks).hasSize(toolRegistry.registeredCount());
        for (var callback : callbacks) {
            String name = callback.getToolDefinition().name();
            assertThat(toolRegistry.getMeta(name)).as("%s 必须有元数据", name).isNotNull();
            assertThat(toolRegistry.getMeta(name).getScopePatterns()).as("%s 必须有 scope", name).isNotEmpty();
        }
    }

    // ── S4.4e 裁决⑥：启动类工具一律经确认门（FR-5.3） ──────────────────────────

    @Test
    void startToolsRequireConfirmGate() {
        for (String name : GATED_START_TOOLS) {
            assertThat(toolRegistry.riskOf(name)).as("%s 必须经确认门（FR-5.3 明文清单）", name)
                    .isEqualTo(ToolMeta.RiskLevel.DANGER);
            assertThat(toolRegistry.channelOf(name)).as("%s 仍由后端执行（放行后创建作业）", name)
                    .isEqualTo(ToolMeta.Channel.BACKEND);
        }
        // 风险元数据 → 挂起种类 → 确认门 的整条链路由 ConfirmGateWiringTest 锁（无 Redis 的行为用例）
    }

    // ── DC-14 T1：防线①（披露）与防线③（执行兜底）必须同源 ─────────────────────

    /**
     * 防线③复查用的 {@code isContextMatched} 与防线①的披露集必须<b>完全一致</b> ——
     * 否则会出现"披露了却被拦"（功能缺失）或"没披露却放行"（防线③形同虚设）两种漂移。
     * 这里对全部注册工具 × 全部代表性上下文做一次全量对账。
     */
    @Test
    void scopeGuardMatchesDisclosedSet() {
        List<AiContext> contexts = List.of(
                AiContext.empty(),
                AiContext.of("tasks", null, null, null, null),
                AiContext.of("definitions", null, null, null, null),
                AiContext.of("data", null, null, null, null),
                AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of()),
                AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of()),
                AiContext.of("import", "IMPORT", "UPLOAD", 1L, Map.of()),
                AiContext.of("import", "IMPORT", "PRECHECK", 1L, Map.of()),
                AiContext.of("import", "IMPORT", "IMPORT", 1L, Map.of()),
                AiContext.of("import", "IMPORT", "PUBLISH", 1L, Map.of()));
        List<String> allTools = List.of("list_config_defs", "get_config_def", "list_tasks", "get_workspace_state",
                "check_job_status", "create_task", "start_export",
                "download_export_files", "navigate_to",
                com.example.configmgr.ai.form.GenerativeFormRules.TOOL_NAME);

        for (AiContext context : contexts) {
            List<String> disclosed = namesFor(context);
            for (String tool : allTools) {
                assertThat(toolRegistry.isContextMatched(tool, context))
                        .as("上下文 %s 下 %s 的执行兜底判定应与披露集一致", context.getContextKey(), tool)
                        .isEqualTo(disclosed.contains(tool));
            }
        }
    }

    @Test
    void nullContextAndNullMetadataDefaultsAreStable() throws Exception {
        assertThat(toolRegistry.isContextMatched("list_tasks", null))
                .isEqualTo(toolRegistry.isContextMatched("list_tasks", AiContext.empty()));
        assertThat(toolRegistry.riskOf("missing-risk-channel")).isEqualTo(ToolMeta.RiskLevel.READ);
        assertThat(toolRegistry.channelOf("missing-risk-channel")).isEqualTo(ToolMeta.Channel.BACKEND);

        ToolMeta meta = new ToolMeta();
        meta.setName("null-risk-channel");
        meta.setRiskLevel(null);
        meta.setChannel(null);
        Field metaMapField = ToolRegistry.class.getDeclaredField("metaMap");
        metaMapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, ToolMeta> metaMap = (Map<String, ToolMeta>) metaMapField.get(toolRegistry);
        metaMap.put(meta.getName(), meta);
        try {
            assertThat(toolRegistry.riskOf(meta.getName())).isEqualTo(ToolMeta.RiskLevel.READ);
            assertThat(toolRegistry.channelOf(meta.getName())).isEqualTo(ToolMeta.Channel.BACKEND);
        } finally {
            metaMap.remove(meta.getName());
        }
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** JSON 数组节点的元素文本（{@code required} 等数组型关键字）。 */
    private static List<String> textValues(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(element -> values.add(element.asText()));
        return values;
    }

    @Test
    void excelStateToolsAreDisclosedOnlyOnExcelEditorPage() {
        List<String> excelTools = List.of("excel_navigate", "excel_state", "excel_edit", "excel_history",
                "excel_find", "excel_replace");
        AiContext editor = AiContext.of("excel-editor", "EXPORT", "EXPORT", 1L, Map.of());
        assertThat(namesFor(editor)).containsAll(excelTools);
        assertThat(namesFor(editor)).as("页面外不披露").contains("navigate_to");
        for (String page : List.of("tasks", "export", "import", "definitions", "data", "settings_ai")) {
            AiContext other = AiContext.of(page, "EXPORT", "EXPORT", 1L, Map.of());
            assertThat(namesFor(other)).as("非 excel-editor 页面不披露 Excel 工具：" + page)
                    .doesNotContainAnyElementsOf(excelTools);
            for (String tool : excelTools) {
                assertThat(toolRegistry.isContextMatched(tool, other)).as("直接调用也必须拒绝：" + page + "/" + tool)
                        .isFalse();
            }
        }
        for (String tool : excelTools) {
            assertThat(toolRegistry.channelOf(tool)).isEqualTo(ToolMeta.Channel.FRONTEND);
            ToolMeta.RiskLevel expected = tool.equals("excel_replace") || tool.equals("excel_edit")
                    || tool.equals("excel_history")
                    ? ToolMeta.RiskLevel.DANGER
                    : ToolMeta.RiskLevel.READ;
            assertThat(toolRegistry.riskOf(tool)).as(tool + " 风险等级").isEqualTo(expected);
            assertThat(toolRegistry.isContextMatched(tool, editor)).isTrue();
        }
    }

    private List<String> namesFor(AiContext context) {
        return toolRegistry.forContext(context).stream()
                .map(ToolCallback::getToolDefinition)
                .map(definition -> definition.name())
                .toList();
    }

}
