package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.form.GenerativeFormGuard;
import com.example.configmgr.ai.form.GenerativeFormRules;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.web.AiToolsController;
import com.example.configmgr.common.ErrorCodes;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * DC-15 用例⑤：{@code generative_form} 的<b>披露上下文</b>与元数据（FR-5.2 防线①）。
 *
 * <p>披露口径：该工具的 scope 为 {@code *}，任何上下文都披露（任务中心、导出/导入向导各步骤、
 * {@code definitions}/{@code data} 等浏览页，以及空上下文）—— 披露回答的是"可不可以看见这个工具"，
 * 不是"模型可不可以开卡"。
 *
 * <p>开卡仍由 {@link GenerativeFormGuard} 收窄：只有"导出选择步 + 选择已初始化 + 任务 id 有效"
 * 才接受模型表单；其余上下文（含本用例覆盖的 {@code definitions}/{@code data}/空上下文）一律拒绝，
 * 由宿主选择卡负责收集。
 *
 * <p>三道防线同源：这里同时断言"披露集"（防线①）与 {@code matchesContext}（防线③执行兜底）
 * 对同一工具给出<b>一致</b>的判定 —— 与 {@code ToolRegistryDisclosureTest#scopeGuardMatchesDisclosedSet}
 * 同一方法论。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:gfa-form-disclosure;DB_CLOSE_DELAY=-1"
})
class GenerativeFormDisclosureTest {

    /** 固定 SELECT_DEFINITIONS 表单：过 schema 白名单；用于"披露但 Guard 仍拒绝模型开卡"的负例。 */
    private static final String SELECT_DEFINITIONS_FORM = "{\"form\":{\"purpose\":\"SELECT_DEFINITIONS\","
            + "\"title\":\"选择配置项\",\"fields\":[{\"key\":\"defCodes\",\"label\":\"配置项\","
            + "\"type\":\"multi_select\",\"required\":true,\"options\":["
            + "{\"value\":\"CURRENCY\",\"label\":\"币种\"}]}]}}";

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private AiTools aiTools;

    @Autowired
    private GenerativeFormGuard guard;

    @Test
    void toolIsRegisteredAsReadOnlyFrontendChannelTool() {
        assertThat(toolRegistry.getMeta(GenerativeFormRules.TOOL_NAME)).isNotNull();
        assertThat(toolRegistry.channelOf(GenerativeFormRules.TOOL_NAME))
                .as("副作用（渲染表单/收集值）在前端，后端只挂起与回灌")
                .isEqualTo(ToolMeta.Channel.FRONTEND);
        assertThat(toolRegistry.riskOf(GenerativeFormRules.TOOL_NAME))
                .as("表单本身不产生后端副作用；用户的提交动作本身就是人的参与（不进确认门）")
                .isEqualTo(ToolMeta.RiskLevel.READ);
    }

    @Test
    void disclosedAtTaskCenterAndInsideTaskWizards() {
        // 场景①：任务中心（AI 面板的主现场）
        assertThat(namesFor(AiContext.of("tasks", null, null, null, null))).contains(GenerativeFormRules.TOOL_NAME);
        // 场景①：导出向导
        for (String step : List.of("SELECT_DEFS", "EXPORT")) {
            assertThat(namesFor(AiContext.of("export", "EXPORT", step, 1L, null)))
                    .as("EXPORT/%s 应披露 generative_form", step)
                    .contains(GenerativeFormRules.TOOL_NAME);
        }
        // 场景②：任意任务上下文（导入向导的各步骤同样可能信息不足）
        for (String step : List.of("SELECT_DEFS", "UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            assertThat(namesFor(AiContext.of("import", "IMPORT", step, 1L, null)))
                    .as("IMPORT/%s 应披露 generative_form", step)
                    .contains(GenerativeFormRules.TOOL_NAME);
        }
    }

    @Test
    void disclosedOnDefinitionsDataAndEmptyContextsWhileGuardStillRejectsModelSelection() {
        for (String page : List.of("definitions", "data")) {
            assertThat(namesFor(AiContext.of(page, null, null, null, null)))
                    .as("页面 %s 同样披露 generative_form（scope=* 与披露面同源）", page)
                    .contains(GenerativeFormRules.TOOL_NAME);
        }
        assertThat(namesFor(AiContext.empty())).contains(GenerativeFormRules.TOOL_NAME);

        // 披露 ≠ 允许模型重开选择卡：definitions/data/empty 三组上下文仍由 Guard 拒绝
        // （选择未初始化 ⇒ 由宿主选择卡负责，表单不下发）。
        for (AiContext context : List.of(
                AiContext.of("definitions", null, null, null, null),
                AiContext.of("data", null, null, null, null),
                AiContext.empty())) {
            FrontendToolGuard.Verdict verdict = this.guard.inspectArguments(
                    GenerativeFormRules.TOOL_NAME, SELECT_DEFINITIONS_FORM, context);
            assertThat(verdict.accepted())
                    .as("上下文 %s：未初始化选择 ⇒ 模型表单必须被拒", context.getContextKey())
                    .isFalse();
            assertThat(verdict.code()).isEqualTo(ErrorCodes.FORM_SLOTS_ALREADY_KNOWN);
        }
    }

    @Test
    void disclosureAndScopeGuardAgreeOnEveryContext() {
        List<AiContext> contexts = List.of(
                AiContext.empty(),
                AiContext.of("tasks", null, null, null, null),
                AiContext.of("definitions", null, null, null, null),
                AiContext.of("data", null, null, null, null),
                AiContext.of("export", "EXPORT", "SELECT_DEFS", 1L, null),
                AiContext.of("export", "EXPORT", "EXPORT", 1L, null),
                AiContext.of("import", "IMPORT", "UPLOAD", 1L, null),
                AiContext.of("import", "IMPORT", "PRECHECK", 1L, null),
                AiContext.of("import", "IMPORT", "IMPORT", 1L, null),
                AiContext.of("import", "IMPORT", "PUBLISH", 1L, null));
        for (AiContext context : contexts) {
            boolean disclosed = namesFor(context).contains(GenerativeFormRules.TOOL_NAME);
            assertThat(toolRegistry.matchesContext(GenerativeFormRules.TOOL_NAME, context))
                    .as("上下文 %s：防线③判定必须与防线①披露集一致", context.getContextKey())
                    .isEqualTo(disclosed);
        }
    }

    @Test
    void toolBodyIsSentinelStub() {
        AiTools.FormSpec form = new AiTools.FormSpec(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS, "选择配置项",
                List.of(new AiTools.FormField(GenerativeFormRules.DEF_CODES_KEY, "配置项", "multi_select", true,
                        List.of("CURRENCY"),
                        List.of(new AiTools.FormOption("CURRENCY", "币种")))));
        assertThat(aiTools.generativeForm(form))
                .as("后端桩体永不执行（副作用在前端）")
                .isEqualTo(AiTools.FRONTEND_STUB);
    }

    @Test
    void guardBeanIsWiredForTheTool() {
        assertThat(guard.isSupported(GenerativeFormRules.TOOL_NAME)).isTrue();
    }

    /** 与 TC15 同一取证面：只读端点 {@code GET /api/ai/tools} 必须与披露集同源。 */
    @Test
    void readOnlyEndpointShowsTheSameDisclosure() throws Exception {
        MockMvc mockMvc = com.example.configmgr.testutil.AiJsonMockMvc.standaloneSetup(new AiToolsController(this.toolRegistry)).build();
        mockMvc.perform(get("/api/ai/tools").param("page", "tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.context").value("page:tasks"))
                .andExpect(jsonPath("$.data.toolNames").value(hasItem(GenerativeFormRules.TOOL_NAME)));
        mockMvc.perform(get("/api/ai/tools").param("page", "data"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.toolNames").value(hasItem(GenerativeFormRules.TOOL_NAME)));
        mockMvc.perform(get("/api/ai/tools").param("taskType", "EXPORT").param("step", "EXPORT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.context").value("task:EXPORT/EXPORT"))
                .andExpect(jsonPath("$.data.toolNames").value(hasItem(GenerativeFormRules.TOOL_NAME)));
    }

    private List<String> namesFor(AiContext context) {
        return this.toolRegistry.forContext(context).stream()
                .map(ToolCallback::getToolDefinition)
                .map(definition -> definition.name())
                .toList();
    }

}
