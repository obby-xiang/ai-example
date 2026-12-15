package com.example.configmgr.ai.tools;

import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.excel.ExcelWriter;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.file.StoredFile;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.repo.TaskRepository;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * S5.a 用例（移植自 glm-5.3 {@code AiToolsTest}）：AI 工具<b>直调</b>（不经过模型），
 * 验证工具行为、作业发起与真实数据面联动。
 *
 * <p>glm 侧的工具集（{@code BasicAiTools/ExportAiTools/ImportAiTools}）与本仓库的
 * {@link AiTools} 是两套工具面：本仓库只保留名称/语义能对上的部分，且工具实现与 REST 走同一服务层
 * （FR-5.4 单一事实源），故这里断言的是"调用工具后库里/盘上真的发生了什么"。
 *
 * <p><b>语义改写点</b>：
 * <ul>
 * <li>{@code list_config_items} → {@link AiTools#listConfigDefs}（返回面向模型的文本，非结构化列表）；</li>
 * <li>{@code get_current_state} → {@link AiTools#getWorkspaceState}；glm 的"无活动任务必须抛
 *     BizException(没有进行中的任务)"在本仓库不存在（工具返回提示文本），断言改为提示文本；</li>
 * <li>{@code create_task} 自 AR-03 起是 DANGER 级确认门工具（宿主幂等 + 单轮上限 1）；
 *     <b>直调</b>本用例绕开确认卡，只验"批准后的创建语义"与幂等 → 用例 3；</li>
 * <li>{@code set_selected_configs} / {@code submit_config_data} 是前端通道的哨兵桩
 *     （选择与上传的副作用在浏览器）→ 用例用 {@code TaskService} 与真实上传件准备前置状态；
 *     导出作业发起在 Task2 后只由宿主筛选启动卡批准后调用 {@code ExportLaunchService}（不再是模型工具），
 *     其真实作业/落盘路径由 {@code ExportLaunchServiceTest} 与 {@code HtaxRealExcelExportTest} 覆盖；</li>
 * <li>glm 的步骤守卫（CHECK 步不许发布）在本仓库不存在，未移植（见证据文档【待裁决】）。</li>
 * </ul>
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:s5a-ai-tools;DB_CLOSE_DELAY=-1",
        "app.job.demo-batch-delay-ms=0",
        "app.file.storage-path=${java.io.tmpdir}/s5a-test-files"
})
class AiToolsInvocationTest {

    private static final String SYS_PARAM = "SYS_PARAM";

    private static final String ROLE_DICT = "ROLE_DICT";

    private static ToolContext ctx(String runId) {
        return new ToolContext(Map.of("runId", runId));
    }

    private static ToolContext ctx(String runId, long boundTaskId) {
        return new ToolContext(Map.of(
                "runId", runId,
                "executionEnvelope", Map.of(
                        "runId", runId,
                        "createdBy", "test",
                        "requestExtraBodyPresent", false,
                        "context", Map.of("taskId", boundTaskId))));
    }

    @Autowired
    private AiTools aiTools;
    @Autowired
    private TaskService taskService;
    @Autowired
    private TaskRepository taskRepository;
    @Autowired
    private JobRepository jobRepository;
    @Autowired
    private TaskFileRepository taskFileRepository;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;
    @Autowired
    private DefinitionService definitionService;
    @Autowired
    private ExcelWriter excelWriter;
    @Autowired
    private FileStorageService fileStorage;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUpIdentity() {
        this.identity = RequestContextUtils.useContext(1L, 101L);
    }

    @AfterEach
    void tearDownIdentity() {
        this.identity.close();
    }

    // ── 用例 1：目录类只读工具 ──

    @Test
    void listConfigDefsReturnsGlmCatalog() {
        String all = aiTools.listConfigDefs();
        List<String> expected = List.of("MERP_HTAX_SS_010", "MERP_HTAX_SS_020", "MERP_HTAX_SS_030",
                "MERP_HTAX_SS_040", "MERP_HTAX_SS_050", "MERP_HTAX_SS_060", "MERP_HTAX_SS_070",
                "MERP_HTAX_SS_080", "MERP_HTAX_SS_090", "MERP_HTAX_SS_100", "MERP_HTAX_SS_110",
                "MERP_HTAX_SS_115", "MERP_HTAX_SS_120", "MERP_HTAX_SS_130", "MERP_HTAX_SS_140",
                "MERP_HTAX_SS_150", "MERP_HTAX_SS_180", "MERP_HTAX_SS_190", "MERP_HTAX_SS_200",
                "MERP_HTAX_SS_210", "MERP_HTAX_SS_220", "MERP_HTAX_SS_230", "MERP_HTAX_SS_240",
                "MERP_HTAX_SS_250", "MERP_HTAX_SS_260", "MERP_HTAX_SS_160", "MERP_HTAX_SS_170");
        String[] lines = all.split("\n");
        assertThat(lines).hasSize(28);
        assertThat(lines[0]).isEqualTo(
                "（共 27 个，本次返回 27 个，完整目录；层级分布:GLOBAL=12,COUNTRY=1,TAX_UNIT=14）");
        for (int index = 0; index < expected.size(); index++) {
            assertThat(lines[index + 1]).startsWith(AiTools.LIST_CONFIG_DEFS_ROW_PREFIX + expected.get(index));
        }

        String detail = aiTools.getConfigDef("MERP_HTAX_SS_140");
        assertThat(detail).contains("配置定义: MERP_HTAX_SS_140").contains("taxRuleCode");
    }

    // ── 用例 2：工作区快照（无任务给提示，有任务给状态）──

    @Test
    void workspaceStateHintsWhenNoTask() {
        assertThat(aiTools.getWorkspaceState(null)).contains("未打开任何任务");
        // P0-1：不存在的任务不再吞成字符串 —— 抛带 RESOURCE_NOT_FOUND 的异常，由信封如实呈给模型
        assertThatThrownBy(() -> aiTools.getWorkspaceState(999_999L))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Task not found: 999999");

        Task task = taskService.create(Task.TaskType.EXPORT, "S5A-AI-工作区");
        taskService.selectDefs(task.getId(), List.of(SYS_PARAM));

        assertThat(aiTools.getWorkspaceState(task.getId()))
                .contains("S5A-AI-工作区")
                .contains("SELECT_DEFS")
                .contains(SYS_PARAM);
    }

    @Test
    void checkJobStatusCannotReadAnotherOwnersJob() {
        Task other = createTaskAs(2L, 202L, "S5A-AI-作业-他人");
        Job job = new Job();
        job.setTaskId(other.getId());
        job.setJobType(Job.JobType.EXPORT);
        job.setStatus(Job.JobStatus.COMPLETED);
        Long jobId = this.jobRepository.save(job).getId();

        assertThatThrownBy(() -> aiTools.checkJobStatus(jobId))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Job not found");
    }

    // ── 用例 3：create_task 创建即落库，并给出下一个动作 ──

    @Test
    void createTaskFromAiPersistsTaskAndReportsNextAction() {
        String text = aiTools.createTask(null, null, null, null, null, null, ctx("s5a-create-1"));

        assertThat(text).contains("已创建导出任务").contains("SELECT_DEFS").contains("navigate_to");
        long taskId = firstId(text);
        Task task = taskRepository.findById(taskId).orElseThrow();
        assertThat(task.getStatus()).isEqualTo(Task.TaskStatus.ACTIVE);
        assertThat(task.getType()).as("create_task 固定 EXPORT").isEqualTo(Task.TaskType.EXPORT);
        assertThat(task.getTitle()).as("缺省标题按导出任务生成").isEqualTo("导出任务");
        assertThat(task.getCurrentStep()).isEqualTo("SELECT_DEFS");
    }

    @Test
    void createTaskWithBoundTaskButNoContinuationCreatesNewTask() {
        Task existing = taskService.create(Task.TaskType.EXPORT, "导出任务");
        long createdId = firstId(aiTools.createTask("导出任务", null, null, null, null, null,
                ctx("run-new-with-bound", existing.getId())));

        assertThat(createdId).isNotEqualTo(existing.getId());
    }

    @Test
    void createTaskRejectsContinuationTargetThatIsNotTheBoundTask() {
        Task bound = taskService.create(Task.TaskType.EXPORT, "导出任务");
        Task other = taskService.create(Task.TaskType.EXPORT, "另一个导出任务");

        assertThatThrownBy(() -> aiTools.createTask("导出任务", null, null, null, other.getId(), null,
                ctx("run-continuation-mismatch", bound.getId())))
                .isInstanceOf(ConflictException.class)
                .hasMessageContaining("not the task bound");
    }

    @Test
    void createTaskSchemaHasNoTypeAndWizardToolsAreNotRegistered() throws Exception {
        ToolCallback create = java.util.Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(aiTools).build()
                        .getToolCallbacks())
                .filter(callback -> AiToolNames.CREATE_TASK.equals(callback.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();
        JsonNode properties = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER
                .readTree(create.getToolDefinition().inputSchema()).path("properties");

        assertThat(properties.has("type")).as("create_task 模型 schema 不再含 type").isFalse();
        assertThat(properties.has("defCodes")).isTrue();
        assertThat(AiToolNames.ALL).doesNotContain("select_definitions", "confirm_step");
    }

    @Test
    void createTaskHostIdempotencyAndSingleTurnLimit() {
        String first = aiTools.createTask("同轮幂等任务", null, null, null, null, null, ctx("run-idem-1"));
        long firstId = firstId(first);

        String repeated = aiTools.createTask("同轮幂等任务", null, null, null, null, null, ctx("run-idem-1"));
        assertThat(firstId(repeated)).as("同轮同键复用，绝不二次创建").isEqualTo(firstId);
        assertThat(repeated).contains("复用");

        assertThatThrownBy(() -> aiTools.createTask("同轮另一个标题", null, null, null, null, null, ctx("run-idem-1")))
            .as("同轮不同键 = 明确冲突，不是静默丢弃")
            .isInstanceOf(ConflictException.class)
            .hasMessageContaining("already created in this turn");

        String nextTurn = aiTools.createTask("同轮幂等任务", null, null, null, null, null, ctx("run-idem-2"));
        assertThat(firstId(nextTurn)).as("新一轮可再创建（幂等按轮作用域）").isNotEqualTo(firstId);
    }

    // ── 用例 6：未知配置编码如实回报 ──

    @Test
    void unknownConfigCodeIsReportedAsNotFound() {
        // P0-1：get_config_def 对不存在的编码抛带码异常（不再返回"未找到"）
        assertThatThrownBy(() -> aiTools.getConfigDef("NO_SUCH_DEF"))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Config definition not found; use list_config_defs to look up codes");
        assertThatThrownBy(() -> aiTools.checkJobStatus(999_999L))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Job not found: 999999");
    }

    @Test
    void aiImportAndWizardToolsAreNotRegisteredAndCreateTaskIsFixedExport() {
        assertThat(AiToolNames.ALL)
                .doesNotContain(AiToolNames.START_PRECHECK, AiToolNames.START_IMPORT, AiToolNames.START_PUBLISH,
                        "select_definitions", "confirm_step");
        String text = aiTools.createTask("不应创建的导入任务", new String[0], null, null, null, null,
                ctx("s-neg-import"));
        Task task = taskRepository.findById(firstId(text)).orElseThrow();
        assertThat(task.getType()).isEqualTo(Task.TaskType.EXPORT);
    }

    // ───────────────────────── helpers ─────────────────────────

    private long firstId(String text) {
        Matcher m = Pattern.compile("#(\\d+)").matcher(text);
        if (!m.find()) {
            throw new AssertionError("工具返回文本里没有任务 id: " + text);
        }
        return Long.parseLong(m.group(1));
    }

    private Task createTaskAs(long tenantId, long userId, String title) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
            return this.taskService.create(Task.TaskType.EXPORT, title);
        }
    }

    /** 上传件准备（前端上传通道的等价物）：真写 xlsx + 真落 task_files(UPLOAD)。 */
    private void upload(Long taskId, String defCode, List<Map<String, Object>> rows) throws Exception {
        ConfigDefinition def = definitionService.findByCode(defCode);
        StoredFile stored = fileStorage.allocate(".xlsx");
        excelWriter.write(def, rows, stored.pathString());

        TaskFile file = taskFileRepository
                .findByTaskIdAndDefCodeAndFileType(taskId, defCode, "UPLOAD")
                .orElseGet(TaskFile::new);
        file.setTaskId(taskId);
        file.setDefCode(defCode);
        file.setFileType("UPLOAD");
        file.setStoragePath(stored.key());
        file.setOriginalPath(stored.key());
        file.setFileName(defCode + ".xlsx");
        file.setRowCount(rows.size());
        taskFileRepository.save(file);
    }

    private Map<String, Object> row(String... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
