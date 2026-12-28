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
 * 工具元数据与渐进披露（FR-5.2 三重防线的防线①）：17 个模型工具的当前契约。
 *
 * <p>覆盖：
 * <ol>
 * <li><b>通道与风险</b>：仍在模型披露面的前端通道工具为 {@code FRONTEND}、当前风险为 {@code READ}；
 * {@code start_review} 保持 IMPORT 任务的 {@code DANGER} 确认门契约；</li>
 * <li><b>披露边界</b>：三个已删除工具及 {@code start_export}/{@code start_precheck} 宿主内部协议名不进入
 * 模型注册表/披露面；空上下文与非向导页面不披露已退出动作；EXPORT/EXPORT 与 COMPLETED 保留
 * 当前下载、导航、create_task、工作区快照等入口；</li>
 * <li><b>防线一致</b>：{@code ToolRegistry.isContextMatched} 与 {@code forContext} 在全部 17 个注册工具 ×
 * 代表性上下文上完全一致。</li>
 * </ol>
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:s44d-tool-disclosure;DB_CLOSE_DELAY=-1"
})
class ToolRegistryDisclosureTest {

    /** 前端通道工具（download_export_files / navigate_to + DC-15 的 generative_form）。 */
    private static final List<String> FRONTEND_TOOLS = List.of("download_export_files",
            "navigate_to", com.example.configmgr.ai.form.GenerativeFormRules.TOOL_NAME);

    /** 已退出模型注册或宿主内部协议名，不得再出现在模型披露面。 */
    private static final List<String> RETIRED_MODEL_TOOL_NAMES = List.of(
            "get_config_def", "list_tasks", "check_job_status", "start_export", "start_precheck");

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private AiTools aiTools;

    @Test
    void wizardToolsUseFrontendChannelAndHonestRisk() {
        for (String name : FRONTEND_TOOLS) {
            assertThat(toolRegistry.channelOf(name))
                    .as("%s 的执行通道", name)
                    .isEqualTo(ToolMeta.Channel.FRONTEND);
            assertThat(toolRegistry.riskOf(name))
                    .as("%s 当前为只读/前端回执通道，风险档 READ", name)
                    .isEqualTo(ToolMeta.RiskLevel.READ);
            assertThat(toolRegistry.getMeta(name)).as("%s 已注册元数据", name).isNotNull();
        }
    }

    /**
     * B3-3 与三工具裁剪后：AI 在线编辑器、表格工具、三个已删除模型工具及宿主内部启动协议名
     * 不再注册、不再披露；人工下载与业务主链工具保留。
     */
    @Test
    void sheetToolsAndEditorAreNotDisclosed() {
        List<String> removed = new ArrayList<>(List.of("open_export_file_editor", "read_sheet_summary", "aggregate_sheet",
                "inspect_columns", "review_cells", "find_rows", "normalize_column", "replace_values", "update_rows",
                "undo_last_sheet_edit"));
        removed.addAll(RETIRED_MODEL_TOOL_NAMES);
        List<String> disclosed = namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of()));
        assertThat(com.example.configmgr.ai.tool.AiToolNames.ALL).hasSize(17);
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
        assertThat(names).contains("list_config_defs", "get_workspace_state", "navigate_to", "create_task");
        assertThat(names).doesNotContain("get_config_def", "list_tasks", "check_job_status", "start_export",
                "start_precheck", "start_import", "start_publish", "select_definitions", "confirm_step");
        assertThat(names).doesNotContain("start_review", "download_export_files");
    }

    @Test
    void wizardToolsAreNotDisclosedOnNonWizardPages() {
        for (String page : List.of("definitions", "data")) {
            List<String> names = namesFor(AiContext.of(page, null, null, null, null));
            assertThat(names).as("页面 %s 不得披露已退出动作", page)
                    .doesNotContain("start_export", "start_precheck", "start_import", "start_publish",
                            "select_definitions", "confirm_step", "get_config_def", "list_tasks", "check_job_status");
            assertThat(names).as("页面 %s 保留导航与当前任务创建入口", page)
                    .contains("navigate_to", "create_task");
            assertThat(names).as("页面 %s 不披露需任务上下文的后端动作", page)
                    .doesNotContain("start_review", "download_export_files");
        }
    }

    /**
     * 披露按现行 scope 生效：下载仅在 EXPORT/EXPORT，start_review 仅在 IMPORT，已退出启动动作永不披露。
     */
    @Test
    void wizardToolDisclosureIsStepScoped() {
        List<String> atSelectDefs = namesFor(AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of()));
        assertThat(atSelectDefs).as("EXPORT/SELECT_DEFS：保留导航与创建入口，下载/启动动作不可见")
                .contains("navigate_to", "create_task")
                .doesNotContain("start_export", "download_export_files", "select_definitions", "confirm_step");

        List<String> atExport = namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of()));
        assertThat(atExport).as("EXPORT/EXPORT：保留下载、导航与创建等现行入口，start_export 不再披露")
                .contains("navigate_to", "download_export_files", "create_task", "get_workspace_state")
                .doesNotContain("start_export", "select_definitions", "confirm_step");

        // 导入：AI 已不再驱动导入向导，已退出启动动作在任何步骤都不披露
        for (String step : List.of("UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            assertThat(namesFor(AiContext.of("import", "IMPORT", step, 1L, Map.of()))).as("IMPORT/%s", step)
                    .contains("navigate_to")
                    .doesNotContain("select_definitions", "confirm_step", "start_precheck", "start_import",
                            "start_publish", "start_export");
        }
    }

    @Test
    void backendToolDisclosureIsUnchanged() {
        // 后端作业类工具的披露口径：下载仅在 EXPORT/EXPORT；start_export 已退出模型披露
        assertThat(namesFor(AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of())))
                .doesNotContain("start_export", "download_export_files");
        assertThat(namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of())))
                .contains("download_export_files", "navigate_to", "create_task")
                .doesNotContain("start_export");
        // 导入启动工具已退出 AI 注册：任何导入步骤都不披露
        for (String step : List.of("UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            assertThat(namesFor(AiContext.of("import", "IMPORT", step, 1L, Map.of()))).as("IMPORT/%s", step)
                    .doesNotContain("start_precheck", "start_import", "start_publish", "start_export");
        }
        // 任务中心保留导航与创建入口，不再披露宿主内部协议名 start_export
        assertThat(namesFor(AiContext.of("tasks", null, null, null, null)))
                .contains("navigate_to", "create_task")
                .doesNotContain("start_export", "start_precheck", "start_import", "start_publish");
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
    void createTaskIsDisclosedWithDangerRisk() {
        for (AiContext context : List.of(
                AiContext.of("tasks", null, null, null, null),
                AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of()),
                AiContext.of("import", "IMPORT", "UPLOAD", 1L, Map.of()),
                AiContext.of("definitions", null, null, null, null),
                AiContext.of("data", null, null, null, null),
                AiContext.empty())) {
            assertThat(namesFor(context)).as("当前 scope=* 的 create_task 应披露于 %s", context.getContextKey())
                    .contains("create_task");
        }
        // 风险 DANGER（AR-03）：创建占任务号/进列表/可被引用，进确认门；执行通道仍是后端
        assertThat(toolRegistry.riskOf("create_task")).isEqualTo(ToolMeta.RiskLevel.DANGER);
        assertThat(toolRegistry.channelOf("create_task")).isEqualTo(ToolMeta.Channel.BACKEND);
    }

    @Test
    void completedExportTaskKeepsCurrentDownloadAndNavigationEntries() {
        AiContext completed = AiContext.of("export", "EXPORT", "EXPORT", 1L, "COMPLETED", Map.of());
        AiContext active = AiContext.of("export", "EXPORT", "EXPORT", 1L, "ACTIVE", Map.of());

        assertThat(namesFor(completed)).as("COMPLETED 仍保留下载、导航、创建与工作区快照等现行入口")
                .contains("download_export_files", "navigate_to", "create_task", "get_workspace_state")
                .doesNotContain("start_export");
        assertThat(namesFor(completed)).as("下载入口在 COMPLETED 仍披露").contains("download_export_files");
        assertThat(namesFor(active)).as("ACTIVE 同样只披露现行入口，不再披露 start_export")
                .contains("download_export_files", "navigate_to", "create_task")
                .doesNotContain("start_export");
        // 导入任务的任何状态都不披露 AI 启动工具（人工导入不受影响）
        AiContext completedImport = AiContext.of("import", "IMPORT", "IMPORT", 2L, "COMPLETED", Map.of());
        assertThat(namesFor(completedImport)).doesNotContain("start_precheck", "start_import", "start_publish",
                "start_export");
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
    void retiredStartToolsAreNotModelRegisteredAndStartReviewKeepsImportConfirmContract() {
        assertThat(com.example.configmgr.ai.tool.AiToolNames.ALL).hasSize(17)
                .doesNotContain("start_export", "start_precheck", "get_config_def", "list_tasks", "check_job_status");
        for (String name : RETIRED_MODEL_TOOL_NAMES) {
            assertThat(toolRegistry.getMeta(name)).as("%s 不应注册元数据", name).isNull();
            assertThat(toolRegistry.getCallback(name)).as("%s 不应注册回调", name).isNull();
        }
        assertThat(toolRegistry.riskOf("start_review")).isEqualTo(ToolMeta.RiskLevel.DANGER);
        assertThat(toolRegistry.channelOf("start_review")).isEqualTo(ToolMeta.Channel.BACKEND);
        assertThat(namesFor(AiContext.of("import", "IMPORT", "PRECHECK", 1L, Map.of())))
                .contains("start_review")
                .doesNotContain("start_export", "start_precheck");
        assertThat(namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of())))
                .doesNotContain("start_review", "start_export");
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
        List<String> allTools = com.example.configmgr.ai.tool.AiToolNames.ALL;

        assertThat(allTools).hasSize(17).doesNotContain("start_export", "start_precheck");
        for (AiContext context : contexts) {
            List<String> disclosed = namesFor(context);
            for (String tool : allTools) {
                assertThat(toolRegistry.isContextMatched(tool, context))
                        .as("上下文 %s 下 %s 的执行兜底判定应与披露集一致", context.getContextKey(), tool)
                        .isEqualTo(disclosed.contains(tool));
            }
            assertThat(disclosed).as("上下文 %s 不披露已退出模型工具/宿主内部协议名", context.getContextKey())
                    .doesNotContain("start_export", "start_precheck", "get_config_def", "list_tasks", "check_job_status");
        }
    }

    @Test
    void nullContextAndNullMetadataDefaultsAreStable() throws Exception {
        assertThat(toolRegistry.isContextMatched("list_config_defs", null))
                .isEqualTo(toolRegistry.isContextMatched("list_config_defs", AiContext.empty()));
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
