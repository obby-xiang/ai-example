package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ReplyLanguage;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.common.jackson.JsonValues;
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
import com.example.configmgr.definition.service.ConfigScope;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.Strings;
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
import java.util.Objects;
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
 * <h2>协议口径</h2>
 * <ul>
 * <li><b>code + args 是协议面</b>：每个检查项带稳定机器码（{@link CheckCode}，如 {@code TASK_EXISTS}）
 * 与结构化参数（{@code args.taskId} 等）。前端/模型按码与参数分支，不解析中文长句；</li>
 * <li><b>展示文案不直接作为协议</b>：{@code name}/{@code detail}/{@code impact}/{@code configSummary}/
 * {@code conditionSummary}/{@link PreflightReport#failureMessage()} 都按本轮 {@link ReplyLanguage} 渲染
 * （既有语言体系，不新增翻译框架）；写错语言不会改变检查判定；</li>
 * <li><b>指纹不直接吃展示文案</b>：{@code reportHash} 由 toolName + target + 检查码/参数 +
 * 影响面/条件事实 + publishMode 决定。{@code name}/{@code detail} 不直接参与，既有 {@code checks.args}
 * 则按协议原样参与，不能为文案治理改值。批准发生在请求线程、执行前复核可能发生在另一线程（locale 不同），
 * 若把新版人读摘要额外纳入指纹，一次英文请求就会在复核时被判 {@code PRECHECK_STALE}。</li>
 * </ul>
 *
 * <h2>覆盖范围</h2>
 * 只认五个进确认门的工具（{@link AiToolNames.ConfirmTool} 的四个 {@code start_*} + {@code create_task}）。
 * 判定靠<b>工具名</b>而不是风险等级：测试/未来新增的 DANGER 工具不该被这里"顺手"改写行为
 * （{@link #isSupported(String)} 为 false 即完全跳过）。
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
        CREATE_CONDITIONS("筛选条件可用", "Filter conditions valid"),
        CREATE_CONTINUATION("续接目标可用", "Continuation target valid"),
        CREATE_CLEAR_DEFINITIONS("清空配置参数可用", "Clear-definitions flag valid");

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
     * 导出必须先走到 EXPORT 步（直接 start_export 不得绕过选择保存与筛选启动卡）。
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
     * 无有效影响信息时的安全空文案。
     */
    public static final String IMPACT_UNKNOWN = "";

    private static final String IMPORT_FILE_TYPE = "UPLOAD";

    private static final String EXPORT_FILE_TYPE = "EXPORT";

    private static final int REPLACE_IMPACT_PAGE_SIZE = 500;

    private static final int REPLACE_IMPACT_MAX_PAGES = 100;

    private static final int REPLACE_IMPACT_MAX_ROWS = 50_000;

    private static final ObjectWriter CANONICAL_JSON = AiJsonUtils.OBJECT_MAPPER.writer()
            .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /**
     * 检查项里按 Long ID 规范化输出的键（值必须是数学精确整数，见 {@link #argsOf}）。
     */
    private static final Set<String> ID_ARG_KEYS = Set.of("taskId", "jobId", "workspaceTaskId", "continuationOfTaskId");

    private final JobService jobService;

    private final TaskFileRepository taskFileRepository;

    private final ConfigStagingRowRepository stagingRowRepository;

    @Autowired(required = false)
    private ConfigDataRowRepository dataRowRepository;

    private ExportFilterSchemaService exportFilterSchemaService;

    private ExportFilterConditionValidator exportFilterConditionValidator;

    private ExportFilterOptionService exportFilterOptionService;

    private ExportFilterDraftStore exportFilterDraftStore;

    @Autowired(required = false)
    public void setExportFilterSchemaService(ExportFilterSchemaService schemaService) {
        this.exportFilterSchemaService = schemaService;
    }

    @Autowired(required = false)
    public void setExportFilterConditionValidator(ExportFilterConditionValidator conditionValidator) {
        this.exportFilterConditionValidator = conditionValidator;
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
     * 该工具是否走预检（{@link AiToolNames.ConfirmTool} 的四个作业工具 + {@code create_task}）。
     */
    public static boolean isSupported(String toolName) {
        if (AiToolNames.ConfirmTool.of(toolName).isPresent()) {
            return true;
        }
        return Strings.CS.equals(TOOL_CREATE_TASK, toolName);
    }

    public String prepareExport(String sessionId, String runId, String argumentsJson, AiContext context) {
        try {
            if (this.exportFilterSchemaService == null || this.exportFilterDraftStore == null) {
                throw new IllegalStateException("Export filter form is not configured");
            }
            Long taskId = taskIdOf(argumentsJson);
            Task task = this.jobService.findTask(taskId)
                    .orElseThrow(() -> new IllegalArgumentException("Export task does not exist"));
            ExportFilterDraftStore.Draft current = this.exportFilterDraftStore.read(sessionId, runId);
            if (this.exportFilterConditionValidator == null) {
                throw new IllegalStateException("Export filter validation is unavailable");
            }
            List<ExportJobInput.Item> items = mergeCreateConditions(exportItems(task, current), current, context);
            items = this.exportFilterConditionValidator.sanitizeDraftItems(items);
            ExportFilterDraftStore.Draft draft = this.exportFilterDraftStore.write(sessionId, runId, items);
            try {
                ObjectNode arguments = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
                arguments.set("items", AiJsonUtils.OBJECT_MAPPER.valueToTree(draft.items()));
                arguments.set("currentValues", AiJsonUtils.OBJECT_MAPPER.valueToTree(draft.items()));
                arguments.set("schema", AiJsonUtils.OBJECT_MAPPER.valueToTree(exportSchema(task)));
                arguments.put("taskId", String.valueOf(taskId));
                arguments.put("revision", String.valueOf(draft.revision()));
                arguments.put("fingerprint", exportFingerprint(taskId, draft.items()));
                return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(arguments);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to create export filter form", ex);
            }
        } catch (RuntimeException ex) {
            throw RunContextRefresher.exportFilterDraftWriteFailure(context, ex);
        }
    }

    public static String exportFingerprint(long taskId, List<ExportJobInput.Item> items) {
        try {
            return "sha256:" + DigestUtils.sha256Hex(taskId + "\n" + CANONICAL_JSON.writeValueAsString(items));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to fingerprint export filter values", ex);
        }
    }

    /**
     * 读取挂起的导出草稿入参：{@code taskId}/{@code revision} 只接受十进制整数文本或数学精确整数。
     *
     * <p>小数（如 {@code 1.9}）、布尔、缺失、超出 Long 范围一律按"待决输入非法"失败关闭，
     * 不做 {@code asLong()} 式截断 —— 截断会把"任务 1 的一半"当成任务 1、把旧版本当成新版本。
     */
    public static ExportJobInput readExportInput(String argumentsJson) {
        try {
            JsonNode arguments = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
            List<ExportJobInput.Item> items = AiJsonUtils.OBJECT_MAPPER.convertValue(arguments.path("items"),
                    new TypeReference<List<ExportJobInput.Item>>() {
                    });
            Long taskId = JsonValues.longValueExact(arguments.path("taskId"));
            Long revision = JsonValues.longValueExact(arguments.path("revision"));
            if (taskId == null || revision == null) {
                throw new IllegalArgumentException("taskId and revision must be decimal integers within Long range");
            }
            return new ExportJobInput(taskId, items, revision, arguments.path("fingerprint").asText());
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
            ObjectNode arguments = (ObjectNode) AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
            Long parsedTaskId = JsonValues.longValueExact(arguments.path("taskId"));
            if (parsedTaskId == null) {
                throw new IllegalArgumentException("taskId must be a decimal integer within Long range");
            }
            ExportJobInput input = confirmedExportInput(parsedTaskId, confirmed);
            arguments.set("items", AiJsonUtils.OBJECT_MAPPER.valueToTree(input.items()));
            arguments.set("currentValues", AiJsonUtils.OBJECT_MAPPER.valueToTree(input.items()));
            arguments.put("taskId", String.valueOf(parsedTaskId));
            arguments.put("revision", String.valueOf(input.revision()));
            arguments.put("fingerprint", input.fingerprint());
            return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(arguments);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to update confirmed export filter values", ex);
        }
    }

    public void refreshConfirmedExport(PendingToolCall pending, AiContext context,
                                       ExportFilterDraftStore.Draft confirmed, ExportStepPolicy exportStepPolicy) {
        pending.setArguments(confirmedExportArguments(pending.getArguments(), confirmed));
        PreflightReport refreshed = inspect(pending.getName(), pending.getArguments(), context, exportStepPolicy);
        if (!refreshed.pass()) {
            throw new IllegalStateException("Confirmed export preflight failed");
        }
        pending.setPreflight(refreshed.asMap());
    }

    /**
     * 创建条件保留到选择完成：已有草案没有该配置条目时，按任务实际 defCodes 重建预填；
     * 已有条目（含用户清空的空条件）保持权威，不被创建条件覆盖。
     */
    private List<ExportJobInput.Item> mergeCreateConditions(List<ExportJobInput.Item> items,
                                                            ExportFilterDraftStore.Draft current, AiContext context) {
        Object raw = context == null || context.getExtra() == null ? null
                : context.getExtra().get(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
        if (raw == null || CollectionUtils.isEmpty(items)) {
            return items;
        }
        JsonNode conditions = parseObject(String.valueOf(raw));
        if (conditions == null || !conditions.isObject()) {
            return items;
        }
        List<String> missing = items.stream().map(ExportJobInput.Item::defCode)
                .filter(defCode -> !hasDraftItem(current, defCode)).toList();
        if (CollectionUtils.isEmpty(missing)) {
            return items;
        }
        Map<String, Map<String, Object>> rebuilt = new LinkedHashMap<>();
        for (ExportJobInput.Item item : this.exportFilterConditionValidator.buildDraftItems(missing, conditions)) {
            rebuilt.put(item.defCode(), item.conditions());
        }
        List<ExportJobInput.Item> merged = new ArrayList<>(CollectionUtils.size(items));
        for (ExportJobInput.Item item : items) {
            merged.add(hasDraftItem(current, item.defCode()) ? item
                    : new ExportJobInput.Item(item.defCode(), rebuilt.getOrDefault(item.defCode(), Map.of())));
        }
        return merged;
    }

    private static boolean hasDraftItem(ExportFilterDraftStore.Draft current, String defCode) {
        return current != null && CollectionUtils.isNotEmpty(current.items())
                && current.items().stream().anyMatch(item -> item != null && Strings.CS.equals(defCode, item.defCode()));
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
                if (Strings.CS.equals(defCode, item.defCode())) {
                    return item.conditions();
                }
            }
        }
        return Map.of();
    }

    private List<Map<String, Object>> exportSchema(Task task) {
        List<Map<String, Object>> schema = new ArrayList<>();
        for (TaskItem item : CollectionUtils.emptyIfNull(task.getItems())) {
            List<ExportFilterDefinition> definitions = this.exportFilterSchemaService.schemaFor(item.getDefCode());
            if (CollectionUtils.isEmpty(definitions)) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("defCode", item.getDefCode());
            entry.put("defName", StringUtils.defaultIfBlank(
                    this.exportFilterSchemaService.displayNameFor(item.getDefCode()), item.getDefCode()));
            entry.put("level", this.exportFilterSchemaService.levelFor(item.getDefCode()));
            entry.put("fields", exportFields(definitions));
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
            if (definition.optionProvider() != null
                    && !Strings.CS.equals(TaxUnitCatalog.COMMON_FIELD_CODE, definition.key())) {
                field.put("options", this.exportFilterOptionService.options(definition.optionProvider()));
            }
            fields.add(field);
        }
        return fields;
    }

    /**
     * 导出步骤放行策略：普通模型直调只认执行步骤；宿主在配置选择刚持久化后的窄路径额外允许
     * {@code SELECT_DEFS + items 非空}，避免提前推进步骤。
     */
    public enum ExportStepPolicy {
        EXPORT_ONLY,
        HOST_AFTER_DEFINITION_SELECTION
    }

    /**
     * 跑一次只读预检（带本轮工作区上下文）。调用方只对 {@link #isSupported(String)} 为真的工具调用本方法。
     *
     * @param context 本轮冻结的工作区上下文；{@code null} = 无工作区（旧调用点/直调测试）。
     *                用于"目标一致"检查：任务 {@code taskId} 必须与工作区绑定任务一致，
     *                把执行前的 {@code ToolTargetResolver} 判据前移一份（执行前复核仍保留）。
     */
    public PreflightReport inspect(String toolName, String argumentsJson, AiContext context) {
        return inspect(toolName, argumentsJson, context, ExportStepPolicy.EXPORT_ONLY);
    }

    /**
     * 跑一次只读预检（带本轮工作区上下文与导出步骤放行策略）。
     *
     * @param exportStepPolicy 仅对 {@code start_export} 生效；普通模型直调必须使用
     *                         {@link ExportStepPolicy#EXPORT_ONLY}
     */
    public PreflightReport inspect(String toolName, String argumentsJson, AiContext context,
                                   ExportStepPolicy exportStepPolicy) {
        if (Strings.CS.equals(TOOL_CREATE_TASK, toolName)) {
            return inspectCreate(argumentsJson, context);
        }
        boolean english = isEnglish();
        AiToolNames.ConfirmTool confirmTool = AiToolNames.ConfirmTool.of(toolName)
                .orElseThrow(() -> new CodedIllegalArgumentException(ErrorCodes.TOOL_NOT_PREFLIGHTABLE,
                        "Tool " + toolName + " is outside the preflight scope (see isSupported)"));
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

        if (Strings.CS.equals(TOOL_EXPORT, toolName)) {
            checks.add(exportStepCheck(taskId, task.orElse(null), exportStepPolicy, english));
            checks.add(exportDraftConditionCheck(taskId, argumentsJson, english));
        }

        Task present = task.orElse(null);
        String publishMode = publishModeOf(jobType, present, context);
        Impact impact = impactOf(toolName, taskId, present, english, publishMode);
        ConditionView conditions = Strings.CS.equals(TOOL_EXPORT, toolName) ? exportConditionView(argumentsJson, english)
                : new ConditionView("", "none");
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String reportHash = reportHash(toolName, target, checks, impact.fact(), conditions.fact(), publishMode);
        return new PreflightReport(pass, target, checks, impact.text(), null, conditions.text(), publishMode,
                reportHash);
    }

    /**
     * {@code create_task} 的专用预检：判"创建参数可用"。
     *
     * <p>新建入参没有 {@code taskId}，四项作业判据不适用；continuation 则只读当前任务，
     * 条件摘要与影响面认任务条目事实，不用新入参覆盖。单轮上限与宿主幂等由
     * {@code TaskService#createIdempotent} 负责（模型重试/并发/重复确认都收敛到同一结果）。
     * 预检本身仍只读：不建任务、不写库。
     *
     * <h2>结构化 {@code defCodes} 必须由宿主校验</h2>
     * {@code create_task} 的 {@code defCodes} 会经 {@code RunContextRefresher} 写成
     * "配置选择卡预选候选"（{@code taskSlots.defCodes}）。若候选来自模型拼出的编码而未校验，
     * 等于让<b>模型参数直接成为宿主事实</b>（不存在的编码会一路成为"已知"，直到保存才 400）。
     * 因此创建预检逐个调 {@link DefinitionService#findByCode}（见 {@code checkCreateDefCodes}）：
     * <ul>
     * <li>全部存在 ⇒ 通过，且编码写进 {@code target.defCodes}、{@code CREATE_DEF_CODES.args}、
     *     影响面文案与报告指纹（确认卡上看到的就是被校验过的那一组）；</li>
     * <li>任一不存在/形状非法/校验器缺失 ⇒ <b>预检失败</b>，不进入确认门、不创建（fail-closed）；</li>
     * <li>NEW 未传 {@code defCodes} ⇒ <b>预检失败</b>；续接缺失/null/空数组且未清空 ⇒ 不修改、不产生检查；
     *     只有 {@code clearDefinitions=true} 才是明确空候选（无候选可校验）。</li>
     * </ul>
     * 执行前复核（{@code verifyApprovedReport}）会重跑本方法：批准与执行之间定义被删 ⇒ 指纹变化 ⇒
     * 要求重新确认，不会带着过期候选创建。
     *
     * <p>{@code openWizard} 以省略 = true 归一化后写入 target 与 reportHash，批准与执行看到的是同一份
     * 自动打开意图；非布尔值按 false 处理，不把未知值当成允许自动打开。
     */
    private PreflightReport inspectCreate(String argumentsJson, AiContext context) {
        CreateInputs create = createInputs(argumentsJson, context);
        List<PreflightReport.Check> checks = createTargetChecks(create);
        DefCodes requested = applyCreateDefCodeCheck(argumentsJson, create, checks);
        boolean clear = applyClearDefinitionsCheck(argumentsJson, create, requested, checks);
        ConditionsRequest requestedConditions = applyCreateConditionsCheck(argumentsJson, create, checks);
        List<String> defCodes = requested.codes();
        List<String> summaryDefCodes = create.continuationTask() == null ? defCodes
                : TaskService.effectiveDefinitionCodes(create.continuationTask(),
                requested.isPresent() ? defCodes : null, clear);
        CreateImpact impact = renderCreateImpact(argumentsJson, create.type(), create.title(), defCodes,
                requestedConditions, create.continuationTask(), create.english());
        String configSummary = createConfigSummary(requested, create.continuationTask(), clear, create.english());
        String conditionSummary = createConditionSummary(requestedConditions, create.type(), summaryDefCodes,
                create.english());
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String reportHash = reportHash(TOOL_CREATE_TASK, create.target(), checks, impact.fact(),
                impact.conditionFact(), null);
        return new PreflightReport(pass, create.target(), checks, impact.text(), configSummary, conditionSummary,
                null, reportHash);
    }

    /**
     * 解析创建参数并解析续接目标：续接成功时类型/标题/taskId 以目标任务为准。
     */
    private CreateInputs createInputs(String argumentsJson, AiContext context) {
        boolean english = isEnglish();
        Map<String, Object> target = new LinkedHashMap<>();
        String type = argumentText(argumentsJson, "type");
        String title = argumentText(argumentsJson, "title");
        boolean typeValid = "EXPORT".equalsIgnoreCase(type) || "IMPORT".equalsIgnoreCase(type);
        Task.TaskType requestedType = typeValid
                ? Task.TaskType.valueOf(StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT)) : null;
        target.put("type", typeValid ? StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT) : null);
        target.put("title", title);
        target.put("openWizard", RunContextRefresher.openWizard(argumentsJson));
        ContinuationRequest continuationRequest = continuationRequest(argumentsJson);
        ContinuationTarget continuation = continuationTarget(continuationRequest, context, requestedType, english);
        Task continuationTask = continuation.task();
        if (continuationTask != null) {
            target.put("taskId", String.valueOf(continuationTask.getId()));
            target.put("type", continuationTask.getType().name());
            target.put("title", continuationTask.getTitle());
        }
        return new CreateInputs(english, target, type, title, typeValid, continuationRequest, continuation,
                continuationTask);
    }

    /**
     * 类型与续接目标检查；两者决定 target 的身份，必须先于配置/条件事实进入报告。
     */
    private List<PreflightReport.Check> createTargetChecks(CreateInputs create) {
        List<PreflightReport.Check> checks = new ArrayList<>(3);
        checks.add(PreflightReport.check(CheckCode.CREATE_TYPE, create.typeValid(), argsOf("type", create.type()),
                create.typeValid() ? "" : create.english()
                        ? "Illegal task type: " + create.type() + " (EXPORT / IMPORT only)"
                        : "任务类型不合法：" + create.type() + "（只支持 EXPORT / IMPORT）"));
        if (create.continuationRequest().isPresent()) {
            checks.add(PreflightReport.check(CheckCode.CREATE_CONTINUATION,
                    StringUtils.isEmpty(create.continuation().failure()),
                    argsOf("continuationOfTaskId", create.continuationRequest().taskId()),
                    create.continuation().failure()));
        }
        return checks;
    }

    private DefCodes applyCreateDefCodeCheck(String argumentsJson, CreateInputs create,
                                             List<PreflightReport.Check> checks) {
        DefCodes requested = defCodesOf(argumentsJson);
        PreflightReport.Check defCodeCheck = checkCreateDefCodes(requested,
                create.continuationRequest().isPresent(), create.english());
        if (defCodeCheck != null) {
            if (!CollectionUtils.isEmpty(requested.codes()) || requested.isInvalid()) {
                create.target().put("defCodes", requested.codes());
            }
            checks.add(defCodeCheck);
        }
        return requested;
    }

    /**
     * 明确清空只允许续接、且不能与非空 defCodes 同时出现；返回归一后的清空标志。
     */
    private boolean applyClearDefinitionsCheck(String argumentsJson, CreateInputs create, DefCodes requested,
                                               List<PreflightReport.Check> checks) {
        ClearDefinitions clearDefinitions = clearDefinitionsOf(argumentsJson);
        boolean clear = clearDefinitions.isPresent() && clearDefinitions.isValue();
        if (clear) {
            create.target().put("clearDefinitions", true);
        }
        if (clearDefinitions.isInvalid() || clear) {
            String failure = clearDefinitionsFailure(clearDefinitions, create, requested);
            checks.add(PreflightReport.check(CheckCode.CREATE_CLEAR_DEFINITIONS, StringUtils.isEmpty(failure),
                    argsOf("clearDefinitions", clear), failure));
        }
        return clear;
    }

    private String clearDefinitionsFailure(ClearDefinitions clearDefinitions, CreateInputs create,
                                           DefCodes requested) {
        boolean english = create.english();
        if (clearDefinitions.isInvalid()) {
            return english ? "clearDefinitions must be a boolean" : "clearDefinitions 必须是布尔值";
        }
        if (!create.continuationRequest().isPresent()) {
            return english ? "clearDefinitions is only allowed when continuing an existing task"
                    : "clearDefinitions 只允许在续接当前任务时使用";
        }
        if (requested.isPresent() && !CollectionUtils.isEmpty(requested.codes())) {
            return english ? "clearDefinitions=true conflicts with non-empty defCodes"
                    : "clearDefinitions=true 与非空 defCodes 冲突";
        }
        return "";
    }

    private ConditionsRequest applyCreateConditionsCheck(String argumentsJson, CreateInputs create,
                                                         List<PreflightReport.Check> checks) {
        ConditionsRequest requestedConditions = conditionsOf(argumentsJson);
        if (requestedConditions.isPresent()) {
            create.target().put("conditions", conditionsMap(requestedConditions.node()));
        }
        if (!create.continuationRequest().isPresent() && "EXPORT".equalsIgnoreCase(create.type())
                && !requestedConditions.isPresent()) {
            checks.add(PreflightReport.check(CheckCode.CREATE_CONDITIONS, false, argsOf(),
                    create.english()
                            ? "NEW EXPORT create_task must pass conditions explicitly (use {} when there is no filter)"
                            : "NEW 导出任务必须显式传 conditions（无筛选传 {}）"));
        }
        return requestedConditions;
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

    private PreflightReport.Check checkCreateDefCodes(DefCodes requested, boolean continuationRequested, boolean english) {
        // 结构化 defCodes：宿主校验通过后才允许成为"已知配置"候选
        List<String> defCodes = requested.codes();
        if (!requested.isPresent()) {
            if (continuationRequested) {
                // 续接省略/null = 不修改配置（空数组在下方同样不产生检查）。
                return null;
            }
            return PreflightReport.check(CheckCode.CREATE_DEF_CODES, false, argsOf("defCodes", "missing"),
                    english
                            ? "NEW create_task must pass defCodes explicitly (use [] when none)"
                            : "NEW 创建任务必须显式传 defCodes（没有配置时传 []）");
        }
        if (!requested.isInvalid() && CollectionUtils.isEmpty(defCodes)) {
            // 空数组没有可校验项；NEW 由选择卡默认全选，续接按无修改处理（清空只由 clearDefinitions 表达）。
            return null;
        }
        if (!requested.isInvalid()) {
            return knownDefCodesCheck(defCodes, english);
        }
        if (requested.isPresent()) {
            return invalidDefCodesCheck(defCodes, english);
        }
        return null;
    }

    private PreflightReport.Check knownDefCodesCheck(List<String> defCodes, boolean english) {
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
            valid = CollectionUtils.isEmpty(missing);
            if (!valid) {
                detail = english
                        ? "Unknown configuration items: " + StringUtils.join(missing, ", ")
                        + "; choose existing configuration items before creating the task"
                        : "配置项不存在：" + StringUtils.join(missing, ", ") + "；请选择存在的配置项后再创建";
            }
        }
        return PreflightReport.check(CheckCode.CREATE_DEF_CODES, valid,
                argsOf("defCodes", defCodes, "missing", missing), detail);
    }

    private PreflightReport.Check invalidDefCodesCheck(List<String> defCodes, boolean english) {
        // 形状非法（非字符串数组/含空编码）：同样不得创建
        String invalidDetail;
        if (english) {
            invalidDetail = CollectionUtils.isEmpty(defCodes)
                    ? "The configuration item code list must not be empty (task not created)"
                    : "Configuration item codes must not be blank or invalid (task not created)";
        } else {
            invalidDetail = CollectionUtils.isEmpty(defCodes)
                    ? "配置项编码列表不能为空（本次未创建）"
                    : "配置项编码不能为空或包含无效内容（本次未创建）";
        }
        return PreflightReport.check(CheckCode.CREATE_DEF_CODES, false,
                argsOf("defCodes", defCodes, "missing", defCodes), invalidDetail);
    }

    private record CreateImpact(String text, String fact, String conditionFact) {
    }

    /**
     * {@code create_task} 预检的已解析入参：target 在三类检查间共享，续接时身份以目标任务为准。
     */
    private record CreateInputs(boolean english, Map<String, Object> target, String type, String title,
                                boolean typeValid, ContinuationRequest continuationRequest,
                                ContinuationTarget continuation, Task continuationTask) {
    }

    private CreateImpact renderCreateImpact(String argumentsJson, String type, String title, List<String> defCodes,
                                            ConditionsRequest requestedConditions, Task continuationTask, boolean english) {
        ConditionView continued = continuationTask == null ? null : continuationConditionViewOf(continuationTask);
        CreateImpact impact = continuationTask != null
                ? renderContinuationImpact(continuationTask, continued, english)
                : renderNewImpact(type, title, defCodes, requestedConditions, english);
        if (RunContextRefresher.openWizard(argumentsJson)) {
            return impact;
        }
        return new CreateImpact(impact.text() + (english ? " (the wizard will not open automatically)"
                : "（不自动打开向导）"), impact.fact(), impact.conditionFact());
    }

    private CreateImpact renderContinuationImpact(Task task, ConditionView continued, boolean english) {
        String title = task.getTitle();
        String text = english
                ? "Will continue " + task.getType() + " task #" + task.getId()
                + (StringUtils.isBlank(title) ? "" : " \"" + StringUtils.trim(title) + "\"")
                + "; configuration or condition differences will be merged into the selection and filter cards"
                : "将续接 " + task.getType() + " 任务 #" + task.getId()
                + (StringUtils.isBlank(title) ? "" : "「" + StringUtils.trim(title) + "」")
                + "；本次配置/条件更新会刷新选择与筛选卡，提交后继续";
        String fact = "continue:" + task.getType() + ":" + task.getId() + ":" + StringUtils.defaultString(title);
        return new CreateImpact(text, fact, continued.fact());
    }

    private CreateImpact renderNewImpact(String type, String title, List<String> defCodes,
                                         ConditionsRequest requested, boolean english) {
        boolean typeValid = "EXPORT".equalsIgnoreCase(type) || "IMPORT".equalsIgnoreCase(type);
        String label = typeValid ? StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT)
                : english ? "unknown type" : "未知类型";
        String codesText = CollectionUtils.isEmpty(defCodes) ? ""
                : english ? " · configuration items: " + StringUtils.join(defCodes, ", ")
                : " · 配置项：" + StringUtils.join(defCodes, "、");
        String text = english ? "Will create a " + label + " task"
                + (StringUtils.isBlank(title) ? "" : " \"" + StringUtils.trim(title) + "\"") + codesText
                : "将创建 " + label + " 任务" + (StringUtils.isBlank(title) ? "" : "「" + StringUtils.trim(title) + "」") + codesText;
        String fact = "create:" + (typeValid ? StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT) : "-") + ":"
                + StringUtils.defaultString(title) + ":" + StringUtils.join(defCodes, ",")
                + (requested.isPresent() ? ":" + requested.node() : "");
        return new CreateImpact(text, fact, "create:none");
    }

    /**
     * 创建摘要的配置行：新建按本次参数，续接展示当前集合与本次最终候选。
     * 无事实时统一“暂未确定”；不推断“全部配置项”，也不读页面选择状态。
     */
    private String createConfigSummary(DefCodes requested, Task continuationTask, boolean clear, boolean english) {
        if (requested.isInvalid()) {
            return notDetermined(english);
        }
        List<String> requestedCodes = requested.codes();
        if (continuationTask == null) {
            return renderConfigCodes(requestedCodes, english);
        }
        List<String> currentCodes = taskDefCodes(continuationTask);
        String current = renderConfigCodes(currentCodes, english);
        if (!clear && (!requested.isPresent() || CollectionUtils.isEmpty(requestedCodes))) {
            return (english ? "Current: " : "当前：") + current;
        }
        List<String> candidate = TaskService.effectiveDefinitionCodes(continuationTask,
                requested.isPresent() ? requestedCodes : null, clear);
        String candidateText = CollectionUtils.isEmpty(candidate) ? (english ? "(empty)" : "（空）")
                : renderConfigCodes(candidate, english);
        return (english ? "Current: " : "当前：") + current
                + (english ? "; this request: " : "；本次候选：") + candidateText;
    }

    private String renderConfigCodes(List<String> codes, boolean english) {
        if (CollectionUtils.isEmpty(codes)) {
            return notDetermined(english);
        }
        List<String> parts = new ArrayList<>(CollectionUtils.size(codes));
        for (String code : codes) {
            parts.add(configSummaryPart(code, english));
        }
        return StringUtils.join(parts, "、");
    }

    private static List<String> taskDefCodes(Task task) {
        List<String> codes = new ArrayList<>();
        for (TaskItem item : CollectionUtils.emptyIfNull(task.getItems())) {
            if (item != null && StringUtils.isNotBlank(item.getDefCode())) {
                codes.add(item.getDefCode());
            }
        }
        return codes;
    }

    private String configSummaryPart(String code, boolean english) {
        String name = null;
        if (this.exportFilterSchemaService != null) {
            try {
                name = this.exportFilterSchemaService.displayNameFor(code);
            } catch (RuntimeException ex) {
                log.warn("could not resolve export filter field display name; falling back to the field code "
                        + "fieldCode={}", code, ex);
                name = null;
            }
        }
        if (StringUtils.isBlank(name)) {
            return code;
        }
        String trimmedName = StringUtils.trim(name);
        if (Strings.CS.equals(code, trimmedName)) {
            return code;
        }
        return english ? code + " (" + trimmedName + ")" : code + "（" + trimmedName + "）";
    }

    /**
     * 创建摘要的条件行：只读 {@code {fields:[{fieldCode,operator,value,defCode?}]}} 的展示解析。
     * 不做 normalize、不新增通过/拒绝结论；缺失、空、未知字段/算子或畸形值统一“暂未确定”。
     */
    private String createConditionSummary(ConditionsRequest requested, String type,
                                          List<String> defCodes, boolean english) {
        if (!"EXPORT".equalsIgnoreCase(type) || !requested.isPresent()) {
            return notDetermined(english);
        }
        JsonNode node = requested.node();
        JsonNode fields = node == null ? null : node.get("fields");
        if (fields == null || !fields.isArray() || fields.isEmpty()) {
            return notDetermined(english);
        }
        List<String> clauses = new ArrayList<>(fields.size());
        for (JsonNode entry : fields) {
            String clause = conditionSummaryClause(entry, defCodes, english);
            if (clause == null) {
                return notDetermined(english);
            }
            clauses.add(clause);
        }
        return StringUtils.join(clauses, english ? "; " : "；");
    }

    private String conditionSummaryClause(JsonNode entry, List<String> defCodes, boolean english) {
        if (entry == null || !entry.isObject()) {
            return null;
        }
        JsonNode fieldCodeNode = entry.get("fieldCode");
        if (fieldCodeNode != null && !fieldCodeNode.isNull() && !fieldCodeNode.isTextual()) {
            return null;
        }
        String operator = conditionOperator(entry);
        if (operator == null) {
            return null;
        }
        String label = conditionEntryLabel(entry, defCodes);
        if (label == null) {
            return null;
        }
        String operatorLabel = ConditionOperators.label(operator, english);
        if (!ConditionOperators.takesValue(operator)) {
            return label + " " + operatorLabel;
        }
        List<String> values = conditionValues(entry.get("value"));
        if (CollectionUtils.isEmpty(values)) {
            return null;
        }
        String joined = StringUtils.join(values, english ? ", " : "、");
        if (Strings.CS.equals("EQ", operator) || Strings.CS.equals("IN", operator)) {
            return label + (english ? ": " : "：") + joined;
        }
        return label + " " + operatorLabel + " " + joined;
    }

    private String conditionOperator(JsonNode entry) {
        JsonNode operatorNode = entry.get("operator");
        if (operatorNode == null || !operatorNode.isTextual()
                || !ConditionOperators.isKnown(operatorNode.asText())) {
            return null;
        }
        return ConditionOperators.normalize(operatorNode.asText());
    }

    private String conditionEntryLabel(JsonNode entry, List<String> defCodes) {
        JsonNode fieldCodeNode = entry.get("fieldCode");
        // 未指定字段的条件项按公共计税单元展示（与创建阶段解析同一口径）
        String fieldCode = fieldCodeNode == null || fieldCodeNode.isNull()
                || StringUtils.isBlank(fieldCodeNode.asText())
                ? TaxUnitCatalog.COMMON_FIELD_CODE : StringUtils.trim(fieldCodeNode.asText());
        String entryDefCode = null;
        if (entry.hasNonNull("defCode")) {
            JsonNode defCodeNode = entry.get("defCode");
            if (!defCodeNode.isTextual() || StringUtils.isBlank(defCodeNode.asText())) {
                return null;
            }
            entryDefCode = StringUtils.trim(defCodeNode.asText());
        }
        return conditionFieldLabel(fieldCode, entryDefCode, defCodes);
    }

    private String conditionFieldLabel(String fieldCode, String entryDefCode, List<String> defCodes) {
        if (this.exportFilterSchemaService == null) {
            return null;
        }
        List<String> candidates = new ArrayList<>();
        if (StringUtils.isNotBlank(entryDefCode)) {
            if (!defCodes.contains(entryDefCode)) {
                return null;
            }
            candidates.add(entryDefCode);
        } else {
            candidates.addAll(defCodes);
        }
        for (String defCode : candidates) {
            LabelLookup lookup = schemaLabelFor(fieldCode, defCode);
            if (lookup.isFound()) {
                return lookup.label();
            }
        }
        if (StringUtils.isNotBlank(entryDefCode)) {
            // 指明了配置项却查不到：保持 fail-closed，不回退公共筛选。
            return null;
        }
        return commonFilterLabel(fieldCode);
    }

    /**
     * 在单个候选配置项的 schema 中查找字段标签；命中即返回（label 为 null 也算命中并停止搜索）。
     */
    private LabelLookup schemaLabelFor(String fieldCode, String candidate) {
        try {
            for (ExportFilterDefinition definition : this.exportFilterSchemaService.schemaFor(candidate)) {
                if (Strings.CS.equals(fieldCode, definition.key())) {
                    return new LabelLookup(true, definition.label());
                }
            }
        } catch (RuntimeException ex) {
            // 该配置取不到 schema：继续尝试其他候选，不用字段编码冒充标签
            if (LogSampling.canAcquire("preflight-schema-candidate")) {
                log.warn("could not read export filter schema for a defCode candidate; continuing", ex);
            }
        }
        return new LabelLookup(false, null);
    }

    private String commonFilterLabel(String fieldCode) {
        try {
            List<ExportFilterDefinition> commonFilters = this.exportFilterSchemaService.commonFilters();
            if (CollectionUtils.isEmpty(commonFilters)) {
                return null;
            }
            for (ExportFilterDefinition definition : commonFilters) {
                if (definition != null && Strings.CS.equals(fieldCode, definition.key())) {
                    return definition.label();
                }
            }
        } catch (RuntimeException ex) {
            // 公共筛选取不到：保持“暂未确定”
            if (LogSampling.canAcquire("preflight-schema-candidate")) {
                log.warn("could not read common export filter schema; keeping the field label undetermined", ex);
            }
        }
        return null;
    }

    private record LabelLookup(boolean isFound, String label) {
    }

    private static List<String> conditionValues(JsonNode valueNode) {
        if (valueNode == null || valueNode.isNull()) {
            return List.of();
        }
        if (valueNode.isArray()) {
            List<String> values = new ArrayList<>(valueNode.size());
            for (JsonNode item : valueNode) {
                String value = scalarText(item);
                if (value == null || StringUtils.isEmpty(value)) {
                    return List.of();
                }
                values.add(value);
            }
            return values;
        }
        String value = scalarText(valueNode);
        return StringUtils.isEmpty(value) ? List.of() : List.of(value);
    }

    private static String scalarText(JsonNode node) {
        if (node == null || !(node.isTextual() || node.isNumber() || node.isBoolean())) {
            return null;
        }
        return StringUtils.trim(node.asText());
    }

    private static String notDetermined(boolean english) {
        return english ? "Not determined" : "暂未确定";
    }

    /**
     * {@code continuationOfTaskId} 的存在性与合法值：缺省 = 新建；显式给值才可能续接。
     */
    private record ContinuationRequest(boolean isPresent, Long taskId) {

        static ContinuationRequest absent() {
            return new ContinuationRequest(false, null);
        }
    }

    /**
     * {@code clearDefinitions} 的三态：缺省 = false；显式布尔才有效；非布尔失败关闭。
     */
    private record ClearDefinitions(boolean isPresent, boolean isValue, boolean isInvalid) {

        static ClearDefinitions absent() {
            return new ClearDefinitions(false, false, false);
        }
    }

    /**
     * 续接目标：{@code task} 非空 = 可续接；否则 {@code failure} 是可读的阻断原因。
     */
    private record ContinuationTarget(Task task, String failure) {

        static ContinuationTarget failed(String failure) {
            return new ContinuationTarget(null, failure);
        }
    }

    private static ClearDefinitions clearDefinitionsOf(String argumentsJson) {
        JsonNode arguments = parseObject(argumentsJson);
        if (arguments == null || !arguments.has("clearDefinitions")) {
            return ClearDefinitions.absent();
        }
        JsonNode raw = arguments.get("clearDefinitions");
        if (raw == null || !raw.isBoolean()) {
            return new ClearDefinitions(true, false, true);
        }
        return new ClearDefinitions(true, raw.asBoolean(), false);
    }

    private static ContinuationRequest continuationRequest(String argumentsJson) {
        JsonNode arguments = parseObject(argumentsJson);
        if (arguments == null || !arguments.has("continuationOfTaskId")) {
            return ContinuationRequest.absent();
        }
        JsonNode raw = arguments.get("continuationOfTaskId");
        if (raw == null || raw.isNull()) {
            return ContinuationRequest.absent();
        }
        return new ContinuationRequest(true, JsonValues.longValueExact(raw));
    }

    /**
     * 显式续接只允许<b>当前上下文同类型 EXPORT 未完成任务</b>。
     * 任务不存在、已完成、类型不符或不是当前任务都 fail-closed，绝不回退成新建。
     */
    private ContinuationTarget continuationTarget(ContinuationRequest request, AiContext context,
                                                  Task.TaskType requestedType, boolean english) {
        if (!request.isPresent()) {
            return new ContinuationTarget(null, "");
        }
        Long taskId = request.taskId();
        if (taskId == null || taskId <= 0L) {
            return ContinuationTarget.failed(english
                    ? "continuationOfTaskId must be a decimal task id within Long range"
                    : "continuationOfTaskId 必须是有效的任务号");
        }
        Long currentTaskId = context == null ? null : context.getTaskId();
        if (ObjectUtils.notEqual(currentTaskId, taskId)) {
            return ContinuationTarget.failed(english
                    ? "Task #" + taskId + " is not the task bound to the current context; nothing was continued"
                    : "任务 #" + taskId + " 不是当前上下文绑定的任务，本次未续接");
        }
        if (requestedType != Task.TaskType.EXPORT) {
            return ContinuationTarget.failed(english
                    ? "create_task can continue only an EXPORT task"
                    : "create_task 只能续接 EXPORT 任务");
        }
        Optional<Task> found = this.jobService.findTask(taskId);
        if (found.isEmpty()) {
            return ContinuationTarget.failed(english
                    ? "Task #" + taskId + " does not exist; nothing was continued"
                    : "任务 #" + taskId + " 不存在，本次未续接");
        }
        Task task = found.get();
        String problem = continuationTaskProblem(task, taskId, requestedType, english);
        if (problem != null) {
            return ContinuationTarget.failed(problem);
        }
        return new ContinuationTarget(task, "");
    }

    private static String continuationTaskProblem(Task task, Long taskId, Task.TaskType requestedType, boolean english) {
        if (task.getType() != Task.TaskType.EXPORT) {
            return english
                    ? "Task #" + taskId + " is not an EXPORT task; nothing was continued"
                    : "任务 #" + taskId + " 不是 EXPORT 任务，本次未续接";
        }
        if (task.getStatus() != Task.TaskStatus.ACTIVE) {
            return english
                    ? "Task #" + taskId + " is " + task.getStatus() + "; only ACTIVE EXPORT tasks can be continued"
                    : "任务 #" + taskId + " 已是 " + task.getStatus() + "，只能续接未完成的 EXPORT 任务";
        }
        if (!TaskService.isContinuationEligible(task, requestedType)) {
            return english
                    ? "Task #" + taskId + " is not eligible for continuation; nothing was continued"
                    : "任务 #" + taskId + " 不满足续接条件，本次未续接";
        }
        return null;
    }

    /**
     * {@code conditions} 的解析结果：{@code isPresent=false} 表示入参没给（或显式 null）。
     */
    private record ConditionsRequest(boolean isPresent, JsonNode node) {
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
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ex) {
            // 同一非法入参在本次预检里只按类别采样记录一次；argumentText/defCodesOf 静默复用失败结果
            if (LogSampling.canAcquire("tool-preflight-json-invalid")) {
                log.warn("tool preflight arguments are not valid JSON; treating them as missing chars={}",
                        StringUtils.length(argumentsJson), ex);
            }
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
            return AiJsonUtils.OBJECT_MAPPER.convertValue(conditionsNode, Map.class);
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("preflight-conditions-map")) {
                log.warn("could not convert the preflight conditions snapshot; reporting no conditions fields={}",
                        conditionsNode.size(), ex);
            }
            return Map.of();
        }
    }

    /**
     * {@code defCodes} 的解析结果：{@code isPresent=false} 表示入参没给该键。
     */
    private record DefCodes(boolean isPresent, boolean isInvalid, List<String> codes) {
    }

    /**
     * 从 {@code create_task} 入参取 {@code defCodes}：去空白、去重并保持顺序。
     *
     * <p>形状判据（fail-closed）：该键存在时必须是数组，元素必须是文本且非空 —— 否则
     * {@code isInvalid=true}（调用方据此判预检失败）。缺失该键 ⇒ {@code isPresent=false}。
     */
    private static DefCodes defCodesOf(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return new DefCodes(false, false, List.of());
        }
        JsonNode node;
        try {
            node = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
        } catch (Exception ex) {
            // 入口 inspect 已统一记录一次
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
            if (element == null || !element.isTextual() || StringUtils.isBlank(element.asText())) {
                invalid = true;
                continue;
            }
            String code = StringUtils.trim(element.asText());
            if (!codes.contains(code)) {
                codes.add(code);
            }
        }
        if (CollectionUtils.isEmpty(codes)) {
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
        List<TaskItem> items = ObjectUtils.getIfNull(task.getItems(), List.of());
        Map<String, Object> args = argsOf("taskId", taskId, "itemCount", CollectionUtils.size(items));
        if (CollectionUtils.isEmpty(items)) {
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
                    .anyMatch(file -> Strings.CS.equals(IMPORT_FILE_TYPE, file.getFileType()));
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
        if (Objects.equals(workspaceTaskId, taskId)) {
            return PreflightReport.check(CheckCode.TARGET_CONSISTENT, true, args, "");
        }
        return PreflightReport.check(CheckCode.TARGET_CONSISTENT, false, args,
                english
                        ? "Task #" + taskId + " does not match the workspace task #" + workspaceTaskId
                        + "; switch to that task first"
                        : "任务 #" + taskId + " 与当前工作区任务 #" + workspaceTaskId + " 不一致；请先切换到该任务再发起");
    }

    /**
     * 导出步骤检查：普通路径要求当前步骤已经是 {@code EXPORT}；宿主在配置选择刚持久化后的窄路径
     * 允许 {@code SELECT_DEFS + items 非空}，此时作业尚未创建，不得提前写执行步骤。
     *
     * <p>未知步骤（旧任务/直调测试没有 {@code currentStep}）不据此拦截 —— 但这不是把未知当通过，
     * 条件检查同样因"无法核对"而只作为说明；真正的执行前复核仍在 {@code JobService}。
     */
    private static PreflightReport.Check exportStepCheck(Long taskId, Task task, ExportStepPolicy policy,
                                                         boolean english) {
        boolean hostAfterSelection = policy == ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION;
        String expected = hostAfterSelection ? TaskSteps.EXPORT + "|" + TaskSteps.SELECT_DEFS : TaskSteps.EXPORT;
        if (task == null) {
            return PreflightReport.check(CheckCode.STEP_READY, false,
                    argsOf("taskId", taskId, "expectedStep", expected),
                    english ? "Task not found; step cannot be checked" : "任务不存在，无法检查步骤");
        }
        String step = StringUtils.trimToEmpty(task.getCurrentStep());
        Map<String, Object> args = argsOf("taskId", taskId, "step", step, "expectedStep", expected);
        if (StringUtils.isEmpty(step)) {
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
        if (hostAfterSelection && Strings.CS.equals(TaskSteps.SELECT_DEFS, step) && CollectionUtils.isNotEmpty(task.getItems())) {
            return PreflightReport.check(CheckCode.STEP_READY, true, args, "");
        }
        return PreflightReport.check(CheckCode.STEP_READY, false, args,
                english
                        ? "Task #" + taskId + " is not ready for export; complete the preceding steps in the export "
                        + "wizard first"
                        : "任务 #" + taskId + " 尚未进入导出步骤；请按导出向导依次完成前置步骤");
    }

    private PreflightReport.Check exportDraftConditionCheck(Long taskId, String argumentsJson,
                                                            boolean english) {
        try {
            if (this.exportFilterConditionValidator == null) {
                throw new IllegalStateException("Export filter validation is unavailable");
            }
            ExportJobInput input = readExportInput(argumentsJson);
            for (ExportJobInput.Item item : input.items()) {
                this.exportFilterConditionValidator.normalizeLaunchItem(item);
            }
            return PreflightReport.check(CheckCode.CONDITIONS_DECIDED, true, argsOf("taskId", taskId), "");
        } catch (Exception ex) {
            if (LogSampling.canAcquire("preflight-export-draft-conditions")) {
                log.warn("could not validate the editable export filter form; reporting the conditions check as failed taskId={}",
                        taskId, ex);
            }
            return PreflightReport.check(CheckCode.CONDITIONS_DECIDED, false, argsOf("taskId", taskId),
                    english ? "The editable export filter form is invalid"
                            : "可编辑的导出筛选表单无效，请重新打开确认卡");
        }
    }

    // ── 筛选摘要 / 发布模式 ─────────────────────────────────────────────────

    private record ConditionView(String text, String fact) {
    }

    private static ConditionView exportConditionView(String argumentsJson, boolean english) {
        try {
            ExportJobInput input = readExportInput(argumentsJson);
            boolean filtered = input.items().stream().anyMatch(item -> !MapUtils.isEmpty(item.conditions()));
            String summary = filtered ? english ? "Filter conditions set" : "已设置筛选条件"
                    : english ? "No filters (all data)" : "不筛选（全部数据）";
            return new ConditionView(summary, "export-filter:" + exportFingerprint(input.taskId(), input.items()));
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("preflight-export-condition-view")) {
                log.warn("could not derive the export filter summary from the confirmed input; falling back to the card hint chars={}",
                        StringUtils.length(argumentsJson), ex);
            }
            return new ConditionView(english ? "Review filter values in the confirmation card" : "在确认卡中核对筛选条件",
                    "editable");
        }
    }

    /**
     * 已确认导出输入的筛选摘要：字段/算子/值复用 {@link #conditionSummaryClause(JsonNode, List, boolean)}
     * 的同一口径，不新增第二套渲染。只有“非空 items 且全部条件项为空”才是“不筛选（全部数据）”；
     * null/空 items、未知字段、Map/嵌套集合、空白值等任一条件不可解析时，整段退回“在确认卡中核对筛选条件”，
     * 不把未知写成无筛选，也不输出部分解析结果。
     */
    public String exportAppliedConditionSummary(ExportJobInput input) {
        String hint = "在确认卡中核对筛选条件";
        if (input == null || CollectionUtils.isEmpty(input.items())) {
            return hint;
        }
        List<String> defCodes = input.items().stream().map(ExportJobInput.Item::defCode).toList();
        List<String> clauses = new ArrayList<>();
        boolean hasConditions = false;
        for (ExportJobInput.Item item : input.items()) {
            if (item == null || StringUtils.isBlank(item.defCode())) {
                return hint;
            }
            if (MapUtils.isEmpty(item.conditions())) {
                continue;
            }
            hasConditions = true;
            if (!hasValidAppliedItemClauses(item, defCodes, clauses)) {
                return hint;
            }
        }
        return hasConditions ? StringUtils.join(clauses, "；") : "不筛选（全部数据）";
    }

    private boolean hasValidAppliedItemClauses(ExportJobInput.Item item, List<String> defCodes, List<String> clauses) {
        for (Map.Entry<String, Object> condition : item.conditions().entrySet()) {
            String clause = appliedConditionClause(condition.getKey(), condition.getValue(), item.defCode(), defCodes);
            if (clause == null) {
                return false;
            }
            clauses.add(clause);
        }
        return true;
    }

    private String appliedConditionClause(String fieldCode, Object rawValue, String defCode, List<String> defCodes) {
        if (StringUtils.isBlank(fieldCode)) {
            return null;
        }
        List<String> values = conditionValues(AiJsonUtils.OBJECT_MAPPER.valueToTree(rawValue));
        if (CollectionUtils.isEmpty(values)) {
            return null;
        }
        ObjectNode entry = AiJsonUtils.OBJECT_MAPPER.createObjectNode();
        entry.put("fieldCode", fieldCode);
        entry.put("operator", CollectionUtils.size(values) > 1 ? "IN" : "EQ");
        entry.put("defCode", defCode);
        if (CollectionUtils.size(values) > 1) {
            var array = entry.putArray("value");
            values.forEach(array::add);
        } else {
            entry.put("value", values.getFirst());
        }
        return conditionSummaryClause(entry, defCodes, false);
    }

    private static ConditionView continuationConditionViewOf(Task task) {
        if (task.getType() != Task.TaskType.EXPORT) {
            return new ConditionView("", "none");
        }
        if (CollectionUtils.isEmpty(task.getItems())) {
            return new ConditionView(isEnglish() ? "Select configuration items, then review filters at launch"
                    : "选择配置项后在启动确认卡核对筛选条件", "selection-required");
        }
        return new ConditionView(isEnglish() ? "Review current filter values in the launch confirmation card"
                : "在启动确认卡核对当前筛选值", "current-launch-draft");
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
        String fromContext = normalizeImportMode(Objects.toString(raw, null));
        return ObjectUtils.getIfNull(fromContext, "MERGE");
    }

    private static String importModeOf(Task task) {
        if (task == null || StringUtils.isBlank(task.getSettingsJson())) {
            return null;
        }
        try {
            return normalizeImportMode(AiJsonUtils.OBJECT_MAPPER.readTree(task.getSettingsJson()).path("importMode").asText(null));
        } catch (Exception ex) {
            log.warn("task settings JSON could not be parsed; treating import mode as unset taskId={}",
                    task.getId(), ex);
            return null;
        }
    }

    private static String normalizeImportMode(String raw) {
        if (raw == null) {
            return null;
        }
        String mode = StringUtils.upperCase(StringUtils.trim(raw), Locale.ROOT);
        return Strings.CS.equals("MERGE", mode) || Strings.CS.equals("REPLACE", mode) ? mode : null;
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
        List<TaskItem> items = ObjectUtils.getIfNull(task.getItems(), List.of());
        int defs = CollectionUtils.size(items);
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
        for (TaskItem item : items) {
            rows += this.stagingRowRepository.countByTaskIdAndDefCode(taskId, item.getDefCode());
        }
        if (!Strings.CS.equals("REPLACE", publishMode)) {
            String formatted = String.format(Locale.ROOT, "%,d", rows);
            return new Impact(
                    english ? "Will publish " + defs + " configuration items · " + formatted + " rows affected"
                            : "将发布 " + defs + " 个配置项 · 影响 " + formatted + " 行数据",
                    "publish:" + defs + ":" + rows);
        }
        return replaceImpact(taskId, items, defs, rows, english);
    }

    private Impact replaceImpact(Long taskId, List<TaskItem> items, int defs, long stagedRows, boolean english) {
        ReplaceImpactBudget budget = new ReplaceImpactBudget(stagedRows);
        String formatted = String.format(Locale.ROOT, "%,d", stagedRows);
        ReplaceDeletionImpact deletion = countReplaceDeletions(taskId, items, budget);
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

    private static final class ReplaceImpactBudget {
        private int pagesRead;
        private int rowsRead;
        private long stagedRows;

        private ReplaceImpactBudget(long stagedRows) {
            addStagedRows(stagedRows);
        }

        private void addStagedRows(long rows) {
            stagedRows += rows;
            if (stagedRows > REPLACE_IMPACT_MAX_ROWS) {
                throw new CodedIllegalStateException(ErrorCodes.ILLEGAL_STATE,
                        "Replace impact staged rows exceed limit " + REPLACE_IMPACT_MAX_ROWS
                                + " (stagedRows=" + stagedRows + ")");
            }
        }

        private void beforePage(String defCode) {
            if (pagesRead >= REPLACE_IMPACT_MAX_PAGES) {
                throw new CodedIllegalStateException(ErrorCodes.ILLEGAL_STATE,
                        "Replace impact exceeded page limit " + REPLACE_IMPACT_MAX_PAGES
                                + " (defCode=" + defCode + ")");
            }
            pagesRead++;
        }

        private void afterPage(int rows, String defCode) {
            rowsRead += rows;
            if (rowsRead > REPLACE_IMPACT_MAX_ROWS) {
                throw new CodedIllegalStateException(ErrorCodes.ILLEGAL_STATE,
                        "Replace impact exceeded row limit " + REPLACE_IMPACT_MAX_ROWS
                                + " (defCode=" + defCode + ")");
            }
        }
    }

    private ReplaceDeletionImpact countReplaceDeletions(Long taskId, List<TaskItem> items,
                                                        ReplaceImpactBudget budget) {
        if (this.definitionService == null || this.dataRowRepository == null) {
            throw new IllegalStateException("Replace impact counters are unavailable");
        }
        long deletedRows = 0L;
        MessageDigest protectedDigest = newSha256();
        for (TaskItem item : items) {
            String defCode = item.getDefCode();
            ConfigDefinition definition = this.definitionService.findByCode(defCode);
            List<ConfigStagingRow> staged = this.stagingRowRepository.findByTaskIdAndDefCode(taskId, defCode);
            if (CollectionUtils.size(staged) > REPLACE_IMPACT_MAX_ROWS) {
                throw new CodedIllegalStateException(ErrorCodes.ILLEGAL_STATE,
                        "Replace impact staged rows exceed limit " + REPLACE_IMPACT_MAX_ROWS
                                + " (defCode=" + defCode + ")");
            }
            deletedRows += countReplaceDeletions(defCode, scopeTypeOf(definition), staged, protectedDigest, budget);
        }
        return new ReplaceDeletionImpact(deletedRows, toHex(protectedDigest.digest()));
    }

    private long countReplaceDeletions(String defCode, String scopeType, List<ConfigStagingRow> staged,
                                       MessageDigest protectedDigest, ReplaceImpactBudget budget) {
        Map<String, Set<String>> keptKeysByScope = new LinkedHashMap<>();
        LocalDateTime importedAt = staged.stream().map(ConfigStagingRow::getCreatedAt)
                .filter(Objects::nonNull).min(LocalDateTime::compareTo).orElse(null);
        for (ConfigStagingRow row : staged) {
            keptKeysByScope.computeIfAbsent(row.getScopeKey(), key -> new LinkedHashSet<>()).add(row.getRowKey());
        }
        long deletedRows = 0L;
        for (Map.Entry<String, Set<String>> entry : keptKeysByScope.entrySet()) {
            deletedRows += countReplaceDeletionsInScope(defCode, scopeType, entry.getKey(), entry.getValue(),
                    importedAt, protectedDigest, budget);
        }
        return deletedRows;
    }

    private long countReplaceDeletionsInScope(String defCode, String scopeType, String scopeKey, Set<String> keptKeys,
                                              LocalDateTime importedAt, MessageDigest protectedDigest,
                                              ReplaceImpactBudget budget) {
        long deletedRows = 0L;
        int pageNumber = 0;
        while (true) {
            budget.beforePage(defCode);
            Page<ConfigDataRow> page = this.dataRowRepository.findRowsInScopePaged(defCode, scopeType, scopeKey,
                    PageRequest.of(pageNumber, REPLACE_IMPACT_PAGE_SIZE));
            pageNumber++;
            budget.afterPage(CollectionUtils.size(page.getContent()), defCode);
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
        digest.update((byte) (ArrayUtils.getLength(bytes) >>> 24));
        digest.update((byte) (ArrayUtils.getLength(bytes) >>> 16));
        digest.update((byte) (ArrayUtils.getLength(bytes) >>> 8));
        digest.update((byte) ArrayUtils.getLength(bytes));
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
        StringBuilder hex = new StringBuilder(ArrayUtils.getLength(bytes) * 2);
        for (byte value : bytes) {
            hex.append(String.format(Locale.ROOT, "%02x", value));
        }
        return hex.toString();
    }

    private static String scopeTypeOf(ConfigDefinition definition) {
        return ConfigScope.scopeType(definition);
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
        for (TaskFile file : this.taskFileRepository.findByTaskId(taskId)) {
            if (!Strings.CS.equals(fileType, file.getFileType()) || file.getRowCount() == null) {
                continue;
            }
            rows += file.getRowCount();
            known = true;
        }
        return known ? rows : null;
    }

    // ── 指纹与小结 ──────────────────────────────────────────────────────────

    /**
     * 报告指纹（8 位十六进制）：对
     * {@code toolName + target + checks(code/pass/args) + impactFact + conditionFact + publishMode}
     * 的规范串取 sha256 —— 同一份预检结论必然同指纹，任一检查结论/影响面/条件事实变化即变号。
     *
     * <p><b>不直接吃展示文案</b>：{@code name}/{@code detail}/{@code impact}/{@code conditionSummary}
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
            log.warn("SHA-256 is unavailable; using the placeholder publish impact fingerprint", ex);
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
     *
     * <p>ID 类键统一按严格 Long 口径规范化：数学精确整数（{@code 1.0}）输出十进制文本
     * {@code "1"}；小数/布尔/溢出输出 {@code null}，绝不截断成相邻任务号。
     */
    static Map<String, Object> argsOf(Object... keyValues) {
        Map<String, Object> args = new LinkedHashMap<>();
        for (int i = 0; i + 1 < ArrayUtils.getLength(keyValues); i += 2) {
            String key = String.valueOf(keyValues[i]);
            Object value = keyValues[i + 1];
            if (value != null && ID_ARG_KEYS.contains(key)) {
                Long id = JsonValues.longValueExact(value);
                value = id == null ? null : String.valueOf(id);
            }
            args.put(key, value);
        }
        return args;
    }

    /**
     * 从工具入参取 {@code taskId}：只接受十进制整数文本或数学精确整数；
     * 缺失/小数/布尔/超 Long 范围一律 {@code null}（由"任务存在"检查如实失败）。
     */
    private static Long taskIdOf(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return null;
        }
        try {
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
            return node == null ? null : JsonValues.longValueExact(node.get("taskId"));
        } catch (Exception ex) {
            log.warn("tool preflight arguments are not valid JSON; treating taskId as missing chars={}",
                    StringUtils.length(argumentsJson), ex);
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
            JsonNode node = AiJsonUtils.OBJECT_MAPPER.readTree(argumentsJson);
            JsonNode value = node == null ? null : node.get(field);
            return value == null || value.isNull() ? null : value.asText();
        } catch (Exception ex) {
            // 入口 inspect 已统一记录一次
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
     * 一份只读预检报告（{@code {target, checks, impact, configSummary, conditionSummary, publishMode, reportHash}}）。
     * {@link #asMap()} 是它的线上形态：进 {@code PendingToolCall.preflight} → 随
     * {@code suspended} / {@code confirm_request} 帧下发。
     */
    public record PreflightReport(boolean pass, Map<String, Object> target, List<Check> checks, String impact,
                                  String configSummary, String conditionSummary, String publishMode,
                                  String reportHash) {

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
        }

        /**
         * 构造一个检查项（码 + 双语名称 + 参数 + 人读 detail）。
         */
        static Check check(CheckCode code, boolean pass, Map<String, Object> args, String detail) {
            return new Check(code.code(), code.label(isEnglish()), pass, StringUtils.defaultString(detail), args);
        }

        /**
         * 线上形态（固定键序：target → checks → impact → configSummary → conditionSummary → publishMode →
         * reportHash）。
         *
         * <p>AR-02 的<b>三项知情字段</b>之外只增创建摘要 {@code configSummary}；{@code impact}（影响面）、
         * {@code conditionSummary}（条件摘要，后端算好）、{@code publishMode}（权威发布模式）口径不变。
         * 每个检查项带 {@code code}/{@code args}（协议面；{@code name}/{@code detail} 保留为人读）。
         */
        public Map<String, Object> asMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("target", this.target);
            List<Map<String, Object>> rendered = new ArrayList<>(CollectionUtils.size(this.checks));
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
            if (this.configSummary != null) {
                out.put("configSummary", this.configSummary);
            }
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
            for (int i = 0; i < CollectionUtils.size(failed); i++) {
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
