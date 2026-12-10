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
 * <li><b>通道与风险（S4.4d；工具安全边界批修订）</b>：前端动作必须是 {@code FRONTEND} 通道
 * （后端只挂起、不执行副作用）；{@code navigate_to} 保持 {@code READ}（只改路由/任务绑定，可逆且无持久写）；
 * <b>不得</b>升级成 DANGER；{@code start_export} 已退出模型工具注册，仅作为宿主确认链路保留；</li>
 * <li><b>披露边界</b>：退役的向导动作集必须为空，且不得出现在注册表或披露面；导入任务不再披露任何
 * AI 启动工具；事实源是 {@code AiToolNames.ALL} 与工具的 {@code @ToolScope}；</li>
 * <li><b>S4.4e + AR-03 三项</b>：{@code create_task} 按 {@code @ToolScope("*")} 在所有上下文披露，
 * 风险 {@code DANGER}、通道 {@code BACKEND}（进确认门）；现行模型注册不再有 start_* 类工具。</li>
 * </ol>
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:s44d-tool-disclosure;DB_CLOSE_DELAY=-1"
})
class ToolRegistryDisclosureTest {

    /**
     * 退役的步骤级向导动作集：当前为空（这些动作已全部退出模型注册，见 {@link #RETIRED_MODEL_TOOLS}）。
     */
    private static final List<String> SCOPED_WIZARD_TOOLS = List.of();

    /** 前端通道工具（download_export_files / navigate_to + DC-15 的 generative_form）。 */
    private static final List<String> FRONTEND_TOOLS = List.of("download_export_files",
            "navigate_to", com.example.configmgr.ai.form.GenerativeFormRules.TOOL_NAME);

    /** 已退出模型工具注册、只保留宿主侧链路的工具名。 */
    private static final List<String> RETIRED_MODEL_TOOLS = List.of("start_export", "select_definitions",
            "confirm_step", "start_precheck", "start_import", "start_publish");

    /** 现行模型注册中必须经确认门（DANGER + BACKEND）的工具（FR-5.3）。 */
    private static final List<String> DANGER_MODEL_TOOLS = List.of("create_task");

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private AiTools aiTools;

    /** 会落服务端的向导动作（已退出 AI 注册；当前为空，显式断言不删）。 */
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
                    .as("%s 的风险等级（FRONTEND 通道优先，风险档只用于如实披露，不新增确认门）", name)
                    .isEqualTo(expected);
            assertThat(toolRegistry.getMeta(name)).as("%s 已注册元数据", name).isNotNull();
        }
    }

    /**
     * 退役的向导写工具集必须为空（没有需要按步骤推进的后端向导动作）；
     * 现行模型工具中只有 {@code create_task} 进确认门（DANGER + BACKEND）。
     */
    @Test
    void wizardWritesAreNeverDanger() {
        assertThat(WIZARD_WRITE_TOOLS).as("退役的向导写工具集必须为空").isEmpty();
        for (String name : DANGER_MODEL_TOOLS) {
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
        assertThat(SCOPED_WIZARD_TOOLS).as("退役的步骤级向导动作集必须为空").isEmpty();
        List<String> names = namesFor(AiContext.empty());
        assertThat(names).as("退役工具不得因空上下文重新出现").doesNotContainAnyElementsOf(RETIRED_MODEL_TOOLS);
        assertThat(names).as("create_task 按 @ToolScope(\"*\") 在空上下文也披露").contains("create_task");
        assertThat(names).contains("list_config_defs", "list_tasks", "navigate_to");
    }

    @Test
    void wizardToolsAreNotDisclosedOnNonWizardPages() {
        assertThat(SCOPED_WIZARD_TOOLS).as("退役的步骤级向导动作集必须为空").isEmpty();
        for (String page : List.of("definitions", "data")) {
            List<String> names = namesFor(AiContext.of(page, null, null, null, null));
            assertThat(names).as("页面 %s 不得披露退役向导动作", page)
                    .doesNotContainAnyElementsOf(RETIRED_MODEL_TOOLS);
            // create_task 是 @ToolScope("*")：任意页面均披露（S4.4e 之后的现行契约）
            assertThat(names).as("页面 %s 按 * 披露 create_task", page).contains("create_task");
            // 导航动作是任意页面进入向导的入口，披露范围最宽
            assertThat(names).contains("navigate_to");
        }
    }

    /**
     * 退役的向导动作不再按步骤披露；导出步骤只剩通用入口，导入任何步骤都没有 AI 启动工具。
     */
    @Test
    void wizardToolDisclosureIsStepScoped() {
        List<String> atSelectDefs = namesFor(AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of()));
        assertThat(atSelectDefs).as("EXPORT/SELECT_DEFS：只剩导航入口，退役向导动作不可见")
                .contains("navigate_to")
                .doesNotContainAnyElementsOf(RETIRED_MODEL_TOOLS);

        List<String> atExport = namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of()));
        assertThat(atExport).as("EXPORT/EXPORT：只剩导航入口（start_export 已退出模型注册）")
                .contains("navigate_to")
                .doesNotContainAnyElementsOf(RETIRED_MODEL_TOOLS);

        // 导入：AI 已不再驱动导入向导，任何步骤都只保留通用导航入口
        for (String step : List.of("UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            assertThat(namesFor(AiContext.of("import", "IMPORT", step, 1L, Map.of()))).as("IMPORT/%s", step)
                    .contains("navigate_to")
                    .doesNotContain("select_definitions", "confirm_step", "start_precheck", "start_import",
                            "start_publish");
        }
    }

    @Test
    void retiredStartAndImportToolsAreNeverDisclosed() {
        assertThat(com.example.configmgr.ai.tool.AiToolNames.ALL).as("start_export 已退出模型注册")
                .doesNotContain("start_export");
        // 退役的 start_export 在任何导出步骤/任务中心都不再出现
        assertThat(namesFor(AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of())))
                .doesNotContain("start_export");
        assertThat(namesFor(AiContext.of("export", "EXPORT", "EXPORT", 1L, Map.of())))
                .doesNotContain("start_export");
        assertThat(namesFor(AiContext.of("tasks", null, null, null, null))).doesNotContain("start_export");
        // 导入三类启动工具已退出 AI 注册：任何导入步骤都不披露
        for (String step : List.of("UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            assertThat(namesFor(AiContext.of("import", "IMPORT", step, 1L, Map.of()))).as("IMPORT/%s", step)
                    .doesNotContain("start_precheck", "start_import", "start_publish");
        }
        // 导入启动工具不放宽：任务中心不披露
        assertThat(namesFor(AiContext.of("tasks", null, null, null, null)))
                .doesNotContain("start_precheck", "start_import", "start_publish");
    }

    @Test
    void wizardToolBodiesAreSentinelStubs() {
        // 后端桩体永不执行：任何直接调用都只能拿到哨兵文本，绝不产生副作用
        assertThat(aiTools.navigateTo("export", 1L)).isEqualTo(AiTools.FRONTEND_STUB);
        assertThat(aiTools.downloadExportFiles(1L, new String[] { "CURRENCY" })).isEqualTo(AiTools.FRONTEND_STUB);
    }

    // ── S4.4e 裁决②：create_task 的披露范围与风险 ───────────────────────────────

    @Test
    void createTaskIsDisclosedEverywhereByWildcardScopeAndDanger() {
        // @ToolScope("*") ⇒ 标签集恒含 *，任何上下文（含空上下文与非向导页面）都披露
        for (AiContext context : List.of(
                AiContext.of("tasks", null, null, null, null),
                AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, Map.of()),
                AiContext.of("import", "IMPORT", "UPLOAD", 1L, Map.of()),
                AiContext.of("definitions", null, null, null, null),
                AiContext.of("data", null, null, null, null),
                AiContext.empty())) {
            assertThat(namesFor(context)).as("上下文 %s 按 * 披露 create_task", context.getContextKey())
                    .contains("create_task");
        }
        assertThat(toolRegistry.getMeta("create_task")).as("create_task 已注册元数据").isNotNull();
        // 风险 DANGER（AR-03）：创建占任务号/进列表/可被引用，进确认门；执行通道仍是后端
        assertThat(toolRegistry.riskOf("create_task")).isEqualTo(ToolMeta.RiskLevel.DANGER);
        assertThat(toolRegistry.channelOf("create_task")).isEqualTo(ToolMeta.Channel.BACKEND);
    }

    @Test
    void retiredStartExportIsNotReintroducedByTaskState() {
        assertThat(toolRegistry.getMeta("start_export")).as("start_export 不应有注册元数据").isNull();
        for (String status : List.of("COMPLETED", "ACTIVE")) {
            AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 1L, status, Map.of());
            assertThat(namesFor(context)).as("任务状态 %s 不得重新披露已退役的 start_export", status)
                    .doesNotContain("start_export");
            assertThat(namesFor(context)).as("下载/查看已有结果的入口必须保留").contains("download_export_files");
        }
        // 导入任务的任何状态都不披露 AI 启动工具（人工导入不受影响）
        AiContext completedImport = AiContext.of("import", "IMPORT", "IMPORT", 2L, "COMPLETED", Map.of());
        assertThat(namesFor(completedImport)).doesNotContain("start_precheck", "start_import", "start_publish");
    }

    @Test
    void everyRegisteredCallbackHasMetadataAndScope() {
        for (var callback : toolRegistry.allCallbacks()) {
            String name = callback.getToolDefinition().name();
            assertThat(toolRegistry.getMeta(name)).as("%s 必须有元数据", name).isNotNull();
            assertThat(toolRegistry.getMeta(name).getScopePatterns()).as("%s 必须有 scope", name).isNotEmpty();
        }
    }

    // ── S4.4e 裁决⑥：现行 DANGER 模型工具一律经确认门（FR-5.3） ─────────────────

    @Test
    void dangerModelToolsRequireConfirmGate() {
        assertThat(DANGER_MODEL_TOOLS).as("现行确认门工具集必须非空").isNotEmpty();
        for (String name : DANGER_MODEL_TOOLS) {
            assertThat(toolRegistry.riskOf(name)).as("%s 必须经确认门（FR-5.3 明文清单）", name)
                    .isEqualTo(ToolMeta.RiskLevel.DANGER);
            assertThat(toolRegistry.channelOf(name)).as("%s 仍由后端执行（放行后创建作业）", name)
                    .isEqualTo(ToolMeta.Channel.BACKEND);
        }
        assertThat(toolRegistry.getMeta("start_export")).as("start_export 已退出模型注册").isNull();
        // 风险元数据 → 挂起种类 → 确认门 的整条链路由 ConfirmGateWiringTest 锁（无 Redis 的行为用例）
    }

    // ── DC-14 T1：防线①（披露）与防线③（执行兜底）必须同源 ─────────────────────

    /**
     * 防线③复查用的 {@code matchesContext} 与防线①的披露集必须<b>完全一致</b> ——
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
        assertThat(allTools).as("scope guard 对账必须使用非空的当前注册工具集").isNotEmpty();

        for (AiContext context : contexts) {
            List<String> disclosed = namesFor(context);
            for (String tool : allTools) {
                assertThat(toolRegistry.matchesContext(tool, context))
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

    private List<String> namesFor(AiContext context) {
        return toolRegistry.forContext(context).stream()
                .map(ToolCallback::getToolDefinition)
                .map(definition -> definition.name())
                .toList();
    }

}
