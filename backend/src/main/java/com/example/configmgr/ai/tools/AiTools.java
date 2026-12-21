package com.example.configmgr.ai.tools;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.gate.ToolExecutionEnvelope;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.PlainTextToolResultConverter;
import com.example.configmgr.ai.tool.ToolCategory;
import com.example.configmgr.ai.tool.ToolChannel;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRisk;
import com.example.configmgr.ai.tool.ToolScope;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.resultview.ToolResultViewProvider;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.data.service.ConditionOperators;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.entity.ConfigField;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.repo.JobRepository;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import jakarta.persistence.EntityManager;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * AI 业务工具集（S4.2 §2 tools/AiTools）：基座业务工具到官方 {@code @Tool} 形态的桥接。
 *
 * <h2>与 REST 同服务层（单一事实源 FR-5.4/D2）</h2>
 * 每个工具方法都直接调用基座业务服务（DefinitionService/TaskService/JobService），
 * 与 REST 控制器走同一服务层，不复制业务逻辑、不另建数据访问路径；唯一例外是
 * {@link #listConfigDefs()} 在缺少专用目录投影服务方法时按所需标量列直读（不水合 EAGER fields），
 * 输出口径与排序仍与 {@code DefinitionService#findAll} 一致。JSON Schema 由 Spring AI 从
 * 方法签名生成（不自建工具协议）。渐进披露标签见 {@link ToolScope}，风险等级见 {@link ToolRisk}，
 * 执行通道见 {@link ToolChannel}，批策略类别见 {@link ToolCategory} —— 这四份元数据正是
 * {@code gate/SpToolCallingManager} 判定"要不要挂起、挂哪种、失败后要不要停"的依据
 * （不在此处硬编码工具名清单）。
 *
 * <h2>接回的工具</h2>
 * <ul>
 * <li><b>只读</b>：查询定义、任务与作业状态 —— 无副作用，直接执行；</li>
 * <li><b>任务创建</b>：{@code create_task}（{@code @ToolRisk(DANGER)}，进确认门；
 * 宿主幂等 + 单轮上限 1）—— 批准后才落库，返回任务 id（见 {@link #createTask}）；</li>
 * <li><b>作业发起（宿主确认卡）</b>：{@code start_export} 已退出模型工具注册，仅保留为宿主筛选
 * 启动卡的内部业务协议名；批准后由 {@code gate/SpToolCallingManager} 在认领后的执行叶直接调用
 * {@code ExportLaunchService}，拒绝/取消不创建作业（FR-5.3 明文）；确认门<b>不再超时</b>
 * ——一直等到用户批准/拒绝/取消；</li>
 * <li><b>前端指令</b>：{@code download_export_files} /
 * {@code navigate_to} / {@code generative_form}
 * （{@code @ToolChannel(FRONTEND)}）—— 副作用在浏览器里，后端方法体是哨兵桩，
 * 由 {@code SpToolCallingManager} 挂起并由 {@code POST /api/ai/frontend-tool-result} 回灌结果。
 * 其中 {@code generative_form}（DC-15）额外挂了两道后端闸门（schema 白名单校验 / 回灌类型复核），
 * 见 {@link #generativeForm}。</li>
 * </ul>
 *
 * <h2>工作区动作</h2>
 * {@code navigate_to} 通过既有前端通道驱动向导。
 * 配置选择只在 SELECT_DEFS/UPLOAD 披露，步骤推进在整个任务内披露；导出筛选值由启动确认卡承载，
 * 不再提供独立的条件工具。工具批之间按真实结果刷新页面、任务与权威步骤，下一跳重新计算披露面。
 *
 * <p>创建任务的缺口已在 S4.4e 补齐（{@link #createTask}）：{@code create_task} 走 BACKEND 通道，
 * 与任务中心/REST 同一服务层。
 *
 * <h2>元数据单一来源（2026-10-30 协议统一批）</h2>
 * 本类的工具<b>不再散写元数据副本</b>：
 * <ul>
 * <li>工具名 → {@link AiToolNames}（含 {@code ConfirmTool} 的"工具 → 作业/任务类型"表，
 *     预检/目标校验/资源锁共用）；{@code @ToolScope} 的步骤级标签也由该表的常量组合，</li>
 * <li>步骤名与序列 → {@code TaskSteps}（见 {@link ToolParam} 描述里的 step 枚举），</li>
 * <li>表单用途 → {@code FormPurposes}（{@code GenerativeFormRules#purposeOf} 是同一入口），</li>
 * <li>算子闭集 → {@link ConditionOperators}（{@code ConditionEvaluator}、向导守卫、
 *     预检摘要共用；{@code @ToolParam} 描述引用 {@link ConditionOperators#JOINED_NAMES}，类初始化对账）。</li>
 * </ul>
 * 配置定义目录（{@link #listConfigDefs}）遵循<b>完整目录 + 总数 + 稳定顺序</b>；未知编码
 * （{@link #getConfigDef}）以"稳定码 + 入参编码"进统一信封的 {@code target}，不靠中文关键字表达。
 */
@Component
public class AiTools {

    private final DefinitionService definitionService;

    private final TaskService taskService;

    private final JobService jobService;

    private final RunStore runStore;

    private final DefinitionSlotCatalog definitionSlotCatalog;

    private final EntityManager entityManager;

    @Autowired
    public AiTools(DefinitionService definitionService, TaskService taskService, JobService jobService,
                   RunStore runStore, DefinitionSlotCatalog definitionSlotCatalog, EntityManager entityManager) {
        this.definitionService = definitionService;
        this.taskService = taskService;
        this.jobService = jobService;
        this.runStore = runStore;
        this.definitionSlotCatalog = definitionSlotCatalog;
        this.entityManager = entityManager;
    }

    public AiTools(DefinitionService definitionService, TaskService taskService, JobService jobService,
                   RunStore runStore, DefinitionSlotCatalog definitionSlotCatalog) {
        this(definitionService, taskService, jobService, runStore, definitionSlotCatalog, null);
    }

    public AiTools(DefinitionService definitionService, TaskService taskService, JobService jobService, RunStore runStore) {
        this(definitionService, taskService, jobService, runStore,
                new DefinitionSlotCatalog(definitionService));
    }

    public AiTools(DefinitionService definitionService, TaskService taskService, JobService jobService) {
        this(definitionService, taskService, jobService, null);
    }

    // ==================== 只读：配置定义 ====================

    /**
     * 结果行格式（归档/诊断按此前缀识别人读行；顺序 = 稳定排序后的定义）。
     */
    public static final String LIST_CONFIG_DEFS_ROW_PREFIX = "- ";

    /**
     * 零定义时的原文（与既有文案逐字一致：模型的"确实没有"判据）。
     */
    public static final String LIST_CONFIG_DEFS_EMPTY_TEXT = "没有找到配置定义";

    /**
     * 总数告知的前缀（中间是总条数）。
     */
    public static final String LIST_CONFIG_DEFS_TOTAL_PREFIX = "（共 ";

    private static final String LIST_CONFIG_DEFS_QUERY =
            "SELECT d.code, d.name, d.level, d.description FROM ConfigDefinition d ORDER BY d.sortOrder, d.code";

    /**
     * 列出配置定义（编码/名称/层级/完整说明）。
     *
     * <p><b>完整目录 + 总数 + 稳定顺序</b>：排序为 {@code sortOrder, code}，与
     * {@code DefinitionService#findAll} 同一口径；只投影目录输出所需的标量列，
     * 不水合 {@code ConfigDefinition.fields} EAGER 集合。始终返回完整目录、权威总数、本次返回数和层级分布，
     * 不把截断清单当完整目录。
     */
    @Tool(name = AiToolNames.LIST_CONFIG_DEFS, description = "列出配置定义目录，用于定义问答及创建前名称/简称校准：用户明确询问配置定义本身时可查询；用户点到明确配置名称或简称时，创建前必须调用本工具校准权威编码与名称；完全未指定配置时不得摸底；返回编码、名称、层级和完整说明， 按 sortOrder、code 稳定排序。始终给出权威总数、本次返回数和层级分布，数量与层级统计必须使用这些值，不自行估算； 始终返回完整目录，不省略条目。 用户要求列出全部配置定义时，最终回答必须逐项展示本次返回的全部编码、名称、层级和完整说明， 不得省略说明、合并条目或只展示部分条目；数量直接使用权威总数。 无匹配时返回“没有找到配置定义”。 已确知编码且需要字段详情时改用 get_config_def；用户要求导出/筛选/创建任务且完全未指定配置时，不得先用本工具摸底；用户点到明确配置名称或简称时，必须先调用本工具校准权威编码与名称，再以编码调用 create_task；校准无唯一匹配时不猜测、不反复查询、不阻断，create_task 传 defCodes=[]，由选择卡按既有默认全选规则兜底且用户可修改；不得用本工具代替创建任务。",
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String listConfigDefs() {
        List<ConfigDefCatalogRow> defs = loadConfigDefCatalogRows();
        if (defs.isEmpty()) {
            return LIST_CONFIG_DEFS_EMPTY_TEXT;
        }
        String rows = defs.stream().map(d ->
                        String.format("%s%s（%s）层级:%s 说明:%s",
                                LIST_CONFIG_DEFS_ROW_PREFIX, d.code(), d.name(), d.level().name(),
                                StringUtils.defaultString(d.description())))
                .collect(Collectors.joining("\n"));
        return LIST_CONFIG_DEFS_TOTAL_PREFIX + defs.size() + " 个，本次返回 " + defs.size()
                + " 个，完整目录；层级分布:GLOBAL=" + configLevelCount(defs, ConfigDefinition.ConfigLevel.GLOBAL)
                + ",COUNTRY=" + configLevelCount(defs, ConfigDefinition.ConfigLevel.COUNTRY)
                + ",TAX_UNIT=" + configLevelCount(defs, ConfigDefinition.ConfigLevel.TAX_UNIT) + "）\n" + rows;
    }

    private List<ConfigDefCatalogRow> loadConfigDefCatalogRows() {
        List<ConfigDefCatalogRow> rows = new ArrayList<>();
        for (Object value : entityManager.createQuery(LIST_CONFIG_DEFS_QUERY).getResultList()) {
            Object[] columns = (Object[]) value;
            rows.add(new ConfigDefCatalogRow((String) columns[0], (String) columns[1],
                    (ConfigDefinition.ConfigLevel) columns[2], (String) columns[3]));
        }
        return rows;
    }

    private static long configLevelCount(List<ConfigDefCatalogRow> defs, ConfigDefinition.ConfigLevel level) {
        return defs.stream().filter(def -> def.level() == level).count();
    }

    private record ConfigDefCatalogRow(String code, String name, ConfigDefinition.ConfigLevel level,
                                       String description) {
    }

    /**
     * 读取单个配置定义的字段详情。
     *
     * <p><b>未知编码 = 结构化 not-found</b>：不再让 {@code definitionService.findByCode}
     * 的默认文案直接上抛，而是抛携带稳定码 {@code RESOURCE_NOT_FOUND} 的
     * {@link com.example.configmgr.common.ResourceNotFoundException}，并把<b>入参编码</b>放进统一信封的
     * {@code target}（{@code ToolResultEnvelope#TARGET_KEYS} 已登记 {@code code}）—— 模型/前端拿到的是
     * "码 + 参数"，不是一句只能靠关键词猜的中文。异常人读文案固定英文，不以其承担前端本地化。
     */
    @Tool(name = AiToolNames.GET_CONFIG_DEF, description = "按配置定义编码读取单个定义的字段详情（编码、标签、类型、必填、主键、引用、枚举值及显示标签）， STRING 的声明选项是带标签的开放建议而非闭集。用于已确知编码后的精确查询。 code 必填且大小写敏感；不要猜测或改用其他编码；仅在用户明确询问已确知编码的定义字段时使用；导出/创建任务前的名称解析不得使用本工具，用户点到明确名称或简称时应先查 list_config_defs 校准权威编码，再以编码创建。 找不到时返回结构化 not-found；本工具只读，不修改定义，也不代替创建任务。",
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String getConfigDef(
            @ToolParam(description = "配置定义编码（必填，大小写敏感）") String code) {
        String requested = StringUtils.trimToEmpty(code);
        ConfigDefinition def;
        try {
            def = definitionService.findByCode(requested);
        } catch (ResourceNotFoundException ex) {
            throw new ResourceNotFoundException(ex.getCode(),
                    "Config definition not found; use list_config_defs to look up codes");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("配置定义: ").append(def.getCode()).append("（").append(def.getName()).append("）\n");
        sb.append("层级: ").append(def.getLevel()).append("\n");
        if (def.getDescription() != null) {
            sb.append("说明: ").append(def.getDescription()).append("\n");
        }
        sb.append("字段:\n");
        CollectionUtils.emptyIfNull(def.getFields()).forEach(f -> {
            sb.append("  - ").append(f.getCode()).append("（").append(f.getLabel()).append("）")
                    .append(" 类型:").append(f.getFieldType())
                    .append(f.isRequired() ? " [必填]" : "")
                    .append(f.isKey() ? " [主键]" : "")
                    .append(f.getRefDefCode() != null ? " 引用:" + f.getRefDefCode() : "")
                    .append(configFieldOptions(f))
                    .append("\n");
        });
        return sb.toString();
    }

    private String configFieldOptions(ConfigField field) {
        List<SlotDefinition.SlotOption> options = this.definitionSlotCatalog.options(field.getOptionsJson());
        if (options.isEmpty()) {
            return "";
        }
        String values = options.stream()
                .map(option -> option.value() + (option.value().equals(option.label()) ? "" : "(" + option.label() + ")"))
                .collect(Collectors.joining(","));
        return field.getFieldType() == ConfigField.FieldType.STRING
                ? " 开放建议(非闭集):" + values : " 可选值:" + values;
    }

    // ==================== 只读：任务与作业 ====================

    /**
     * {@code list_tasks} 一轮最多回填给模型的任务条数。
     *
     * <p>本工具面向“最近工作集”，不是任务全集：按任务记录更新时间倒序取最近 20 条，既能覆盖近期上下文，
     * 又不会把陈旧任务塞进模型窗口。必须小于 {@code app.ai.result-budget.model.max-rows}（200，见
     * application.yml），否则二次截断会先于本上限生效，下方“共 N 条仅显示前 M 条”的告知就成了假话。
     *
     * <p>超出上限时必须带告知：本工具是模型判断“任务是否存在、处于哪一步”的入口；静默截断会让模型把
     * 不完整清单当完整清单。
     */
    public static final int LIST_TASKS_MAX_ROWS = 20;

    /**
     * {@code get_workspace_state} 最多展示的导出文件编码数；超出部分只给省略数量。
     */
    public static final int WORKSPACE_FILES_MAX_CODES = 50;

    /**
     * {@code list_tasks} 结果行格式（{@code - #7 [EXPORT] 标题 步骤:SELECT_DEFS 状态:ACTIVE}）。
     *
     * <p><b>为什么把格式点亮出来</b>：历史归档的 {@code list_tasks} 卡面必须显示<b>当时</b>的结果
     * （BZ-33：{@code /history} 曾用当前任务表重造卡面，刷新即与同轮文本自相矛盾），
     * 而当时那次调用的唯一持久事实就是这段回填文本 —— 归档投影按下面这组标记反解它。
     * 因此格式一改，历史卡面的可解析性就跟着改：生产者（{@link #listTasks()}）与归档投影
     * （{@code ListTasksResultViewProvider}）必须共用这组常量，不得各写一份字面量。
     */
    public static final String LIST_TASKS_ROW_PREFIX = "- #";

    /**
     * 行内的步骤标记（标题之后、状态之前）。
     */
    public static final String LIST_TASKS_STEP_TOKEN = " 步骤:";

    /**
     * 行内的状态标记（行尾）。
     */
    public static final String LIST_TASKS_STATUS_TOKEN = " 状态:";

    /**
     * 零任务时的原文（归档投影据此识别"当时确实没有任务"的空态）。
     */
    public static final String LIST_TASKS_EMPTY_TEXT = "当前没有任务，可以创建一个新任务";

    /**
     * 超限告知的前缀与后缀（中间是总条数；归档投影据此还原"共 N 条"）。
     */
    public static final String LIST_TASKS_TOTAL_PREFIX = "（共 ";

    public static final String LIST_TASKS_TOTAL_SUFFIX = " 条，仅显示前 " + LIST_TASKS_MAX_ROWS + " 条）";

    // 上限的调用前告知：模型据此知道本工具不是全量返回，避免把截断后的列表当成任务的完整集合。
    @Tool(name = AiToolNames.LIST_TASKS, description = "按任务记录更新时间倒序列出最近的任务，用于查找已有任务、核对任务类型、当前步骤和状态；返回任务 ID、标题、类型、步骤和状态， 始终给出权威总数和本次返回数，数量按总数回答，不自行逐行估算；最多返回最近 20 条，不把截断清单当作全集。 没有任务时返回空结果提示。已知任务上下文且需要工作区快照时改用 get_workspace_state；查询作业进度改用 check_job_status。 本工具只读，不创建任务、不启动作业；不得用于作业启动成功后的进度轮询或终态等待。",
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String listTasks(ToolContext toolContext) {
        TaskService.TaskListSnapshot snapshot = taskService.listRecentTasks(LIST_TASKS_MAX_ROWS);
        publishResultData(toolContext, snapshot);
        return renderTaskList(snapshot);
    }

    public String listTasks() {
        return listTasks((ToolContext) null);
    }

    private static void publishResultData(ToolContext toolContext, Object resultData) {
        Map<String, Object> context = toolContext == null ? null : toolContext.getContext();
        if (context != null
                && context.get(ToolResultViewProvider.TOOL_CONTEXT_RESULT_DATA_KEY) instanceof AtomicReference<?> holder) {
            ((AtomicReference<Object>) holder).set(resultData);
        }
    }

    private static String renderTaskList(TaskService.TaskListSnapshot snapshot) {
        if (snapshot.total() == 0L) {
            return LIST_TASKS_EMPTY_TEXT;
        }
        String rows = snapshot.rows().stream().map(row ->
                        String.format("%s%d [%s] %s%s%s%s%s",
                                LIST_TASKS_ROW_PREFIX, row.id(), row.type(), row.title(),
                                LIST_TASKS_STEP_TOKEN, row.currentStep(),
                                LIST_TASKS_STATUS_TOKEN, row.status()))
                .collect(Collectors.joining("\n"));
        if (snapshot.total() <= LIST_TASKS_MAX_ROWS) {
            return LIST_TASKS_TOTAL_PREFIX + snapshot.total() + " 条，本次返回 " + snapshot.rows().size()
                    + " 条，完整列表）\n" + rows;
        }
        return rows + "\n" + LIST_TASKS_TOTAL_PREFIX + snapshot.total() + LIST_TASKS_TOTAL_SUFFIX;
    }

    @Tool(name = AiToolNames.GET_WORKSPACE_STATE, description = "读取当前页面与工作区绑定任务的状态快照：第一行是当前页面；有任务时返回任务 ID、标题、类型、当前步骤、状态、 最近一条作业（id/类型/状态/进度/错误数）、EXPORT 导出文件数量与编码、选择是否已初始化及已保存配置项； 无作业/无文件时明确返回“无作业/无导出文件”。 选择已初始化且当前集合为空时明确返回“空，已明确清空”；未初始化时返回“未初始化”。 未打开任务时只返回页面与提示，不查询任务、作业或文件；只输出最近一条作业和文件数量/编码， 不输出 storagePath、全部历史作业或文件内容。 任务上下文由宿主提供；不自动创建或选择任务。 需要查找已有任务时改用 list_tasks；需要单个作业详情时改用 check_job_status。本工具只读，不推进步骤或启动作业；不得用于作业启动成功后的进度轮询或终态等待。",
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String getWorkspaceState(
            @ToolParam(description = "任务ID（可选；宿主已有任务上下文时以当前绑定为准）", required = false) Long taskId,
            ToolContext toolContext) {
        ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromToolContext(
                toolContext == null ? null : toolContext.getContext());
        Long currentTaskId = envelope == null ? taskId : JsonValues.longValueExact(envelope.context().get("taskId"));
        Object pageValue = envelope == null ? null : envelope.context().get("page");
        String page = pageValue instanceof String text ? text : null;
        return workspaceState(currentTaskId, page);
    }

    public String getWorkspaceState(Long taskId) {
        return workspaceState(taskId);
    }

    private String workspaceState(Long taskId) {
        return workspaceState(taskId, "tasks");
    }

    String workspaceState(Long taskId, String page) {
        StringBuilder sb = new StringBuilder();
        sb.append("页面：").append(ContextBuilder.pageLabel(page)).append("\n");
        if (taskId == null) {
            sb.append("当前未打开任何任务，请先创建或选择一个任务");
            return sb.toString();
        }
        Task task = taskService.findById(taskId);
        sb.append("任务 #").append(task.getId()).append(": ").append(task.getTitle()).append("\n");
        sb.append("类型: ").append(task.getType()).append("，步骤: ").append(task.getCurrentStep())
                .append("，状态: ").append(task.getStatus()).append("\n");
        appendLatestJob(sb, taskId);
        appendExportFiles(sb, taskId);
        appendSelection(sb, task);
        return sb.toString();
    }

    private void appendLatestJob(StringBuilder sb, Long taskId) {
        Optional<JobRepository.LatestJobRef> latest = this.taskService.findLatestJob(taskId);
        if (latest.isEmpty()) {
            sb.append("最近作业: 无作业\n");
            return;
        }
        JobRepository.LatestJobRef job = latest.get();
        sb.append(String.format("最近作业: 作业 #%d [%s] 状态:%s 进度:%d/%d 错误:%d",
                job.getId(), job.getJobType(), job.getStatus(),
                job.getProgress(), job.getTotal(), job.getErrorCount())).append("\n");
    }

    private void appendExportFiles(StringBuilder sb, Long taskId) {
        List<String> codes = CollectionUtils.emptyIfNull(this.taskService.findExportDefCodes(taskId)).stream()
                .filter(StringUtils::isNotBlank)
                .toList();
        if (codes.isEmpty()) {
            sb.append("导出文件: 无导出文件\n");
            return;
        }
        sb.append("导出文件: ").append(codes.size()).append(" 个（")
                .append(codes.stream().limit(WORKSPACE_FILES_MAX_CODES).collect(Collectors.joining(", ")));
        int omitted = codes.size() - WORKSPACE_FILES_MAX_CODES;
        if (omitted > 0) {
            sb.append("，… 等 ").append(omitted).append(" 个");
        }
        sb.append("）\n");
    }

    private void appendSelection(StringBuilder sb, Task task) {
        boolean initialized = TaskSlotResolver.hasPersistedSelection(task);
        List<String> savedCodes = TaskSlotResolver.savedDefCodes(task);
        sb.append("已初始化选择: ").append(initialized).append("\n");
        if (CollectionUtils.isNotEmpty(savedCodes)) {
            sb.append("已保存配置项: ").append(StringUtils.join(savedCodes, ", ")).append("\n");
        } else if (initialized) {
            sb.append("已保存配置项: （空，已明确清空）\n");
        } else {
            sb.append("已保存配置项: （未初始化）\n");
        }
    }

    @Tool(name = AiToolNames.CHECK_JOB_STATUS, description = "按作业 ID 查询单个已有作业的类型、状态、进度和错误数，仅在用户明确询问进度、排查失败时使用；作业真实启动成功后不得自动调用。 jobId 必须来自已启动作业返回的作业编号或已有作业信息，不要用任务 ID 代替； 没有 jobId 时先调用 get_workspace_state 读取最近作业，不得据此断言没有作业或没有文件。 FAILED/COMPLETED 只表示作业状态，不是导出文件数量、可下载性或下载授权。 本工具只读，不启动、取消或重试作业，也不表示导出文件已经下载；任务步骤改用 list_tasks 或 get_workspace_state。启动成功后不要自动查询；不得用 get_workspace_state/list_tasks 变相轮询或等待终态。",
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope({"page:tasks", "task:*"})
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String checkJobStatus(
            @ToolParam(description = "作业ID（必须来自已启动作业返回的作业编号或已有作业信息，不是任务ID）") Long jobId) {
        Job job = jobService.findById(jobId);
        return String.format("作业 #%d [%s] 状态:%s 进度:%d/%d 错误:%d",
                job.getId(), job.getJobType(), job.getStatus(),
                job.getProgress(), job.getTotal(), job.getErrorCount());
    }

    @Tool(name = AiToolNames.READ_TOOL_RESULT, description = "按 toolCallId 分页读取本轮被截断的非 KB 工具结果。offset 从 0 开始，maxChars 默认 4000、范围 2..8000； 返回 originalChars/returnedChars/nextOffset/content，nextOffset 非空时用它续读。 只能读取当前 run、当前身份下的既有台账；KB 结果继续使用 kb_read_doc 原生分页。",
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String readToolResult(
            @ToolParam(description = "本轮已执行工具调用的 toolCallId") String toolCallId,
            @ToolParam(description = "字符偏移，从 0 开始；续读必须传上一页 nextOffset", required = false) Integer offset,
            @ToolParam(description = "本页最大字符数，默认 4000，范围 2..8000", required = false) Integer maxChars,
            ToolContext toolContext) {
        if (this.runStore == null) {
            throw new IllegalStateException("No run ledger is configured; tool results cannot be read");
        }
        Map<String, Object> context = toolContext == null ? null : toolContext.getContext();
        String runId = context == null ? null : Objects.toString(context.get("runId"), null);
        String sessionId = context == null ? null : Objects.toString(context.get("sessionId"), null);
        return this.runStore.readToolResult(runId, sessionId, toolCallId, offset, maxChars);
    }

    // ==================== 任务创建（AI 可从零创建任务） ====================

    /**
     * 任务创建：AI 从零建任务。
     *
     * <p><b>与任务中心/REST 同一服务层（FR-5.4 单一事实源）</b>：直接调 {@link TaskService#create}，
     * 与 {@code POST /api/tasks}（{@code TaskController#create}）是同一条路径，标题缺省规则也一致
     * —— 因此"AI 建的任务"与"手点建的任务"在库里的形态没有差别（含 {@code currentStep} 初值与任务变更事件）。
     *
     * <p><b>为什么需要它</b>：S44d 的 V2/V3 实测里 AI 只能 {@code list_tasks} 选已有任务，
     * 空任务中心的"帮我新建一个导出任务并导出 CONFIG_CODE"走不通。
     * 补齐后的链路：{@code create_task} → {@code navigate_to(page, taskId)}
     * → 宿主配置选择卡 → 筛选启动确认卡 → {@code start_export}。
     *
     * <p><b>披露范围（{@code *}）</b>：任务中心、任意业务页面以及没有显式工作区上下文的场景都可创建任务；
     * 已有任务或已完成任务页面也可按用户要求另建一条，无需先导航回任务中心。
     * 同一批内的披露面在批首冻结，跨页的披露切换由<b>批间</b>的运行上下文刷新完成
     * （{@code create_task} 成功结算后按真实任务号写入快照，下一跳重算披露面）。
     *
     * <p><b>风险等级 {@code DANGER}</b>（AR-03：进确认门）：创建会占任务号、进列表、可被后续引用，
     * 属有后果动作；用户拒绝/取消即<b>不创建</b>。确认门复用既有三态语义（批准/拒绝/取消），
     * 前端零新形态。
     *
     * <p><b>宿主幂等 + 单轮上限 1</b>：{@link TaskService#createIdempotent} 以
     * "规范化标题 + 本轮 runId + 类型"的哈希为幂等键；同轮同键复用、同轮第二个直接拒绝
     * （{@code CREATE_TASK_CONFLICT} / {@code CREATE_TASK_TURN_LIMIT}），模型重试、并发调用、
     * 用户重复确认都收敛到"至多一个任务"。
     *
     * <p><b>创建≠执行</b>：本工具只建任务，不启动作业。{@code openWizard=false} 时只创建并返回任务 id，
     * 宿主不自动导航、代选或发配置表单；以后用户明确打开或配置仍可继续。省略或传 true 时，
     * 返回值同时给出 {@code navigate_to} 的目标页面，后续分批完成所需配置/条件和启动确认
     * （不与本次创建并批，SUSPENDED 不得提前 DONE）。
     *
     * @param openWizard  是否让宿主创建后自动打开向导；省略 = true
     * @param toolContext 宿主上下文（含 {@code runId}，单轮上限/幂等的作用域）；直调测试可为 null
     */
    @Tool(name = AiToolNames.CREATE_TASK, description = "用户要求导出、筛选或准备导出配置（包括“导出X配置”“导出0021X配置”这类动作句）时：准确配置编码直接调用 create_task；完全未指定配置直接调用 create_task 且 defCodes=[]，不得先用列表摸底；用户点到明确配置名称或简称时，必须先调用 list_config_defs 校准权威编码与名称，再以编码 create_task；不以知识库、get_config_def 作为创建前置，也不以文字追问代替创建。 默认新建：不因当前页已绑定任务或标题相同而续接；只有用户明确要求继续当前导出任务时才传 continuationOfTaskId=当前任务号。 续接只允许当前上下文绑定的同类型未完成 EXPORT 任务；任务不存在、已完成、类型不符或非当前任务时如实说明并停止。 续接未明确修改配置时 defCodes 可省略/null/[]，均表示无修改；只有用户明确清空全部配置时才传 clearDefinitions=true；明确修改传最终完整集合。 续接未明确修改条件时必须整个省略 conditions，不得传 null，也不得以 {} 表示不修改；只有用户明确清空全部条件时才传 {}。 续接明确修改时仍传最终完整集合/完整条件；非空 conditions 只对明确点名的 defCode 整体替换其完整条件，未点名配置保留，省略字段视为删除。 续接草稿更新后刷新选择卡、筛选卡，用户提交后继续，不直接启动导出。标题不是续接身份。 固定创建 EXPORT 任务；NEW（未传 continuationOfTaskId）必须显式传 defCodes：用户点名或引用的配置必须在数组中包含且不得为空；明确名称或简称先经 list_config_defs 校准，defCodes 传校准后的权威编码，一个配置一个数组元素，不合并多个配置；准确编码可直接复用；校准无唯一匹配时不猜测、不反复查询、不阻断，create_task 传 defCodes=[]，由选择卡按既有默认全选规则兜底且用户可修改；用户完全未指定配置时同样传 []。NEW EXPORT 必须显式传 conditions（无筛选传 {}）。 defCodes 只放配置编码；无法唯一校准时传 defCodes=[]（不猜编码），由选择卡按既有默认全选规则兜底且用户可修改；用户同时提到配置与数据限定时，必须分别填写 defCodes 和 conditions.fields，不得把限定词拼入 defCodes。 先按用户语义选择字段，再规范化值；有效性、类型、状态等描述不得放入编码或名称字段。 字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析；未识别的配置引用交给创建后的选择卡，不得清空 fields。 非空 conditions 按 defCodes 分组：单配置 entry 保持 fieldCode/operator/value；多配置专属条件必须带属于所选 defCodes 的 defCode，同配置同字段不得重复。 公共计税单元只在 conditions.fields 中使用 taxCalcCommunityCode，标准写法为 operator=IN、value=[明确编码/完整英文名/完整中文别名]，可省略 defCode 共享到所有支持的已选配置；也接受 EQ+单个字符串并由宿主归一为 IN 数组。无法确定或引用不完整时省略该条件并继续创建，由筛选卡兜底；不得放入 defCodes 或配置专属字段，也不因此阻断创建。 公共计税单元编码是四位数字字符串（含前导零）；配置名称前出现该编码且未明确指定其他业务字段时，必须放入 taxCalcCommunityCode，不得放入配置专属编码字段。 字段必须属于目标配置项的固定导出筛选 schema；EXACT_TEXT 与 SINGLE_SELECT 按等值、 FUZZY_TEXT 按包含、MULTI_SELECT 按多值处理；创建条件只接受 fields，不使用独立范围键。 defCodes 只作配置选择卡预选，conditions 只写入当前会话与 run 的导出筛选草案；创建确认只创建任务，不写配置项勾选或任务条目条件。 标题不追问，缺省按导出任务生成。确认卡批准后才会创建；同一轮最多一次；创建不等于执行。 未明确要求限制后续配置、打开或启动时，默认完整续接，openWizard 省略或传 true；用户明确限定创建后停止时才传 false。 完整导出在配置选择后通过筛选启动确认卡核对并冻结当前输入，批准后才真实执行；SUSPENDED 不得提前 DONE。 用户明确要下载已有导出文件时改用 download_export_files；本工具不下载文件，也不得把下载已有文件的请求改写成创建任务。 可选 taskType=EXPORT|IMPORT，缺省 EXPORT，上述导出规则在缺省或显式 EXPORT 时不变；用户要求创建导入任务时传 taskType=IMPORT，defCodes 传已知配置编码或 []（未指定时），IMPORT 不使用 conditions 与筛选草案，创建后若完整接续须单独调用 navigate_to(page=\"import\", taskId=任务号) 打开导入向导，不进入导出筛选。",
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.DANGER)
    @ToolCategory(ToolMeta.Category.W)
    public String createTask(
            @ToolParam(description = "任务标题，不传则按导出任务生成默认标题", required = false) String title,
            @ToolParam(description = "NEW 必传：配置定义编码的结构化数组；明确名称/简称须先经 list_config_defs 校准为权威编码，一个配置一个元素，不合并多个配置；准确编码可直接复用；无法唯一校准时传 defCodes=[]，由选择卡按既有默认全选规则兜底且用户可修改。用户点名或引用的配置必须包含且不得为空，完全未指定配置时同样传 []。续接未明确修改配置时可省略/null/[]，均表示无修改；明确修改传最终完整集合；明确清空传 clearDefinitions=true。仅作宿主槽位候选，不在创建时隐式落库", required = false) String[] defCodes,
            @ToolParam(description = "NEW 必传条件对象；无筛选传 {}。续接未明确修改条件时整个省略 conditions，不得传 null，也不得以 {} 表示不修改；只有明确清空全部条件才传 {}；非清空修改传最终完整条件，只对明确点名的 defCode 整体替换其条件，未点名配置保留。先按用户语义选择字段，再规范化值；有效性、类型、状态不得放入编码或名称字段。多配置专属 entry 必须带 defCode；公共计税单元只使用 taxCalcCommunityCode，IN 传数组，EQ 单值会归一为 IN。字段未知时省略 fieldCode 或传 null，宿主按公共计税单元解析；未识别的配置引用交给创建后的选择卡", required = false) CreateTaskFieldQueryCondition conditions,
            @ToolParam(description = "仅续接时明确清空全部配置才传 true；默认 false。false/省略且 defCodes 缺失/null/[] 表示不修改；true 时 defCodes 必须缺失/null/[]，非空冲突。NEW 不得传 true", required = false) Boolean clearDefinitions,
            @ToolParam(description = "续接当前导出任务时才传当前任务号；不传=新建。只有当前上下文绑定的同类型未完成 EXPORT 任务可续接；标题不作为续接身份", required = false) Long continuationOfTaskId,
            @ToolParam(description = "是否打开向导；省略或 true 表示打开，用户明确限定创建后停止时传 false", required = false) Boolean openWizard,
            @ToolParam(description = "任务类型：EXPORT（导出，缺省）或 IMPORT（导入）；省略按 EXPORT 处理", required = false) String taskType,
            ToolContext toolContext) {
        Task.TaskType resolvedType = resolveCreateTaskType(taskType);
        String effectiveTitle = TaskService.effectiveCreateTitle(resolvedType, title);
        boolean shouldOpenWizard = BooleanUtils.isNotFalse(openWizard);
        Map<String, Object> context = toolContext == null ? null : toolContext.getContext();
        String runId = context == null ? null : Objects.toString(context.get("runId"), null);
        ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromToolContext(context);
        Long currentTaskId = envelope == null ? null : JsonValues.longValueExact(envelope.context().get("taskId"));
        try {
            if (continuationOfTaskId != null
                    && (continuationOfTaskId <= 0L || ObjectUtils.notEqual(continuationOfTaskId, currentTaskId))) {
                throw new ConflictException(ErrorCodes.TARGET_INVALID,
                        "Task #" + continuationOfTaskId
                                + " is not the task bound to the current context; no task was created or continued");
            }
            TaskService.CreateOutcome outcome = continuationOfTaskId == null
                    ? taskService.createIdempotent(resolvedType, effectiveTitle, runId)
                    : taskService.createIdempotent(resolvedType, effectiveTitle, runId, continuationOfTaskId);
            return createTaskOutcomeText(outcome, shouldOpenWizard, context, continuationOfTaskId != null);
        } catch (ConflictException e) {
            throw e;
        } catch (AiStateUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new CodedIllegalStateException(ErrorCodes.TOOL_EXECUTION_FAILED,
                    "Failed to create the task; verify the current task state and retry, or contact an administrator", e);
        }
    }

    private static Task.TaskType resolveCreateTaskType(String raw) {
        if (StringUtils.isBlank(raw)) {
            return Task.TaskType.EXPORT;
        }
        String normalized = StringUtils.upperCase(StringUtils.trim(raw), Locale.ROOT);
        if (Strings.CS.equals("EXPORT", normalized)) {
            return Task.TaskType.EXPORT;
        }
        if (Strings.CS.equals("IMPORT", normalized)) {
            return Task.TaskType.IMPORT;
        }
        throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                "taskType only supports EXPORT or IMPORT");
    }

    private static String createTaskOutcomeText(TaskService.CreateOutcome outcome,
                                                boolean shouldOpenWizard, Map<String, Object> context,
                                                boolean continued) {
        Task task = outcome.task();
        if (context != null && context.get(PendingToolCall.CREATED_TASK_ID) instanceof AtomicReference<?> holder) {
            ((AtomicReference<Long>) holder).set(task.getId());
        }
        String nextAction = nextCreateTaskAction(task, shouldOpenWizard);
        if (outcome.reused()) {
            String action = continued
                    ? "本次显式续接任务 #" + task.getId() + "，新的配置或条件会合并到当前草稿并刷新选择/筛选卡，"
                    + "用户提交后继续；尚未启动作业。"
                    : "该任务已创建，本次复用任务 #" + task.getId() + "；尚未启动作业。";
            return String.format("%s（标题：%s，当前步骤：%s）。%s%s",
                    action, task.getTitle(), task.getCurrentStep(), reusedTaskFacts(task), nextAction);
        }
        if (task.getType() == Task.TaskType.IMPORT) {
            return String.format("已创建导入任务 #%d（标题：%s，当前步骤：%s）。创建不等于执行：尚未启动任何作业；"
                            + "导入配置项与文件准备在导入向导与准备卡中由用户确认后继续。"
                            + "用户明确限定创建后停止时可返回任务号收尾。" + nextAction,
                    task.getId(), task.getTitle(), task.getCurrentStep());
        }
        return String.format("已创建导出任务 #%d（标题：%s，当前步骤：%s）。创建不等于执行：尚未启动任何作业；"
                        + "defCodes 仅用于配置选择卡预选，筛选条件仅进入当前导出草案。"
                        + "用户明确限定创建后停止时可返回任务号收尾。" + nextAction
                        + "配置选择仍需确认，启动导出前还需核对筛选启动确认卡。",
                task.getId(), task.getTitle(), task.getCurrentStep());
    }

    private static String nextCreateTaskAction(Task task, boolean shouldOpenWizard) {
        if (task.getType() == Task.TaskType.IMPORT) {
            return shouldOpenWizard
                    ? "若原始意图是完整导入，下一步 navigate_to(page=\"import\", taskId=" + task.getId() + ") 打开导入向导，"
                    + "按真实步骤完成配置选择与文件准备；挂起等待不是完成。"
                    : "仅创建，不自动打开导入向导、代选或生成卡片；以后你明确打开或继续时仍可继续。";
        }
        return shouldOpenWizard
                ? "若原始意图是完整导出，下一步 navigate_to(page=\"export\", taskId=" + task.getId() + ") 打开向导，"
                + "按真实步骤完成所需配置/条件，再经确认启动；挂起等待不是完成。"
                : "仅创建，不自动打开向导、代选或配置表单；以后你明确打开或配置时仍可继续。";
    }

    private static String reusedTaskFacts(Task task) {
        if (CollectionUtils.isEmpty(task.getItems())) {
            return "当前没有任务条目。";
        }
        return task.getItems().stream().map(item -> item.getDefCode())
                .collect(Collectors.joining("、", "当前任务条目：", "。"));
    }

    // ==================== 前端指令（副作用在浏览器，后端桩体永不执行） ====================

    /**
     * 前端工具哨兵：正常路径下 {@code SpToolCallingManager} 会识别
     * {@code @ToolChannel(FRONTEND)} 并挂起，本方法体<b>不会</b>被执行。
     * 若某处看到这段文本，说明该工具被绕开挂起、按普通工具执行了（例如 runId/toolContext 缺失），
     * 是必须立刻定位的缺陷信号（SP-01ab §4 的同一手法）。
     */
    static final String FRONTEND_STUB = "FRONTEND_STUB_SHOULD_NOT_RUN";

    /**
     * 批量下载。**单工具按数量分流**，避免模型逐个调用触发浏览器的
     * 连续下载拦截（Chrome/Edge 默认阻止自动连续下载）：
     * <ul>
     * <li>1 个码 ⇒ 直出单文件 xlsx（与旧单文件工具行为一致）；</li>
     * <li>≥2 个码 ⇒ 客户端打包，**单次 zip 浏览器下载**；</li>
     * <li>码不在当前可导出清单里 ⇒ 整体失败并回执可用码清单，不静默丢弃。</li>
     * </ul>
     */
    @Tool(name = AiToolNames.DOWNLOAD_EXPORT_FILES, description = "下载指定配置项的既有导出文件（前端执行）：1 个编码直出单文件 xlsx，2 个及以上编码打包为单个 zip； 不启动新的导出。前置：任务已有导出文件（包括 FAILED 任务已生成的部分文件）； 作业成功不是唯一前提，以可用导出文件清单/回执为准。 任务或作业状态不是文件存在性、可下载性或下载授权；FAILED/COMPLETED 本身都不授权下载。 只在用户明确提出下载/获取既有导出文件意图时调用；导出、筛选、创建或准备导出配置不是下载，不得把这类动作路由到本工具；查看文件列表不等于下载。不得在作业启动后自动下载，也不得为下载自动轮询作业终态。 浏览器下载结局未确认时如实说明，不把已发起当作已保存。")
    @ToolScope(AiToolNames.SCOPE_EXPORT_EXECUTION)
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.F)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String downloadExportFiles(
            @ToolParam(description = "任务ID") Long taskId,
            @ToolParam(description = "配置定义编码列表（必填非空）") String[] defCodes) {
        return FRONTEND_STUB;
    }

    // ==================== 前端指令：工作区动作（S4.4d 向导驱动；S4.4e 条件契约对齐） ====================

    /**
     * 页面导航。披露范围为 {@code *}：它是任意页面进入向导的唯一入口动作，
     * 目标页面的合法性由前端动作表白名单（{@code allowPages}）兜底校验。
     */
    @Tool(name = AiToolNames.NAVIGATE_TO, description = "跳转页面（前端执行）。目标页面：tasks（任务中心）/export（导出向导）/definitions（配置定义）/data（数据浏览）； settings_ai（AI 设置）是纯页面目标，不绑定任务、不读取设置表单；import 不带 taskId 时只打开导入纯页面，带 taskId 时绑定并恢复对应导入向导。 export/import 可带 taskId 打开已有任务向导；create_task 返回任务 id 后用它打开该任务。 只打开任务时，页面、任务绑定与详情就绪后即可收尾；完整执行时下一批按最新披露继续， 不要在同一批里并排调用后续动作。同一目标页不要重复导航。")
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.U)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String navigateTo(
            @ToolParam(description = "目标页面：tasks（任务中心）/export（导出向导）/import（导入向导）/definitions（配置定义）/data（数据浏览）；settings_ai 为纯页面目标，import 不带 taskId 时也仅打开纯页面") String page,
            @ToolParam(description = "任务ID：打开已有任务的导出或导入向导时必填（可从 list_tasks 或任务中心获得）；纯页面目标忽略", required = false) Long taskId) {
        return FRONTEND_STUB;
    }

    /**
     * create_task 的导出创建条件；只暴露执行器支持的 fields 契约。
     */
    public record CreateTaskFieldQueryCondition(
            @JsonProperty("fields") @ToolParam(description = "字段级过滤条件（多条之间 AND）。公共计税单元标准写法：{fieldCode=taxCalcCommunityCode,operator=IN,value=[编码/完整英文名/完整中文别名]}；也接受 EQ+单个字符串并归一为 IN。多配置专属 entry 必须带 defCode，公共 entry 可省略表示共享", required = false) List<FieldCondition> fields) {
    }

    /**
     * 单字段条件。
     */
    public record FieldCondition(
            @JsonProperty("defCode") @ToolParam(description = "仅 create_task 多配置条件使用：目标配置编码，必须属于 defCodes；专属条件必传，公共 taxCalcCommunityCode 可省略表示共享；其他工具忽略此字段", required = false) String defCode,
            @JsonProperty("fieldCode") @ToolParam(description = "字段编码；仅 create_task 接受精确字段标签。先按用户语义选字段再规范化值，有效性、类型、状态不得放入编码或名称字段；字段未知时查已披露元数据或用既有澄清。未提供或 null 时宿主按公共计税单元解析；其他工具不接受标签或 null") String fieldCode,
            @JsonProperty("operator") @ToolParam(description = "操作符（闭集，见 ConditionOperators）：" + ConditionOperators.JOINED_NAMES) String operator,
            @JsonProperty("value") @ToolParam(description = "条件值（文本/数字）；EMPTY/NOT_EMPTY 不传，IN 传字符串数组", required = false) Object value) {
    }

    // ==================== 生成式表单（DC-15：限定形态生成式 UI 的后端工具） ====================

    /**
     * 配置项选择表单：固定 {@code purpose=SELECT_DEFINITIONS}，恰好一个
     * {@code defCodes/multi_select/required=true} 字段，选项为当次完整配置目录。
     * 提交 defCodes 非空去重集合与全量定义展示快照；表单提交不推进步骤，取消形成真实终态。
     */
    @Tool(name = AiToolNames.GENERATIVE_FORM, description = "在对话内渲染配置项选择表单并等待用户选择。form.purpose 固定 SELECT_DEFINITIONS， form.fields 恰好一个 defCodes 字段（multi_select、required=true），options 为当次完整配置目录， defaultValue 为其非重复子集；工具参数只允许 form 一个顶层键。 只在任务选择已初始化、仍在导出 SELECT_DEFS，且用户在本轮新消息明确要求新增/删除/改选时使用； 先调用 get_workspace_state 读取已保存 defCodes 与 selectionInitialized；若结构化工作区已有同步后的页面 selectedDefs（含未提交编辑和空集）优先，否则用工具已保存 defCodes。 按 REPLACE/ADD 并集去重/REMOVE 差集计算最终非空集合写入 defaultValue，不新增 operation 字段； REMOVE 结果为空时不得开卡、不得保存，说明至少保留 1 项。首次/未初始化仍由宿主选择卡负责； 不用于无新增/删除/改选意图的已知配置复述或二次确认，也不在取消后自动重问；用户提交值为 defCodes 非空去重集合与全量 definitionDisplaySnapshot； 导出筛选值在启动确认卡中核对和修改，不使用本工具；表单提交不推进向导步骤，取消为 outcome=cancelled，schema 不合规则 rejected 且未下发。")
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.H)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String generativeForm(
            @ToolParam(description = "选择表单对象：purpose 固定 SELECT_DEFINITIONS，fields 恰好一个 "
                    + "defCodes（multi_select、required=true、options 为完整配置目录）") FormSpec form) {
        return FRONTEND_STUB;
    }

    /**
     * 表单 schema 的类型化镜像（只为让官方 JSON Schema 生成器把内层形状写进工具 Schema）。
     *
     * <p>校验事实源是 {@code GenerativeFormRules} 对入参原文的判定；record 只为生成 schema。
     *
     * @param purpose 用途：固定 {@code SELECT_DEFINITIONS}
     * @param title   表单标题（可选）
     * @param fields  字段列表（恰好 1 个 defCodes）
     */
    public record FormSpec(
            @ToolParam(description = "用途：固定 SELECT_DEFINITIONS") String purpose,
            @ToolParam(description = "表单标题（可选，≤100 字符）", required = false) String title,
            @ToolParam(description = "字段列表（恰好 1 个 defCodes）") List<FormField> fields) {
    }

    /**
     * 配置项选择字段（属性白名单与 {@code GenerativeFormRules.FIELD_ATTRIBUTES} 逐项对账）。
     *
     * @param key          固定 {@code defCodes}
     * @param label        字段标签（≤100 字符）
     * @param type         固定 {@code multi_select}
     * @param required     固定 true
     * @param defaultValue 默认选项子集（去重、必须在 options 内）
     * @param options      完整配置目录（value=defCode，label=定义名称）
     */
    public record FormField(
            @ToolParam(description = "字段键：固定 defCodes") String key,
            @ToolParam(description = "字段标签（≤100 字符）") String label,
            @ToolParam(description = "字段类型：固定 multi_select") String type,
            @ToolParam(description = "是否必填：固定 true") Boolean required,
            @ToolParam(description = "默认选项子集（去重、必须在 options 内）", required = false) List<String> defaultValue,
            @ToolParam(description = "完整配置目录（value=defCode，label=定义名称）") List<FormOption> options) {
    }

    /**
     * 选项 —— 统一为 {@code {"value":"…","label":"…"}} 对象（不接受裸字符串）。
     *
     * @param value 选项值（配置定义编码，≤100 字符）
     * @param label 选项展示文本（可选，≤100 字符，缺省用 value）
     */
    public record FormOption(
            @ToolParam(description = "选项值（配置定义编码，≤100 字符）") String value,
            @ToolParam(description = "选项展示文本（可选，≤100 字符，缺省用 value）", required = false) String label) {
    }

}
