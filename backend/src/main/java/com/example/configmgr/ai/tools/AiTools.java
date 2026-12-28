package com.example.configmgr.ai.tools;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.gate.ToolExecutionEnvelope;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.CheckJobStatusResult;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.PlainTextToolResultConverter;
import com.example.configmgr.ai.tool.ToolCategory;
import com.example.configmgr.ai.tool.ToolChannel;
import com.example.configmgr.ai.tool.ToolMeta;
import com.example.configmgr.ai.tool.ToolRisk;
import com.example.configmgr.ai.tool.ToolScope;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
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
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.service.ReviewService;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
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

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * AI 业务工具集（S4.2 §2 tools/AiTools）：基座业务工具到官方 {@code @Tool} 形态的桥接。
 *
 * <h2>与 REST 同服务层（单一事实源 FR-5.4/D2）</h2>
 * 每个工具方法都直接调用基座业务服务（DefinitionService/TaskService/JobService），
 * 与 REST 控制器走同一服务层，不复制业务逻辑、不另建数据访问路径；JSON Schema 由 Spring AI 从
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
@Slf4j
@Component
public class AiTools {

    private final DefinitionService definitionService;

    private final TaskService taskService;

    private final JobService jobService;

    private final RunStore runStore;

    private final DefinitionSlotCatalog definitionSlotCatalog;

    private ExportFilterDraftStore exportFilterDraftStore;

    private ReviewService reviewService;

    @Autowired
    public AiTools(DefinitionService definitionService, TaskService taskService, JobService jobService,
                   RunStore runStore, DefinitionSlotCatalog definitionSlotCatalog) {
        this.definitionService = definitionService;
        this.taskService = taskService;
        this.jobService = jobService;
        this.runStore = runStore;
        this.definitionSlotCatalog = definitionSlotCatalog;
    }

    @Autowired(required = false)
    public void setExportFilterDraftStore(ExportFilterDraftStore exportFilterDraftStore) {
        this.exportFilterDraftStore = exportFilterDraftStore;
    }

    @Autowired(required = false)
    public void setReviewService(ReviewService reviewService) {
        this.reviewService = reviewService;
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
    public static final String LIST_CONFIG_DEFS_EMPTY_TEXT = "没有找到配置定义。";

    /**
     * 总数告知的前缀（中间是总条数）。
     */
    public static final String LIST_CONFIG_DEFS_TOTAL_PREFIX = "（目录总数 ";

    /**
     * 列出配置定义（编码/名称/层级/完整说明）。
     *
     * <p><b>完整目录 + 总数 + 稳定顺序</b>：排序为 {@code sortOrder, code}，与
     * {@code DefinitionService#findAll} 同一口径；始终返回完整目录、权威总数、本次返回数和层级分布，
     * 不把截断清单当完整目录。
     */
    @Tool(name = AiToolNames.LIST_CONFIG_DEFS, description = """
            读取配置定义目录，用于配置定义问答、按定义层级选择编码，以及 create_task 决策表要求的名称、简称、别名或模糊描述的一次定向目录校准。配置泛称或无具体配置引用时不调用本工具；KB 与 get_config_def 不代替本目录。
            先分离数据编码与配置引用。用户明确按名称包含、关键词或相关语义筛选配置时，从目录中选择所有符合的配置并去重；用户明确要求名称以某个前缀开头时，仅按目录名称前缀选择全部匹配配置并按目录顺序保留，不得只取首项，也不得扩展为别名或描述匹配；点名单个配置时，结合目录登记的全称、简称、别名和描述理解用户意图并按目录现有项校准。目录名称去掉末尾通用类型后缀“配置”后的完整业务术语也是通用简称；可对名称做 Unicode NFKC、英文统一小写、常见连字符及下划线与空白差异归一，错字、重复、拼音、谐音或部分名等常见表达可结合目录语义理解，但不得编造目录外配置。NEW 中确实无法识别时交创建后的选择卡，不反复查询、不追加 KB/get_config_def/目录调用。仅指定层级时选择该层级全部编码，多个层级取并集去重；同时存在具体定义引用时取交集。国家/国家地区=COUNTRY、计税单元层级=TAX_UNIT、全局=GLOBAL。结果提供 code/name/level/description 与层级分布；本工具无 level/levels 入参。目录行按稳定顺序返回，每行格式为“- 编码（名称）层级:LEVEL 说明:DESC”；按层级或名称前缀等集合条件选出的多个配置，create_task 的 defCodes 必须按目录返回顺序逐字复制各 code，不得自行重排、只取首项，也不得把层级或前缀文字写入 defCodes；用户按名称或编码逐个点名的多个配置保持用户点名顺序，不得改成目录顺序。\
            """,
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String listConfigDefs() {
        List<ConfigDefinition> defs = definitionService.findAll();
        if (defs.isEmpty()) {
            return LIST_CONFIG_DEFS_EMPTY_TEXT;
        }
        String rows = defs.stream().map(d ->
                        String.format("%s%s（%s）层级:%s 说明:%s",
                                LIST_CONFIG_DEFS_ROW_PREFIX, d.getCode(), d.getName(), d.getLevel().name(),
                                StringUtils.defaultString(d.getDescription())))
                .collect(Collectors.joining("\n"));
        return LIST_CONFIG_DEFS_TOTAL_PREFIX + defs.size() + " 个，本次工具生成 " + defs.size()
                + " 个；层级分布:GLOBAL=" + configLevelCount(defs, ConfigDefinition.ConfigLevel.GLOBAL)
                + ",COUNTRY=" + configLevelCount(defs, ConfigDefinition.ConfigLevel.COUNTRY)
                + ",TAX_UNIT=" + configLevelCount(defs, ConfigDefinition.ConfigLevel.TAX_UNIT) + "）\n" + rows;
    }

    private static long configLevelCount(List<ConfigDefinition> defs, ConfigDefinition.ConfigLevel level) {
        return defs.stream().filter(def -> def.getLevel() == level).count();
    }

    /**
     * 读取单个配置定义的字段详情。
     *
     * <p><b>未知编码 = 结构化 not-found</b>：不再让 {@code definitionService.findByCode}
     * 的默认文案直接上抛，而是抛携带稳定码 {@code RESOURCE_NOT_FOUND} 的
     * {@link com.example.configmgr.common.ResourceNotFoundException}，并把<b>入参编码</b>放进统一信封的
     * {@code target}（{@code ToolResultEnvelope#TARGET_KEYS} 已登记 {@code code}）—— 模型/前端拿到的是
     * "码 + 参数"，不是一句只能靠关键词猜的中文。异常携带稳定业务码并附中文模型回执，不以其承担前端本地化。
     */
    @Tool(name = AiToolNames.GET_CONFIG_DEF, description = """
            仅在用户明确询问已确知配置定义编码的字段、选项或引用详情时使用。返回该定义的基本信息、层级和固定字段元数据；不用于名称/别名/层级解析，不代替 list_config_defs，也不作为任务动作前置。\
            """,
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String getConfigDef(
            @ToolParam(description = "已确知的配置定义编码，大小写敏感。") String code) {
        String requested = StringUtils.trimToEmpty(code);
        ConfigDefinition def;
        try {
            def = definitionService.findByCode(requested);
        } catch (ResourceNotFoundException ex) {
            throw new ResourceNotFoundException(ex.getCode(),
                    "配置定义不存在或不可用；需要定位编码时使用 list_config_defs。");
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
    public static final String LIST_TASKS_EMPTY_TEXT = "当前没有任务。";

    /**
     * 超限告知的前缀与后缀（中间是总条数；归档投影据此还原"共 N 条"）。
     */
    public static final String LIST_TASKS_TOTAL_PREFIX = "（共 ";

    public static final String LIST_TASKS_TOTAL_SUFFIX = " 条，仅显示前 " + LIST_TASKS_MAX_ROWS + " 条）";

    // 上限的调用前告知：模型据此知道本工具不是全量返回，避免把截断后的列表当成任务的完整集合。
    @Tool(name = AiToolNames.LIST_TASKS, description = """
            按更新时间倒序查找最近任务，返回任务 ID、标题、类型、当前步骤和状态，并给出权威总数与本次返回数。最多返回最近 20 条，不能把该清单当任务全集。仅在用户明确要求浏览/列举任务列表，或明确要求按编号查找某个任务时使用；不得为“当前/这个/该任务”的状态核对而调用。回答当前任务状态、已保存配置、筛选、作业、文件等当前事实时，只使用 get_workspace_state 及相应权威专用工具，不得调用本工具代替，不得从历史任务列表挑选其他任务事实。查询单个作业用 check_job_status。只读，不创建任务、不启动作业。\
            """,
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String listTasks() {
        List<Task> tasks = taskService.findAll();
        if (tasks.isEmpty()) {
            return LIST_TASKS_EMPTY_TEXT;
        }
        String rows = tasks.stream().limit(LIST_TASKS_MAX_ROWS).map(t ->
                        String.format("%s%d [%s] %s%s%s%s%s",
                                LIST_TASKS_ROW_PREFIX, t.getId(), t.getType(), t.getTitle(),
                                LIST_TASKS_STEP_TOKEN, t.getCurrentStep(),
                                LIST_TASKS_STATUS_TOKEN, t.getStatus()))
                .collect(Collectors.joining("\n"));
        if (tasks.size() <= LIST_TASKS_MAX_ROWS) {
            return LIST_TASKS_TOTAL_PREFIX + tasks.size() + " 条，本次返回 " + tasks.size()
                    + " 条）\n" + rows;
        }
        return rows + "\n" + LIST_TASKS_TOTAL_PREFIX + tasks.size() + LIST_TASKS_TOTAL_SUFFIX;
    }

    @Tool(name = AiToolNames.GET_WORKSPACE_STATE, description = """
            读取当前页面与宿主绑定任务的快照，用于核对任务类型/步骤/状态、最近一条作业、EXPORT 文件数量与编码、选择是否初始化及已保存配置项、EXPORT 当前任务最近一次已确认的筛选条件（无记录、明确不筛选或完整条件）。无作业或无文件会明确返回；选择初始化为空与未初始化、无已确认筛选记录与用户确认不筛选（全部数据）分别返回。未打开任务时不查询任务、作业或文件。
            结果不含 storagePath、全部历史作业、文件内容或页面实时未提交选择。需要查找任务用 list_tasks，需要指定作业的最新详情用 check_job_status。只读，不创建或选择任务，不推进步骤。
            用户询问当前任务/工作区状态、已保存配置项、已确认筛选条件、最近作业、导出文件等当前事实，或在刷新、切换/恢复任务后核对当前事实、执行依赖这些事实的后续动作前，若当前系统工作区快照未直接给出该事实且尚无当前权威结果，必须先调用本工具读取当前快照；同一会话、同一任务且上下文未变化、已有当前权威结果时，标题询问、对同一事实的复述/改写或重复问句直接复用已有权威结果，不重复调用本工具；当前用户明确给出的新配置引用、筛选值或修改要求永远优先于历史消息、旧快照、旧工具结果或旧空集，不得用旧空集或旧值省略、替换或吞掉本轮明确新值，也不得以此为由跳过本轮动作；用户已明确给出 jobId 或当前任务上下文已有真实 jobId 并只查询该单个作业状态/进度时，直接使用 check_job_status 的实时结果，不再额外调用本工具。刷新、切换/恢复任务、页面或任务上下文变化后，历史消息、先前工具结果与旧快照不能替代本次当前读取，即使上次结果相同，仍必须先读取当前快照。没有当前事实需求时不调用；同一轮已读取当前结果后不重复调用。回答当前任务状态、已保存配置、筛选、作业、文件等当前事实时，只使用本工具及相应权威专用工具，不得调用 list_tasks 代替，不得从历史任务列表挑选其他任务事实。\
            """,
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String getWorkspaceState(
            @ToolParam(description = "仅供没有宿主执行信封的直调使用。正常模型调用始终以宿主当前绑定的 taskId/page 为准；此值不改变绑定，宿主信封存在时被忽略。", required = false) Long taskId,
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
            sb.append("当前未打开任何任务；本结果不含任务、作业或文件信息。");
            return sb.toString();
        }
        Task task = taskService.findById(taskId);
        sb.append("任务 #").append(task.getId()).append(": ").append(task.getTitle()).append("\n");
        sb.append("类型: ").append(task.getType()).append("，步骤: ").append(task.getCurrentStep())
                .append("，状态: ").append(task.getStatus()).append("\n");
        appendLatestJob(sb, taskId);
        appendExportFiles(sb, taskId);
        appendSelection(sb, task);
        appendConfirmedFilter(sb, task);
        return sb.toString();
    }

    private void appendLatestJob(StringBuilder sb, Long taskId) {
        List<Job> jobs = this.jobService.findByTaskId(taskId);
        if (CollectionUtils.isEmpty(jobs)) {
            sb.append("最近作业: 无作业\n");
            return;
        }
        Job job = jobs.getFirst();
        sb.append(String.format("最近作业: 作业 #%d [%s] 状态:%s 进度:%d/%d 错误:%d",
                job.getId(), job.getJobType(), job.getStatus(),
                job.getProgress(), job.getTotal(), job.getErrorCount())).append("\n");
    }

    private void appendExportFiles(StringBuilder sb, Long taskId) {
        List<TaskFile> files = this.taskService.getFiles(taskId);
        List<String> codes = CollectionUtils.emptyIfNull(files).stream()
                .filter(file -> "EXPORT".equals(file.getFileType()))
                .map(TaskFile::getDefCode)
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

    private void appendConfirmedFilter(StringBuilder sb, Task task) {
        if (task.getType() != Task.TaskType.EXPORT) {
            return;
        }
        if (this.exportFilterDraftStore == null) {
            sb.append("已确认筛选条件: 无法确认（筛选记录存储不可用）\n");
            return;
        }
        List<ExportJobInput.Item> items;
        try {
            items = this.exportFilterDraftStore.readLatestConfirmed(task.getId());
        } catch (RuntimeException ex) {
            log.warn("Failed to read latest confirmed export filter taskId={}", task.getId(), ex);
            sb.append("已确认筛选条件: 无法确认（读取已确认筛选记录失败）\n");
            return;
        }
        if (items == null) {
            sb.append("已确认筛选条件: 无已确认筛选记录\n");
            return;
        }
        if (CollectionUtils.isEmpty(items)) {
            sb.append("已确认筛选条件: 用户确认不筛选（全部数据）\n");
            return;
        }
        String json;
        try {
            json = ProtocolJson.WRITER.writeValueAsString(items);
        } catch (JsonProcessingException ex) {
            log.warn("Failed to serialize latest confirmed export filter taskId={}", task.getId(), ex);
            sb.append("已确认筛选条件: 无法确认（筛选条件序列化失败）\n");
            return;
        }
        sb.append("已确认筛选条件: ").append(json).append("\n");
    }

    @Tool(name = AiToolNames.CHECK_JOB_STATUS, description = """
            按真实 jobId 读取单个已有作业的类型、状态、进度和错误数，仅在用户明确询问进度或排查失败时使用。用户已明确给出 jobId 或当前任务上下文已有真实 jobId 并只查询该单个作业状态/进度时，直接调用本工具读取实时结果，不再额外调用 get_workspace_state 核对最近作业。没有 jobId 且当前有绑定任务时，先由 get_workspace_state 获取最近作业；不得把任务 ID 当 jobId。结果不含文件清单、错误明细或下载授权。\
            """,
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope({"page:tasks", "task:*"})
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String checkJobStatus(
            @ToolParam(description = "已启动作业回复或已有作业信息中的真实作业 ID，不是任务 ID。") Long jobId,
            ToolContext toolContext) {
        if (jobId == null) {
            throw new CodedIllegalArgumentException(ErrorCodes.ILLEGAL_ARGUMENT,
                    "ILLEGAL_ARGUMENT：jobId 必填，且必须来自真实作业信息；不要用任务 ID 代替。");
        }
        CheckJobStatusResult result = CheckJobStatusResult.of(jobService.findById(jobId));
        recordJobStatus(toolContext, result.status());
        return result.displayText();
    }

    /**
     * 将本次真实读取到的作业状态写入执行上下文的结构化槽，供结算时持久化；无槽（直调）不缓存。
     */
    @SuppressWarnings("unchecked")
    private static void recordJobStatus(ToolContext toolContext, Job.JobStatus status) {
        Map<String, Object> context = toolContext == null ? null : toolContext.getContext();
        if (context == null || status == null) {
            return;
        }
        if (context.get(PendingToolCall.JOB_STATUS) instanceof AtomicReference<?> holder) {
            ((AtomicReference<Job.JobStatus>) holder).set(status);
        }
    }

    @Tool(name = AiToolNames.READ_TOOL_RESULT, description = """
            按 toolCallId 分页读取当前 run、当前身份下存在“模型侧截断证据”的非 KB 工具原始结果。没有该证据、结果不存在或不属于当前身份时不能读取；KB 结果使用 kb_read_doc 原生分页。返回工具名、offset/maxChars、originalChars/returnedChars、nextOffset 和 content；nextOffset 非空时以其续读。读取内容是台账原文，不包含后来生成的 conditionSummary 或其他信封投影。\
            """,
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    public String readToolResult(
            @ToolParam(description = "当前 run 中已产生模型侧截断证据的工具调用 ID。") String toolCallId,
            @ToolParam(description = "字符偏移，从 0 开始；续读必须传上一页 nextOffset，且必须落在完整字素边界。", required = false) Integer offset,
            @ToolParam(description = "本页字符预算，默认 4000，范围 2..8000。", required = false) Integer maxChars,
            ToolContext toolContext) {
        if (this.runStore == null) {
            throw new IllegalStateException(
                    "AI_STATE_UNAVAILABLE：当前运行状态暂不可确认，本次未读取；待运行状态恢复后再按原 toolCallId 请求。");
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
    @Tool(name = AiToolNames.CREATE_TASK, description = """
            创建 NEW 任务，或按用户明确要求续接当前导出任务。用于导出、筛选、准备导出配置和创建 EXPORT 或 IMPORT 任务；不用于下载既有文件。
            意图映射：新增、添加、修改、编辑、调整、变更配置走 IMPORT；查看、查询、拉取、导出、拿一份配置走 EXPORT；仅询问业务概念时不创建任务。
            用户明确给出的配置引用与筛选条件必须同时进入本次 create_task：defCodes 与 conditions 均须写入且不得漏任一；目录校准只解决配置编码，不替代筛选条件，筛选条件也不替代配置项。当前用户明确给出的新配置引用、筛选值或修改要求永远优先于历史消息、旧快照、旧工具结果或旧空集，不得用旧空集或旧值省略、替换或吞掉本轮明确新值，也不得以此为由跳过本轮动作。
            配置引用决策（只决定是否调用 list_config_defs 校准）：
            - 无具体配置引用（含仅“配置”泛称）：直接调用本工具创建；不调用 list_config_defs，也不调用任何其他只读工具摸底；不因配置或可选条件未确定而追问。用户话中出现配置名称、简称、别名或其动宾表达（如“加一条税则”“导一下税码”，即使同时带有数据编码、编号、数量词或“一条/一份”），都算有具体配置引用，必须按下方名称引用规则先且仅调用一次 list_config_defs 校准，不得按无具体引用直接建空任务。
            - 准确配置编码（与目录编码逐字一致，或仅 Unicode NFKC 与大小写/全角/连字符差异）：直接调用本工具创建，但 defCodes 必须写入目录权威大写编码（如输入为小写或全角，先按 Unicode NFKC 并转为大写后写入，例如 merp_htax_ss_140 写为 MERP_HTAX_SS_140）；不强制先调用 list_config_defs。含中文名称、数字前缀与名称拼接或无法确认属于目录编码的字符串不属于准确配置编码，按名称或未知引用先调用一次 list_config_defs 核对；目录中不存在该名称时省略 defCodes 交选择卡；无论配置名称是否匹配目录，用户同时明确给出的数据编码或筛选值仍必须写入 conditions，不是只有目录未匹配时才写，不得因名称已匹配目录而省略，也不得并入 defCodes，不得把整段拼接文本当作编码直建。
            - 一个或多个名称、简称、别名或模糊描述：只做一次定向目录校准——先且仅调用一次 list_config_defs；校准后只使用目录权威编码；用户点名的多个配置全部包含并写入 defCodes，按用户点名顺序保序去重（不得留空或省略），由层级或名称前缀等集合条件选出的多个配置按目录返回顺序复制；单个引用按目录语义尽量理解并校准；NEW 确实无法识别时省略 defCodes 交创建后的选择卡。经 list_config_defs 校准的引用，每个 defCodes 元素必须逐字复制本次目录结果中的 code，不得缩写、改前缀/后缀或凭记忆重建；已匹配到目录项时必须把对应 code 写入 defCodes，不得以空数组代替或省略；无法逐字对应目录 code 的引用不得写入 defCodes，不得编造或静默保留部分错误集合。
            多个配置名称或引用同时出现时，按常见中英文及全角列表分隔符（含 +、＋、顿号、逗号、斜杠、竖线、分号、空白及“和/与/及”等）拆分，逐项识别并全部包含、按用户点名顺序保序去重（不得改成目录顺序）；混合、连续或末尾分隔符不得漏项，也不得把分隔符并入编码。
            EXPORT 中原始数据编码与配置名称同现时分别写入 conditions 和 defCodes，不得把限定词拼入 defCodes；EXPORT 中多配置公共计税单元合并为一个公共条件并取值并集。公共计税单元条件在单配置和多配置下都不写 defCode（只写条件字段、操作符和值）。未识别/不完整的配置与条件由创建后的选择卡、筛选卡兜底，不用文字追问或说明代替创建。
            默认 NEW，不以当前页任务或标题推断续接；标题缺省生成，无需追问。直接调用本工具进入现有确认卡，批准后才创建，每轮最多一次；创建只产生任务，不启动作业；配置或筛选尚未确定时不要追问。
            NEW 省略 defCodes 时交创建后的宿主选择卡；NEW EXPORT 确实无筛选时省略 conditions 或传 {}，交后续筛选卡。NEW IMPORT 不支持 conditions 或 clearDefinitions，出现任一参数即拒绝创建。结果只返回真实任务事实、下一步和有效条件摘要，不返回被丢弃的原始条件。\
            """,
            resultConverter = PlainTextToolResultConverter.class)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.DANGER)
    @ToolCategory(ToolMeta.Category.W)
    public String createTask(
            @ToolParam(description = "任务标题；省略时按 taskType 生成默认标题。标题不作为续接身份。", required = false) String title,
            @ToolParam(description = """
                    配置定义编码数组，每个配置一个元素，去重保序，只放目录权威编码。配置编码匹配按 Unicode NFKC 与大小写安全归一到目录权威编码；无法唯一匹配的引用不得编造，交选择卡。多个配置名称或引用同时出现时，按常见中英文及全角列表分隔符（含 +、＋、顿号、逗号、斜杠、竖线、分号、空白及“和/与/及”等）拆分，逐项识别并全部包含、保序去重；混合、连续或末尾分隔符不得漏项，也不得把分隔符并入编码。经目录校准的引用，每个 defCodes 元素必须逐字复制本次目录结果中的 code，不得缩写、改前缀/后缀或凭记忆重建；无法逐字对应目录 code 的引用不得写入，无法识别时省略交选择卡，不得编造或静默保留部分错误集合。准确配置编码直建不强制先做目录校准，逐字复制要求仅适用于经目录校准的引用。匹配出的点名配置必须全部包含且不得无故遗漏；NEW 确实无法识别时省略、传 null 或 [] 交选择卡。数据编码和限定词不得写入本字段，公共计税单元条件写入 conditions。
                    续接未修改时省略、传 null 或 [] 表示不修改；明确修改时传最终完整集合；明确清空使用 clearDefinitions=true。仅作宿主选择候选，不在创建时隐式落库。\
                    """, required = false) String[] defCodes,
            @ToolParam(description = """
                    EXPORT 固定筛选条件对象。NEW EXPORT 确实无筛选时省略或传 {}，由后续筛选卡处理，不要因此追问；用户已给出公共条件时不得按无筛选省略。NEW IMPORT 不支持本参数，出现即拒绝创建。
                    续接未修改时整个省略，不传 null，也不以 {} 表示不修改；明确清空全部条件才传 {}；非空修改传最终完整条件。非空条件只整体替换所点名 defCode 的条件，未点名配置保留，省略字段视为删除。
                    配置名称已匹配目录时，用户同时明确给出的数据编码或筛选值仍必须写入 conditions，不是只有目录未匹配时才写；多个配置与公共条件按现有规则处理。
                    conditions 只接受既定对象 schema 与 fields 数组结构（{"fields":[...]}）；字段值按既定规则使用原始字符串数组（仅既有允许的 EQ 单值等等价标量可由宿主归一，不改变合法输入范围），禁止额外嵌套包装、字符串化 JSON 或凭空改形，不得省略 fields。
                    用户给出的原始数据编码列表与配置名称同时出现，或用户只说“导出若干编码的配置”时，数据编码列表是公共计税单元条件，不得把编码当作配置名称的前缀或异常字符；NEW 确实无法识别配置时 defCodes 省略、传 null 或 [] 交选择卡。公共计税单元在单配置和多配置下都不写 defCode，只作用于 TAX_UNIT；多配置分别给出不同值时也合并为一个公共条件，value 取并集去重保序，非法值由预检过滤并保留审计。其他多配置专属字段必须带目标 defCode，同配置同字段不得重复。在 fields 中写 fieldCode=taxCalcCommunityCode、operator=IN，value 为逐项保留的原始输入字符串数组（编码或完整别名）；不得因配置层级、配置项未确定或值有效性待判定而省略，值的有效性由工具预检和筛选卡处理，不预删。
                    fields 仅承载固定导出筛选 schema 中的业务条件，不承载定义层级或独立范围键；公共计税单元条件的 fieldCode 可省略或传 null，由宿主按公共计税单元解析，其他字段取目标配置固定导出筛选 schema。EXACT_TEXT/SINGLE_SELECT 使用等值，FUZZY_TEXT 使用包含，MULTI_SELECT 使用多值。结果中的 conditionSummary 直接描述实际识别的有效条件；部分有效时追加未采用提示，全部无效时明确说明未识别到有效条件，不是完整结构化条件回读。\
                    """, required = false) CreateTaskFieldQueryCondition conditions,
            @ToolParam(description = "仅续接且用户明确清空全部配置时传 true；此时 defCodes 必须省略、为 null 或 []。NEW EXPORT 省略或传 false；NEW IMPORT 不支持本参数，出现（包括 null、false）即拒绝创建。续接省略/false 且 defCodes 缺失、null 或 [] 表示不修改。", required = false) Boolean clearDefinitions,
            @ToolParam(description = "仅用户明确续接当前导出任务时传当前绑定的任务号；省略表示 NEW。目标必须是同类型未完成 EXPORT。", required = false) Long continuationOfTaskId,
            @ToolParam(description = "省略或 true 表示创建后打开对应向导；仅用户明确限定创建后停止时传 false。", required = false) Boolean openWizard,
            @ToolParam(description = "EXPORT 或 IMPORT；省略按 EXPORT。IMPORT 不使用 conditions/clearDefinitions。", required = false) String taskType,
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
                        "TARGET_INVALID：任务 #" + continuationOfTaskId
                                + " 不是当前绑定的可续接任务，本次未创建或续接；核对当前任务后重新发起。");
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

    // ==================== 复核流程（动作工具：用户确认后真实分配复核人） ====================

    /**
     * 提交复核动作：模型只触发动作链且不接受任何业务参数；复核人只能由宿主复核表单选择并由用户
     * 明确提交，批准后服务端将宿主选择的复核人经 ToolContext 传入，本方法调用
     * {@link ReviewService#assignReviewer(Long, Long)} 真实分配（或既有幂等返回）；任务号只取当前
     * 权威任务上下文，真实分配成功后才返回权威结果。
     */
    @Tool(name = AiToolNames.START_REVIEW, description = """
            当用户在导入任务中明确要求“提交复核/提交审核/进入复核”时调用，实际提交复核动作；本工具不接受任何业务参数，不得从对话提取或传递审核人，复核人只能由宿主复核表单选择并由用户明确提交。任务号只取当前任务上下文，不接受任务号参数。只有宿主表单提交后真实分配成功或同提交人、同复核人、同绑定预检的既有幂等分配才返回权威结果；不创建任务、不启动作业。空候选可查看并取消但不可提交；非候选、自提名、空值、类型错误、任务锁定/取消/已发布、预检失效、在途冲突和输入快照漂移均失败关闭；携带任何业务参数预检失败关闭，不进入确认卡或分配。\
            """)
    @ToolScope("task:IMPORT")
    @ToolRisk(ToolMeta.RiskLevel.DANGER)
    @ToolCategory(ToolMeta.Category.W)
    public String startReview(ToolContext toolContext) {
        Map<String, Object> context = toolContext == null ? null : toolContext.getContext();
        ToolExecutionEnvelope envelope = ToolExecutionEnvelope.fromToolContext(context);
        TenantUser current = RequestContextUtils.currentOrNull();
        if (envelope == null || current == null || current.tenantId() != envelope.tenantId()
                || current.userId() != envelope.userId()) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Review assignment requires the authoritative current task and identity");
        }
        Long taskId = JsonValues.longValueExact(envelope.context().get("taskId"));
        if (taskId == null || taskId <= 0L) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Review assignment requires the authoritative current task");
        }
        Object rawReviewerId = context == null ? null : context.get(ReviewAssignmentForm.TOOL_CONTEXT_REVIEWER_ID);
        Long parsedReviewerId = rawReviewerId instanceof String text
                ? ReviewAssignmentForm.parseReviewerId(text) : null;
        if (parsedReviewerId == null) {
            throw new ConflictException(ErrorCodes.REVIEW_STATE_INVALID,
                    "Review assignment requires the reviewer selected in the host form");
        }
        if (this.reviewService == null) {
            throw new CodedIllegalStateException(ErrorCodes.TOOL_EXECUTION_FAILED,
                    "Review assignment service is unavailable");
        }
        Task task = this.reviewService.assignReviewer(taskId, parsedReviewerId);
        return ReviewAssignmentForm.successResultJson(task);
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
                "ILLEGAL_ARGUMENT：taskType 仅支持 EXPORT 或 IMPORT，本次未创建。");
    }

    private static String createTaskOutcomeText(TaskService.CreateOutcome outcome,
                                                boolean shouldOpenWizard, Map<String, Object> context,
                                                boolean continued) {
        Task task = outcome.task();
        if (context != null && context.get(PendingToolCall.CREATED_TASK_ID) instanceof AtomicReference<?> holder) {
            ((AtomicReference<Long>) holder).set(task.getId());
        }
        if (outcome.reused()) {
            if (continued) {
                return String.format("本次续接任务 #%d（标题：%s，当前步骤：%s）。未修改的配置与条件保持不变；"
                                + "配置候选和筛选草案由宿主选择卡、筛选卡核对后继续，尚未启动作业。",
                        task.getId(), task.getTitle(), task.getCurrentStep());
            }
            return reusedTaskOutcomeText(task, shouldOpenWizard);
        }
        if (task.getType() == Task.TaskType.IMPORT) {
            return shouldOpenWizard
                    ? String.format("已创建导入任务 #%d（标题：%s，当前步骤：%s）。尚未启动作业；"
                            + "配置与文件准备由现有导入向导和准备卡继续。"
                            + "下一步：单独调用 navigate_to(page=\"import\", taskId=%d)。",
                    task.getId(), task.getTitle(), task.getCurrentStep(), task.getId())
                    : String.format("已创建导入任务 #%d（标题：%s，当前步骤：%s）。尚未启动作业；"
                            + "本次仅创建，不自动打开导入向导或生成后续卡片。",
                    task.getId(), task.getTitle(), task.getCurrentStep());
        }
        return shouldOpenWizard
                ? String.format("已创建导出任务 #%d（标题：%s，当前步骤：%s）。尚未启动作业；"
                        + "配置候选与筛选草案仍需宿主卡确认。"
                        + "下一步：单独调用 navigate_to(page=\"export\", taskId=%d)，由宿主继续固定选择与筛选流程。",
                task.getId(), task.getTitle(), task.getCurrentStep(), task.getId())
                : String.format("已创建导出任务 #%d（标题：%s，当前步骤：%s）。尚未启动作业；"
                        + "本次仅创建，不自动打开向导、代选或生成后续卡片。",
                task.getId(), task.getTitle(), task.getCurrentStep());
    }

    private static String reusedTaskOutcomeText(Task task, boolean shouldOpenWizard) {
        if (task.getType() == Task.TaskType.IMPORT) {
            return shouldOpenWizard
                    ? String.format("该任务已创建，本次复用导入任务 #%d（标题：%s，当前步骤：%s）；尚未启动作业。"
                            + "配置与文件准备由现有导入向导和准备卡继续。"
                            + "下一步：单独调用 navigate_to(page=\"import\", taskId=%d)。",
                    task.getId(), task.getTitle(), task.getCurrentStep(), task.getId())
                    : String.format("该任务已创建，本次复用导入任务 #%d（标题：%s，当前步骤：%s）；尚未启动作业。"
                            + "本次仅创建，不自动打开导入向导或生成后续卡片。",
                    task.getId(), task.getTitle(), task.getCurrentStep());
        }
        return shouldOpenWizard
                ? String.format("该任务已创建，本次复用导出任务 #%d（标题：%s，当前步骤：%s）；尚未启动作业。"
                        + "配置候选与筛选草案仍需宿主卡确认。"
                        + "下一步：单独调用 navigate_to(page=\"export\", taskId=%d)，由宿主继续固定选择与筛选流程。",
                task.getId(), task.getTitle(), task.getCurrentStep(), task.getId())
                : String.format("该任务已创建，本次复用导出任务 #%d（标题：%s，当前步骤：%s）；尚未启动作业。"
                        + "本次仅创建，不自动打开向导、代选或生成后续卡片。",
                task.getId(), task.getTitle(), task.getCurrentStep());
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
    @Tool(name = AiToolNames.DOWNLOAD_EXPORT_FILES, description = """
            仅在用户明确要求下载当前 EXPORT 任务已有导出文件时使用；导出、筛选、创建、准备配置或查看文件清单不等于下载。1 个编码生成单文件 xlsx，2 个及以上编码打包为一个 zip，不启动新导出。
            下载对象以当前 <workspace_state> 中的任务号（context.taskId）为准；用户说“这个/当前/本任务”时不得改用历史消息、工具结果或任务列表中较新的任务号。用户明确指定其他 EXPORT 任务时，先调用 navigate_to(page="export", taskId=目标任务) 打开并刷新当前工作区后再调用本工具。
            可用性以当前导出文件清单和预检回执为准；FAILED 任务已生成的部分文件可能可下载，任务/作业状态本身不构成文件事实或下载授权。当前有导出作业运行时，预检会拒绝本次调用并说明原因。浏览器只确认是否发起，落盘结局未确认时不得宣称已保存。\
            """)
    @ToolScope(AiToolNames.SCOPE_EXPORT_EXECUTION)
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.F)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String downloadExportFiles(
            @ToolParam(description = "任务 ID 十进制字符串。调用前核对当前 <workspace_state> 中的任务号（context.taskId）：用户说“这个/当前/本任务”时，taskId 必须等于该任务号，即使历史消息、工具结果或任务列表中出现了更新的任务号也不得改用或优先选用历史较新任务。用户明确指定其他 EXPORT 任务号时，必须先调用 navigate_to(page=\"export\", taskId=目标任务)，导航成功并刷新当前工作区后再调用本工具下载。") String taskId,
            @ToolParam(description = "要下载的配置定义编码数组，必填非空；每个编码必须在当前可下载文件清单中。") String[] defCodes) {
        return FRONTEND_STUB;
    }

    // ==================== 前端指令：工作区动作（S4.4d 向导驱动；S4.4e 条件契约对齐） ====================

    /**
     * 页面导航。披露范围为 {@code *}：它是任意页面进入向导的唯一入口动作，
     * 目标页面的合法性由前端动作表白名单（{@code allowPages}）兜底校验。
     */
    @Tool(name = AiToolNames.NAVIGATE_TO, description = """
            打开目标页面或任务向导。仅在用户明确要求或创建/恢复流程必需时使用；只要求打开时直接收尾。page 支持 tasks/export/import/definitions/data/settings_ai；settings_ai 与不携带 taskId 的 import 都是纯页面导航。export/import 携带 taskId 时打开已有任务，create_task 返回任务号后也使用此工具。
            带 taskId 时以服务端任务类型决定实际向导；请求页与类型不一致时按类型纠正并在回执说明，其他纯页面忽略 taskId。导航成功只要求路由受理及必要的任务身份绑定，不要求任务详情加载完成。同一目标已在当前页时不重复导航。\
            """)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.U)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String navigateTo(
            @ToolParam(description = "目标页面：tasks/export/import/definitions/data/settings_ai。") String page,
            @ToolParam(description = "打开已有 EXPORT/IMPORT 任务向导时传真实任务号；纯页面目标忽略。", required = false) Long taskId) {
        return FRONTEND_STUB;
    }

    /**
     * create_task 的导出创建条件；只暴露执行器支持的 fields 契约。
     */
    public record CreateTaskFieldQueryCondition(
            @JsonProperty("fields") @ToolParam(description = "固定导出筛选条件数组（多条之间 AND）。公共计税单元使用 fieldCode=taxCalcCommunityCode、operator=IN，value 为原始输入字符串数组（编码或完整别名）；也接受 EQ+单个字符串并由宿主归一为 IN 数组。公共计税单元在单配置和多配置下都不写 defCode，只共享到 TAX_UNIT 配置；多配置分别给出不同值时也合并为一个公共条件并取值并集，去重保序。其他单配置条件可省略 defCode，其他多配置专属字段必须带目标 defCode，同配置同字段不得重复。仅承载固定导出筛选 schema 的业务条件，不承载定义层级或独立范围键。", required = false) List<FieldCondition> fields) {
    }

    /**
     * 单字段条件。
     */
    public record FieldCondition(
            @JsonProperty("defCode") @ToolParam(description = "该条件所属的配置定义编码；仅多配置专属条件必填。不得把层级名或公共计税单元数据编码写入此字段。", required = false) String defCode,
            @JsonProperty("fieldCode") @ToolParam(description = "筛选字段编码。公共计税单元数据条件使用 taxCalcCommunityCode，可省略或传 null 由宿主按公共计税单元解析；裸公共计税单元编码、完整英文名或完整中文别名放在 value，不放入 defCode。COUNTRY/TAX_UNIT/GLOBAL 是定义层级，不是 fieldCode。其他字段取目标配置固定导出筛选 schema 中的字段。") String fieldCode,
            @JsonProperty("operator") @ToolParam(description = "必填操作符，仅限 EQ/NE/CONTAINS/LIKE/STARTS_WITH/IN/EMPTY/NOT_EMPTY/GT/GTE/LT/LTE。公共计税单元标准使用 IN；EQ 单值由宿主归一为 IN 数组。") String operator,
            @JsonProperty("value") @ToolParam(description = "条件值，可为文本或数字；IN 传字符串数组，EMPTY/NOT_EMPTY 省略。原始输入必须交预检，不编造、不预删。明确列表句法按常见中英文列表分隔符及其全角形式拆分，逐项保留原始字符串；显式字段赋值默认为单个原始值，只有用户明确表达列表时才拆分；单值中的非枚举符号（如 # 等不属于列表分隔符集合的符号）不得拆分，也不得解释为范围或多项，作为 IN 条件值时仍必须原样保留为数组中的单个字符串元素。创建阶段目录别名可由预检归一为权威编码，非法值由预检和筛选卡处理并保留审计，不把原始输入、规范值与审计值混为一谈。仅在用户未提供可保留值时省略该条件并交筛选卡；不因配置项、字段或值有效性未确定而省略，不把原值转移到 defCode 或其他字段。", required = false) Object value) {
    }

    // ==================== 生成式表单（DC-15：限定形态生成式 UI 的后端工具） ====================

    /**
     * 配置项选择表单：固定 {@code purpose=SELECT_DEFINITIONS}，恰好一个
     * {@code defCodes/multi_select/required=true} 字段，选项为当次完整配置目录。
     * 提交 defCodes 非空去重集合与全量定义展示快照；表单提交不推进步骤，取消形成真实终态。
     */
    @Tool(name = AiToolNames.GENERATIVE_FORM, description = """
            在对话内打开固定配置项选择表单并等待用户选择。仅当选择已初始化，且 EXPORT 位于 export/SELECT_DEFS 或 IMPORT 位于 import/UPLOAD，同时用户本轮明确新增、删除或改选时使用；首次/未初始化选择由宿主选择卡负责。
            先读取 get_workspace_state 的已保存集合与初始化状态；若工作区已有同步后的页面 selectedDefs（含未提交编辑和显式空集），以其为当前编辑值，否则使用已保存集合。按 REPLACE/ADD 并集去重/REMOVE 差集计算最终非空 defaultValue，不增加 operation 字段；REMOVE 为空时不开卡、不保存。
            不用于已知配置复述、二次确认、导出筛选或取消后的自动重问。提交只确认用户选择，不推进向导。\
            """)
    @ToolScope("*")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.H)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String generativeForm(
            @ToolParam(description = "固定选择表单对象：purpose=SELECT_DEFINITIONS；fields 恰好一个 defCodes 字段，type=multi_select、required=true；options 是当次完整配置目录，defaultValue 是其非重复子集。顶层只允许 form。") FormSpec form) {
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
            @ToolParam(description = "固定 SELECT_DEFINITIONS。") String purpose,
            @ToolParam(description = "可选表单标题，最多 100 字符。", required = false) String title,
            @ToolParam(description = "恰好一个配置选择字段。") List<FormField> fields) {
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
            @ToolParam(description = "固定 defCodes。") String key,
            @ToolParam(description = "字段标签，最多 100 字符。") String label,
            @ToolParam(description = "固定 multi_select。") String type,
            @ToolParam(description = "固定 true。") Boolean required,
            @ToolParam(description = "Schema 与宿主表单允许省略或空数组以承载显式空集；模型主动调用本工具做增量改选时，必须显式提供非空、去重且属于 options 的子集；REMOVE 为空时不调用。", required = false) List<String> defaultValue,
            @ToolParam(description = "当次完整配置目录，value 为定义编码，label 为定义名称；不得缺项或多项。") List<FormOption> options) {
    }

    /**
     * 选项 —— 统一为 {@code {"value":"…","label":"…"}} 对象（不接受裸字符串）。
     *
     * @param value 选项值（配置定义编码，≤100 字符）
     * @param label 选项展示文本（可选，≤100 字符，缺省用 value）
     */
    public record FormOption(
            @ToolParam(description = "配置定义编码，最多 100 字符。") String value,
            @ToolParam(description = "可选展示文本，最多 100 字符；省略时使用 value。", required = false) String label) {
    }

    // ==================== AI Excel 工具（仅 excel-editor 页面披露与执行） ====================

    /**
     * 共享 Range：0 基数据行列坐标，不含表头。
     */
    public record ExcelRange(
            @JsonProperty("row") @ToolParam(description = "起始行，0 基数据行索引，不包含表头。") Integer row,
            @JsonProperty("col") @ToolParam(description = "起始列，0 基数据列索引。") Integer col,
            @JsonProperty("rowCount") @ToolParam(description = "区域行数，必须为正整数；row + rowCount 不得超出目标数据范围。") Integer rowCount,
            @JsonProperty("colCount") @ToolParam(description = "区域列数，必须为正整数；col + colCount 不得超出目标数据范围。") Integer colCount) {
    }

    /**
     * 独立真实工作表坐标：0 基、包含表头行；与不含表头的 {@link ExcelRange} 完全分离。
     */
    public record ExcelWorksheetRange(
            @JsonProperty("row") @ToolParam(description = "起始真实行号，0 基，包含表头行（工作表第 1 行对应 0）。") Integer row,
            @JsonProperty("col") @ToolParam(description = "起始真实列号，0 基。") Integer col,
            @JsonProperty("rowCount") @ToolParam(description = "区域行数，必须为正整数；row + rowCount 不得超出工作表真实行数。") Integer rowCount,
            @JsonProperty("colCount") @ToolParam(description = "区域列数，必须为正整数；col + colCount 不得超出工作表真实列数。") Integer colCount) {
    }

    /**
     * excel_edit 的单项编辑操作；按 action 使用对应字段，真实工作表 0 基坐标。
     */
    public record ExcelEditOperation(
            @JsonProperty("action") @ToolParam(description = "必填操作：SET_VALUES、CLEAR_VALUES、INSERT_ROWS、DELETE_ROWS、PAD、UPPER、LOWER、FILL_DOWN 或 COPY_RANGE。") String action,
            @JsonProperty("range") @ToolParam(description = "目标真实工作表范围（ExcelWorksheetRange，0 基含表头）；SET_VALUES/CLEAR_VALUES/PAD/UPPER/LOWER/FILL_DOWN 使用。", required = false) ExcelWorksheetRange range,
            @JsonProperty("sourceRange") @ToolParam(description = "COPY_RANGE 源范围；与 targetRange 行数列数一致。", required = false) ExcelWorksheetRange sourceRange,
            @JsonProperty("targetRange") @ToolParam(description = "COPY_RANGE 目标范围；与 sourceRange 行数列数一致。", required = false) ExcelWorksheetRange targetRange,
            @JsonProperty("values") @ToolParam(description = "SET_VALUES 的字符串二维数组，形状必须与 range 一致；禁止公式值（以 = 开头）。", required = false) List<List<String>> values,
            @JsonProperty("row") @ToolParam(description = "INSERT_ROWS 指定真实插入行（在该行前插入；省略时追加到数据末行）；DELETE_ROWS 必填起始数据行。", required = false) Integer row,
            @JsonProperty("count") @ToolParam(description = "INSERT_ROWS/DELETE_ROWS 行数，默认 1，范围 1..5000。", required = false) Integer count,
            @JsonProperty("mode") @ToolParam(description = "PAD 使用 ADD/REMOVE；FILL_DOWN 使用 COPY_VALUE/NUMBER_SEQUENCE。", required = false) String mode,
            @JsonProperty("prefix") @ToolParam(description = "PAD 可选前缀；省略/null/空串表示无前缀；最多 10000 UTF-16 code unit。", required = false) String prefix,
            @JsonProperty("suffix") @ToolParam(description = "PAD 可选后缀；省略/null/空串表示无后缀；最多 10000 UTF-16 code unit。", required = false) String suffix,
            @JsonProperty("start") @ToolParam(description = "FILL_DOWN NUMBER_SEQUENCE 的种子数值；同列种子必须等于该值。", required = false) Double start,
            @JsonProperty("step") @ToolParam(description = "FILL_DOWN NUMBER_SEQUENCE 的固定步长（有限数值）。", required = false) Double step) {
    }

    @Tool(name = AiToolNames.EXCEL_NAVIGATE, description = """
            仅在 excel-editor 页面切换当前任务条目内的 Excel 工作簿、工作表或选区。workbookId 必须取自页面上下文当前 workbookId 或任务条目 workbookId/defCode/name 列表，格式为 <taskId>:<defCode>；只允许切换到列表中的目标，不得读取或修改未挂载 Workbook。切换后 find/replace/history 绑定新的活动 Workbook，旧实例执行器、查询快照和恢复资格失效。导航不修改单元格、不进入数据撤销栈；成功返回新的 workbookId、workbookInstanceId、loadGeneration 和 activeSheet。\
            """)
    @ToolScope("page:excel-editor")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.U)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String excelNavigate(
            @ToolParam(description = "目标 Workbook ID，必填；必须原样取自页面上下文当前 workbookId 或任务条目列表，格式为 <taskId>:<defCode>，不得自行编造。") String workbookId,
            @ToolParam(description = "可选目标工作表名称；与 sheetIndex 同时提供时，二者必须指向同一工作表。", required = false) String sheetName,
            @ToolParam(description = "可选目标工作表索引，0 基；与 sheetName 同时提供时，二者必须指向同一工作表。", required = false) Integer sheetIndex,
            @ToolParam(description = "可选目标选区；使用 0 基数据行列坐标且不包含表头，rowCount/colCount 必须为正整数，范围不得越界。Excel 含表头的 A1:D2（第 1 行表头 + 第 2 行一行数据）对应 {row:0,rowCount:1,col:0,colCount:4}；rowCount=2 表示两行数据，不包含表头。", required = false) ExcelRange range) {
        return FRONTEND_STUB;
    }

    @Tool(name = AiToolNames.EXCEL_STATE, description = """
            仅在 excel-editor 页面读取当前活动 Workbook 与注册数据 sheet 的可信结构、表头列映射、合并区域和少量样本。workbookId 必须等于页面上下文当前活动 workbookId；sheetName 与 sheetIndex 可选且必须同时提供、共同匹配当前活动注册数据 sheet，省略时使用当前活动注册数据 sheet。只返回 registered=true 的可见数据 sheet；隐藏、下划线辅助表与评估水印表的名称和元数据均不返回。表头深度只认模板/注册 sheet 的可信元数据，缺失、冲突或合并跨越数据区时返回 UNRESOLVED，不猜列名；合并区域仅使用当前已挂载 SpreadJS 的有界 getSpans，文本取左上锚点并向下继承。可选样本使用包含表头的真实 0 基坐标（ExcelWorksheetRange）、target=VALUE/TEXT/FORMULA 只读，maxRows 默认 10、最大 20，0 返回空样本；sheets/columns/mergedRegions/range 列数/总单元格/单格文本/输出大小均有固定上限，超限返回 rejected 或显式 truncated=true，文本按 grapheme 安全截断且不截断序列化 JSON。\
            """)
    @ToolScope("page:excel-editor")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String excelState(
            @ToolParam(description = "目标 Workbook ID，必填；必须等于页面上下文当前活动 workbookId，格式为 <taskId>:<defCode>，不得访问其他 Workbook。") String workbookId,
            @ToolParam(description = "可选目标工作表名称；必须与 sheetIndex 同时提供且共同匹配当前活动注册数据 sheet，二者均省略时使用当前活动注册数据 sheet。", required = false) String sheetName,
            @ToolParam(description = "可选目标工作表索引，0 基；必须与 sheetName 同时提供且共同匹配当前活动注册数据 sheet，二者均省略时使用当前活动注册数据 sheet。", required = false) Integer sheetIndex,
            @ToolParam(description = "可选样本范围；使用包含表头的真实 0 基工作表坐标（ExcelWorksheetRange），row/col 为真实行名列号、rowCount/colCount 必须为正整数且不得越界；不是不含表头的数据坐标 ExcelRange，仅用于只读样本。", required = false) ExcelWorksheetRange range,
            @ToolParam(description = "可选样本读取目标：VALUE、TEXT 或 FORMULA；默认 VALUE。FORMULA 仅用于只读样本，不表示允许写入公式。", required = false) String target,
            @ToolParam(description = "可选样本最大行数，默认 10，范围 0..20；0 返回空样本，超过 20 拒绝。", required = false) Integer maxRows) {
        return FRONTEND_STUB;
    }

    @Tool(name = AiToolNames.EXCEL_EDIT, description = """
            仅在 excel-editor 页面按真实工作表 0 基坐标（含表头）顺序编辑当前活动 Workbook 注册数据 sheet 的普通数据。workbookId 必须等于页面上下文当前活动 workbookId；sheetName 与 sheetIndex 可选且必须同时提供、共同匹配当前活动注册数据 sheet。operations 最多 50 个，先在内存影子状态顺序预检，再按同序执行；支持 SET_VALUES/CLEAR_VALUES/INSERT_ROWS/DELETE_ROWS/PAD/UPPER/LOWER/FILL_DOWN/COPY_RANGE，不支持公式、样式、插删列、合并拆分、排序筛选或数字格式。任一越界、超限、公式单元格或合并区域相交整组 rejected；整组真实落笔后未完整成功返回 partially_applied，完整写入并回读核对才返回 succeeded；本工具使用 AI 对话内确认卡，用户拒绝或批准后才在已挂载的 Excel 页执行。\
            """)
    @ToolScope("page:excel-editor")
    @ToolRisk(ToolMeta.RiskLevel.DANGER)
    @ToolCategory(ToolMeta.Category.W)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String excelEdit(
            @ToolParam(description = "目标 Workbook ID，必填；必须等于页面上下文当前活动 workbookId，格式为 <taskId>:<defCode>，不得访问其他 Workbook。") String workbookId,
            @ToolParam(description = "可选目标工作表名称；必须与 sheetIndex 同时提供且共同匹配当前活动注册数据 sheet，二者均省略时使用当前活动注册数据 sheet。", required = false) String sheetName,
            @ToolParam(description = "可选目标工作表索引，0 基；必须与 sheetName 同时提供且共同匹配当前活动注册数据 sheet，二者均省略时使用当前活动注册数据 sheet。", required = false) Integer sheetIndex,
            @ToolParam(description = "必填编辑操作数组，最多 50 个；按顺序执行，单项字段取决于 action 且坐标均为真实工作表 0 基（含表头）。") List<ExcelEditOperation> operations) {
        return FRONTEND_STUB;
    }

    @Tool(name = AiToolNames.EXCEL_HISTORY, description = """
            仅在 excel-editor 页面撤销或恢复当前活动 Workbook 中已确认的 AI 编辑计划。steps 是 AI 编辑计划数，不是单元格修改数；UNDO 按计划逆序、REDO 按计划正序，默认 1 步。本工具使用 AI 对话内确认卡，用户拒绝或批准，批准后才在已挂载的 Excel 页执行。每个计划必须具有本地 before/after、前后内容版本和逆操作；UNDO 仅当前值匹配 after 时恢复 before，REDO 仅当前值匹配 before 时恢复 after。执行前核对步骤数、计划身份和版本链；纯 replace/edit 计划先整组核对当前值，混合计划按顺序逐计划核对当前值与逆操作，任一计划核对或写入失败时已完成的计划保持不变并返回 partially_applied；步数不足、后续发生其他编辑、Workbook/实例/版本失效均不得强行执行，不得使用全局 undoManager 代替计划级恢复。\
            """)
    @ToolScope("page:excel-editor")
    @ToolRisk(ToolMeta.RiskLevel.DANGER)
    @ToolCategory(ToolMeta.Category.U)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String excelHistory(
            @ToolParam(description = "必填操作：UNDO 表示撤销已确认的 AI 编辑计划，REDO 表示恢复已撤销的 AI 编辑计划。") String action,
            @ToolParam(description = "可选正整数，默认 1；每一项对应一个已确认的 AI 编辑计划，不按单元格计数；可用计划不足时整组拒绝。", required = false) Integer steps) {
        return FRONTEND_STUB;
    }

    @Tool(name = AiToolNames.EXCEL_FIND, description = """
            仅在 excel-editor 页面的当前挂载 Workbook 内查找。workbookId 必须等于页面上下文当前 workbookId；可限定同一 Workbook 的工作表或 Range，不得跨 Workbook 查找。匹配文本、坐标、数量、0 匹配和分页结果只在本地展示；成功结果仅包含 completed 和 localQueryId，失败仅返回 rejected 或 stale，不向模型返回任何内容依赖布尔答案。\
            """)
    @ToolScope("page:excel-editor")
    @ToolRisk(ToolMeta.RiskLevel.READ)
    @ToolCategory(ToolMeta.Category.R)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String excelFind(
            @ToolParam(description = "目标 Workbook ID，必填；必须等于页面上下文当前活动 workbookId，格式为 <taskId>:<defCode>，不得访问其他 Workbook。") String workbookId,
            @ToolParam(description = "可选工作表名称；限定工作表时必须与 sheetIndex 同时提供且共同匹配，二者均省略时查找整个当前 Workbook。", required = false) String sheetName,
            @ToolParam(description = "可选工作表索引，0 基；限定工作表时必须与 sheetName 同时提供且共同匹配，二者均省略时查找整个当前 Workbook。", required = false) Integer sheetIndex,
            @ToolParam(description = "可选查找范围；使用 0 基数据行列坐标且不包含表头，rowCount/colCount 必须为正整数，范围不得越界。", required = false) ExcelRange range,
            @ToolParam(description = "必填非空查找字符串；按 searchTarget 在值、显示文本或公式中查找，仅用于本地搜索，不作为匹配结果回传。") String searchString,
            @ToolParam(description = "可选，是否区分大小写；默认 false。", required = false) Boolean matchCase,
            @ToolParam(description = "可选，是否要求整个单元格匹配；默认 false。", required = false) Boolean wholeCell,
            @ToolParam(description = "可选，是否使用 Spread.Sheets 通配符规则；默认 false，不开放正则表达式。", required = false) Boolean useWildcard,
            @ToolParam(description = "可选搜索目标：VALUE、TEXT 或 FORMULA；默认 VALUE。FORMULA 仅用于本地查找，不表示允许写入公式。", required = false) String searchTarget,
            @ToolParam(description = "可选搜索顺序：ROW 按行、COLUMN 按列；默认 ROW。", required = false) String searchOrder) {
        return FRONTEND_STUB;
    }

    @Tool(name = AiToolNames.EXCEL_REPLACE, description = """
            使用与 excel_find 完全相同的查找条件并额外提供 replacement。本工具使用 AI 对话内确认卡，用户拒绝或批准，批准后才进入已挂载的 Excel 页执行；不要求先调用 excel_find，不接受 localQueryId、匹配坐标或 expectedContentVersion。仅允许替换当前活动注册数据 sheet 中既有非空记录的值，且替换后每条记录仍须非空；不得写公式、样式、行列结构、其他 sheet 或其他 Workbook。匹配数量、坐标和替换前后文本仅用于本地结果展示；快照、实例或版本变化返回 stale，已有部分真实落笔时返回 partially_applied，不得宣称全部成功。\
            """)
    @ToolScope("page:excel-editor")
    @ToolRisk(ToolMeta.RiskLevel.DANGER)
    @ToolCategory(ToolMeta.Category.W)
    @ToolChannel(ToolMeta.Channel.FRONTEND)
    public String excelReplace(
            @ToolParam(description = "目标 Workbook ID，必填；必须等于页面上下文当前活动 workbookId，格式为 <taskId>:<defCode>，不得访问其他 Workbook。") String workbookId,
            @ToolParam(description = "可选目标工作表名称；必须与 sheetIndex 同时提供且共同对应当前活动注册数据 sheet，二者均省略时仅使用当前活动注册数据 sheet。", required = false) String sheetName,
            @ToolParam(description = "可选目标工作表索引，0 基；必须与 sheetName 同时提供且共同对应当前活动注册数据 sheet，二者均省略时仅使用当前活动注册数据 sheet。", required = false) Integer sheetIndex,
            @ToolParam(description = "可选替换范围；使用 0 基数据行列坐标且不包含表头，rowCount/colCount 必须为正整数，范围必须位于当前活动注册数据 sheet 内。", required = false) ExcelRange range,
            @ToolParam(description = "必填非空查找字符串；按 searchTarget 在值、显示文本或公式中查找，仅用于本地搜索，不作为匹配结果回传。") String searchString,
            @ToolParam(description = "可选，是否区分大小写；默认 false。", required = false) Boolean matchCase,
            @ToolParam(description = "可选，是否要求整个单元格匹配；默认 false。", required = false) Boolean wholeCell,
            @ToolParam(description = "可选，是否使用 Spread.Sheets 通配符规则；默认 false，不开放正则表达式。", required = false) Boolean useWildcard,
            @ToolParam(description = "可选搜索目标：VALUE、TEXT 或 FORMULA；默认 VALUE。FORMULA 仅用于本地查找，不表示允许写入公式。", required = false) String searchTarget,
            @ToolParam(description = "可选搜索顺序：ROW 按行、COLUMN 按列；默认 ROW。", required = false) String searchOrder,
            @ToolParam(description = "必填替换文本，允许空字符串以删除匹配内容；不得使任何受影响记录变为全空。") String replacement) {
        return FRONTEND_STUB;
    }

}
