package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.run.ReplyLanguage;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.slot.ConditionAssessment;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.WizardActionGuard;
import com.example.configmgr.common.BlankText;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.GraphemeText;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.data.service.ConditionOperators;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 确认门的<b>只读预检</b>（F5 预检前移：先把"能不能做"问清楚，再问"要不要做"）。
 *
 * <h2>为什么要有它</h2>
 * 确认卡此前只带 {@code args}，审批人不知道这个任务当前是否可执行；业务守卫全在批准<b>之后</b>的
 * {@link JobService#createAndStart} 里才跑（{@code TASK_FINALIZED} / {@code JOB_ALREADY_RUNNING} /
 * {@code PRECHECK_NOT_PASSED} / {@code PRECHECK_STALE}）。于是"已批准 + 执行失败"在审计上自相矛盾，
 * 用户也是在批准之后才发现做不了。本类把同一批守卫<b>提前</b>到挂起之前跑一遍：
 *
 * <ul>
 * <li><b>判据只借不抄</b>：四项检查全部复用 {@link JobService} 的只读守卫口径
 * （{@code finalizedConflict} / {@code inFlightConflict} / {@code precheckConflict}），
 * 与执行路径是同一份代码 —— 预检不会因为守卫改写而静默漂移；</li>
 * <li><b>只读</b>：不建作业、不写库、不改任务状态；唯一的"重活"是 IMPORT 的指纹比对（读文件算 sha256），
 * 那也是执行路径同样要做的事；</li>
 * <li><b>不替代执行前校验</b>：预检通过 ≠ 执行一定成功。批准到执行之间资源仍可变（文件被替换、
 * 别人先发了作业），{@code createAndStart} 里的守卫照旧复核 —— 预检只是让审批人"批准时看到的那一版"
 * 有据可查（{@code reportHash} 随批准绑定进台账）。</li>
 * </ul>
 *
 * <h2>协议口径（本批收口）</h2>
 * <ul>
 * <li><b>code + args 是协议面</b>：每个检查项带稳定机器码（{@link CheckCode}，如 {@code TASK_EXISTS}）
 * 与结构化参数（{@code args.taskId} 等）。前端/模型按码与参数分支，不解析中文长句；</li>
 * <li><b>展示文案不直接作为协议</b>：{@code name}/{@code detail}/{@code impact}/{@code conditionSummary}/
 * {@link PreflightReport#failureMessage()} 都按本轮 {@link ReplyLanguage} 渲染（既有语言体系，
 * 不新增翻译框架）；写错语言不会改变检查判定；</li>
 * <li><b>指纹不直接吃展示文案</b>：{@code reportHash} 由 toolName + target + 检查码/参数 +
 * 影响面/条件事实 + publishMode 决定。{@code name}/{@code detail} 不直接参与，既有 {@code checks.args}
 * 则按协议原样参与，不能为文案治理改值。批准发生在请求线程、执行前复核可能发生在另一线程（locale 不同），
 * 若把新版人读摘要额外纳入指纹，一次英文请求就会在复核时被判 {@code PRECHECK_STALE}。</li>
 * </ul>
 *
 * <h2>覆盖范围</h2>
 * 只认五个进确认门的工具（{@link AiToolNames.ConfirmTool} 的四个 {@code start_*} + {@code create_task}）。
 * 判定靠<b>工具名</b>而不是风险等级：测试/未来新增的 DANGER 工具不该被这里"顺手"改写行为
 * （{@link #supports(String)} 为 false 即完全跳过）。
 */
@Slf4j
@Component
public class ToolPreflightService {

    public static final String TOOL_EXPORT = AiToolNames.START_EXPORT;

    public static final String TOOL_PRECHECK = AiToolNames.START_PRECHECK;

    public static final String TOOL_IMPORT = AiToolNames.START_IMPORT;

    public static final String TOOL_PUBLISH = AiToolNames.START_PUBLISH;

    /**
     * 创建任务（AR-03：创建也进确认门，但判据与四个 {@code start_*} 不同）。
     */
    public static final String TOOL_CREATE_TASK = AiToolNames.CREATE_TASK;

    /**
     * 每个检查项的稳定机器码 + 双语名称（<b>唯一注册定义</b>）。
     *
     * <p>码是协议面：{@code checks[].code} 与 {@code args} 一起构成"可分支的结论"；
     * 名称只是人读渲染，随 {@link ReplyLanguage} 变，不参与指纹。
     */
    public enum CheckCode {
        TASK_EXISTS("任务存在", "Task exists"),
        TYPE_MATCH("任务类型匹配", "Task type matches"),
        NO_JOB_IN_FLIGHT("没有正在执行的作业", "No running job"),
        FRESH_PRECHECK("预检结果有效", "Precheck result is current"),
        HAS_ITEMS("配置项齐备", "Configuration items selected"),
        HAS_UPLOAD("上传文件齐备", "Upload present"),
        TARGET_CONSISTENT("目标任务一致", "Target task matches"),
        STEP_READY("步骤就绪", "Step ready"),
        CONDITIONS_DECIDED("筛选条件已确认", "Filter conditions confirmed"),
        CREATE_TYPE("任务类型可用", "Task type valid"),
        CREATE_DEF_CODES("配置项可用", "Configuration items valid"),
        CREATE_CONDITIONS("筛选条件可用", "Filter conditions valid");

        private final String zh;

        private final String en;

        CheckCode(String zh, String en) {
            this.zh = zh;
            this.en = en;
        }

        /**
         * 稳定机器码（= 枚举名）。
         */
        public String code() {
            return name();
        }

        /**
         * 人读名称（按本轮语言渲染）。
         */
        public String label(boolean english) {
            return english ? this.en : this.zh;
        }
    }

    /**
     * 检查项名称常量（<b>既有调用点兼容别名</b>，值由 {@link CheckCode} 渲染，不再抄一份字面量）。
     * 协议面用 {@link CheckCode#code()}；人读面随 {@link ReplyLanguage} 变。
     */
    public static final String CHECK_TASK_EXISTS = CheckCode.TASK_EXISTS.label(false);

    public static final String CHECK_TYPE_MATCH = CheckCode.TYPE_MATCH.label(false);

    public static final String CHECK_NO_JOB_IN_FLIGHT = CheckCode.NO_JOB_IN_FLIGHT.label(false);

    public static final String CHECK_FRESH_PRECHECK = CheckCode.FRESH_PRECHECK.label(false);

    /**
     * 任务有可执行的配置项（导出/导入都为必需；空任务会在 runner 里跑成 0 条目失败）。
     */
    public static final String CHECK_HAS_ITEMS = CheckCode.HAS_ITEMS.label(false);

    /**
     * 导入类任务有上传文件（预检查/导入/发布的前置；缺文件会在作业里直接失败）。
     */
    public static final String CHECK_HAS_UPLOAD = CheckCode.HAS_UPLOAD.label(false);

    /**
     * 目标任务与当前工作区绑定的任务一致（把执行前的 ToolTargetResolver 判据前移一份）。
     */
    public static final String CHECK_TARGET_CONSISTENT = CheckCode.TARGET_CONSISTENT.label(false);

    /**
     * 导出必须先走到 EXPORT 步（直接 start_export 不得绕过 confirm_step 链）。
     */
    public static final String CHECK_STEP_READY = CheckCode.STEP_READY.label(false);

    /**
     * 每个配置项的条件都已有答案（已设置或明确不设）；未决定/无法解析不得按全量发起。
     */
    public static final String CHECK_CONDITIONS_DECIDED = CheckCode.CONDITIONS_DECIDED.label(false);

    /**
     * {@code create_task} 的类型判据。
     */
    public static final String CHECK_CREATE_TYPE = CheckCode.CREATE_TYPE.label(false);

    /**
     * {@code create_task} 的配置项候选判据（编码必须全部存在）。
     */
    public static final String CHECK_CREATE_DEF_CODES = CheckCode.CREATE_DEF_CODES.label(false);

    /**
     * 未进确认门 / 未执行的显式前缀（与"已批准·未执行"必须可区分）。
     */
    public static final String NOT_APPROVED_NOT_EXECUTED = "未批准·未执行";

    /**
     * 已批准但执行前复核失败的前缀（目标不一致/资源被占等）。
     */
    public static final String APPROVED_NOT_EXECUTED = "已批准·未执行";

    /**
     * 旧调用点的默认条件摘要。
     */
    public static final String CONDITION_ALL = "全部数据（无条件）";

    /**
     * 无有效影响信息时的安全空文案。
     */
    public static final String IMPACT_UNKNOWN = "";

    private static final String IMPORT_FILE_TYPE = "UPLOAD";

    private static final String EXPORT_FILE_TYPE = "EXPORT";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final ObjectMapper CANONICAL_JSON = JSON.copy()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final JobService jobService;

    private final TaskFileRepository taskFileRepository;

    private final ConfigStagingRowRepository stagingRowRepository;

    @Autowired(required = false)
    private ConfigDataRowRepository dataRowRepository;

    private ExportFilterSchemaService exportFilterSchemaService;

    private ExportFilterOptionService exportFilterOptionService;

    private ExportFilterDraftStore exportFilterDraftStore;

    @Autowired(required = false)
    public void setExportFilterSchemaService(ExportFilterSchemaService schemaService) {
        this.exportFilterSchemaService = schemaService;
    }

    @Autowired(required = false)
    public void setExportFilterOptionService(ExportFilterOptionService optionService) {
        this.exportFilterOptionService = optionService;
    }

    @Autowired(required = false)
    public void setExportFilterDraftStore(ExportFilterDraftStore draftStore) {
        this.exportFilterDraftStore = draftStore;
    }

    /**
     * 配置定义只读校验（{@code create_task(defCodes=…)} 的候选必须逐个存在才允许创建）。
     */
    private final DefinitionService definitionService;

    @Autowired
    public ToolPreflightService(JobService jobService, TaskFileRepository taskFileRepository,
                                ConfigStagingRowRepository stagingRowRepository, DefinitionService definitionService) {
        this.jobService = jobService;
        this.taskFileRepository = taskFileRepository;
        this.stagingRowRepository = stagingRowRepository;
        this.definitionService = definitionService;
    }

    /**
     * 兼容构造器（既有直调用例只构造三个协作者）：<b>不带定义校验器</b>。
     *
     * <p>带 {@code defCodes} 的预检在该构造器下会 fail-closed（"校验不可用 ⇒ 不得创建"），
     * 生产装配永远走四参构造器 —— 于是"少了校验器"不会静默变成"跳过校验"。
     */
    public ToolPreflightService(JobService jobService, TaskFileRepository taskFileRepository,
                                ConfigStagingRowRepository stagingRowRepository) {
        this(jobService, taskFileRepository, stagingRowRepository, null);
    }

    /**
     * 该工具是否走预检（{@link AiToolNames.ConfirmTool} 的四个作业工具 + {@code create_task}）。
     */
    public static boolean isSupported(String toolName) {
        if (AiToolNames.ConfirmTool.of(toolName).isPresent()) {
            return true;
        }
        return TOOL_CREATE_TASK.equals(toolName);
    }

    public static boolean supports(String toolName) {
        return isSupported(toolName);
    }

    public String prepareExport(String sessionId, String runId, String argumentsJson) {
        if (this.exportFilterSchemaService == null || this.exportFilterDraftStore == null) {
            throw new IllegalStateException("Export filter form is not configured");
        }
        Long taskId = taskIdOf(argumentsJson);
        Task task = this.jobService.findTask(taskId)
                .orElseThrow(() -> new IllegalArgumentException("Export task does not exist"));
        ExportFilterDraftStore.Draft current = this.exportFilterDraftStore.read(sessionId, runId);
        List<ExportJobInput.Item> items = exportItems(task, current);
        ExportFilterDraftStore.Draft draft = this.exportFilterDraftStore.write(sessionId, runId, items);
        try {
            ObjectNode arguments = (ObjectNode) JSON.readTree(argumentsJson);
            arguments.set("items", JSON.valueToTree(draft.items()));
            arguments.set("currentValues", JSON.valueToTree(draft.items()));
            arguments.set("schema", JSON.valueToTree(exportSchema(task)));
            arguments.put("revision", draft.revision());
            arguments.put("fingerprint", exportFingerprint(taskId, draft.items()));
            return JSON.writeValueAsString(arguments);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to create export filter form", ex);
        }
    }

    public static String exportFingerprint(long taskId, List<ExportJobInput.Item> items) {
        try {
            return "sha256:" + DigestUtils.sha256Hex(taskId + "\n" + CANONICAL_JSON.writeValueAsString(items));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to fingerprint export filter values", ex);
        }
    }

    public static ExportJobInput readExportInput(String argumentsJson) {
        try {
            JsonNode arguments = JSON.readTree(argumentsJson);
            List<ExportJobInput.Item> items = JSON.convertValue(arguments.path("items"),
                    new TypeReference<List<ExportJobInput.Item>>() {
                    });
            return new ExportJobInput(arguments.path("taskId").asLong(), items,
                    arguments.path("revision").asLong(), arguments.path("fingerprint").asText());
        } catch (Exception ex) {
            throw new IllegalArgumentException("Pending export input is invalid", ex);
        }
    }

    public static ExportJobInput confirmedExportInput(long taskId, ExportFilterDraftStore.Draft confirmed) {
        if (confirmed == null) {
            throw new IllegalArgumentException("Confirmed export filter draft is missing");
        }
        return new ExportJobInput(taskId, confirmed.items(), confirmed.revision(),
                exportFingerprint(taskId, confirmed.items()));
    }

    public static String confirmedExportArguments(String argumentsJson, ExportFilterDraftStore.Draft confirmed) {
        try {
            ObjectNode arguments = (ObjectNode) JSON.readTree(argumentsJson);
            long taskId = arguments.path("taskId").asLong();
            ExportJobInput input = confirmedExportInput(taskId, confirmed);
            arguments.set("items", JSON.valueToTree(input.items()));
            arguments.set("currentValues", JSON.valueToTree(input.items()));
            arguments.put("revision", input.revision());
            arguments.put("fingerprint", input.fingerprint());
            return JSON.writeValueAsString(arguments);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to update confirmed export filter values", ex);
        }
    }

    private List<ExportJobInput.Item> exportItems(Task task, ExportFilterDraftStore.Draft current) {
        List<ExportJobInput.Item> items = new ArrayList<>();
        for (TaskItem item : CollectionUtils.emptyIfNull(task.getItems())) {
            items.add(new ExportJobInput.Item(item.getDefCode(), currentConditions(current, item.getDefCode())));
        }
        return items;
    }

    private static Map<String, Object> currentConditions(ExportFilterDraftStore.Draft current, String defCode) {
        if (current != null) {
            for (ExportJobInput.Item item : current.items()) {
                if (defCode.equals(item.defCode())) {
                    return item.conditions();
                }
            }
        }
        return Map.of();
    }

    private List<Map<String, Object>> exportSchema(Task task) {
        List<Map<String, Object>> schema = new ArrayList<>();
        for (TaskItem item : CollectionUtils.emptyIfNull(task.getItems())) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("defCode", item.getDefCode());
            entry.put("fields", exportFields(this.exportFilterSchemaService.schemaFor(item.getDefCode())));
            schema.add(entry);
        }
        return schema;
    }

    private List<Map<String, Object>> exportFields(List<ExportFilterDefinition> definitions) {
        List<Map<String, Object>> fields = new ArrayList<>();
        for (ExportFilterDefinition definition : definitions) {
            Map<String, Object> field = new LinkedHashMap<>();
            field.put("key", definition.key());
            field.put("label", definition.label());
            field.put("control", definition.control());
            field.put("required", definition.required());
            if (definition.optionProvider() != null) {
                field.put("options", this.exportFilterOptionService.options(definition.optionProvider()));
            }
            fields.add(field);
        }
        return fields;
    }

    /**
     * 跑一次只读预检。调用方只对 {@link #supports(String)} 为真的工具调用本方法。
     *
     * @param toolName      工具名（决定作业类型与影响面口径）
     * @param argumentsJson 工具入参原文（取 {@code taskId}）
     * @return 预检报告（{@link PreflightReport#pass()} 为 false 时不得进入确认门）
     */
    public PreflightReport inspect(String toolName, String argumentsJson) {
        return inspect(toolName, argumentsJson, null);
    }

    /**
     * 跑一次只读预检（带本轮工作区上下文）。
     *
     * @param context 本轮冻结的工作区上下文；{@code null} = 无工作区（旧调用点/直调测试）。
     *                用于"目标一致"检查：任务 {@code taskId} 必须与工作区绑定任务一致，
     *                把执行前的 {@code ToolTargetResolver} 判据前移一份（执行前复核仍保留）。
     */
    public PreflightReport inspect(String toolName, String argumentsJson, AiContext context) {
        if (TOOL_CREATE_TASK.equals(toolName)) {
            return inspectCreate(argumentsJson, context);
        }
        boolean english = isEnglish();
        AiToolNames.ConfirmTool confirmTool = AiToolNames.ConfirmTool.of(toolName)
                .orElseThrow(() -> new CodedIllegalArgumentException(ErrorCodes.TOOL_NOT_PREFLIGHTABLE,
                        "Tool " + toolName + " is outside the preflight scope (see supports)"));
        Job.JobType jobType = confirmTool.jobType();
        Long taskId = taskIdOf(argumentsJson);
        Optional<Task> task = jobService.findTask(taskId);

        Map<String, Object> target = targetOf(taskId, task);
        List<PreflightReport.Check> checks = new ArrayList<>(9);

        // ① 任务存在
        boolean exists = task.isPresent();
        checks.add(PreflightReport.check(CheckCode.TASK_EXISTS, exists, argsOf("taskId", taskId),
                exists ? "" : english ? "Task #" + taskId + " not found (or not accessible)"
                        : "未找到任务 #" + taskId + "（或当前无权访问）"));

        checks.add(typeMatchCheck(taskId, task, confirmTool, exists, english));

        // ③ 无在途作业
        if (!exists) {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("taskId", taskId == null ? null : String.valueOf(taskId));
            args.put("jobType", jobType.name());
            checks.add(PreflightReport.check(CheckCode.NO_JOB_IN_FLIGHT, false, args,
                    english ? "Task not found; running jobs cannot be checked" : "任务不存在，无法检查正在执行的作业"));
        } else {
            ConflictException inFlight = jobService.inFlightConflict(taskId, jobType);
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("taskId", taskId == null ? null : String.valueOf(taskId));
            args.put("jobType", jobType.name());
            checks.add(PreflightReport.check(CheckCode.NO_JOB_IN_FLIGHT, inFlight == null, args,
                    inFlight == null ? "" : english ? "Another job is running for this task" : "该任务已有正在执行的作业"));
        }

        checks.add(freshPrecheckCheck(taskId, jobType, exists, english));

        // ⑤ 配置项 / 上传文件齐备（review-03 第 4 项：此前预检四项全过，批准后作业立刻 FAILED）
        checks.add(itemsCheck(taskId, task.orElse(null), english));
        checks.add(uploadCheck(taskId, task.orElse(null), jobType, english));

        // ⑥ 目标一致（把 ToolTargetResolver 的"参数目标 vs 工作区任务"判据前移；执行前仍复核）
        checks.add(targetConsistencyCheck(taskId, task.isPresent(), context, english));

        if (TOOL_EXPORT.equals(toolName)) {
            checks.add(exportStepCheck(taskId, task.orElse(null), english));
            checks.add(exportDraftConditionCheck(taskId, argumentsJson, english));
        }

        Task present = task.orElse(null);
        String publishMode = publishModeOf(jobType, present, context);
        Impact impact = impactOf(toolName, taskId, present, english, publishMode);
        ConditionView conditions = TOOL_EXPORT.equals(toolName)
                ? new ConditionView(english ? "Review filter values in the confirmation card" : "在确认卡中核对筛选条件",
                "editable") : conditionViewOf(present);
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String reportHash = reportHash(toolName, target, checks, impact.fact(), conditions.fact(), publishMode);
        return new PreflightReport(pass, target, checks, impact.text(), conditions.text(), publishMode, reportHash);
    }

    /**
     * {@code create_task} 的专用预检：判"创建参数可用"。
     *
     * <p>新建入参没有 {@code taskId}，四项作业判据不适用；continuation 则只读当前任务，
     * 条件摘要与影响面认任务条目事实，不用新入参覆盖。单轮上限与宿主幂等由
     * {@code TaskService#createIdempotent} 负责（模型重试/并发/重复确认都收敛到同一结果）。
     * 预检本身仍只读：不建任务、不写库。
     *
     * <h2>结构化 {@code defCodes} 必须由宿主校验（2026-10-30 复审项）</h2>
     * {@code create_task} 的 {@code defCodes} 会经 {@code RunContextRefresher} 写成
     * "已知配置项候选"（{@code taskSlots.defCodes}），从而让配置选择表单被
     * {@code FORM_SLOTS_ALREADY_KNOWN} 拒绝、模型直接 {@code select_definitions}。若候选来自模型
     * 拼出的编码而未校验，等于让<b>模型参数直接成为宿主事实</b>（不存在的编码会一路成为"已知"，
     * 直到前端落库才 400）。因此本方法逐个调 {@link DefinitionService#findByCode}：
     * <ul>
     * <li>全部存在 ⇒ 通过，且编码写进 {@code target.defCodes}、{@code CREATE_DEF_CODES.args}、
     *     影响面文案与报告指纹（确认卡上看到的就是被校验过的那一组）；</li>
     * <li>任一不存在/形状非法/校验器缺失 ⇒ <b>预检失败</b>，不进入确认门、不创建（fail-closed）；</li>
     * <li>未传 {@code defCodes} ⇒ 不产生该项检查（宿主仍只弹一次配置表，行为不变）。</li>
     * </ul>
     * 执行前复核（{@code verifyApprovedReport}）会重跑本方法：批准与执行之间定义被删 ⇒ 指纹变化 ⇒
     * 要求重新确认，不会带着过期候选创建。
     *
     * <p>{@code openWizard} 以省略 = true 归一化后写入 target 与 reportHash，批准与执行看到的是同一份
     * 自动续接意图；非布尔值按 false 处理，不把未知值当成允许自动续接。
     */
    private PreflightReport inspectCreate(String argumentsJson, AiContext context) {
        boolean english = isEnglish();
        Map<String, Object> target = new LinkedHashMap<>();
        String type = argumentText(argumentsJson, "type");
        String title = argumentText(argumentsJson, "title");
        boolean typeValid = "EXPORT".equalsIgnoreCase(type) || "IMPORT".equalsIgnoreCase(type);
        Task.TaskType requestedType = typeValid ? Task.TaskType.valueOf(type.trim().toUpperCase(Locale.ROOT)) : null;
        String effectiveTitle = TaskService.effectiveCreateTitle(requestedType, title);
        target.put("type", typeValid ? type.trim().toUpperCase(Locale.ROOT) : null);
        target.put("title", title);
        target.put("openWizard", RunContextRefresher.openWizard(argumentsJson));
        Task continuationTask = continuationTask(argumentsJson, context, requestedType, effectiveTitle);
        if (continuationTask != null) {
            target.put("taskId", String.valueOf(continuationTask.getId()));
            target.put("type", continuationTask.getType().name());
            target.put("title", continuationTask.getTitle());
        }
        List<PreflightReport.Check> checks = new ArrayList<>(2);
        checks.add(PreflightReport.check(CheckCode.CREATE_TYPE, typeValid, argsOf("type", type),
                typeValid ? "" : english
                        ? "Illegal task type: " + type + " (EXPORT / IMPORT only)"
                        : "任务类型不合法：" + type + "（只支持 EXPORT / IMPORT）"));

        DefCodes requested = defCodesOf(argumentsJson);
        List<String> defCodes = requested.codes();
        PreflightReport.Check defCodeCheck = checkCreateDefCodes(requested, english);
        if (defCodeCheck != null) {
            if (!defCodes.isEmpty() || requested.invalid()) {
                target.put("defCodes", defCodes);
            }
            checks.add(defCodeCheck);
        }

        ConditionsRequest requestedConditions = conditionsOf(argumentsJson);
        JsonNode conditionsNode = requestedConditions.node();
        PreflightReport.Check conditionCheck = checkCreateConditions(requestedConditions, requested, defCodes, type, english);
        if (conditionCheck != null) {
            if (requestedConditions.present()) {
                target.put("conditions", conditionsMap(conditionsNode));
            }
            checks.add(conditionCheck);
        }

        CreateImpact impact = renderCreateImpact(argumentsJson, type, title, defCodes, requestedConditions,
                continuationTask, english);
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String reportHash = reportHash(TOOL_CREATE_TASK, target, checks, impact.fact(), impact.conditionFact(), null);
        return new PreflightReport(pass, target, checks, impact.text(), impact.conditionText(), null, reportHash);
    }

    private PreflightReport.Check typeMatchCheck(Long taskId, Optional<Task> task,
                                                 AiToolNames.ConfirmTool confirmTool, boolean exists, boolean english) {
        // ② 类型匹配（任务类型 vs 作业类型；任务已终态也在此项失败 —— 检查项名称/顺序保持既有口径，
        //    失败 detail 直说"任务已 <STATUS>，不可再发起 <JOB> 作业"，不把终态结论藏在类型文案里）
        if (!exists) {
            return PreflightReport.check(CheckCode.TYPE_MATCH, false, argsOf("taskId", taskId),
                    english ? "Task not found; type cannot be determined" : "任务不存在，无法判断类型");
        }
        Task present = task.get();
        Job.JobType jobType = confirmTool.jobType();
        ConflictException finalized = finalizedOf(taskId, jobType);
        Task.TaskType expected = confirmTool.taskType();
        boolean typeMatches = present.getType() == expected;
        boolean pass = typeMatches && finalized == null;
        String detail;
        if (!typeMatches) {
            detail = english
                    ? "Task #" + taskId + " is " + present.getType() + " and cannot start a " + jobType + " job"
                    : "任务 #" + taskId + " 类型 " + present.getType() + "，不能发起 " + jobType + " 作业";
        } else if (finalized != null) {
            detail = english
                    ? "Task #" + taskId + " is " + present.getStatus() + " and cannot start another " + jobType
                    + " job (" + finalized.getCode() + ")"
                    : "任务 #" + taskId + " 已 " + present.getStatus() + "，不可再发起 " + jobType + " 作业（"
                    + finalized.getCode() + "）";
        } else {
            detail = "";
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("taskId", taskId == null ? null : String.valueOf(taskId));
        args.put("taskType", String.valueOf(present.getType()));
        args.put("jobType", jobType.name());
        // 状态是语言中立枚举：终态迁移必须改变指纹（否则"卡上还是 ACTIVE、批准时已 COMPLETED"会漏检）
        args.put("status", String.valueOf(present.getStatus()));
        return PreflightReport.check(CheckCode.TYPE_MATCH, pass, args, detail);
    }

    private PreflightReport.Check freshPrecheckCheck(Long taskId, Job.JobType jobType, boolean exists,
                                                     boolean english) {
        // ④ 预检指纹新鲜（IMPORT/PUBLISH 要"最近一次预检查通过"，IMPORT 还要文件指纹未变；
        //    EXPORT/PRECHECK 不依赖既往预检查 —— 通过但如实说明依据）
        Optional<Job> latestPrecheck = exists ? jobService.latestPrecheck(taskId) : Optional.empty();
        // 指纹依据进 args（语言中立）：预检查换了一份，"批准时看到的那一版"必须随之变号
        Job precheckBasis = latestPrecheck.orElse(null);
        Map<String, Object> precheckArgs = new LinkedHashMap<>();
        precheckArgs.put("taskId", taskId == null ? null : String.valueOf(taskId));
        precheckArgs.put("jobType", jobType.name());
        precheckArgs.put("jobId", precheckBasis == null ? null : String.valueOf(precheckBasis.getId()));
        precheckArgs.put("fingerprint", fingerprint4(precheckBasis == null ? null : precheckBasis.getResultJson()));
        if (!exists) {
            return PreflightReport.check(CheckCode.FRESH_PRECHECK, false, precheckArgs,
                    english ? "Task not found; the precheck result cannot be checked"
                            : "任务不存在，无法检查预检结果");
        }
        if (jobType != Job.JobType.IMPORT && jobType != Job.JobType.PUBLISH) {
            return PreflightReport.check(CheckCode.FRESH_PRECHECK, true, precheckArgs,
                    describeFingerprint(precheckBasis, jobType, english));
        }
        ConflictException stale = jobService.precheckConflict(taskId, jobType);
        return PreflightReport.check(CheckCode.FRESH_PRECHECK, stale == null, precheckArgs,
                stale == null ? describeFingerprint(precheckBasis, jobType, english)
                        : english ? "The precheck is stale; run precheck again" : "预检已过期，请重新预检");
    }

    private PreflightReport.Check checkCreateDefCodes(DefCodes requested, boolean english) {
        // 结构化 defCodes：宿主校验通过后才允许成为"已知配置"候选
        List<String> defCodes = requested.codes();
        if (requested.present() && !requested.invalid()) {
            List<String> missing = new ArrayList<>();
            boolean valid = true;
            String detail = "";
            if (this.definitionService == null) {
                // 少了校验器不得静默跳过校验（直调/测试构造器路径）
                valid = false;
                detail = english
                        ? "Configuration items cannot be verified right now; the task was not created"
                        : "暂时无法核对配置项，本次未创建";
            } else {
                for (String defCode : defCodes) {
                    try {
                        this.definitionService.findByCode(defCode);
                    } catch (ResourceNotFoundException ex) {
                        missing.add(defCode);
                    }
                }
                valid = missing.isEmpty();
                if (!valid) {
                    detail = english
                            ? "Unknown configuration items: " + String.join(", ", missing)
                            + "; choose existing configuration items before creating the task"
                            : "配置项不存在：" + String.join(", ", missing) + "；请选择存在的配置项后再创建";
                }
            }
            return PreflightReport.check(CheckCode.CREATE_DEF_CODES, valid,
                    argsOf("defCodes", defCodes, "missing", missing), detail);
        }
        if (requested.present()) {
            // 形状非法（非字符串数组/含空编码）：同样不得创建
            String invalidDetail = english
                    ? defCodes.isEmpty() ? "The configuration item code list must not be empty (task not created)"
                    : "Configuration item codes must not be blank or invalid (task not created)"
                    : defCodes.isEmpty() ? "配置项编码列表不能为空（本次未创建）"
                    : "配置项编码不能为空或包含无效内容（本次未创建）";
            return PreflightReport.check(CheckCode.CREATE_DEF_CODES, false,
                    argsOf("defCodes", defCodes, "missing", defCodes), invalidDetail);
        }
        return null;
    }

    private static boolean hasConditionEntries(JsonNode conditionsNode) {
        if (conditionsNode == null || conditionsNode.isEmpty()) {
            return false;
        }
        JsonNode fields = conditionsNode.get("fields");
        return fields == null || !fields.isArray() || !fields.isEmpty();
    }

    private PreflightReport.Check checkCreateConditions(ConditionsRequest requestedConditions, DefCodes requested,
                                                        List<String> defCodes, String type, boolean english) {
        JsonNode conditionsNode = requestedConditions.node();
        if (!requestedConditions.present() && "EXPORT".equalsIgnoreCase(type)) {
            return PreflightReport.check(CheckCode.CREATE_CONDITIONS, false,
                    argsOf("reason", "missing conditions"),
                    english ? "Export tasks require filter conditions; provide an empty condition set when undecided "
                            + "(task not created)"
                            : "导出任务必须包含筛选条件；暂不确定时请给出空条件（本次未创建）");
        }
        if (!requestedConditions.present()) {
            return null;
        }
        List<String> conditionIssues = new ArrayList<>(), conditionDetails = new ArrayList<>();
        boolean conditionsValid = true;
        if (!"EXPORT".equalsIgnoreCase(type)) {
            conditionsValid = false;
            appendConditionMessages(conditionIssues, conditionDetails, ConditionMessages.of(english,
                    "conditions apply to EXPORT tasks only (import tasks have no filter step)",
                    "conditions 仅适用于导出（EXPORT）任务（导入没有筛选步骤）",
                    "Filter conditions apply to export tasks only; import tasks do not use them",
                    "筛选条件仅适用于导出任务，导入任务无需设置"));
        } else if (conditionsNode == null || !conditionsNode.isObject()) {
            conditionsValid = false;
            appendConditionMessages(conditionIssues, conditionDetails, ConditionMessages.of(english,
                    "conditions must be an object; use {} when undecided", "conditions 必须是对象；条件未决定时传 {}",
                    "The filter condition format is invalid; provide an empty condition set when undecided",
                    "筛选条件格式不正确；暂不确定时请给出空条件"));
        } else if (hasConditionEntries(conditionsNode)
                && (!requested.present() || requested.invalid() || defCodes.size() != 1)) {
            conditionsValid = false;
            appendConditionMessages(conditionIssues, conditionDetails, ConditionMessages.of(english,
                    "non-empty conditions require exactly one valid defCode",
                    "非空 conditions 只允许一个合法的 defCode",
                    "Provide exactly one configuration item, then use one set_conditions(items) call for the others",
                    "非空条件只允许一个配置项；不同配置项的条件请在创建后通过一次 set_conditions(items) 批量给出"));
        } else if (hasConditionEntries(conditionsNode) && this.definitionService == null) {
            conditionsValid = false;
            appendConditionMessages(conditionIssues, conditionDetails, ConditionMessages.of(english,
                    "Definition validation is unavailable; cannot create a task with conditions",
                    "配置定义校验不可用，不能带 conditions 创建任务",
                    "Configuration items cannot be verified right now; the task was not created", "暂时无法核对配置项，本次未创建"));
        } else if (hasConditionEntries(conditionsNode)) {
            conditionsValid = validateConditionDefinitions(defCodes, conditionsNode, conditionIssues, conditionDetails,
                    english);
        }
        return PreflightReport.check(CheckCode.CREATE_CONDITIONS, conditionsValid,
                argsOf("conditions", conditionsMap(conditionsNode), "reasons", conditionIssues),
                conditionsValid ? "" : String.join("；", conditionDetails));
    }

    private record ConditionMessages(String issue, String detail) {
        static ConditionMessages of(boolean english, String issueEnglish, String issueChinese,
                                    String detailEnglish, String detailChinese) {
            return new ConditionMessages(english ? issueEnglish : issueChinese,
                    english ? detailEnglish : detailChinese);
        }
    }

    private static void appendConditionMessages(List<String> conditionIssues, List<String> conditionDetails,
                                                ConditionMessages messages) {
        conditionIssues.add(messages.issue());
        conditionDetails.add(messages.detail());
    }

    private boolean validateConditionDefinitions(List<String> defCodes, JsonNode conditionsNode,
                                                 List<String> conditionIssues, List<String> conditionDetails,
                                                 boolean english) {
        String probe;
        try {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("defCode", defCodes.getFirst());
            item.put("conditions", conditionsNode);
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("items", List.of(item));
            probe = JSON.writeValueAsString(args);
        } catch (Exception ex) {
            conditionIssues.add(english ? "conditions could not be serialized or validated" : "conditions 无法序列化或校验");
            conditionDetails.add(english ? "Filter conditions cannot be validated" : "筛选条件无法校验");
            if (LogSampling.canAcquire("preflight-condition-serialization")) {
                log.warn("conditions could not be serialized or validated", ex);
            }
            return false;
        }
        var verdict = new WizardActionGuard(this.definitionService)
                .inspectArgumentsFor(AiToolNames.SET_CONDITIONS, probe);
        if (verdict.accepted()) {
            return true;
        }
        for (String reason : verdict.reasons()) {
            if (conditionIssues.size() < 5) {
                conditionIssues.add(reason);
                conditionDetails.add(reason);
            }
        }
        return false;
    }

    private record CreateImpact(String text, String fact, String conditionText, String conditionFact) {
    }

    private CreateImpact renderCreateImpact(String argumentsJson, String type, String title, List<String> defCodes,
                                            ConditionsRequest requestedConditions, Task continuationTask, boolean english) {
        ConditionView continued = continuationTask == null ? null : continuationConditionViewOf(continuationTask);
        String conditionText = createConditionText(requestedConditions, continued, type, english);
        CreateImpact impact = continuationTask != null
                ? renderContinuationImpact(continuationTask, continued, conditionText, english)
                : renderNewImpact(type, title, defCodes, requestedConditions, conditionText, english);
        if (RunContextRefresher.openWizard(argumentsJson)) {
            return impact;
        }
        return new CreateImpact(impact.text() + (english ? " (the wizard will not open automatically)"
                : "（不自动打开向导）"), impact.fact(), impact.conditionText(), impact.conditionFact());
    }

    private String createConditionText(ConditionsRequest requested, ConditionView continued, String type,
                                       boolean english) {
        if (continued != null) {
            return continued.text();
        }
        if (!requested.present()) {
            if (!"EXPORT".equalsIgnoreCase(type)) {
                return "";
            }
            return english ? "Filter conditions not set" : "尚未设置筛选条件";
        }
        JsonNode node = requested.node();
        if (node != null && node.isEmpty()) {
            return english ? "Set filter conditions after creation" : "创建后设置筛选条件";
        }
        return english ? "Filter conditions set" : "已设置筛选条件";
    }

    private CreateImpact renderContinuationImpact(Task task, ConditionView continued, String conditionText,
                                                  boolean english) {
        String title = task.getTitle();
        String text = english
                ? "Will reuse " + task.getType() + " task #" + task.getId()
                + (StringUtils.isBlank(title) ? "" : " \"" + title.trim() + "\"")
                : "将复用 " + task.getType() + " 任务 #" + task.getId()
                + (StringUtils.isBlank(title) ? "" : "「" + title.trim() + "」");
        String fact = "continue:" + task.getType() + ":" + task.getId() + ":" + StringUtils.defaultString(title);
        return new CreateImpact(text, fact, conditionText, continued.fact());
    }

    private CreateImpact renderNewImpact(String type, String title, List<String> defCodes,
                                         ConditionsRequest requested, String conditionText, boolean english) {
        boolean typeValid = "EXPORT".equalsIgnoreCase(type) || "IMPORT".equalsIgnoreCase(type);
        String label = typeValid ? type.trim().toUpperCase(Locale.ROOT) : english ? "unknown type" : "未知类型";
        String codesText = defCodes.isEmpty() ? "" : english ? " · configuration items: " + String.join(", ", defCodes)
                : " · 配置项：" + String.join("、", defCodes);
        String text = english ? "Will create a " + label + " task"
                + (StringUtils.isBlank(title) ? "" : " \"" + title.trim() + "\"") + codesText
                : "将创建 " + label + " 任务" + (StringUtils.isBlank(title) ? "" : "「" + title.trim() + "」") + codesText;
        String fact = "create:" + (typeValid ? type.trim().toUpperCase(Locale.ROOT) : "-") + ":"
                + StringUtils.defaultString(title) + ":" + String.join(",", defCodes)
                + (requested.present() ? ":" + requested.node() : "");
        return new CreateImpact(text, fact, conditionText, "create:none");
    }

    private Task continuationTask(String argumentsJson, AiContext context, Task.TaskType requestedType,
                                  String effectiveTitle) {
        JsonNode arguments = parseObject(argumentsJson);
        if (arguments != null && arguments.path("independent").asBoolean(false)) {
            return null;
        }
        Long taskId = context == null ? null : context.getTaskId();
        if (taskId == null || taskId <= 0L) {
            return null;
        }
        return this.jobService.findTask(taskId)
                .filter(task -> TaskService.isContinuationEligible(task, requestedType, effectiveTitle))
                .orElse(null);
    }

    /**
     * {@code conditions} 的解析结果：{@code present=false} 表示入参没给（或显式 null）。
     */
    private record ConditionsRequest(boolean present, JsonNode node) {
    }

    /**
     * {@code conditions} 入参的存在性与原样对象（只解析，不做校验）。
     */
    private static ConditionsRequest conditionsOf(String argumentsJson) {
        JsonNode node = parseObject(argumentsJson);
        if (node == null || !node.has("conditions")) {
            return new ConditionsRequest(false, null);
        }
        JsonNode conditions = node.get("conditions");
        if (conditions == null || conditions.isNull()) {
            return new ConditionsRequest(false, null);
        }
        return new ConditionsRequest(true, conditions);
    }

    private static JsonNode parseObject(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(argumentsJson);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 预检报告里回显的条件对象（JsonNode → Map，帧/指纹序列化口径统一）。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> conditionsMap(JsonNode conditionsNode) {
        if (conditionsNode == null || !conditionsNode.isObject()) {
            return Map.of();
        }
        try {
            return JSON.convertValue(conditionsNode, Map.class);
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    /**
     * {@code defCodes} 的解析结果：{@code present=false} 表示入参没给该键。
     */
    private record DefCodes(boolean present, boolean invalid, List<String> codes) {
    }

    /**
     * 从 {@code create_task} 入参取 {@code defCodes}：去空白、去重并保持顺序。
     *
     * <p>形状判据（fail-closed）：该键存在时必须是数组，元素必须是文本且非空 —— 否则
     * {@code invalid=true}（调用方据此判预检失败）。缺失该键 ⇒ {@code present=false}。
     */
    private static DefCodes defCodesOf(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return new DefCodes(false, false, List.of());
        }
        JsonNode node;
        try {
            node = JSON.readTree(argumentsJson);
        } catch (Exception ex) {
            return new DefCodes(false, false, List.of());
        }
        if (node == null || !node.isObject() || !node.has("defCodes")) {
            return new DefCodes(false, false, List.of());
        }
        JsonNode raw = node.get("defCodes");
        if (raw == null || raw.isNull()) {
            return new DefCodes(false, false, List.of());
        }
        if (!raw.isArray()) {
            return new DefCodes(true, true, List.of());
        }
        List<String> codes = new ArrayList<>();
        boolean invalid = false;
        for (JsonNode element : raw) {
            if (element == null || !element.isTextual() || element.asText().isBlank()) {
                invalid = true;
                continue;
            }
            String code = element.asText().trim();
            if (!codes.contains(code)) {
                codes.add(code);
            }
        }
        if (codes.isEmpty()) {
            // 空数组/全是空串：不给候选（但形状若含非法元素仍判非法）
            return new DefCodes(true, invalid, List.of());
        }
        return new DefCodes(true, invalid, List.copyOf(codes));
    }

    // ── 配置项 / 上传文件 ─────────────────────────────────────────────────────

    private PreflightReport.Check itemsCheck(Long taskId, Task task, boolean english) {
        if (task == null) {
            return PreflightReport.check(CheckCode.HAS_ITEMS, false, argsOf("taskId", taskId),
                    english ? "Task not found; configuration items cannot be checked" : "任务不存在，无法检查配置项");
        }
        List<TaskItem> items = ObjectUtils.defaultIfNull(task.getItems(), List.of());
        Map<String, Object> args = argsOf("taskId", taskId, "itemCount", items.size());
        if (items.isEmpty()) {
            return PreflightReport.check(CheckCode.HAS_ITEMS, false, args,
                    english
                            ? "Task #" + taskId + " has no configuration items selected; select them before continuing"
                            : "任务 #" + taskId + " 尚未选择配置项，请先选择配置项再发起");
        }
        return PreflightReport.check(CheckCode.HAS_ITEMS, true, args, "");
    }

    private PreflightReport.Check uploadCheck(Long taskId, Task task, Job.JobType jobType, boolean english) {
        if (task == null) {
            return PreflightReport.check(CheckCode.HAS_UPLOAD, false, argsOf("taskId", taskId),
                    english ? "Task not found; uploads cannot be checked" : "任务不存在，无法检查上传文件");
        }
        Map<String, Object> args = argsOf("taskId", taskId, "jobType", jobType.name());
        if (jobType == Job.JobType.EXPORT) {
            return PreflightReport.check(CheckCode.HAS_UPLOAD, true, args,
                    english ? "Export jobs need no upload" : "导出作业不需要上传文件");
        }
        try {
            boolean hasUpload = this.taskFileRepository.findByTaskId(taskId).stream()
                    .anyMatch(file -> IMPORT_FILE_TYPE.equals(file.getFileType()));
            return PreflightReport.check(CheckCode.HAS_UPLOAD, hasUpload, args,
                    hasUpload ? "" : english
                            ? "Task #" + taskId + " has no uploaded data file yet; upload it in the import wizard "
                            + "and run precheck again"
                            : "任务 #" + taskId + " 尚未上传数据文件；请先在导入向导上传文件，再重新预检");
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("preflight-upload-read")) {
                log.warn("preflight could not read task file taskId={}", taskId, ex);
            }
            // 失败开放：查不了 ≠ 没有（与 ToolTargetResolver 同一口径）
            return PreflightReport.check(CheckCode.HAS_UPLOAD, true, args,
                    english ? "Upload state is temporarily unavailable (rechecked before execution)"
                            : "暂时无法确认上传文件，执行前会再次检查");
        }
    }

    private static PreflightReport.Check targetConsistencyCheck(Long taskId, boolean exists, AiContext context,
                                                                boolean english) {
        Long workspaceTaskId = context == null ? null : context.getTaskId();
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("taskId", taskId == null ? null : String.valueOf(taskId));
        args.put("workspaceTaskId", workspaceTaskId == null ? null : String.valueOf(workspaceTaskId));
        if (!exists) {
            return PreflightReport.check(CheckCode.TARGET_CONSISTENT, false, args,
                    english ? "Task not found; target cannot be verified" : "任务不存在，无法核对目标");
        }
        if (workspaceTaskId == null) {
            return PreflightReport.check(CheckCode.TARGET_CONSISTENT, true, args,
                    english ? "Workspace is not bound to a task (no conflict)"
                            : "当前工作区未绑定任务（不构成冲突）");
        }
        if (workspaceTaskId.equals(taskId)) {
            return PreflightReport.check(CheckCode.TARGET_CONSISTENT, true, args, "");
        }
        return PreflightReport.check(CheckCode.TARGET_CONSISTENT, false, args,
                english
                        ? "Task #" + taskId + " does not match the workspace task #" + workspaceTaskId
                        + "; switch to that task first"
                        : "任务 #" + taskId + " 与当前工作区任务 #" + workspaceTaskId + " 不一致；请先切换到该任务再发起");
    }

    /**
     * 导出步骤检查：当前步骤必须已经是 {@code EXPORT}。
     *
     * <p>未知步骤（旧任务/直调测试没有 {@code currentStep}）不据此拦截 —— 但这不是把未知当通过，
     * 条件检查同样因"无法核对"而只作为说明；真正的执行前复核仍在 {@code JobService}。
     */
    private static PreflightReport.Check exportStepCheck(Long taskId, Task task, boolean english) {
        String expected = TaskSteps.EXPORT;
        if (task == null) {
            return PreflightReport.check(CheckCode.STEP_READY, false,
                    argsOf("taskId", taskId, "expectedStep", expected),
                    english ? "Task not found; step cannot be checked" : "任务不存在，无法检查步骤");
        }
        String step = StringUtils.trimToEmpty(task.getCurrentStep());
        Map<String, Object> args = argsOf("taskId", taskId, "step", step, "expectedStep", expected);
        if (step.isEmpty()) {
            // fail-closed：步骤未知时不能声称"已到 EXPORT"，否则直接 start_export 会同时绕过步骤与条件
            return PreflightReport.check(CheckCode.STEP_READY, false, args,
                    english
                            ? "Current step of task #" + taskId + " is unknown; open the export wizard and confirm "
                            + "the export step first"
                            : "任务 #" + taskId + " 的当前步骤未知；请先打开导出向导并确认导出步骤");
        }
        if (TaskSteps.isExportExecutionStep(step)) {
            return PreflightReport.check(CheckCode.STEP_READY, true, args, "");
        }
        return PreflightReport.check(CheckCode.STEP_READY, false, args,
                english
                        ? "Task #" + taskId + " is not ready for export; complete the preceding steps in the export "
                        + "wizard first"
                        : "任务 #" + taskId + " 尚未进入导出步骤；请按导出向导依次完成前置步骤");
    }

    private static PreflightReport.Check exportDraftConditionCheck(Long taskId, String argumentsJson,
                                                                   boolean english) {
        try {
            JsonNode items = JSON.readTree(argumentsJson).path("items");
            if (!items.isArray()) {
                throw new IllegalArgumentException("Export items must be an array");
            }
            for (JsonNode item : items) {
                if (!item.path("conditions").isObject()) {
                    throw new IllegalArgumentException("Export item conditions must be an object");
                }
            }
            return PreflightReport.check(CheckCode.CONDITIONS_DECIDED, true, argsOf("taskId", taskId), "");
        } catch (Exception ex) {
            return PreflightReport.check(CheckCode.CONDITIONS_DECIDED, false, argsOf("taskId", taskId),
                    english ? "The editable export filter form is invalid"
                            : "可编辑的导出筛选表单无效，请重新打开确认卡");
        }
    }

    // ── 条件摘要 / 发布模式（AR-02：只三字段，不恢复旧预检区） ────────────────

    /**
     * 该配置项的条件 JSON 是否为 null 或 Unicode 空白（坏 JSON 不算）。
     */
    private static boolean isBlankCondition(Task task, String defCode) {
        if (task == null || task.getItems() == null || defCode == null) {
            return false;
        }
        for (TaskItem item : task.getItems()) {
            if (item != null && defCode.equals(item.getDefCode())) {
                return BlankText.isBlank(item.getConditionJson());
            }
        }
        return false;
    }

    /**
     * 条件摘要的<b>结构化视图</b>：{@code text} 是人读摘要（按语言渲染），{@code fact} 是参与指纹的
     * 语言中立事实串（同一条任务在任何语言下同值）。
     */
    private record ConditionView(String text, String fact) {
    }

    private static ConditionView continuationConditionViewOf(Task task) {
        if (task.getType() == Task.TaskType.EXPORT && (CollectionUtils.isEmpty(task.getItems()))) {
            return new ConditionView(isEnglish() ? "Select configuration items, then set filter conditions"
                    : "选择配置项后设置筛选条件", "undecided");
        }
        return conditionViewOf(task, false);
    }

    private static ConditionView conditionViewOf(Task task) {
        return conditionViewOf(task, true);
    }

    private static ConditionView conditionViewOf(Task task, boolean manualExportBlankAsExplicit) {
        boolean english = isEnglish();
        if (task == null || task.getItems() == null) {
            return new ConditionView("", "none");
        }
        ConditionAssessment.Assessment assessment = ConditionAssessment.of(task);
        boolean export = task.getType() == Task.TaskType.EXPORT;
        boolean manualExport = manualExportBlankAsExplicit && export
                && TaskSteps.isExportExecutionStep(task.getCurrentStep());
        Map<String, JsonNode> rawConditions = rawConditionsOf(task);
        List<ConditionDisplayGroup> groups = new ArrayList<>();
        StringBuilder fact = new StringBuilder();
        int displayedItems = 0;
        int explicitUnsetItems = 0;
        for (ConditionAssessment.ItemCondition item : assessment.items()) {
            ConditionAssessment.State state = effectiveConditionState(task, item, manualExport);
            if (!export && state == ConditionAssessment.State.UNDECIDED) {
                continue;
            }
            appendConditionFact(item, state, fact);
            displayedItems++;
            explicitUnsetItems += state == ConditionAssessment.State.EXPLICIT_UNSET ? 1 : 0;
            addConditionGroup(groups, item, state, rawConditions.get(item.defCode()), english);
        }
        if (groups.isEmpty()) {
            return new ConditionView("", "none");
        }
        if (displayedItems == explicitUnsetItems) {
            return new ConditionView(english
                    ? "All " + displayedItems + " configuration items have no filters (all data)"
                    : displayedItems + " 个配置项均不筛选（全部数据）", fact.toString());
        }
        return new ConditionView(renderConditionGroups(groups, english), fact.toString());
    }

    private static ConditionAssessment.State effectiveConditionState(Task task, ConditionAssessment.ItemCondition item,
                                                                     boolean manualExport) {
        if (item.state() == ConditionAssessment.State.UNDECIDED && manualExport && !item.unparseable()
                && isBlankCondition(task, item.defCode())) {
            return ConditionAssessment.State.EXPLICIT_UNSET;
        }
        return item.state();
    }

    private static Map<String, JsonNode> rawConditionsOf(Task task) {
        Map<String, JsonNode> rawConditions = new LinkedHashMap<>();
        for (TaskItem item : task.getItems()) {
            if (item == null || StringUtils.isBlank(item.getDefCode()) || BlankText.isBlank(item.getConditionJson())) {
                continue;
            }
            try {
                rawConditions.putIfAbsent(item.getDefCode(), JSON.readTree(item.getConditionJson()));
            } catch (Exception ex) {
                // ConditionAssessment owns the invalid state; it simply cannot join a valid JSON group.
            }
        }
        return rawConditions;
    }

    private record ConditionDisplayGroup(JsonNode rawCondition, List<String> defCodes, String conditionText) {
    }

    private static void addConditionGroup(List<ConditionDisplayGroup> groups, ConditionAssessment.ItemCondition item,
                                          ConditionAssessment.State state, JsonNode rawCondition, boolean english) {
        if (state != ConditionAssessment.State.UNDECIDED && rawCondition != null) {
            for (ConditionDisplayGroup group : groups) {
                if (rawCondition.equals(group.rawCondition())) {
                    group.defCodes().add(item.defCode());
                    return;
                }
            }
        }
        List<String> defCodes = new ArrayList<>();
        defCodes.add(item.defCode());
        String conditionText = switch (state) {
            case SET -> renderFacts(item.facts(), english);
            case EXPLICIT_UNSET -> english ? "no filter (all data)" : "不筛选（全部数据）";
            case UNDECIDED -> undecidedConditionText(item, english);
        };
        groups.add(new ConditionDisplayGroup(rawCondition, defCodes, conditionText));
    }

    private static String renderConditionGroups(List<ConditionDisplayGroup> groups, boolean english) {
        String separator = english ? "; " : "；";
        List<String> prefixes = new ArrayList<>(groups.size());
        List<String> fullParts = new ArrayList<>(groups.size());
        for (ConditionDisplayGroup group : groups) {
            String prefix = conditionGroupPrefix(group, english);
            prefixes.add(prefix);
            fullParts.add(prefix + group.conditionText());
        }
        String fullSummary = String.join(separator, fullParts);
        if (fullSummary.length() <= 240) {
            return fullSummary;
        }
        int identifiersLength = conditionGroupIdentifiersLength(prefixes, separator);
        if (identifiersLength > 240) {
            return taskConditionsSummary(groups, english);
        }
        return truncateConditionGroups(groups, prefixes, separator, identifiersLength);
    }

    private static String conditionGroupPrefix(ConditionDisplayGroup group, boolean english) {
        String codes = String.join(english ? ", " : "、", group.defCodes());
        return codes + (english ? ": " : "：");
    }

    private static int conditionGroupIdentifiersLength(List<String> prefixes, String separator) {
        int length = separator.length() * (prefixes.size() - 1);
        for (String prefix : prefixes) {
            length += prefix.length();
        }
        return length;
    }

    private static String taskConditionsSummary(List<ConditionDisplayGroup> groups, boolean english) {
        int itemCount = 0;
        for (ConditionDisplayGroup group : groups) {
            itemCount += group.defCodes().size();
        }
        return english ? "See the task for filter conditions of " + itemCount + " configuration items"
                : itemCount + " 个配置项的筛选条件详见任务";
    }

    private static String truncateConditionGroups(List<ConditionDisplayGroup> groups, List<String> prefixes,
                                                  String separator, int identifiersLength) {
        List<String> parts = new ArrayList<>(groups.size());
        int remainingChars = 240 - identifiersLength;
        for (int index = 0; index < groups.size(); index++) {
            int remainingGroups = groups.size() - index;
            int budget = remainingChars / remainingGroups;
            String conditionText = truncateConditionText(groups.get(index).conditionText(), budget);
            parts.add(prefixes.get(index) + conditionText);
            remainingChars -= conditionText.length();
        }
        return String.join(separator, parts);
    }

    private static String truncateConditionText(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        if (maxChars <= 0) {
            return "";
        }
        int end = GraphemeText.precedingBoundary(text, maxChars - 1);
        return text.substring(0, end) + "…";
    }

    private static void appendConditionFact(ConditionAssessment.ItemCondition item, ConditionAssessment.State state,
                                            StringBuilder fact) {
        fact.append(item.defCode() == null ? "-" : item.defCode()).append(':').append(state.name())
                .append(':').append(item.unparseable()).append(':');
        for (ConditionAssessment.ConditionFact conditionFact : item.facts()) {
            fact.append(conditionFact.fieldCode()).append('|').append(conditionFact.operator()).append('|')
                    .append(conditionFact.value()).append(';');
        }
        fact.append('/');
    }

    private static String undecidedConditionText(ConditionAssessment.ItemCondition item, boolean english) {
        if (item.unparseable()) {
            return english ? "Filter conditions are invalid; set them again" : "筛选条件无效，请重新设置";
        }
        return english ? "Filter conditions not set" : "尚未设置筛选条件";
    }

    private static String renderFacts(List<ConditionAssessment.ConditionFact> facts, boolean english) {
        List<String> rendered = new ArrayList<>(facts.size());
        for (ConditionAssessment.ConditionFact fact : facts) {
            if (ConditionOperators.SCOPE.equals(fact.operator())) {
                rendered.add((english ? "scope = " : "范围 = ") + fact.value());
            } else {
                rendered.add(fact.fieldCode() + " " + ConditionOperators.label(fact.operator(), english)
                        + (StringUtils.isBlank(fact.value()) ? "" : " " + fact.value()));
            }
        }
        return String.join(english ? "; " : "；", rendered);
    }

    /**
     * 权威发布模式：只取宿主（任务设置 {@code importMode}，其次本轮上下文 {@code extra.importMode}），
     * 缺省 = {@code MERGE}（发布执行器的默认语义）。<b>模型文本永远不参与</b>。
     */
    private static String publishModeOf(Job.JobType jobType, Task task, AiContext context) {
        if (jobType != Job.JobType.PUBLISH) {
            return null;
        }
        String fromTask = importModeOf(task);
        if (fromTask != null) {
            return fromTask;
        }
        Object raw = context == null || context.getExtra() == null ? null : context.getExtra().get("importMode");
        String fromContext = normalizeImportMode(ObjectUtils.toString(raw, (String) null));
        return ObjectUtils.defaultIfNull(fromContext, "MERGE");
    }

    private static String importModeOf(Task task) {
        if (task == null || StringUtils.isBlank(task.getSettingsJson())) {
            return null;
        }
        try {
            return normalizeImportMode(JSON.readTree(task.getSettingsJson()).path("importMode").asText(null));
        } catch (Exception ex) {
            return null;
        }
    }

    private static String normalizeImportMode(String raw) {
        if (raw == null) {
            return null;
        }
        String mode = raw.trim().toUpperCase(Locale.ROOT);
        return "MERGE".equals(mode) || "REPLACE".equals(mode) ? mode : null;
    }

    // ── 影响面 ──────────────────────────────────────────────────────────────

    /**
     * 影响面：{@code text} 人读（按语言），{@code fact} 语言中立（参与指纹）。
     */
    private record Impact(String text, String fact) {
    }

    private Impact impactOf(String toolName, Long taskId, Task task, boolean english, String publishMode) {
        if (task == null) {
            return new Impact(IMPACT_UNKNOWN, "unknown");
        }
        List<TaskItem> items = ObjectUtils.defaultIfNull(task.getItems(), List.of());
        int defs = items.size();
        if (defs == 0) {
            return new Impact(IMPACT_UNKNOWN, "unknown");
        }
        return switch (toolName) {
            case TOOL_PUBLISH -> stagingImpact(taskId, items, defs, english, publishMode);
            case TOOL_IMPORT -> uploadImpact(taskId, defs, english);
            case TOOL_EXPORT -> exportImpact(taskId, defs, english);
            default -> new Impact(
                    english ? "Will validate upload files for " + defs + " configuration items"
                            : "将校验 " + defs + " 个配置项的上传文件",
                    "validate:" + defs);
        };
    }

    /**
     * 发布影响面：MERGE 只报暂存写入；REPLACE 另报范围内既有删除。
     */
    private Impact stagingImpact(Long taskId, List<TaskItem> items, int defs, boolean english, String publishMode) {
        long rows = 0L;
        try {
            for (TaskItem item : items) {
                rows += this.stagingRowRepository.countByTaskIdAndDefCode(taskId, item.getDefCode());
            }
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("preflight-staging-impact-read")) {
                log.warn("publish impact could not read staged row count (treated as inestimable)", ex);
            }
            return new Impact(
                    english ? "Will publish " + defs + " configuration items" : "将发布 " + defs + " 个配置项",
                    "publish:" + defs + ":unknown");
        }
        if (!"REPLACE".equals(publishMode)) {
            String formatted = String.format(Locale.ROOT, "%,d", rows);
            return new Impact(
                    english ? "Will publish " + defs + " configuration items · " + formatted + " rows affected"
                            : "将发布 " + defs + " 个配置项 · 影响 " + formatted + " 行数据",
                    "publish:" + defs + ":" + rows);
        }
        return replaceImpact(taskId, items, defs, rows, english);
    }

    private Impact replaceImpact(Long taskId, List<TaskItem> items, int defs, long stagedRows, boolean english) {
        String formatted = String.format(Locale.ROOT, "%,d", stagedRows);
        ReplaceDeletionImpact deletion;
        try {
            deletion = countReplaceDeletions(taskId, items);
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("preflight-replace-impact-read")) {
                log.warn("publish replace impact could not count existing rows for deletion (treated as inestimable)", ex);
            }
            return new Impact(
                    english ? "Will publish " + defs + " configuration items · write/replace " + formatted
                            + " staged rows; the number of existing rows to delete in the replaced scopes is unknown"
                            : "将发布 " + defs + " 个配置项 · 写入/替换 " + formatted
                            + " 行暂存数据；范围内删除的既有数据行数未知",
                    "publish-replace:" + defs + ":" + stagedRows + ":unknown");
        }
        String deleted = String.format(Locale.ROOT, "%,d", deletion.deletedRows());
        return new Impact(
                english ? "Will publish " + defs + " configuration items · write/replace " + formatted
                        + " staged rows and delete " + deleted + " existing rows in the replaced scopes"
                        : "将发布 " + defs + " 个配置项 · 写入/替换 " + formatted + " 行暂存数据，范围内替换将删除 "
                        + deleted + " 行既有数据",
                "publish-replace:" + defs + ":" + stagedRows + ":" + deletion.deletedRows()
                        + ":" + deletion.protectedFact());
    }

    private record ReplaceDeletionImpact(long deletedRows, String protectedFact) {
    }

    private ReplaceDeletionImpact countReplaceDeletions(Long taskId, List<TaskItem> items) {
        if (this.definitionService == null || this.dataRowRepository == null) {
            throw new IllegalStateException("Replace impact counters are unavailable");
        }
        long deletedRows = 0L;
        MessageDigest protectedDigest = newSha256();
        for (TaskItem item : items) {
            String defCode = item.getDefCode();
            ConfigDefinition definition = this.definitionService.findByCode(defCode);
            List<ConfigStagingRow> staged = this.stagingRowRepository.findByTaskIdAndDefCode(taskId, defCode);
            deletedRows += countReplaceDeletions(defCode, scopeTypeOf(definition), staged, protectedDigest);
        }
        return new ReplaceDeletionImpact(deletedRows, toHex(protectedDigest.digest()));
    }

    private long countReplaceDeletions(String defCode, String scopeType, List<ConfigStagingRow> staged,
                                       MessageDigest protectedDigest) {
        Map<String, Set<String>> keptKeysByScope = new LinkedHashMap<>();
        LocalDateTime importedAt = staged.stream().map(ConfigStagingRow::getCreatedAt)
                .filter(java.util.Objects::nonNull).min(LocalDateTime::compareTo).orElse(null);
        for (ConfigStagingRow row : staged) {
            keptKeysByScope.computeIfAbsent(row.getScopeKey(), key -> new LinkedHashSet<>()).add(row.getRowKey());
        }
        long deletedRows = 0L;
        for (Map.Entry<String, Set<String>> entry : keptKeysByScope.entrySet()) {
            deletedRows += countReplaceDeletionsInScope(defCode, scopeType, entry.getKey(), entry.getValue(),
                    importedAt, protectedDigest);
        }
        return deletedRows;
    }

    private long countReplaceDeletionsInScope(String defCode, String scopeType, String scopeKey, Set<String> keptKeys,
                                              LocalDateTime importedAt, MessageDigest protectedDigest) {
        long deletedRows = 0L;
        for (int pageNo = 0; ; pageNo++) {
            Page<ConfigDataRow> page = this.dataRowRepository.findRowsInScopePaged(defCode, scopeType, scopeKey,
                    PageRequest.of(pageNo, 500));
            for (ConfigDataRow row : page.getContent()) {
                if (keptKeys.contains(row.getRowKey())) {
                    continue;
                }
                if (isProtected(row, importedAt)) {
                    updateProtectedFact(protectedDigest, row);
                    continue;
                }
                deletedRows++;
            }
            if (!page.hasNext()) {
                return deletedRows;
            }
        }
    }

    private static boolean isProtected(ConfigDataRow row, LocalDateTime importedAt) {
        return importedAt != null && row.getUpdatedAt() != null && !row.getUpdatedAt().isBefore(importedAt);
    }

    private static void updateProtectedFact(MessageDigest digest, ConfigDataRow row) {
        updateFactPart(digest, row.getDefCode());
        updateFactPart(digest, row.getScopeKey());
        updateFactPart(digest, row.getRowKey());
        updateFactPart(digest, String.valueOf(row.getVersion()));
        updateFactPart(digest, String.valueOf(row.getUpdatedAt()));
    }

    private static void updateFactPart(MessageDigest digest, String value) {
        byte[] bytes = String.valueOf(value).getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new CodedIllegalStateException(ErrorCodes.SHA256_UNAVAILABLE,
                    "SHA-256 is unavailable; cannot generate publish impact fingerprint", ex);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            hex.append(String.format(Locale.ROOT, "%02x", value));
        }
        return hex.toString();
    }

    private static String scopeTypeOf(ConfigDefinition definition) {
        return definition.getLevel() == ConfigDefinition.ConfigLevel.GLOBAL ? "GLOBAL"
                : definition.getLevel() == ConfigDefinition.ConfigLevel.REGION ? "REGION" : "PROJECT";
    }

    private Impact uploadImpact(Long taskId, int defs, boolean english) {
        Long rows = summedRows(taskId, IMPORT_FILE_TYPE);
        if (rows == null) {
            return new Impact(
                    english ? "Will write data for " + defs + " configuration items into staging"
                            : "将 " + defs + " 个配置项的数据写入暂存区",
                    "import:" + defs + ":unknown");
        }
        String formatted = String.format(Locale.ROOT, "%,d", rows);
        return new Impact(
                english ? "Will write data for " + defs + " configuration items into staging · " + formatted
                        + " rows involved"
                        : "将 " + defs + " 个配置项的数据写入暂存区 · 涉及 " + formatted + " 行",
                "import:" + defs + ":" + rows);
    }

    private Impact exportImpact(Long taskId, int defs, boolean english) {
        Long rows = summedRows(taskId, EXPORT_FILE_TYPE);
        if (rows == null) {
            return new Impact(
                    english ? "Will export " + defs + " configuration items" : "将导出 " + defs + " 个配置项",
                    "export:" + defs + ":unknown");
        }
        String formatted = String.format(Locale.ROOT, "%,d", rows);
        return new Impact(
                english ? "Will export " + defs + " configuration items · " + formatted + " rows involved"
                        : "将导出 " + defs + " 个配置项 · 涉及 " + formatted + " 行数据",
                "export:" + defs + ":" + rows);
    }

    /**
     * 该任务该类型文件的已知行数合计；一律取不到行数时返回 null（不把"未知"写成 0）。
     */
    private Long summedRows(Long taskId, String fileType) {
        long rows = 0L;
        boolean known = false;
        try {
            for (TaskFile file : this.taskFileRepository.findByTaskId(taskId)) {
                if (!fileType.equals(file.getFileType()) || file.getRowCount() == null) {
                    continue;
                }
                rows += file.getRowCount();
                known = true;
            }
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("preflight-file-impact-read")) {
                log.warn("impact could not read file row count (treated as inestimable)", ex);
            }
            return null;
        }
        return known ? rows : null;
    }

    // ── 指纹与小结 ──────────────────────────────────────────────────────────

    /**
     * 报告指纹（8 位十六进制）：对
     * {@code toolName + target + checks(code/pass/args) + impactFact + conditionFact + publishMode}
     * 的规范串取 sha256 —— 同一份预检结论必然同指纹，任一检查结论/影响面/条件事实变化即变号。
     *
     * <p><b>不直接吃展示文案</b>（本批收口）：{@code name}/{@code detail}/{@code impact}/{@code conditionSummary}
     * 的措辞随 {@link ReplyLanguage} 变，不直接参与哈希；若把新版展示文案额外加入哈希材料，英文请求在批准后
     * （复核线程 locale 可能为 zh）会被判 {@code PRECHECK_STALE}。既有 {@code checks[].args.reasons}
     * 仍按协议原样参与，校验方可从 {@code asMap()} 的 {@code checks[].code/args} 重算同一口径。
     */
    private static String reportHash(String toolName, Map<String, Object> target,
                                     List<PreflightReport.Check> checks, String impactFact, String conditionFact, String publishMode) {
        StringBuilder material = new StringBuilder("tool=").append(toolName);
        material.append("|target=").append(target);
        for (PreflightReport.Check check : checks) {
            material.append("|check=").append(check.code()).append(':').append(check.pass())
                    .append(':').append(check.args());
        }
        material.append("|impact=").append(impactFact);
        material.append("|condition=").append(conditionFact);
        material.append("|publishMode=").append(publishMode);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(material.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new CodedIllegalStateException(ErrorCodes.SHA256_UNAVAILABLE, "SHA-256 is unavailable; cannot generate precheck fingerprint", ex);
        }
    }

    /**
     * 通过时的预检依据（人读）：有新预检查就给出它的作业号，没有就说明"该项不依赖既往预检查"。
     */
    private static String describeFingerprint(Job precheck, Job.JobType jobType, boolean english) {
        if (precheck == null) {
            return jobType == Job.JobType.IMPORT || jobType == Job.JobType.PUBLISH
                    ? "" : english ? "This job does not depend on a previous precheck" : "该作业不依赖既往预检查";
        }
        return (english ? "Based on precheck job #" : "依据预检作业 #") + precheck.getId();
    }

    /**
     * 预检查结果指纹（4 位）：没有结果摘要时锚定作业号，"改了预检查就换号"的判据仍在。
     */
    private static String fingerprint4(String material) {
        String source = StringUtils.defaultIfBlank(material, "-");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(4);
            for (int i = 0; i < 2; i++) {
                hex.append(String.format("%02x", digest[i]));
            }
            return hex.append('…').toString();
        } catch (NoSuchAlgorithmException ex) {
            return "…";
        }
    }

    private static Map<String, Object> targetOf(Long taskId, Optional<Task> task) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("taskId", taskId == null ? null : String.valueOf(taskId));
        target.put("title", task.map(Task::getTitle).orElse(null));
        target.put("type", task.map(t -> String.valueOf(t.getType())).orElse(null));
        target.put("status", task.map(t -> String.valueOf(t.getStatus())).orElse(null));
        return target;
    }

    /**
     * 检查项参数（偶数位：键、值、键、值……；保持插入顺序，指纹因此稳定）。
     */
    private static Map<String, Object> argsOf(Object... keyValues) {
        Map<String, Object> args = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            String key = String.valueOf(keyValues[i]);
            Object value = keyValues[i + 1];
            if (value instanceof Number && ("taskId".equals(key) || "jobId".equals(key) || "workspaceTaskId".equals(key))) {
                value = String.valueOf(value);
            }
            args.put(key, value);
        }
        return args;
    }

    /**
     * 从工具入参取 {@code taskId}（缺失/非法一律 null，由"任务存在"检查如实失败）。
     */
    private static Long taskIdOf(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(argumentsJson);
            JsonNode taskId = node == null ? null : node.get("taskId");
            return taskId == null || taskId.isNull() ? null : taskId.asLong();
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 从入参取文本字段（缺失/非法一律 null）。
     */
    private static String argumentText(String argumentsJson, String field) {
        if (StringUtils.isBlank(argumentsJson)) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(argumentsJson);
            JsonNode value = node == null ? null : node.get(field);
            return value == null || value.isNull() ? null : value.asText();
        } catch (Exception ex) {
            return null;
        }
    }

    private ConflictException finalizedOf(Long taskId, Job.JobType jobType) {
        try {
            return this.jobService.finalizedConflict(taskId, jobType);
        } catch (ResourceNotFoundException ex) {
            return null; // 存在性由"任务存在"检查负责，这里不重复判
        }
    }

    /**
     * 本轮回答语言（与系统提示、错误体同一个取值点；缺失/异常一律中文）。
     */
    private static boolean isEnglish() {
        return ReplyLanguage.current().english();
    }

    // ── 报告 ────────────────────────────────────────────────────────────────

    /**
     * 一份只读预检报告（{@code {target, checks, impact, conditionSummary, publishMode, reportHash}}）。
     * {@link #asMap()} 是它的线上形态：进 {@code PendingToolCall.preflight} → 随
     * {@code suspended} / {@code confirm_request} 帧下发。
     */
    public record PreflightReport(boolean pass, Map<String, Object> target, List<Check> checks, String impact,
                                  String conditionSummary, String publishMode, String reportHash) {

        /**
         * 兼容构造器：{@code conditionSummary}/{@code publishMode} 之前的调用点无需改动。
         */
        public PreflightReport(boolean pass, Map<String, Object> target, List<Check> checks, String impact,
                               String reportHash) {
            this(pass, target, checks, impact, CONDITION_ALL, null, reportHash);
        }

        /**
         * 单项检查。
         *
         * <ul>
         * <li>{@code code}：稳定机器码（{@link CheckCode}），<b>协议面</b>；</li>
         * <li>{@code name}：人读名称（按本轮语言渲染，不参与指纹）；</li>
         * <li>{@code pass}：布尔结论；</li>
         * <li>{@code detail}：失败原因/通过依据（人读，按本轮语言渲染）；</li>
         * <li>{@code args}：结构化参数（如 {@code taskId}/{@code jobType}/{@code undecided}），<b>协议面</b>。</li>
         * </ul>
         */
        public record Check(String code, String name, boolean pass, String detail, Map<String, Object> args) {

            public Check {
                // 保留插入顺序（指纹按 args 的规范串计算，顺序必须稳定）；
                // 不用 Map.copyOf：它会拒绝 null 值并丢掉顺序（taskId 可为 null）。
                args = args == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(args));
            }

            /**
             * 兼容构造器：只给名称的旧调用点（码按名称反查，查不到用名称本身）。
             */
            public Check(String name, boolean pass, String detail) {
                this(codeOfName(name), name, pass, detail, Map.of());
            }
        }

        /**
         * 按当前或旧版中英文名称反查检查码（兼容构造器用；名称改词不影响已登记的码路径）。
         */
        private static String codeOfName(String name) {
            for (CheckCode code : CheckCode.values()) {
                if (code.label(false).equals(name) || code.label(true).equals(name)) {
                    return code.code();
                }
            }
            if (name == null) {
                return null;
            }
            return switch (name) {
                case "类型匹配", "Type matches" -> CheckCode.TYPE_MATCH.code();
                case "无在途作业", "No job in flight" -> CheckCode.NO_JOB_IN_FLIGHT.code();
                case "预检指纹新鲜", "Precheck fingerprint fresh" -> CheckCode.FRESH_PRECHECK.code();
                case "配置项齐备", "Definitions selected" -> CheckCode.HAS_ITEMS.code();
                case "目标一致", "Target consistent" -> CheckCode.TARGET_CONSISTENT.code();
                case "条件已决定", "Conditions decided" -> CheckCode.CONDITIONS_DECIDED.code();
                case "创建类型合法", "Create type valid" -> CheckCode.CREATE_TYPE.code();
                case "创建配置项合法", "Create definitions valid" -> CheckCode.CREATE_DEF_CODES.code();
                case "创建条件合法", "Create conditions valid" -> CheckCode.CREATE_CONDITIONS.code();
                default -> name;
            };
        }

        /**
         * 构造一个检查项（码 + 双语名称 + 参数 + 人读 detail）。
         */
        static Check check(CheckCode code, boolean pass, Map<String, Object> args, String detail) {
            return new Check(code.code(), code.label(isEnglish()), pass, StringUtils.defaultString(detail), args);
        }

        /**
         * 线上形态（固定键序：target → checks → impact → conditionSummary → publishMode → reportHash）。
         *
         * <p>AR-02 的<b>三项知情字段</b>只增这三项：{@code impact}（影响面）、
         * {@code conditionSummary}（条件摘要，后端算好）、{@code publishMode}（权威发布模式）。
         * 本批给每个检查项增 {@code code}/{@code args}（协议面；{@code name}/{@code detail} 保留为人读）。
         */
        public Map<String, Object> asMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("target", this.target);
            List<Map<String, Object>> rendered = new ArrayList<>(this.checks.size());
            for (Check check : this.checks) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("code", check.code());
                item.put("name", check.name());
                item.put("pass", check.pass());
                item.put("detail", check.detail());
                item.put("args", check.args());
                rendered.add(item);
            }
            out.put("checks", rendered);
            out.put("impact", this.impact);
            out.put("conditionSummary", this.conditionSummary);
            out.put("publishMode", this.publishMode);
            out.put("reportHash", this.reportHash);
            return out;
        }

        /**
         * 未通过项（人读文案的取材面）。
         */
        public List<Check> failures() {
            return this.checks.stream().filter(check -> !check.pass()).toList();
        }

        /**
         * 回给模型的人读文案：逐项列出未通过原因 + 明确的下一步（不是"失败了"，而是"改什么再试"）。
         * 确认门在这里<b>没有</b>被建立，模型应把它当成"这次没做成"向用户解释，而不是等一张卡。
         *
         * <p>按本轮 {@link ReplyLanguage} 渲染；检查码本身不翻译（模型按码分支）。
         */
        public String failureMessage() {
            boolean english = isEnglish();
            StringBuilder sb = new StringBuilder(english
                    ? "NOT APPROVED · NOT EXECUTED (preflight failed): this call did not enter the confirm gate and did "
                    + "not execute (the user was not asked to confirm). Failed checks:"
                    : NOT_APPROVED_NOT_EXECUTED + "（预检未通过）：本次未进入确认门、未执行"
                    + "（用户未被打扰确认）。未通过项：");
            List<Check> failed = failures();
            for (int i = 0; i < failed.size(); i++) {
                Check check = failed.get(i);
                sb.append('\n').append(i + 1).append(". ").append(check.code()).append(" / ")
                        .append(check.name()).append(english ? ": " : "：").append(check.detail());
            }
            sb.append(english
                    ? "\nFix the reasons above and retry (this failure is retryable); if data files changed, "
                    + "upload again and rerun precheck first."
                    : "\n请按上述原因修正后重试（该失败可重试）；如涉及数据文件变更，先重新上传并重跑预检查。");
            return sb.toString();
        }

    }
}
