package com.example.configmgr.ai.web;

import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * M1 收尾守卫⑤（S5.b §6.6 建议 + 裁决"采纳：补只读 /api/ai/tools 端点"）的回归用例。
 *
 * <p>端点回答"当前上下文会向模型披露哪些工具"，供 CI 与排障替代"读后端 DEBUG 日志行"的取证手法
 * （TC15 已改用本端点）。本类断言：披露子集与 {@link ToolRegistry#forContext} <b>同源</b>、
 * 关键分隔（{@code page:tasks} 无导入启动工具；{@code task:IMPORT/*} 不再披露任何启动工具）、
 * 无参时给出全部登记工具、以及"调用它不产生任何副作用"（只读/无状态）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:s5f-ai-tools-endpoint;DB_CLOSE_DELAY=-1"
})
class AiToolsDisclosureEndpointTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ToolRegistry toolRegistry;
    private ObjectMapper objectMapper = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskRepository taskRepository;

    @Test
    void pageTasksDisclosesWorkspaceToolsButNotPublish() throws Exception {
        mockMvc.perform(get("/api/ai/tools").param("page", "tasks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.context").value("page:tasks"))
                .andExpect(jsonPath("$.data.toolNames").value(hasItem("list_config_defs")))
                .andExpect(jsonPath("$.data.toolNames").value(hasItem("create_task")))
                .andExpect(jsonPath("$.data.toolNames").value(not(hasItem("start_export"))))
                .andExpect(jsonPath("$.data.toolNames").value(not(hasItem("start_publish"))));
    }

    @Test
    void importStepsDiscloseNoAiStartTools() throws Exception {
        for (String step : List.of("UPLOAD", "PRECHECK", "IMPORT", "PUBLISH")) {
            mockMvc.perform(get("/api/ai/tools").param("taskType", "IMPORT").param("step", step))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.context").value("task:IMPORT/" + step))
                    .andExpect(jsonPath("$.data.toolNames").value(not(hasItem("start_precheck"))))
                    .andExpect(jsonPath("$.data.toolNames").value(not(hasItem("start_import"))))
                    .andExpect(jsonPath("$.data.toolNames").value(not(hasItem("start_publish"))))
                    .andExpect(jsonPath("$.data.toolNames").value(not(hasItem("start_export"))));
        }
    }

    @Test
    void disclosureCarriesRiskAndChannelMetadata() throws Exception {
        JsonNode tools = fetchData(null, "EXPORT", "EXPORT").path("tools");
        assertThat(tools.isArray()).isTrue();

        JsonNode createTask = null;
        for (JsonNode tool : tools) {
            if ("create_task".equals(tool.path("name").asText())) {
                createTask = tool;
            }
        }
        assertThat(createTask).as("task:EXPORT/EXPORT 应披露 create_task").isNotNull();
        assertThat(createTask.path("riskLevel").asText()).isEqualTo("DANGER");
        assertThat(createTask.path("channel").asText()).isEqualTo("BACKEND");
        assertThat(createTask.path("scopePatterns").isArray()).isTrue();
    }

    /**
     * 无参 = 上下文 {@code *}（无页面/无任务），披露的是"任何上下文都可见"的工具子集；
     * 带 scope 的工具（如 {@code start_publish}）不在其中 —— 与
     * {@link ToolRegistry#forContext} 对空上下文的裁剪完全一致。
     */
    @Test
    void withoutParamsDisclosesUnscopedSubsetOfRegisteredTools() throws Exception {
        JsonNode data = fetchData(null, null, null);
        assertThat(data.path("context").asText()).isEqualTo("*");

        int disclosed = data.path("count").asInt();
        int registered = toolRegistry.registeredCount();
        assertThat(disclosed).isGreaterThan(0);
        assertThat(disclosed).isLessThanOrEqualTo(registered);
        assertThat(toolNames(data)).containsExactlyElementsOf(
                toolRegistry.forContext(AiContext.empty()).stream()
                        .map(callback -> callback.getToolDefinition().name())
                        .toList());
        assertThat(toolNames(data)).as("带 scope 的工具不在空上下文的披露集里")
                .doesNotContain("start_publish");
    }

    @Test
    void disclosureIsSameSourceAsToolRegistry() throws Exception {
        for (Object[] ctx : List.of(
                new Object[] { "tasks", null, null },
                new Object[] { null, "IMPORT", "PUBLISH" },
                new Object[] { null, "EXPORT", null })) {
            String page = (String) ctx[0];
            String taskType = (String) ctx[1];
            String step = (String) ctx[2];

            List<String> endpoint = toolNames(fetchData(page, taskType, step));
            List<String> registry = toolRegistry
                    .forContext(AiContext.of(page, taskType, step, null, null)).stream()
                    .map(callback -> callback.getToolDefinition().name())
                    .toList();

            assertThat(endpoint).as("端点和 ToolRegistry.forContext 必须同源（page=%s taskType=%s step=%s）",
                    page, taskType, step).containsExactlyElementsOf(registry);
        }
    }

    @Test
    void endpointIsReadOnlyAndStateless() throws Exception {
        long jobsBefore = jobRepository.count();
        long tasksBefore = taskRepository.count();
        long registeredBefore = toolRegistry.registeredCount();

        fetchData("tasks", null, null);
        fetchData("import", "IMPORT", "PUBLISH");
        fetchData(null, null, null);

        assertThat(jobRepository.count()).as("不得新建作业").isEqualTo(jobsBefore);
        assertThat(taskRepository.count()).as("不得新建任务").isEqualTo(tasksBefore);
        assertThat(toolRegistry.registeredCount()).as("登记表不被端点改动").isEqualTo(registeredBefore);
    }

    /**
     * P1-10 批策略的<b>类别接线</b>：{@code @ToolCategory} 注解经真实 {@link ToolRegistry} 扫描后，
     * 停走类工具必须落到 W/J。这当前是批策略的"停走面"，任一注解缺失/写错都会让
     * 首错即停静默失效（该停的批次继续执行）—— 因此逐名断言，不做集合近似。
     */
    @Test
    void batchStopCategoriesAreWiredFromToolAnnotations() {
        assertThat(toolRegistry.categoryOf("create_task")).isEqualTo(ToolMeta.Category.W);
        // J 类启动工具已退出模型注册：不再有 J 类模型工具，退役工具也不得被补回元数据
        assertThat(toolRegistry.categoryOf("start_export")).isNull();
    }

    /**
     * 元数据字段面：展示名唯一来源是前端 i18n（{@code titleKey}），不再下发已退役的 displayName。
     */
    @Test
    void disclosureCarriesTitleKeyWithoutRetiredDisplayName() throws Exception {
        JsonNode tools = fetchData(null, "EXPORT", "EXPORT").path("tools");
        assertThat(tools.isArray()).isTrue();
        assertThat(tools.size()).isGreaterThan(0);
        for (JsonNode tool : tools) {
            assertThat(tool.has("displayName"))
                    .as("%s 不得再下发 displayName", tool.path("name").asText()).isFalse();
            assertThat(tool.path("titleKey").asText()).startsWith("tool.");
            assertThat(tool.path("lang").asText()).isNotBlank();
        }
    }

    // ───────────────────────── helpers ─────────────────────────

    private JsonNode fetchData(String page, String taskType, String step) throws Exception {
        var request = get("/api/ai/tools");
        if (page != null) {
            request = request.param("page", page);
        }
        if (taskType != null) {
            request = request.param("taskType", taskType);
        }
        if (step != null) {
            request = request.param("step", step);
        }
        MvcResult result = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private List<String> toolNames(JsonNode data) {
        List<String> names = new ArrayList<>();
        data.path("toolNames").forEach(node -> names.add(node.asText()));
        return names;
    }
}
