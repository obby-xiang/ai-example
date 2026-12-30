package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.ai.form.ReviewAssignmentForm;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.ReplyLanguage;
import com.example.configmgr.ai.slot.DefinitionSlotCatalog;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.file.FileStorageService;
import com.example.configmgr.common.CodedIllegalArgumentException;
import com.example.configmgr.common.CodedIllegalStateException;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.data.service.ConditionOperators;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.ReviewService;
import com.example.configmgr.task.service.TaskService;
import com.example.configmgr.task.service.TaskSteps;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.ListUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
 * 只认进确认门的工具（{@link AiToolNames.ConfirmTool} 的 {@code start_export} + {@code create_task}）。
 * 判定靠<b>工具名</b>而不是风险等级：测试/未来新增的 DANGER 工具不该被这里"顺手"改写行为
 * （{@link #isSupported(String)} 为 false 即完全跳过）。
 */
@Slf4j
@Component
public class ToolPreflightService {

    public static final String TOOL_EXPORT = AiToolNames.START_EXPORT;

    /**
     * 创建任务（AR-03：创建也进确认门，但判据与 {@code start_export} 不同）。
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
        SELECTION_INITIALIZED("选择已初始化", "Selection initialized"),
        UPLOAD_PENDING("待上传文件", "Uploads pending"),
        RUNNER_IDLE("没有在途执行器", "No active runner"),
        TARGET_CONSISTENT("目标任务一致", "Target task matches"),
        STEP_READY("步骤就绪", "Step ready"),
        CONDITIONS_DECIDED("筛选条件已确认", "Filter conditions confirmed"),
        CREATE_TYPE("任务类型可用", "Task type valid"),
        CREATE_DEF_CODES("配置项可用", "Configuration items valid"),
        CREATE_CONDITIONS("筛选条件可用", "Filter conditions valid"),
        CREATE_CONTINUATION("续接目标可用", "Continuation target valid"),
        CREATE_CLEAR_DEFINITIONS("清空配置参数可用", "Clear-definitions flag valid"),
        IMPORT_SUBMISSION("导入提交内容可用", "Import submission valid"),
        REVIEW_ASSIGNMENT("复核提交条件", "Review assignment conditions"),
        EXCEL_PAGE("Excel 编辑页", "Excel editor page"),
        EXCEL_WORKBOOK("目标 Workbook 一致", "Target workbook matches");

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

    private static final String EXPORT_FILE_TYPE = "EXPORT";

    private static final ObjectReader PROTOCOL_ARGUMENTS_READER = ProtocolJson.READER
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .with(JsonNodeFactory.withExactBigDecimals(true));

    private static final ObjectReader EXPORT_ITEMS_READER = PROTOCOL_ARGUMENTS_READER.forType(
            new TypeReference<List<ExportJobInput.Item>>() {
            });

    private static final ObjectReader CONDITION_MAP_READER = PROTOCOL_ARGUMENTS_READER.forType(
            new TypeReference<Map<String, Object>>() {
            });

    private static final ObjectWriter CANONICAL_JSON = ProtocolJson.WRITER
            .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /**
     * 检查项里按 Long ID 规范化输出的键（值必须是数学精确整数，见 {@link #argsOf}）。
     */
    private static final Set<String> ID_ARG_KEYS = Set.of("taskId", "jobId", "workspaceTaskId", "continuationOfTaskId");

    private final JobService jobService;

    private final TaskFileRepository taskFileRepository;

    private ObjectProvider<FileStorageService> fileStorageProvider;

    /**
     * 可选：{@code start_precheck} 启动指纹需要读取 UPLOAD 物理文件 sha256/size；缺失时启动预检失败关闭。
     */
    @Autowired(required = false)
    public void setFileStorageProvider(ObjectProvider<FileStorageService> provider) {
        this.fileStorageProvider = provider;
    }

    private FileStorageService fileStorageService() {
        return this.fileStorageProvider == null ? null : this.fileStorageProvider.getIfAvailable();
    }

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

    private ReviewService reviewService;

    @Autowired
    public ToolPreflightService(JobService jobService, TaskFileRepository taskFileRepository,
                                DefinitionService definitionService) {
        this.jobService = jobService;
        this.taskFileRepository = taskFileRepository;
        this.definitionService = definitionService;
    }

    @Autowired(required = false)
    public void setReviewService(ReviewService reviewService) {
        this.reviewService = reviewService;
    }

    /**
     * 该工具是否走预检（{@link AiToolNames.ConfirmTool} 的作业工具、{@code create_task}、
     * Excel 写入工具与 {@code start_review} 动作工具）。
     */
    public static boolean isSupported(String toolName) {
        if (AiToolNames.ConfirmTool.of(toolName).isPresent()) {
            return true;
        }
        return TOOL_CREATE_TASK.equals(toolName) || AiToolNames.START_REVIEW.equals(toolName)
                || AiToolNames.EXCEL_REPLACE.equals(toolName)
                || AiToolNames.EXCEL_EDIT.equals(toolName) || AiToolNames.EXCEL_HISTORY.equals(toolName);
    }

    public String prepareExport(String sessionId, String runId, String argumentsJson, AiContext context) {
        return prepareExport(sessionId, runId, argumentsJson, context, newSchemaSnapshotContext());
    }

    public String prepareExport(String sessionId, String runId, String argumentsJson, AiContext context,
                                SchemaSnapshotContext schemaContext) {
        return prepareExport(sessionId, runId, argumentsJson, context, schemaContext, null);
    }

    /**
     * 同操作任务复用入口：使用调用方已读取的 readyTask，不再查询 {@link JobService#findTask(Long)}；
     * {@code readyTask == null} 时回落原签名读取语义（仍调用 {@link JobService#findTask(Long)}）。
     */
    public String prepareExport(String sessionId, String runId, String argumentsJson, AiContext context,
                                Task readyTask) {
        return prepareExport(sessionId, runId, argumentsJson, context, newSchemaSnapshotContext(), readyTask);
    }

    /**
     * 同操作任务复用入口：使用调用方已读取的 readyTask，不再查询 {@link JobService#findTask(Long)}；
     * {@code readyTask == null} 时回落原签名读取语义（仍调用 {@link JobService#findTask(Long)}）。
     */
    public String prepareExport(String sessionId, String runId, String argumentsJson, AiContext context,
                                SchemaSnapshotContext schemaContext, Task readyTask) {
        try {
            if (this.exportFilterSchemaService == null || this.exportFilterDraftStore == null) {
                throw new IllegalStateException("Export filter form is not configured");
            }
            Long taskId = taskIdOf(argumentsJson);
            Task task = readyTask != null ? readyTask : this.jobService.findTask(taskId)
                    .orElseThrow(() -> new IllegalArgumentException("Export task does not exist"));
            ExportFilterDraftStore.Draft current = this.exportFilterDraftStore.read(sessionId, runId);
            if (this.exportFilterConditionValidator == null) {
                throw new IllegalStateException("Export filter validation is unavailable");
            }
            DefinitionSlotCatalog.Snapshot schemaSnapshot = snapshotOrNull(schemaContext);
            List<ExportJobInput.Item> items = mergeCreateConditions(exportItems(task, current), current, context,
                    schemaSnapshot);
            items = this.exportFilterConditionValidator.sanitizeDraftItems(schemaSnapshot, items);
            ExportFilterDraftStore.Draft draft = this.exportFilterDraftStore.write(sessionId, runId, items);
            clearCreateConditions(context);
            try {
                ObjectNode arguments = (ObjectNode) PROTOCOL_ARGUMENTS_READER.readTree(argumentsJson);
                arguments.set("items", protocolTree(draft.items()));
                arguments.set("currentValues", protocolTree(draft.items()));
                arguments.set("schema", protocolTree(exportSchema(task, schemaSnapshot)));
                arguments.put("taskId", taskId);
                arguments.put("revision", String.valueOf(draft.revision()));
                arguments.put("fingerprint", exportFingerprint(taskId, draft.items()));
                return ProtocolJson.WRITER.writeValueAsString(arguments);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to create export filter form", ex);
            }
        } catch (RuntimeException ex) {
            throw RunContextRefresher.exportFilterDraftWriteFailure(context, ex);
        }
    }

    private static void clearCreateConditions(AiContext context) {
        Map<String, Object> extra = context == null ? null : context.getExtra();
        if (extra != null) {
            extra.remove(RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS);
        }
    }

    /**
     * 宿主导出超时精确对账复用与确认预检/启动相同的归一化入口。
     */
    public LaunchNormalization normalizeExportLaunchItems(ExportJobInput input) {
        if (input == null) {
            throw new IllegalArgumentException("Export input is missing");
        }
        if (this.exportFilterConditionValidator == null) {
            throw new IllegalStateException("Export filter validation is unavailable");
        }
        return this.exportFilterConditionValidator.normalizeLaunchItems(input.items());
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
            JsonNode arguments = PROTOCOL_ARGUMENTS_READER.readTree(argumentsJson);
            List<ExportJobInput.Item> items = EXPORT_ITEMS_READER.readValue(
                    ProtocolJson.WRITER.writeValueAsString(arguments.path("items")));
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
            ObjectNode arguments = (ObjectNode) PROTOCOL_ARGUMENTS_READER.readTree(argumentsJson);
            Long parsedTaskId = JsonValues.longValueExact(arguments.path("taskId"));
            if (parsedTaskId == null) {
                throw new IllegalArgumentException("taskId must be a decimal integer within Long range");
            }
            ExportJobInput input = confirmedExportInput(parsedTaskId, confirmed);
            arguments.set("items", protocolTree(input.items()));
            arguments.set("currentValues", protocolTree(input.items()));
            arguments.put("taskId", parsedTaskId);
            arguments.put("revision", String.valueOf(input.revision()));
            arguments.put("fingerprint", input.fingerprint());
            return ProtocolJson.WRITER.writeValueAsString(arguments);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to update confirmed export filter values", ex);
        }
    }

    public void refreshConfirmedExport(PendingToolCall pending, AiContext context,
                                       ExportFilterDraftStore.Draft confirmed, ExportStepPolicy exportStepPolicy) {
        refreshConfirmedExport(pending, context, confirmed, exportStepPolicy, newSchemaSnapshotContext());
    }

    public void refreshConfirmedExport(PendingToolCall pending, AiContext context,
                                       ExportFilterDraftStore.Draft confirmed, ExportStepPolicy exportStepPolicy,
                                       SchemaSnapshotContext schemaContext) {
        refreshConfirmedExportArguments(pending, confirmed);
        PreflightReport refreshed = inspect(pending.getName(), pending.getArguments(), context, exportStepPolicy,
                schemaContext);
        if (!refreshed.pass()) {
            throw new IllegalStateException("Confirmed export preflight failed");
        }
        pending.setPreflight(refreshed.asMap());
    }

    /**
     * 执行前只把已确认草稿写回待决参数；批准报告不在此覆盖，随后由执行前复核单独比较。
     */
    public void refreshConfirmedExportArguments(PendingToolCall pending, ExportFilterDraftStore.Draft confirmed) {
        pending.setArguments(confirmedExportArguments(pending.getArguments(), confirmed));
    }

    /**
     * 创建条件保留到选择完成：已有草案没有该配置条目时，按任务实际 defCodes 重建预填；
     * 已有条目（含用户清空的空条件）保持权威，不被创建条件覆盖。
     */
    private List<ExportJobInput.Item> mergeCreateConditions(List<ExportJobInput.Item> items,
                                                            ExportFilterDraftStore.Draft current, AiContext context,
                                                            DefinitionSlotCatalog.Snapshot schemaSnapshot) {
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
        if (missing.isEmpty()) {
            return items;
        }
        Map<String, Map<String, Object>> rebuilt = new LinkedHashMap<>();
        for (ExportJobInput.Item item : this.exportFilterConditionValidator.buildDraftItems(schemaSnapshot, missing,
                conditions)) {
            rebuilt.put(item.defCode(), item.conditions());
        }
        List<ExportJobInput.Item> merged = new ArrayList<>(items.size());
        for (ExportJobInput.Item item : items) {
            merged.add(hasDraftItem(current, item.defCode()) ? item
                    : new ExportJobInput.Item(item.defCode(), rebuilt.getOrDefault(item.defCode(), Map.of())));
        }
        return merged;
    }

    private static JsonNode protocolTree(Object value) throws JsonProcessingException {
        return PROTOCOL_ARGUMENTS_READER.readTree(ProtocolJson.WRITER.writeValueAsString(value));
    }

    private static boolean hasDraftItem(ExportFilterDraftStore.Draft current, String defCode) {
        return current != null && CollectionUtils.isNotEmpty(current.items())
                && current.items().stream().anyMatch(item -> item != null && defCode.equals(item.defCode()));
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

    private List<Map<String, Object>> exportSchema(Task task, DefinitionSlotCatalog.Snapshot schemaSnapshot) {
        List<Map<String, Object>> schema = new ArrayList<>();
        for (TaskItem item : CollectionUtils.emptyIfNull(task.getItems())) {
            List<ExportFilterDefinition> definitions = schemaFor(schemaSnapshot, item.getDefCode());
            if (CollectionUtils.isEmpty(definitions)) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("defCode", item.getDefCode());
            entry.put("defName", StringUtils.defaultIfBlank(
                    displayNameFor(schemaSnapshot, item.getDefCode()), item.getDefCode()));
            entry.put("level", levelFor(schemaSnapshot, item.getDefCode()));
            entry.put("fields", exportFields(definitions));
            schema.add(entry);
        }
        return schema;
    }

    public SchemaSnapshotContext newSchemaSnapshotContext() {
        return new SchemaSnapshotContext();
    }

    private DefinitionSlotCatalog.Snapshot schemaSnapshotOrNull() {
        if (this.exportFilterSchemaService == null) {
            return null;
        }
        return this.exportFilterSchemaService.snapshot();
    }

    private DefinitionSlotCatalog.Snapshot snapshotOrNull(SchemaSnapshotContext schemaContext) {
        if (schemaContext == null) {
            return schemaSnapshotOrNull();
        }
        if (!schemaContext.loaded) {
            schemaContext.snapshot = schemaSnapshotOrNull();
            schemaContext.loaded = true;
        }
        return schemaContext.snapshot;
    }

    private List<ExportFilterDefinition> schemaFor(DefinitionSlotCatalog.Snapshot snapshot, String defCode) {
        return this.exportFilterSchemaService.schemaFor(snapshot, defCode);
    }

    private String displayNameFor(DefinitionSlotCatalog.Snapshot snapshot, String defCode) {
        return this.exportFilterSchemaService.displayNameFor(snapshot, defCode);
    }

    private String levelFor(DefinitionSlotCatalog.Snapshot snapshot, String defCode) {
        return this.exportFilterSchemaService.levelFor(snapshot, defCode);
    }

    /**
     * 单次操作内的目录快照上下文；由调用方显式创建和传递，不存入服务字段或持久化状态。
     */
    public static final class SchemaSnapshotContext {

        private boolean loaded;

        private DefinitionSlotCatalog.Snapshot snapshot;

        private SchemaSnapshotContext() {
        }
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
                    && !TaxUnitCatalog.COMMON_FIELD_CODE.equals(definition.key())) {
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
        return inspect(toolName, argumentsJson, context, exportStepPolicy, newSchemaSnapshotContext());
    }

    public PreflightReport inspect(String toolName, String argumentsJson, AiContext context,
                                   ExportStepPolicy exportStepPolicy, SchemaSnapshotContext schemaContext) {
        return inspect(toolName, argumentsJson, context, exportStepPolicy, schemaContext, false);
    }

    public PreflightReport inspect(String toolName, String argumentsJson, AiContext context,
                                   ExportStepPolicy exportStepPolicy, SchemaSnapshotContext schemaContext,
                                   boolean hasDroppedConditions) {
        return inspect(toolName, argumentsJson, context, exportStepPolicy, schemaContext, hasDroppedConditions,
                null);
    }

    /**
     * 同操作任务复用入口：使用调用方已读取的 readyTask，不再查询 {@link JobService#findTask(Long)}；
     * {@code readyTask == null} 时回落原签名读取语义（仍调用 {@link JobService#findTask(Long)}）。
     */
    public PreflightReport inspect(String toolName, String argumentsJson, AiContext context,
                                   ExportStepPolicy exportStepPolicy, Task readyTask) {
        return inspect(toolName, argumentsJson, context, exportStepPolicy, newSchemaSnapshotContext(), false,
                readyTask);
    }

    /**
     * 同操作任务复用入口：使用调用方已读取的 readyTask，不再查询 {@link JobService#findTask(Long)}；
     * {@code readyTask == null} 时回落原签名读取语义（仍调用 {@link JobService#findTask(Long)}）。
     */
    public PreflightReport inspect(String toolName, String argumentsJson, AiContext context,
                                   ExportStepPolicy exportStepPolicy, SchemaSnapshotContext schemaContext,
                                   Task readyTask) {
        return inspect(toolName, argumentsJson, context, exportStepPolicy, schemaContext, false, readyTask);
    }

    private PreflightReport inspect(String toolName, String argumentsJson, AiContext context,
                                    ExportStepPolicy exportStepPolicy, SchemaSnapshotContext schemaContext,
                                    boolean hasDroppedConditions, Task readyTask) {
        PreflightReport special = inspectSpecial(toolName, argumentsJson, context, hasDroppedConditions);
        if (special != null) {
            return special;
        }
        boolean english = isEnglish();
        AiToolNames.ConfirmTool confirmTool = AiToolNames.ConfirmTool.of(toolName)
                .orElseThrow(() -> new CodedIllegalArgumentException(ErrorCodes.TOOL_NOT_PREFLIGHTABLE,
                        "Tool " + toolName + " is outside the preflight scope (see isSupported)"));
        Job.JobType jobType = confirmTool.jobType();
        Long taskId = taskIdOf(argumentsJson);
        Optional<Task> task = readyTask != null ? Optional.of(readyTask) : jobService.findTask(taskId);

        Map<String, Object> target = targetOf(taskId, task);
        List<PreflightReport.Check> checks = new ArrayList<>(9);

        // ① 任务存在
        boolean exists = task.isPresent();
        checks.add(PreflightReport.check(CheckCode.TASK_EXISTS, exists, argsOf("taskId", taskId),
                exists ? "" : english ? "Task #" + taskId + " not found (or not accessible)"
                        : "未找到任务 #" + taskId + "（或当前无权访问）"));

        checks.add(typeMatchCheck(taskId, task, confirmTool, exists, english));
        addInFlightCheck(checks, taskId, jobType, exists, english);

        checks.add(freshPrecheckCheck(taskId, jobType, exists, english));

        // ⑤ 配置项 / 上传文件齐备（review-03 第 4 项：此前预检四项全过，批准后作业立刻 FAILED）
        checks.add(itemsCheck(taskId, task.orElse(null), english));
        checks.add(uploadCheck(taskId, task.orElse(null), jobType, english));

        // ⑥ 目标一致（把 ToolTargetResolver 的"参数目标 vs 工作区任务"判据前移；执行前仍复核）
        checks.add(targetConsistencyCheck(taskId, task.isPresent(), context, english));

        if (TOOL_EXPORT.equals(toolName)) {
            checks.add(exportStepCheck(taskId, task.orElse(null), exportStepPolicy, english));
            checks.add(exportDraftConditionCheck(taskId, argumentsJson, english, schemaContext));
        }

        Task present = task.orElse(null);
        // 仅 start_export 进入本预检：publishMode 恒为 null，保留报告键面与 reportHash 材料口径。
        String publishMode = null;
        Impact impact = impactOf(taskId, present, english);
        ConditionView conditions = exportConditionView(argumentsJson, english);
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String reportHash = reportHash(toolName, target, checks, impact.fact(), conditions.fact(), publishMode);
        return new PreflightReport(pass, target, checks, impact.text(), null, conditions.text(), publishMode,
                reportHash);
    }

    /**
     * 追加「无在途作业」检查项：任务不存在与非存在分支的 args/文案保持原口径。
     */
    private void addInFlightCheck(List<PreflightReport.Check> checks, Long taskId, Job.JobType jobType,
                                  boolean exists, boolean english) {
        if (!exists) {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("taskId", taskId == null ? null : String.valueOf(taskId));
            args.put("jobType", jobType.name());
            checks.add(PreflightReport.check(CheckCode.NO_JOB_IN_FLIGHT, false, args,
                    english ? "Task not found; running jobs cannot be checked" : "任务不存在，无法检查正在执行的作业"));
            return;
        }
        ConflictException inFlight = jobService.inFlightConflict(taskId, jobType);
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("taskId", taskId == null ? null : String.valueOf(taskId));
        args.put("jobType", jobType.name());
        checks.add(PreflightReport.check(CheckCode.NO_JOB_IN_FLIGHT, inFlight == null, args,
                inFlight == null ? "" : english ? "Another job is running for this task" : "该任务已有正在执行的作业"));
    }

    private PreflightReport inspectSpecial(String toolName, String argumentsJson, AiContext context,
                                           boolean hasDroppedConditions) {
        if (TOOL_CREATE_TASK.equals(toolName)) {
            return inspectCreate(argumentsJson, context, hasDroppedConditions);
        }
        if (AiToolNames.START_PRECHECK.equals(toolName)) {
            return inspectStartPrecheckLaunch(argumentsJson, context);
        }
        if (AiToolNames.START_REVIEW.equals(toolName)) {
            return inspectStartReview(argumentsJson, context);
        }
        if (AiToolNames.EXCEL_REPLACE.equals(toolName) || AiToolNames.EXCEL_EDIT.equals(toolName)
                || AiToolNames.EXCEL_HISTORY.equals(toolName)) {
            return inspectExcelWrite(toolName, argumentsJson, context);
        }
        return null;
    }

    /**
     * Excel 写入工具（replace/history）的 D0/D2 预检：只校验页面/Workbook 与声明式目标及输入，
     * 不读取单元格、不查找匹配、不构造 before/after；浏览器执行段仍复核真实数据、版本与实例。
     */
    private PreflightReport inspectExcelWrite(String toolName, String argumentsJson, AiContext context) {
        boolean english = isEnglish();
        Map<String, Object> target = new LinkedHashMap<>();
        String currentWorkbookId = excelCurrentWorkbookId(context);
        boolean replace = AiToolNames.EXCEL_REPLACE.equals(toolName);
        boolean edit = AiToolNames.EXCEL_EDIT.equals(toolName);
        JsonNode args = parseExcelWriteArguments(toolName, argumentsJson);
        String requestedWorkbook = (replace || edit) && args != null && args.hasNonNull("workbookId")
                ? args.get("workbookId").asText() : currentWorkbookId;
        String workbookName = resolveExcelWorkbookName(context, requestedWorkbook);
        target.put("workbookId", requestedWorkbook);
        target.put("workbookName", workbookName);
        if (replace) {
            putExcelReplaceTarget(target, args);
        } else if (edit) {
            putExcelEditTarget(target, args);
        } else {
            putExcelHistoryTarget(target, args);
        }
        List<PreflightReport.Check> checks = excelWriteChecks(context, args != null, requestedWorkbook,
                currentWorkbookId, workbookName, english);
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String impact = excelWriteImpact(toolName, english);
        String hash = reportHash(toolName, target, checks, impact, null, null);
        return new PreflightReport(pass, target, checks, impact, null, null, null, hash);
    }

    private static String excelCurrentWorkbookId(AiContext context) {
        Object extraWorkbookId = context == null || context.getExtra() == null ? null
                : context.getExtra().get("workbookId");
        return extraWorkbookId == null ? null : String.valueOf(extraWorkbookId);
    }

    private static JsonNode parseExcelWriteArguments(String toolName, String argumentsJson) {
        try {
            return PROTOCOL_ARGUMENTS_READER.readTree(StringUtils.defaultString(argumentsJson));
        } catch (Exception notJson) {
            log.warn("Failed to parse Excel write arguments; failing closed toolName={} context={}", toolName,
                    "excel-write-preflight", notJson);
            return null;
        }
    }

    private static void putExcelReplaceTarget(Map<String, Object> target, JsonNode args) {
        if (args == null) {
            return;
        }
        if (args.hasNonNull("sheetName")) {
            target.put("sheetName", args.get("sheetName").asText());
        }
        if (args.hasNonNull("sheetIndex")) {
            target.put("sheetIndex", args.get("sheetIndex").asInt());
        }
        if (args.has("range") && args.get("range").isObject()) {
            JsonNode range = args.get("range");
            Map<String, Object> targetRange = new LinkedHashMap<>();
            for (String key : List.of("row", "col", "rowCount", "colCount")) {
                if (range.hasNonNull(key)) {
                    targetRange.put(key, range.get(key).asInt());
                }
            }
            target.put("range", targetRange);
        }
        target.put("searchString", args.hasNonNull("searchString") ? args.get("searchString").asText() : null);
        target.put("replacement", args.hasNonNull("replacement") ? args.get("replacement").asText() : null);
        target.put("searchTarget", args.hasNonNull("searchTarget") ? args.get("searchTarget").asText() : "VALUE");
        target.put("searchOrder", args.hasNonNull("searchOrder") ? args.get("searchOrder").asText() : "ROW");
        target.put("matchCase", args.hasNonNull("matchCase") && args.get("matchCase").asBoolean());
        target.put("wholeCell", args.hasNonNull("wholeCell") && args.get("wholeCell").asBoolean());
        target.put("useWildcard", args.hasNonNull("useWildcard") && args.get("useWildcard").asBoolean());
    }

    private static void putExcelHistoryTarget(Map<String, Object> target, JsonNode args) {
        target.put("action", args != null && args.hasNonNull("action") ? args.get("action").asText() : null);
        target.put("steps", args != null && args.hasNonNull("steps") ? args.get("steps").asInt() : 1);
    }

    private static void putExcelEditTarget(Map<String, Object> target, JsonNode args) {
        if (args == null) {
            target.put("operationCount", 0);
            target.put("impactCells", 0);
            return;
        }
        if (args.hasNonNull("sheetName")) {
            target.put("sheetName", args.get("sheetName").asText());
        }
        if (args.hasNonNull("sheetIndex")) {
            target.put("sheetIndex", args.get("sheetIndex").asInt());
        }
        JsonNode operations = args.get("operations");
        List<Map<String, Object>> sanitized = new ArrayList<>();
        long impactCells = 0;
        if (operations != null && operations.isArray()) {
            for (JsonNode operation : operations) {
                if (operation == null || !operation.isObject()) {
                    continue;
                }
                Map<String, Object> one = new LinkedHashMap<>();
                String action = operation.hasNonNull("action") ? operation.get("action").asText() : null;
                one.put("action", action);
                copyExcelRange(one, "range", operation.get("range"));
                copyExcelRange(one, "sourceRange", operation.get("sourceRange"));
                copyExcelRange(one, "targetRange", operation.get("targetRange"));
                if (operation.hasNonNull("row")) {
                    one.put("row", operation.get("row").asInt());
                }
                if (operation.hasNonNull("count")) {
                    one.put("count", operation.get("count").asInt());
                }
                impactCells += excelEditOperationImpact(action, operation);
                sanitized.add(one);
            }
        }
        target.put("operations", sanitized);
        target.put("operationCount", sanitized.size());
        target.put("impactCells", impactCells);
    }

    private static void copyExcelRange(Map<String, Object> target, String key, JsonNode range) {
        if (range == null || !range.isObject()) {
            return;
        }
        Map<String, Object> copied = new LinkedHashMap<>();
        for (String field : List.of("row", "col", "rowCount", "colCount")) {
            if (range.hasNonNull(field)) {
                copied.put(field, range.get(field).asInt());
            }
        }
        target.put(key, copied);
    }

    private static long excelEditOperationImpact(String action, JsonNode operation) {
        if ("INSERT_ROWS".equals(action) || "DELETE_ROWS".equals(action)) {
            return operation.hasNonNull("count") ? Math.max(0, operation.get("count").asInt()) : 1;
        }
        JsonNode range = "COPY_RANGE".equals(action) ? operation.get("targetRange") : operation.get("range");
        if (range == null || !range.isObject() || !range.hasNonNull("rowCount")
                || !range.hasNonNull("colCount")) {
            return 0;
        }
        long rows = Math.max(0, range.get("rowCount").asInt());
        long cols = Math.max(0, range.get("colCount").asInt());
        return rows * cols;
    }

    private static List<PreflightReport.Check> excelWriteChecks(AiContext context, boolean argsParsed,
                                                                String requestedWorkbook, String currentWorkbookId, String workbookName, boolean english) {
        boolean pageOk = context != null && "excel-editor".equals(context.getPage());
        boolean workbookMatched = argsParsed && StringUtils.isNotBlank(requestedWorkbook)
                && StringUtils.equals(requestedWorkbook, currentWorkbookId);
        boolean workbookOk = workbookMatched && StringUtils.isNotBlank(workbookName);
        List<PreflightReport.Check> checks = new ArrayList<>(2);
        Map<String, Object> pageArgs = new LinkedHashMap<>();
        pageArgs.put("page", context == null ? null : context.getPage());
        checks.add(PreflightReport.check(CheckCode.EXCEL_PAGE, pageOk, pageArgs,
                pageOk ? "" : (english ? "Not on the Excel editor page" : "当前不在 Excel 在线编辑页")));
        Map<String, Object> workbookArgs = new LinkedHashMap<>();
        workbookArgs.put("workbookId", requestedWorkbook);
        checks.add(PreflightReport.check(CheckCode.EXCEL_WORKBOOK, workbookOk, workbookArgs,
                excelWorkbookDetail(english, workbookOk, workbookMatched)));
        return checks;
    }

    private static String excelWorkbookDetail(boolean english, boolean workbookOk, boolean workbookMatched) {
        if (workbookOk) {
            return "";
        }
        if (workbookMatched) {
            return english ? "Current workbook is not listed in the D0 workbook list"
                    : "当前工作簿不在 D0 工作簿列表中";
        }
        return english ? "Target workbook does not match the current workbook"
                : "目标 Workbook 与当前活动 Workbook 不一致";
    }

    private static String excelWriteImpact(String toolName, boolean english) {
        if (AiToolNames.EXCEL_REPLACE.equals(toolName)) {
            return english
                    ? "Approved: replace matching values in the current workbook; records and versions are still verified before writing"
                    : "批准后将在当前 Workbook 按上述条件执行替换；执行前仍会复核记录与版本。";
        }
        if (AiToolNames.EXCEL_EDIT.equals(toolName)) {
            return english
                    ? "Approved: apply the listed edit operations in order in the current workbook; formula, merge, instance and version checks still run before writing"
                    : "批准后将在当前 Workbook 按上述操作顺序编辑普通数据；执行前仍会复核公式、合并、实例与版本。";
        }
        return english
                ? "Approved: undo or redo the selected AI edit plans in the current workbook; plan state is still verified before writing"
                : "批准后将在当前 Workbook 按 AI 编辑计划撤销或恢复；执行前仍会核对计划前后状态。";
    }

    /**
     * 从当前 D0 {@code workbooks} 列表解析目标 Workbook 名称；缺失/非列表/无对应项/名称为空返回 null，
     * 由调用方按失败关闭处理（不猜测名称、不回落显示裸 ID）。
     */
    private static String resolveExcelWorkbookName(AiContext context, String workbookId) {
        if (context == null || context.getExtra() == null || StringUtils.isBlank(workbookId)) {
            return null;
        }
        Object raw = context.getExtra().get("workbooks");
        if (!(raw instanceof List<?> list)) {
            return null;
        }
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Object id = map.get("workbookId");
            if (!StringUtils.equals(workbookId, id == null ? null : String.valueOf(id))) {
                continue;
            }
            Object name = map.get("name");
            return name instanceof String text && StringUtils.isNotBlank(text) ? text : null;
        }
        return null;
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
     * 因此创建预检对非空 {@code defCodes} 优先使用本次操作目录快照批量校验
     * （{@link DefinitionSlotCatalog.Snapshot#contains(String)}），
     * 快照读取异常直接抛出交由预检边界处理，仅在该功能未装配快照读取服务时回退一次
     * {@link DefinitionService#findAll()} 建立已知编码集合；任一缺失仍 fail-closed：
     * <ul>
     * <li>全部存在 ⇒ 通过，且编码写进 {@code target.defCodes}、{@code CREATE_DEF_CODES.args}、
     *     影响面文案与报告指纹（确认卡上看到的就是被校验过的那一组）；</li>
     * <li>任一不存在/形状非法/校验器缺失 ⇒ <b>预检失败</b>，不进入确认门、不创建（fail-closed）；</li>
     * <li>NEW EXPORT 与 NEW IMPORT 省略/null/空数组 {@code defCodes} ⇒ 通过，由创建后的宿主选择卡收集配置
     *     （不产生 {@code CREATE_DEF_CODES} 检查）；续接缺失/null/空数组且未清空 ⇒ 不修改、不产生检查；
     *     只有 {@code clearDefinitions=true} 才是明确空候选（无候选可校验）。</li>
     * </ul>
     *
     * <p>NEW EXPORT 省略或空对象 {@code conditions} 表示无筛选，由后续筛选卡处理；NEW IMPORT 出现
     * {@code conditions} 或 {@code clearDefinitions} 键（含 null/false/空对象）在写 target 前失败关闭。
     * 执行前复核（{@code verifyApprovedReport}）会重跑本方法：批准与执行之间定义被删 ⇒ 指纹变化 ⇒
     * 要求重新确认，不会带着过期候选创建。
     *
     * <p>{@code openWizard} 以省略 = true 归一化后写入 target 与 reportHash，批准与执行看到的是同一份
     * 自动打开意图；非布尔值按 false 处理，不把未知值当成允许自动打开。
     */
    private PreflightReport inspectCreate(String argumentsJson, AiContext context, boolean hasDroppedConditions) {
        CreateInputs create = createInputs(argumentsJson, context);
        List<PreflightReport.Check> checks = createTargetChecks(create);
        DefCodes requested = defCodesOf(argumentsJson);
        SchemaSnapshotContext schema = newSchemaSnapshotContext();
        applyCreateDefCodeCheck(requested, create, checks, schema);
        boolean clear = isClearDefinitionsApplied(argumentsJson, create, requested, checks);
        ConditionsRequest requestedConditions = applyCreateConditionsCheck(argumentsJson, create, checks);
        List<String> defCodes = requested.codes();
        List<String> summaryDefCodes = create.continuationTask() == null ? defCodes
                : TaskService.effectiveDefinitionCodes(create.continuationTask(),
                requested.present() ? defCodes : null, clear);
        CreateImpact impact = renderCreateImpact(argumentsJson, create.type(), create.title(), defCodes,
                requestedConditions, create.continuationTask(), create.english());
        String configSummary = createConfigSummary(requested, create.continuationTask(), clear, create.english(),
                schema, create.type());
        String conditionSummary = createConditionSummary(requestedConditions, create.type(), summaryDefCodes,
                create.english(), schema, hasDroppedConditions);
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String reportHash = reportHash(TOOL_CREATE_TASK, create.target(), checks, impact.fact(),
                impact.conditionFact(), null);
        return new PreflightReport(pass, create.target(), checks, impact.text(), configSummary, conditionSummary,
                null, reportHash);
    }

    /**
     * {@code start_review} 的模型侧动作预检：工具不接受任何业务参数，复核人候选仅来自服务端配置；
     * 只读判定当前任务是否可分配（READY）并生成 {@code target.review}，不生成任何复核人预填。
     * 若模型或伪造请求携带任一业务参数（含 reviewerId），在进入分配预检前即失败关闭。
     */
    private PreflightReport inspectStartReview(String argumentsJson, AiContext context) {
        boolean english = isEnglish();
        Long taskId = context == null ? null : context.getTaskId();
        Optional<Task> found = taskId == null ? Optional.empty() : this.jobService.findTask(taskId);
        Task task = found.orElse(null);
        if (ReviewAssignmentForm.hasBusinessArguments(argumentsJson)) {
            return invalidReviewArgumentsReport(taskId, task, english);
        }
        TenantUser current = RequestContextUtils.currentOrNull();
        List<Map<String, Object>> options = reviewOptions(current);
        ReviewInspection checked = inspectAssignableReview(taskId, task, current, english);
        ReviewService.AssignmentInspection inspection = checked.inspection();
        Long precheckId = inspection != null && inspection.precheck() != null
                ? inspection.precheck().getId() : latestPrecheckId(taskId);
        Map<String, Object> target = reviewTarget(taskId, precheckId, options);
        List<PreflightReport.Check> checks = reviewChecks(taskId, task, null, checked, english);
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String impact = reviewImpact(inspection, english);
        String reportHash = reportHash(AiToolNames.START_REVIEW, target, checks, "review_assignment", null, null);
        return new PreflightReport(pass, target, checks, impact, null, null, null, reportHash);
    }

    /**
     * 宿主复核表单提交批准时的复核预检：复核人来自宿主表单 {@code reviewSubmission}，并调用
     * {@link ReviewService#inspectAssignment(Long, Long)} 校验候选、自提名、任务状态与 READY；
     * 仅 READY 通过，已分配等业务冲突保留真实错误码并失败关闭。
     */
    public PreflightReport inspectStartReviewConfirmation(AiContext context, Long reviewerId) {
        boolean english = isEnglish();
        Long taskId = context == null ? null : context.getTaskId();
        Optional<Task> found = taskId == null ? Optional.empty() : this.jobService.findTask(taskId);
        Task task = found.orElse(null);
        TenantUser current = RequestContextUtils.currentOrNull();
        List<Map<String, Object>> options = reviewOptions(current);
        ReviewInspection checked = inspectConfirmedReview(taskId, task, reviewerId, current, english);
        ReviewService.AssignmentInspection inspection = checked.inspection();
        Long precheckId = inspection != null && inspection.precheck() != null
                ? inspection.precheck().getId() : latestPrecheckId(taskId);
        Map<String, Object> target = reviewTarget(taskId, precheckId, options);
        List<PreflightReport.Check> checks = reviewChecks(taskId, task, reviewerId, checked, english);
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String impact = reviewImpact(inspection, english);
        String reportHash = reportHash(AiToolNames.START_REVIEW, target, checks, "review_assignment", null, null);
        return new PreflightReport(pass, target, checks, impact, null, null, null, reportHash);
    }

    private PreflightReport invalidReviewArgumentsReport(Long taskId, Task task, boolean english) {
        Map<String, Object> target = reviewTarget(taskId, null, List.of());
        List<PreflightReport.Check> checks = reviewBaseChecks(taskId, task, english);
        checks.add(PreflightReport.check(CheckCode.REVIEW_ASSIGNMENT, false,
                argsOf("taskId", taskId, "errorCode", ErrorCodes.REVIEW_STATE_INVALID),
                english ? "start_review does not accept business arguments; the reviewer is selected only in the host form"
                        : "start_review 不接受业务参数；复核人只能由宿主复核表单选择并提交"));
        String reportHash = reportHash(AiToolNames.START_REVIEW, target, checks, "review_assignment", null, null);
        return new PreflightReport(false, target, checks, "", null, null, null, reportHash);
    }

    private static List<PreflightReport.Check> reviewBaseChecks(Long taskId, Task task, boolean english) {
        List<PreflightReport.Check> checks = new ArrayList<>(3);
        boolean exists = task != null;
        checks.add(PreflightReport.check(CheckCode.TASK_EXISTS, exists, argsOf("taskId", taskId),
                exists ? "" : english ? "Task #" + taskId + " not found (or not accessible)"
                        : "未找到任务 #" + taskId + "（或当前无权访问）"));
        boolean typeMatch = task != null && task.getType() == Task.TaskType.IMPORT;
        checks.add(PreflightReport.check(CheckCode.TYPE_MATCH, typeMatch,
                argsOf("taskId", taskId, "taskType", task == null ? null : String.valueOf(task.getType())),
                typeMatch ? "" : english ? "Review assignment requires an IMPORT task" : "提交复核仅支持 IMPORT 任务"));
        return checks;
    }

    private List<Map<String, Object>> reviewOptions(TenantUser current) {
        if (this.reviewService == null || current == null) {
            return List.of();
        }
        return ReviewAssignmentForm.reviewerOptions(this.reviewService.listReviewers(), current.userId());
    }

    private ReviewInspection inspectAssignableReview(Long taskId, Task task, TenantUser current, boolean english) {
        if (this.reviewService == null || current == null) {
            return new ReviewInspection(null, null, ErrorCodes.REVIEW_STATE_INVALID,
                    english ? "Review assignment service is unavailable" : "复核分配服务当前不可用");
        }
        ReviewService.ReviewReadiness readiness = task == null
                ? ReviewService.ReviewReadiness.notImport()
                : this.reviewService.reviewReadiness(task);
        if (!readiness.ready()) {
            return new ReviewInspection(null, readiness, readiness.errorCode(),
                    reviewBlockDetail(readiness.blockReason(), english));
        }
        return new ReviewInspection(new ReviewService.AssignmentInspection(
                ReviewService.AssignmentStatus.READY, task, readiness.precheck()), readiness, null, "");
    }

    private ReviewInspection inspectConfirmedReview(Long taskId, Task task, Long reviewerId, TenantUser current,
                                                    boolean english) {
        if (taskId == null || task == null) {
            return new ReviewInspection(null, null, ErrorCodes.REVIEW_STATE_INVALID,
                    english ? "Current task was not found" : "未找到当前任务");
        }
        if (task.getType() != Task.TaskType.IMPORT) {
            return new ReviewInspection(null, null, ErrorCodes.REVIEW_STATE_INVALID,
                    english ? "Review assignment requires an IMPORT task" : "提交复核仅支持 IMPORT 任务");
        }
        if (reviewerId == null) {
            return new ReviewInspection(null, null, ErrorCodes.REVIEWER_INVALID,
                    english ? "Reviewer is required" : "必须选择复核人");
        }
        if (this.reviewService == null || current == null) {
            return new ReviewInspection(null, null, ErrorCodes.REVIEW_STATE_INVALID,
                    english ? "Review assignment service is unavailable" : "复核分配服务当前不可用");
        }
        try {
            return new ReviewInspection(this.reviewService.inspectAssignment(taskId, reviewerId), null, null, "");
        } catch (CodedIllegalArgumentException ex) {
            log.warn("start_review confirmation rejected by argument rule taskId={} reviewerId={} code={}",
                    taskId, reviewerId, ex.getCode(), ex);
            return new ReviewInspection(null, null, ex.getCode(), reviewFailureDetail(ex.getCode(), english));
        } catch (ConflictException ex) {
            log.warn("start_review confirmation rejected by task state taskId={} reviewerId={} code={}",
                    taskId, reviewerId, ex.getCode(), ex);
            return new ReviewInspection(null, null, ex.getCode(), reviewFailureDetail(ex.getCode(), english));
        }
    }

    private Long latestPrecheckId(Long taskId) {
        if (taskId == null || this.jobService == null) {
            return null;
        }
        return this.jobService.latestPrecheck(taskId).map(Job::getId).orElse(null);
    }

    private static Map<String, Object> reviewTarget(Long taskId, Long precheckId,
                                                    List<Map<String, Object>> options) {
        Map<String, Object> review = new LinkedHashMap<>();
        review.put("taskId", taskId == null ? null : String.valueOf(taskId));
        review.put("precheckJobId", precheckId == null ? null : String.valueOf(precheckId));
        review.put("options", ListUtils.defaultIfNull(options, List.of()));
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("review", review);
        return target;
    }

    private List<PreflightReport.Check> reviewChecks(Long taskId, Task task, Long reviewerId,
                                                     ReviewInspection checked, boolean english) {
        List<PreflightReport.Check> checks = reviewBaseChecks(taskId, task, english);
        Long precheckId = checked.inspection() != null && checked.inspection().precheck() != null
                ? checked.inspection().precheck().getId() : latestPrecheckId(taskId);
        Map<String, Object> reviewArgs = argsOf("taskId", taskId, "precheckJobId", precheckId);
        if (reviewerId != null) {
            reviewArgs.put("reviewerId", String.valueOf(reviewerId));
        }
        if (checked.readiness() != null) {
            reviewArgs.put("reviewBlockReason", checked.readiness().blockReason().name());
        }
        if (checked.failureCode() != null) {
            reviewArgs.put("errorCode", checked.failureCode());
        }
        boolean pass = checked.inspection() != null;
        String detail = pass ? "" : StringUtils.defaultIfBlank(checked.failureDetail(),
                reviewFailureDetail(checked.failureCode(), english));
        checks.add(PreflightReport.check(CheckCode.REVIEW_ASSIGNMENT, pass, reviewArgs, detail));
        return checks;
    }

    private static String reviewImpact(ReviewService.AssignmentInspection inspection, boolean english) {
        if (inspection == null) {
            return "";
        }
        return english ? "Will assign the confirmed reviewer after user submission"
                : "用户确认提交后将分配复核人并提交复核";
    }

    private static String reviewFailureDetail(String code, boolean english) {
        String normalized = StringUtils.defaultString(code);
        if (ErrorCodes.REVIEWER_INVALID.equals(normalized)) {
            return english ? "Reviewer is not in the configured candidate list" : "复核人不在候选列表";
        }
        if (ErrorCodes.REVIEWER_SELF_NOT_ALLOWED.equals(normalized)) {
            return english ? "Submitter must not assign themselves as reviewer" : "提交人不能自提名";
        }
        if (ErrorCodes.REVIEW_IMPORT_STALE.equals(normalized)) {
            return english ? "Review input snapshot is stale; recheck the task" : "复核输入快照已变化，请重新核对任务";
        }
        return english ? "Current task state does not allow review assignment" : "当前任务状态不允许提交复核";
    }

    private static String reviewBlockDetail(ReviewService.ReviewBlockReason reason, boolean english) {
        return switch (reason) {
            case READY -> "";
            case PENDING_REVIEW -> english
                    ? "Task is pending review (PENDING_REVIEW); wait for the reviewer, do not submit again"
                    : "任务已提交复核（PENDING_REVIEW），当前待复核，无需重复提交";
            case APPROVED -> english
                    ? "Task is already approved (APPROVED); do not submit for review again"
                    : "任务已通过复核（APPROVED），无需重复提交";
            case PUBLISHED -> english
                    ? "Task is already published (PUBLISHED); review is closed, do not retry"
                    : "任务已发布（PUBLISHED），复核流程已结束，无需重试";
            case CANCELLED -> english
                    ? "Task is cancelled (CANCELLED); review cannot be submitted, do not retry"
                    : "任务已取消（CANCELLED），不能提交复核，无需重试";
            case NO_PRECHECK -> english
                    ? "Task has no valid PRECHECK (NO_PRECHECK); complete a valid precheck before submitting for review"
                    : "任务尚无有效预检（NO_PRECHECK），请先完成预检后再提交复核";
            case PRECHECK_PENDING -> english
                    ? "Latest PRECHECK is pending (PRECHECK_PENDING); wait for precheck to finish before submitting for review"
                    : "最近预检尚未开始（PRECHECK_PENDING），请等待预检完成后再提交复核";
            case PRECHECK_RUNNING -> english
                    ? "Latest PRECHECK is running (PRECHECK_RUNNING); wait for precheck to finish before submitting for review"
                    : "最近预检正在运行（PRECHECK_RUNNING），请等待预检完成后再提交复核";
            case PRECHECK_FAILED -> english
                    ? "Latest PRECHECK failed (PRECHECK_FAILED); complete a new valid precheck before submitting for review"
                    : "最近预检失败（PRECHECK_FAILED），请重新完成有效预检后再提交复核";
            case PRECHECK_ERRORS -> english
                    ? "Latest PRECHECK has errors (PRECHECK_ERRORS); resolve errors and complete a new valid precheck before submitting for review"
                    : "最近预检存在错误（PRECHECK_ERRORS），请处理错误并重新完成有效预检后再提交复核";
            case STALE_ROUND -> english
                    ? "PRECHECK belongs to an obsolete round after rejection (STALE_ROUND); complete a new precheck before submitting for review"
                    : "驳回后的旧预检已失效（STALE_ROUND），请重新完成预检后再提交复核";
            case INPUT_DRIFT -> english
                    ? "Input or upload snapshot changed after precheck (INPUT_DRIFT); verify input and complete a new precheck before submitting for review"
                    : "预检后输入或上传快照已变化（INPUT_DRIFT），请核对输入并重新完成预检后再提交复核";
            case IN_FLIGHT -> english
                    ? "A job runner is still active for this task (IN_FLIGHT); wait for it to finish before submitting for review"
                    : "任务仍有执行器在运行（IN_FLIGHT），请等待当前执行结束后再提交复核";
            case NOT_IMPORT -> english
                    ? "Current task is not an IMPORT task or no task is bound (NOT_IMPORT); review submission is not supported"
                    : "当前任务不是导入任务或未绑定任务（NOT_IMPORT），不支持提交复核";
        };
    }

    private record ReviewInspection(ReviewService.AssignmentInspection inspection,
                                    ReviewService.ReviewReadiness readiness, String failureCode,
                                    String failureDetail) {
    }

    /**
     * 准备阶段预检（挂起准备卡）：校验未取消且未成功发布的 IMPORT、UPLOAD 步骤、选择已初始化且 items 非空、
     * 无在途作业/runner 冲突与目标一致；缺 UPLOAD 仅作为卡片提示不阻断挂卡。{@code reportHash} 为
     * {@code preparationHash}（不含卡内可变上传内容/版本/数量）。
     */
    public PreflightReport inspectStartPrecheckPreparation(String argumentsJson, AiContext context) {
        boolean english = isEnglish();
        Long taskId = taskIdOf(argumentsJson);
        Optional<Task> found = jobService.findTask(taskId);
        Task task = found.orElse(null);
        StartState state = startState(taskId, task);
        Map<String, Object> target = targetOf(taskId, found);
        ImportPrecheckFacts.PreparationSnapshot prep = ImportPrecheckFacts.preparation(
                taskId == null ? 0L : taskId, task, state.inFlight(), state.runner(), state.finalized());
        List<PreflightReport.Check> checks = preparationChecks(taskId, task, state, english, context);
        List<String> missing = missingUploadHints(taskId, state.defCodes());
        checks.add(PreflightReport.check(CheckCode.UPLOAD_PENDING, true,
                argsOf("taskId", taskId, "missing", missing, "itemCount", state.defCodes().size()),
                missing.isEmpty() ? "" : english ? "Uploads pending in the preparation card: "
                        + StringUtils.join(missing, ", ") : "待准备卡内上传：" + StringUtils.join(missing, "、")));
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String impactText = english ? "Will prepare precheck for " + state.defCodes().size() + " configuration items"
                : "将准备预检：" + state.defCodes().size() + " 个配置项";
        String configSummary = renderConfigCodes(state.defCodes(), english, newSchemaSnapshotContext());
        return new PreflightReport(pass, target, checks, impactText, configSummary, null, null,
                ImportPrecheckFacts.preparationHash(prep));
    }

    /**
     * 启动阶段预检（批准时）：每个选中 defCode 恰好一个 UPLOAD，读取 storageKey/@Version/sha256/size
     * 计算 {@code launchFactsHash}；缺失/重复/非法元数据失败关闭。
     */
    public PreflightReport inspectStartPrecheckLaunch(String argumentsJson, AiContext context) {
        return inspectStartPrecheckLaunch(argumentsJson, context, null).report();
    }

    /**
     * 启动阶段预检（带可选导入提交候选）：同一次读取 Task、UPLOAD 行与 digest 完成校验并规范化
     * 候选 Submission（不新增第二轮文件 IO）。候选为 {@code null} 时行为与两参入口一致。
     *
     * @return 报告 + 可选规范化提交值（候选无效或报告未通过时为 {@code null}）
     */
    public ImportLaunchInspection inspectStartPrecheckLaunch(String argumentsJson, AiContext context,
                                                             ImportPrepareSubmission candidate) {
        boolean english = isEnglish();
        Long taskId = taskIdOf(argumentsJson);
        Optional<Task> found = jobService.findTask(taskId);
        Task task = found.orElse(null);
        StartState state = startState(taskId, task);
        Map<String, Object> target = targetOf(taskId, found);
        List<TaskFile> uploads = taskId == null || this.taskFileRepository == null ? List.of()
                : this.taskFileRepository.findByTaskIdAndFileType(taskId, "UPLOAD");
        ImportPrecheckFacts.LaunchSnapshot launch = ImportPrecheckFacts.launch(
                taskId == null ? 0L : taskId, state.defCodes(), uploads, fileStorageService());
        List<PreflightReport.Check> checks = preparationChecks(taskId, task, state, english, context);
        Map<String, Object> uploadArgs = argsOf("taskId", taskId, "itemCount", state.defCodes().size(),
                "uploaded", launch.files().size(), "missing", launch.missing(), "duplicates", launch.duplicates(),
                "invalid", launch.invalid());
        checks.add(PreflightReport.check(CheckCode.HAS_UPLOAD,
                task != null && !state.defCodes().isEmpty() && launch.isComplete(), uploadArgs,
                uploadDetail(launch, english)));
        ImportPrepareSubmission normalized = null;
        if (candidate != null) {
            ImportSubmissionRules.Result rules = ImportSubmissionRules.validate(candidate, state.defCodes(),
                    uploads, launch, english);
            checks.add(PreflightReport.check(CheckCode.IMPORT_SUBMISSION, rules.pass(), argsOf(),
                    StringUtils.defaultString(rules.detail())));
            normalized = rules.submission();
        }
        boolean pass = checks.stream().allMatch(PreflightReport.Check::pass);
        String impactText = english ? "Will start precheck for " + state.defCodes().size() + " configuration items"
                : "将启动预检：" + state.defCodes().size() + " 个配置项";
        String configSummary = renderConfigCodes(state.defCodes(), english, newSchemaSnapshotContext());
        PreflightReport report = new PreflightReport(pass, target, checks, impactText, configSummary, null, null,
                ImportPrecheckFacts.launchFactsHash(launch));
        return new ImportLaunchInspection(report, pass ? normalized : null);
    }

    /**
     * 启动阶段预检结果：报告 + 可选规范化 {@link ImportPrepareSubmission}（普通执行前复核不带候选）。
     */
    public record ImportLaunchInspection(PreflightReport report, ImportPrepareSubmission submission) {
    }

    private List<PreflightReport.Check> preparationChecks(Long taskId, Task task, StartState state, boolean english,
                                                          AiContext context) {
        boolean exists = task != null;
        List<PreflightReport.Check> checks = new ArrayList<>();
        checks.add(PreflightReport.check(CheckCode.TASK_EXISTS, exists, argsOf("taskId", taskId),
                exists ? "" : english ? "Task #" + taskId + " not found" : "未找到任务 #" + taskId));
        checks.add(precheckTypeStatusCheck(taskId, task, state, english));
        checks.add(precheckUploadStepCheck(taskId, task, english));
        checks.add(PreflightReport.check(CheckCode.HAS_ITEMS, !state.defCodes().isEmpty(),
                argsOf("taskId", taskId, "itemCount", state.defCodes().size()),
                english ? "Select configuration items before precheck" : "请先选择配置项再发起预检"));
        checks.add(precheckSelectionInitializedCheck(taskId, task, state, english));
        checks.add(precheckInFlightCheck(taskId, state, english));
        checks.add(PreflightReport.check(CheckCode.RUNNER_IDLE, !state.runner(), argsOf("taskId", taskId),
                state.runner() ? english ? "A previous runner is still active" : "上一次执行器仍在收尾" : ""));
        checks.add(targetConsistencyCheck(taskId, exists, context, english));
        return checks;
    }

    private static PreflightReport.Check precheckTypeStatusCheck(Long taskId, Task task, StartState state,
                                                                 boolean english) {
        boolean valid = task != null && task.getType() == Task.TaskType.IMPORT && !state.finalized();
        return PreflightReport.check(CheckCode.TYPE_MATCH, valid,
                argsOf("taskId", taskId, "taskType", task == null ? null : String.valueOf(task.getType())),
                valid ? "" : english ? "Task must be an IMPORT task that is neither cancelled nor successfully published"
                        : "任务必须是未取消且未成功发布的 IMPORT 任务");
    }

    private static PreflightReport.Check precheckUploadStepCheck(Long taskId, Task task, boolean english) {
        boolean ready = task != null && TaskSteps.UPLOAD.equals(task.getCurrentStep());
        return PreflightReport.check(CheckCode.STEP_READY, ready,
                argsOf("taskId", taskId, "step", task == null ? null : task.getCurrentStep(),
                        "expectedStep", TaskSteps.UPLOAD),
                ready ? "" : english ? "Task must be at the UPLOAD step" : "任务必须处于 UPLOAD 步骤");
    }

    private static PreflightReport.Check precheckSelectionInitializedCheck(Long taskId, Task task, StartState state,
                                                                           boolean english) {
        boolean initialized = task != null && TaskSlotResolver.isSelectionInitialized(task)
                && !state.defCodes().isEmpty();
        return PreflightReport.check(CheckCode.SELECTION_INITIALIZED, initialized, argsOf("taskId", taskId),
                initialized ? "" : english ? "Selection must be initialized" : "配置选择尚未初始化");
    }

    private static PreflightReport.Check precheckInFlightCheck(Long taskId, StartState state, boolean english) {
        return PreflightReport.check(CheckCode.NO_JOB_IN_FLIGHT, !state.inFlight(),
                argsOf("taskId", taskId, "jobType", Job.JobType.PRECHECK.name()),
                state.inFlight() ? english ? "Another precheck is running for this task" : "该任务已有正在执行的预检" : "");
    }

    private StartState startState(Long taskId, Task task) {
        if (task == null) {
            return new StartState(List.of(), false, false, false);
        }
        return new StartState(ImportPrecheckFacts.sortedSelection(task),
                jobService.inFlightConflict(taskId, Job.JobType.PRECHECK) != null,
                jobService.runnerConflict(taskId) != null,
                jobService.finalizedConflict(task, Job.JobType.PRECHECK) != null);
    }

    private List<String> missingUploadHints(Long taskId, List<String> defCodes) {
        if (taskId == null || this.taskFileRepository == null) {
            return defCodes;
        }
        List<TaskFile> uploads = this.taskFileRepository.findByTaskIdAndFileType(taskId, "UPLOAD");
        List<String> present = ObjectUtils.getIfNull(uploads, List.<TaskFile>of()).stream()
                .map(TaskFile::getDefCode).filter(StringUtils::isNotBlank).toList();
        return defCodes.stream().filter(code -> !present.contains(code)).toList();
    }

    private static String uploadDetail(ImportPrecheckFacts.LaunchSnapshot launch, boolean english) {
        List<String> parts = new ArrayList<>();
        if (CollectionUtils.isNotEmpty(launch.missing())) {
            parts.add((english ? "missing: " : "缺失：") + StringUtils.join(launch.missing(), ", "));
        }
        if (CollectionUtils.isNotEmpty(launch.duplicates())) {
            parts.add((english ? "duplicates: " : "重复：") + StringUtils.join(launch.duplicates(), ", "));
        }
        if (CollectionUtils.isNotEmpty(launch.invalid())) {
            parts.add((english ? "invalid metadata: " : "非法元数据：") + StringUtils.join(launch.invalid(), ", "));
        }
        return StringUtils.join(parts, "; ");
    }

    private record StartState(List<String> defCodes, boolean inFlight, boolean runner, boolean finalized) {
    }

    /**
     * 解析创建参数并解析续接目标：续接成功时类型/标题/taskId 以目标任务为准。
     */
    private CreateInputs createInputs(String argumentsJson, AiContext context) {
        boolean english = isEnglish();
        Map<String, Object> target = new LinkedHashMap<>();
        String type = argumentText(argumentsJson, "taskType");
        String title = argumentText(argumentsJson, "title");
        boolean typeValid = Strings.CI.equals("EXPORT", type) || Strings.CI.equals("IMPORT", type);
        Task.TaskType requestedType = typeValid
                ? Task.TaskType.valueOf(StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT)) : null;
        target.put("type", typeValid ? StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT) : null);
        target.put("title", title);
        target.put("openWizard", RunContextRefresher.isOpenWizard(argumentsJson));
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
        if (create.continuationRequest().present()) {
            checks.add(PreflightReport.check(CheckCode.CREATE_CONTINUATION,
                    create.continuation().failure().isEmpty(),
                    argsOf("continuationOfTaskId", create.continuationRequest().taskId()),
                    create.continuation().failure()));
        }
        return checks;
    }

    private void applyCreateDefCodeCheck(DefCodes requested, CreateInputs create,
                                         List<PreflightReport.Check> checks, SchemaSnapshotContext schema) {
        PreflightReport.Check defCodeCheck = checkCreateDefCodes(requested, create.english(), schema);
        if (defCodeCheck != null) {
            if (CollectionUtils.isNotEmpty(requested.codes()) || requested.invalid()) {
                create.target().put("defCodes", requested.codes());
            }
            checks.add(defCodeCheck);
        }
    }

    /**
     * 明确清空只允许续接、且不能与非空 defCodes 同时出现；NEW IMPORT 出现该键一律拒绝，返回归一后的清空标志。
     */
    private boolean isClearDefinitionsApplied(String argumentsJson, CreateInputs create, DefCodes requested,
                                              List<PreflightReport.Check> checks) {
        ClearDefinitions clearDefinitions = clearDefinitionsOf(argumentsJson);
        if (isNewImport(create)) {
            if (hasArgument(argumentsJson, "clearDefinitions")) {
                checks.add(PreflightReport.check(CheckCode.CREATE_CLEAR_DEFINITIONS, false,
                        argsOf("clearDefinitions", clearDefinitions.value()),
                        importUnsupportedParameterDetail(create.english(), "clearDefinitions")));
            }
            return false;
        }
        boolean clear = clearDefinitions.present() && clearDefinitions.value();
        if (clear) {
            create.target().put("clearDefinitions", true);
        }
        if (clearDefinitions.invalid() || clear) {
            String failure = clearDefinitionsFailure(clearDefinitions, create, requested);
            checks.add(PreflightReport.check(CheckCode.CREATE_CLEAR_DEFINITIONS, failure.isEmpty(),
                    argsOf("clearDefinitions", clear), failure));
        }
        return clear;
    }

    private String clearDefinitionsFailure(ClearDefinitions clearDefinitions, CreateInputs create,
                                           DefCodes requested) {
        boolean english = create.english();
        if (clearDefinitions.invalid()) {
            return english ? "clearDefinitions must be a boolean" : "clearDefinitions 必须是布尔值";
        }
        if (!create.continuationRequest().present()) {
            return english ? "clearDefinitions is only allowed when continuing an existing task"
                    : "clearDefinitions 只允许在续接当前任务时使用";
        }
        if (requested.present() && CollectionUtils.isNotEmpty(requested.codes())) {
            return english ? "clearDefinitions=true conflicts with non-empty defCodes"
                    : "clearDefinitions=true 与非空 defCodes 冲突";
        }
        return "";
    }

    private ConditionsRequest applyCreateConditionsCheck(String argumentsJson, CreateInputs create,
                                                         List<PreflightReport.Check> checks) {
        if (isNewImport(create)) {
            if (hasArgument(argumentsJson, "conditions")) {
                checks.add(PreflightReport.check(CheckCode.CREATE_CONDITIONS, false, argsOf(),
                        importUnsupportedParameterDetail(create.english(), "conditions")));
            }
            return new ConditionsRequest(false, null);
        }
        ConditionsRequest requestedConditions = conditionsOf(argumentsJson);
        if (requestedConditions.present()) {
            create.target().put("conditions", conditionsMap(requestedConditions.node()));
        }
        return requestedConditions;
    }

    private static boolean isNewImport(@NonNull CreateInputs create) {
        return !create.continuationRequest().present() && Strings.CI.equals("IMPORT", create.type());
    }

    private static boolean hasArgument(String argumentsJson, @NonNull String name) {
        JsonNode arguments = parseObject(argumentsJson);
        return arguments != null && arguments.has(name);
    }

    @NonNull
    private static String importUnsupportedParameterDetail(boolean english, @NonNull String parameter) {
        if (english) {
            return "IMPORT tasks do not support the " + parameter
                    + " parameter. Omit it and try again; no task was created.";
        }
        return "IMPORT 任务不支持 " + parameter + " 参数；请省略该参数后重试，本次未创建任务。";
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
        ConflictException finalized = finalizedOf(taskId, present, jobType);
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
        // ④ 预检指纹新鲜：EXPORT 不依赖既往预检查 —— 通过但如实说明依据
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
        return PreflightReport.check(CheckCode.FRESH_PRECHECK, true, precheckArgs,
                describeFingerprint(precheckBasis, english));
    }

    private PreflightReport.Check checkCreateDefCodes(DefCodes requested, boolean english,
                                                      SchemaSnapshotContext schema) {
        // 结构化 defCodes：宿主校验通过后才允许成为"已知配置"候选
        List<String> defCodes = requested.codes();
        if (!requested.present()) {
            // NEW EXPORT/IMPORT 省略/null = 交给创建后宿主选择卡收集；续接省略/null = 不修改配置。
            return null;
        }
        if (!requested.invalid()) {
            if (defCodes.isEmpty()) {
                // 空数组没有可校验项；NEW 由选择卡默认全选，续接按无修改处理（清空只由 clearDefinitions 表达）。
                return null;
            }
            return validateKnownCreateDefCodes(defCodes, english, snapshotOrNull(schema));
        }
        if (requested.present()) {
            return invalidCreateDefCodesCheck(defCodes, english);
        }
        return null;
    }

    private PreflightReport.Check validateKnownCreateDefCodes(List<String> defCodes, boolean english,
                                                              DefinitionSlotCatalog.Snapshot catalogSnapshot) {
        if (this.definitionService == null) {
            // 少了校验器不得静默跳过校验（直调/测试构造器路径）
            return PreflightReport.check(CheckCode.CREATE_DEF_CODES, false,
                    argsOf("defCodes", defCodes, "missing", List.of()),
                    english ? "Configuration items cannot be verified right now; the task was not created"
                            : "暂时无法核对配置项，本次未创建");
        }
        List<String> missing = new ArrayList<>();
        if (catalogSnapshot != null) {
            collectMissingDefCodes(defCodes, catalogSnapshot, missing);
        } else {
            collectMissingDefCodes(defCodes, knownDefinitionCodes(), missing);
        }
        if (missing.isEmpty()) {
            return PreflightReport.check(CheckCode.CREATE_DEF_CODES, true,
                    argsOf("defCodes", defCodes, "missing", missing), "");
        }
        log.warn("Configuration items not found while validating defCodes codes={}", missing);
        String detail = english
                ? "Unknown configuration items: " + StringUtils.join(missing, ", ")
                + "; choose existing configuration items before creating the task"
                : "配置项不存在：" + StringUtils.join(missing, ", ") + "；请选择存在的配置项后再创建";
        return PreflightReport.check(CheckCode.CREATE_DEF_CODES, false,
                argsOf("defCodes", defCodes, "missing", missing), detail);
    }

    private static void collectMissingDefCodes(List<String> defCodes,
                                               DefinitionSlotCatalog.Snapshot catalogSnapshot,
                                               List<String> missing) {
        for (String defCode : defCodes) {
            if (!catalogSnapshot.contains(defCode)) {
                missing.add(defCode);
            }
        }
    }

    private static void collectMissingDefCodes(List<String> defCodes, Set<String> knownCodes,
                                               List<String> missing) {
        for (String defCode : defCodes) {
            if (!knownCodes.contains(defCode)) {
                missing.add(defCode);
            }
        }
    }

    private Set<String> knownDefinitionCodes() {
        Set<String> knownCodes = new HashSet<>();
        for (ConfigDefinition definition : CollectionUtils.emptyIfNull(this.definitionService.findAll())) {
            if (definition != null && StringUtils.isNotBlank(definition.getCode())) {
                knownCodes.add(definition.getCode());
            }
        }
        return knownCodes;
    }

    private PreflightReport.Check invalidCreateDefCodesCheck(List<String> defCodes, boolean english) {
        // 形状非法（非字符串数组/含空编码）：同样不得创建
        String invalidDetail = english
                ? defCodes.isEmpty() ? "The configuration item code list must not be empty (task not created)"
                : "Configuration item codes must not be blank or invalid (task not created)"
                : defCodes.isEmpty() ? "配置项编码列表不能为空（本次未创建）"
                : "配置项编码不能为空或包含无效内容（本次未创建）";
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
        if (RunContextRefresher.isOpenWizard(argumentsJson)) {
            return impact;
        }
        return new CreateImpact(impact.text() + (english ? " (the wizard will not open automatically)"
                : "（不自动打开向导）"), impact.fact(), impact.conditionFact());
    }

    private CreateImpact renderContinuationImpact(Task task, ConditionView continued, boolean english) {
        String title = task.getTitle();
        String trimmedTitle = StringUtils.trim(title);
        if (task.getType() == Task.TaskType.IMPORT) {
            String importText = english
                    ? "Will continue IMPORT task #" + task.getId()
                    + (StringUtils.isBlank(title) ? "" : " \"" + trimmedTitle + "\"")
                    + "; configuration updates will refresh the import selection card and continue after submission"
                    : "将续接 IMPORT 任务 #" + task.getId()
                    + (StringUtils.isBlank(title) ? "" : "「" + trimmedTitle + "」")
                    + "；本次配置更新会刷新导入选择卡，提交后继续";
            return new CreateImpact(importText, "continue:IMPORT:" + task.getId() + ":" + StringUtils.defaultString(title),
                    "continue:none");
        }
        String text = english
                ? "Will continue " + task.getType() + " task #" + task.getId()
                + (StringUtils.isBlank(title) ? "" : " \"" + trimmedTitle + "\"")
                + "; configuration or condition differences will be merged into the selection and filter cards"
                : "将续接 " + task.getType() + " 任务 #" + task.getId()
                + (StringUtils.isBlank(title) ? "" : "「" + trimmedTitle + "」")
                + "；本次配置/条件更新会刷新选择与筛选卡，提交后继续";
        String fact = "continue:" + task.getType() + ":" + task.getId() + ":" + StringUtils.defaultString(title);
        return new CreateImpact(text, fact, continued.fact());
    }

    private CreateImpact renderNewImpact(String type, String title, List<String> defCodes,
                                         ConditionsRequest requested, boolean english) {
        boolean typeValid = Strings.CI.equals("EXPORT", type) || Strings.CI.equals("IMPORT", type);
        String label = typeValid ? StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT)
                : english ? "unknown type" : "未知类型";
        String trimmedTitle = StringUtils.trim(title);
        String codesText = defCodes.isEmpty() ? ""
                : english ? " · configuration items: " + StringUtils.join(defCodes, ", ")
                : " · 配置项：" + StringUtils.join(defCodes, "、");
        String text = english ? "Will create a " + label + " task"
                + (StringUtils.isBlank(title) ? "" : " \"" + trimmedTitle + "\"") + codesText
                : "将创建 " + label + " 任务" + (StringUtils.isBlank(title) ? "" : "「" + trimmedTitle + "」") + codesText;
        String fact = "create:" + (typeValid ? StringUtils.upperCase(StringUtils.trim(type), Locale.ROOT) : "-") + ":"
                + StringUtils.defaultString(title) + ":" + StringUtils.join(defCodes, ",")
                + (requested.present() ? ":" + requested.node() : "");
        return new CreateImpact(text, fact, "create:none");
    }

    /**
     * 创建摘要的配置行：IMPORT 无具体配置事实时不产生该行，避免“暂未确定”占位。
     */
    private String createConfigSummary(DefCodes requested, Task continuationTask, boolean clear, boolean english,
                                       SchemaSnapshotContext schema, String type) {
        String summary = renderConfigSummary(requested, continuationTask, clear, english, schema);
        if (Strings.CI.equals("IMPORT", type) && isUndeterminedImportConfig(requested, continuationTask, clear)) {
            return null;
        }
        return summary;
    }

    /**
     * IMPORT 配置摘要无事实且无真实候选时属于占位：本次非法/新建空配置，或续接当前无配置项且
     * 本次省略/空 defCodes 且未明确清空；真实候选与明确清空的“（空）”不命中。
     */
    private static boolean isUndeterminedImportConfig(DefCodes requested, Task continuationTask, boolean clear) {
        if (requested.invalid()) {
            return true;
        }
        List<String> requestedCodes = requested.codes();
        if (continuationTask == null) {
            return CollectionUtils.isEmpty(requestedCodes);
        }
        boolean noCandidate = !clear && (!requested.present() || CollectionUtils.isEmpty(requestedCodes));
        return CollectionUtils.isEmpty(taskDefCodes(continuationTask)) && noCandidate;
    }

    /**
     * 配置摘要正文：新建按本次参数，续接展示当前集合与本次最终候选。
     * 无事实时统一“暂未确定”；不推断“全部配置项”，也不读页面选择状态。
     */
    private String renderConfigSummary(DefCodes requested, Task continuationTask, boolean clear, boolean english,
                                       SchemaSnapshotContext schema) {
        if (requested.invalid()) {
            return notDetermined(english);
        }
        List<String> requestedCodes = requested.codes();
        if (continuationTask == null) {
            return renderConfigCodes(requestedCodes, english, schema);
        }
        List<String> currentCodes = taskDefCodes(continuationTask);
        String current = renderConfigCodes(currentCodes, english, schema);
        if (!clear && (!requested.present() || requestedCodes.isEmpty())) {
            return (english ? "Current: " : "当前：") + current;
        }
        List<String> candidate = TaskService.effectiveDefinitionCodes(continuationTask,
                requested.present() ? requestedCodes : null, clear);
        String candidateText = candidate.isEmpty() ? (english ? "(empty)" : "（空）")
                : renderConfigCodes(candidate, english, schema);
        return (english ? "Current: " : "当前：") + current
                + (english ? "; this request: " : "；本次候选：") + candidateText;
    }

    private String renderConfigCodes(List<String> codes, boolean english, SchemaSnapshotContext schema) {
        if (CollectionUtils.isEmpty(codes)) {
            return notDetermined(english);
        }
        List<String> parts = new ArrayList<>(codes.size());
        for (String code : codes) {
            parts.add(configSummaryPart(code, english, schema));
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

    private String configSummaryPart(String code, boolean english, SchemaSnapshotContext schema) {
        String name = this.exportFilterSchemaService == null ? null
                : displayNameFor(snapshotOrNull(schema), code);
        if (StringUtils.isBlank(name)) {
            return code;
        }
        String trimmedName = StringUtils.trim(name);
        if (code.equals(trimmedName)) {
            return code;
        }
        return english ? code + " (" + trimmedName + ")" : code + "（" + trimmedName + "）";
    }

    /**
     * 创建摘要的条件行：只读 {@code {fields:[{fieldCode,operator,value,defCode?}]}} 的展示解析。
     * 不做 normalize、不新增通过/拒绝结论；IMPORT 没有导出筛选条件时不产生该行，返回 {@code null}；
     * 可生成摘要的条件逐项输出，无法生成摘要的单项跳过；直接输出摘要，存在丢弃条件时加部分无效后缀，
     * 全部无法生成时有丢弃返回“未识别到有效的筛选条件”，无丢弃保持“暂未确定”。
     */
    private String createConditionSummary(ConditionsRequest requested, String type,
                                          List<String> defCodes, boolean english, SchemaSnapshotContext schema,
                                          boolean hasDroppedConditions) {
        if (Strings.CI.equals("IMPORT", type)) {
            return null;
        }
        if (!Strings.CI.equals("EXPORT", type) || !requested.present()) {
            return notDetermined(english);
        }
        RecognizedFilterSummary summary = recognizedFilterSummary(requested.node(), defCodes, english, schema);
        if (!summary.hasRecognizedClause()) {
            return hasDroppedConditions ? noRecognizedFiltersText(english) : summary.text();
        }
        return hasDroppedConditions ? StringUtils.join(summary.text(), invalidConditionsSuffix(english)) : summary.text();
    }

    private record RecognizedFilterSummary(boolean hasRecognizedClause, @NonNull String text) {
    }

    @NonNull
    private RecognizedFilterSummary recognizedFilterSummary(JsonNode node, List<String> defCodes, boolean english,
                                                            SchemaSnapshotContext schema) {
        JsonNode fields = node == null ? null : node.get("fields");
        if (fields == null || !fields.isArray() || fields.isEmpty()) {
            return new RecognizedFilterSummary(false, notDetermined(english));
        }
        List<String> clauses = new ArrayList<>(fields.size());
        for (JsonNode entry : fields) {
            String clause = conditionSummaryClause(entry, defCodes, english, schema);
            if (clause != null) {
                clauses.add(clause);
            }
        }
        if (CollectionUtils.isEmpty(clauses)) {
            return new RecognizedFilterSummary(false, notDetermined(english));
        }
        return new RecognizedFilterSummary(true, StringUtils.join(clauses, english ? "; " : "；"));
    }

    private static String noRecognizedFiltersText(boolean english) {
        return english ? "No valid filters recognized" : "未识别到有效的筛选条件";
    }

    private static String invalidConditionsSuffix(boolean english) {
        return english ? "; some conditions were invalid and were not applied"
                : "；部分条件不合法，未予采纳";
    }

    private String conditionSummaryClause(JsonNode entry, List<String> defCodes, boolean english,
                                          SchemaSnapshotContext schema) {
        if (entry == null || !entry.isObject()) {
            return null;
        }
        JsonNode fieldCodeNode = entry.get("fieldCode");
        if (fieldCodeNode != null && !fieldCodeNode.isNull() && !fieldCodeNode.isTextual()) {
            return null;
        }
        JsonNode operatorNode = entry.get("operator");
        if (operatorNode == null || !operatorNode.isTextual()
                || !ConditionOperators.isKnown(operatorNode.asText())) {
            return null;
        }
        // 未指定字段的条件项按公共计税单元展示（与创建阶段解析同一口径）
        String fieldCode = fieldCodeNode == null || fieldCodeNode.isNull()
                || StringUtils.isBlank(fieldCodeNode.asText())
                ? TaxUnitCatalog.COMMON_FIELD_CODE : StringUtils.trim(fieldCodeNode.asText());
        String operator = ConditionOperators.normalize(operatorNode.asText());
        String entryDefCode = null;
        if (entry.hasNonNull("defCode")) {
            JsonNode defCodeNode = entry.get("defCode");
            if (!defCodeNode.isTextual() || StringUtils.isBlank(defCodeNode.asText())) {
                return null;
            }
            entryDefCode = StringUtils.trim(defCodeNode.asText());
        }
        String label = conditionFieldLabel(fieldCode, entryDefCode, defCodes, schema);
        if (label == null) {
            return null;
        }
        String operatorLabel = ConditionOperators.label(operator, english);
        if (!ConditionOperators.hasValue(operator)) {
            return label + " " + operatorLabel;
        }
        return summarizeConditionValue(label, operator, operatorLabel, entry.get("value"), english);
    }

    private String summarizeConditionValue(String label, String operator, String operatorLabel,
                                           JsonNode valueNode, boolean english) {
        if (!(conditionValues(valueNode) instanceof ConditionValueResult.Values parsed)
                || CollectionUtils.isEmpty(parsed.values())) {
            return null;
        }
        List<String> values = parsed.values();
        String joined = StringUtils.join(values, english ? ", " : "、");
        if ("EQ".equals(operator) || "IN".equals(operator)) {
            return label + (english ? ": " : "：") + joined;
        }
        return label + " " + operatorLabel + " " + joined;
    }

    private String conditionFieldLabel(String fieldCode, String entryDefCode, List<String> defCodes,
                                       SchemaSnapshotContext schema) {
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
            for (ExportFilterDefinition definition : schemaFor(snapshotOrNull(schema), defCode)) {
                if (fieldCode.equals(definition.key())) {
                    return definition.label();
                }
            }
        }
        if (StringUtils.isNotBlank(entryDefCode)) {
            // 指明了配置项却查不到：保持 fail-closed，不回退公共筛选。
            return null;
        }
        List<ExportFilterDefinition> commonFilters = this.exportFilterSchemaService.commonFilters();
        if (CollectionUtils.isEmpty(commonFilters)) {
            return null;
        }
        for (ExportFilterDefinition definition : commonFilters) {
            if (definition != null && fieldCode.equals(definition.key())) {
                return definition.label();
            }
        }
        return null;
    }

    private sealed interface ConditionValueResult
            permits ConditionValueResult.Values, ConditionValueResult.Invalid {
        record Values(List<String> values) implements ConditionValueResult {
        }

        record Invalid() implements ConditionValueResult {
        }
    }

    private static ConditionValueResult conditionValues(JsonNode valueNode) {
        if (valueNode == null || valueNode.isNull()) {
            return new ConditionValueResult.Values(List.of());
        }
        if (valueNode.isArray()) {
            List<String> values = new ArrayList<>(valueNode.size());
            for (JsonNode item : valueNode) {
                String value = scalarText(item);
                if (StringUtils.isEmpty(value)) {
                    return new ConditionValueResult.Invalid();
                }
                values.add(value);
            }
            return new ConditionValueResult.Values(values);
        }
        String value = scalarText(valueNode);
        if (value == null) {
            return new ConditionValueResult.Invalid();
        }
        return new ConditionValueResult.Values(value.isEmpty() ? List.of() : List.of(value));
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
    private record ContinuationRequest(boolean present, Long taskId) {

        static ContinuationRequest absent() {
            return new ContinuationRequest(false, null);
        }
    }

    /**
     * {@code clearDefinitions} 的三态：缺省 = false；显式布尔才有效；非布尔失败关闭。
     */
    private record ClearDefinitions(boolean present, boolean value, boolean invalid) {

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
        if (!request.present()) {
            return new ContinuationTarget(null, "");
        }
        ContinuationTarget guardFailure = continuationGuardFailure(request, context, requestedType, english);
        if (guardFailure != null) {
            return guardFailure;
        }
        Long taskId = request.taskId();
        Optional<Task> found = this.jobService.findTask(taskId);
        if (found.isEmpty()) {
            return ContinuationTarget.failed(english
                    ? "Task #" + taskId + " does not exist; nothing was continued"
                    : "任务 #" + taskId + " 不存在，本次未续接");
        }
        return continuationEligibilityFailure(found.get(), taskId, requestedType, english);
    }

    private ContinuationTarget continuationGuardFailure(ContinuationRequest request, AiContext context,
                                                        Task.TaskType requestedType, boolean english) {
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
        if (requestedType != Task.TaskType.EXPORT && requestedType != Task.TaskType.IMPORT) {
            return ContinuationTarget.failed(english
                    ? "create_task can continue only an EXPORT or IMPORT task"
                    : "create_task 只能续接 EXPORT 或 IMPORT 任务");
        }
        return null;
    }

    private ContinuationTarget continuationEligibilityFailure(Task task, Long taskId, Task.TaskType requestedType,
                                                              boolean english) {
        if (task.getType() != requestedType) {
            return ContinuationTarget.failed(english
                    ? "Task #" + taskId + " is not "
                    + (requestedType == Task.TaskType.EXPORT ? "an" : "a")
                    + " " + requestedType + " task; nothing was continued"
                    : "任务 #" + taskId + " 不是 " + requestedType + " 任务，本次未续接");
        }
        if (task.getStatus() != Task.TaskStatus.ACTIVE) {
            return ContinuationTarget.failed(english
                    ? "Task #" + taskId + " is " + task.getStatus() + "; only ACTIVE " + requestedType
                    + " tasks can be continued"
                    : "任务 #" + taskId + " 已是 " + task.getStatus() + "，只能续接未完成的 " + requestedType + " 任务");
        }
        if (!TaskService.isContinuationEligible(task, requestedType)) {
            return ContinuationTarget.failed(english
                    ? "Task #" + taskId + " is not eligible for continuation; nothing was continued"
                    : "任务 #" + taskId + " 不满足续接条件，本次未续接");
        }
        return new ContinuationTarget(task, "");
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
            JsonNode node = PROTOCOL_ARGUMENTS_READER.readTree(argumentsJson);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ex) {
            log.warn("Failed to parse JSON arguments", ex);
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
            return CONDITION_MAP_READER.readValue(ProtocolJson.WRITER.writeValueAsString(conditionsNode));
        } catch (Exception ex) {
            log.warn("Failed to convert conditions JSON to map", ex);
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
            node = PROTOCOL_ARGUMENTS_READER.readTree(argumentsJson);
        } catch (Exception ex) {
            log.warn("Failed to parse create_task defCodes JSON", ex);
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
            String code = StringUtils.trim(element.asText());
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
        List<TaskItem> items = ObjectUtils.getIfNull(task.getItems(), List.of());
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
        return PreflightReport.check(CheckCode.HAS_UPLOAD, true, args,
                english ? "Export jobs need no upload" : "导出作业不需要上传文件");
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
        if (hostAfterSelection && TaskSteps.SELECT_DEFS.equals(step) && CollectionUtils.isNotEmpty(task.getItems())) {
            return PreflightReport.check(CheckCode.STEP_READY, true, args, "");
        }
        return PreflightReport.check(CheckCode.STEP_READY, false, args,
                english
                        ? "Task #" + taskId + " is not ready for export; complete the preceding steps in the export "
                        + "wizard first"
                        : "任务 #" + taskId + " 尚未进入导出步骤；请按导出向导依次完成前置步骤");
    }

    private PreflightReport.Check exportDraftConditionCheck(Long taskId, String argumentsJson,
                                                            boolean english, SchemaSnapshotContext schemaContext) {
        if (this.exportFilterConditionValidator == null) {
            return invalidExportConditionsCheck(taskId, english,
                    new IllegalStateException("Export filter validation is unavailable"));
        }
        ExportJobInput input;
        try {
            input = readExportInput(argumentsJson);
        } catch (RuntimeException ex) {
            return invalidExportConditionsCheck(taskId, english, ex);
        }
        if (input.items().isEmpty()) {
            return PreflightReport.check(CheckCode.CONDITIONS_DECIDED, true, argsOf("taskId", taskId), "");
        }
        DefinitionSlotCatalog.Snapshot snapshot = snapshotOrNull(schemaContext);
        try {
            this.exportFilterConditionValidator.normalizeLaunchItems(snapshot, input.items());
            return PreflightReport.check(CheckCode.CONDITIONS_DECIDED, true, argsOf("taskId", taskId), "");
        } catch (RuntimeException ex) {
            return invalidExportConditionsCheck(taskId, english, ex);
        }
    }

    private static PreflightReport.Check invalidExportConditionsCheck(Long taskId, boolean english,
                                                                      RuntimeException failure) {
        log.warn("Failed to validate export filter conditions taskId={}", taskId, failure);
        return PreflightReport.check(CheckCode.CONDITIONS_DECIDED, false, argsOf("taskId", taskId),
                english ? "The editable export filter form is invalid"
                        : "可编辑的导出筛选表单无效，请重新打开确认卡");
    }

    // ── 筛选摘要 / 发布模式 ─────────────────────────────────────────────────

    private record ConditionView(String text, String fact) {
    }

    private static ConditionView exportConditionView(String argumentsJson, boolean english) {
        try {
            ExportJobInput input = readExportInput(argumentsJson);
            boolean filtered = input.items().stream().anyMatch(item -> MapUtils.isNotEmpty(item.conditions()));
            String summary = filtered ? english ? "Filter conditions set" : "已设置筛选条件"
                    : english ? "No filters (all data)" : "不筛选（全部数据）";
            return new ConditionView(summary, "export-filter:" + exportFingerprint(input.taskId(), input.items()));
        } catch (RuntimeException ex) {
            log.warn("Failed to build export filter condition summary", ex);
            return new ConditionView(english ? "Review filter values in the confirmation card" : "在确认卡中核对筛选条件",
                    "editable");
        }
    }

    /**
     * 冻结 fields 的筛选摘要：只读 {@link FrozenExportConditionReader} 与持久化 dropped，复用
     * {@link #conditionSummaryClause(JsonNode, List, boolean, SchemaSnapshotContext)} 渲染。
     */
    public String exportAppliedConditionSummary(ExportJobInput input, boolean conditionsDropped) {
        if (input == null || CollectionUtils.isEmpty(input.items())) {
            return "暂未确定";
        }
        List<FrozenExportConditionReader.Item> frozen = FrozenExportConditionReader.read(input);
        List<String> defCodes = frozen.stream().map(FrozenExportConditionReader.Item::defCode).toList();
        Set<String> commonFields = commonAppliedFieldCodes();
        Set<FrozenConditionKey> seenCommon = new HashSet<>();
        List<String> clauses = new ArrayList<>();
        SchemaSnapshotContext schema = newSchemaSnapshotContext();
        for (FrozenExportConditionReader.Item item : frozen) {
            for (FrozenExportConditionReader.Field field : item.fields()) {
                appendFrozenCondition(item, field, defCodes, commonFields, seenCommon, schema, clauses);
            }
        }
        if (CollectionUtils.isEmpty(clauses)) {
            boolean hasFields = frozen.stream().anyMatch(item -> CollectionUtils.isNotEmpty(item.fields()));
            if (!hasFields) {
                return conditionsDropped
                        ? "未识别到有效的筛选条件；本次未应用筛选（全部数据）" : "不筛选（全部数据）";
            }
            return "暂未确定";
        }
        String summary = StringUtils.join(clauses, "；");
        return conditionsDropped ? StringUtils.join(summary, invalidConditionsSuffix(false)) : summary;
    }

    private Set<String> commonAppliedFieldCodes() {
        if (this.exportFilterSchemaService == null) {
            return Set.of();
        }
        try {
            List<ExportFilterDefinition> commonFilters = this.exportFilterSchemaService.commonFilters();
            if (CollectionUtils.isEmpty(commonFilters)) {
                return Set.of();
            }
            Set<String> fieldCodes = new HashSet<>();
            for (ExportFilterDefinition definition : commonFilters) {
                if (definition != null && StringUtils.isNotBlank(definition.key())) {
                    fieldCodes.add(definition.key());
                }
            }
            return Set.copyOf(fieldCodes);
        } catch (RuntimeException ex) {
            log.warn("Failed to load common export filters for applied condition summary", ex);
            return Set.of();
        }
    }

    private void appendFrozenCondition(FrozenExportConditionReader.Item item,
                                       FrozenExportConditionReader.Field field,
                                       List<String> defCodes, Set<String> commonFields,
                                       Set<FrozenConditionKey> seenCommon, SchemaSnapshotContext schema,
                                       List<String> clauses) {
        boolean common = Strings.CS.equals(TaxUnitCatalog.COMMON_FIELD_CODE, field.fieldCode())
                || commonFields.contains(field.fieldCode());
        if (common) {
            if (!seenCommon.add(FrozenConditionKey.of(field))) {
                return;
            }
            String clause = frozenConditionClause(null, field, List.of(), schema);
            if (clause != null) {
                clauses.add(clause);
            }
            return;
        }
        String clause = frozenConditionClause(item.defCode(), field, defCodes, schema);
        if (clause != null) {
            clauses.add(clause);
        }
    }

    private record FrozenConditionKey(String fieldCode, String operator, List<String> values) {

        private static FrozenConditionKey of(FrozenExportConditionReader.Field field) {
            List<String> values = field.value() instanceof List<?> list
                    ? list.stream().map(String::valueOf).sorted().toList()
                    : List.of(String.valueOf(field.value()));
            return new FrozenConditionKey(field.fieldCode(), field.operator(), values);
        }
    }

    private String frozenConditionClause(String entryDefCode, FrozenExportConditionReader.Field field,
                                         List<String> defCodes, SchemaSnapshotContext schema) {
        ObjectNode entry = ProtocolJson.newObjectNode();
        entry.put("fieldCode", field.fieldCode());
        entry.put("operator", field.operator());
        if (StringUtils.isNotBlank(entryDefCode)) {
            entry.put("defCode", entryDefCode);
        }
        if (field.value() instanceof List<?> values) {
            var array = entry.putArray("value");
            for (Object value : values) {
                array.add(String.valueOf(value));
            }
        } else {
            entry.put("value", String.valueOf(field.value()));
        }
        return conditionSummaryClause(entry, defCodes, false, schema);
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

    // ── 影响面 ──────────────────────────────────────────────────────────────

    /**
     * 影响面：{@code text} 人读（按语言），{@code fact} 语言中立（参与指纹）。
     */
    private record Impact(String text, String fact) {
    }

    private Impact impactOf(Long taskId, Task task, boolean english) {
        if (task == null) {
            return new Impact(IMPACT_UNKNOWN, "unknown");
        }
        List<TaskItem> items = ObjectUtils.getIfNull(task.getItems(), List.of());
        int defs = items.size();
        if (defs == 0) {
            return new Impact(IMPACT_UNKNOWN, "unknown");
        }
        return exportImpact(taskId, defs, english);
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
                if (ObjectUtils.notEqual(fileType, file.getFileType()) || file.getRowCount() == null) {
                    continue;
                }
                rows += file.getRowCount();
                known = true;
            }
        } catch (RuntimeException ex) {
            log.warn(
                    "impact could not read file row count (treated as inestimable)", ex);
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
    private static String describeFingerprint(Job precheck, boolean english) {
        if (precheck == null) {
            return english ? "This job does not depend on a previous precheck" : "该作业不依赖既往预检查";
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
            log.warn("SHA-256 digest unavailable for fingerprint; using placeholder", ex);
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
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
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
            JsonNode node = PROTOCOL_ARGUMENTS_READER.readTree(argumentsJson);
            return node == null ? null : JsonValues.longValueExact(node.get("taskId"));
        } catch (Exception ex) {
            log.warn("Failed to parse taskId from arguments", ex);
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
            JsonNode node = PROTOCOL_ARGUMENTS_READER.readTree(argumentsJson);
            JsonNode value = node == null ? null : node.get(field);
            return value == null || value.isNull() ? null : value.asText();
        } catch (Exception ex) {
            log.warn("Failed to parse argument field {} from JSON", field, ex);
            return null;
        }
    }

    private ConflictException finalizedOf(Long taskId, Task task, Job.JobType jobType) {
        try {
            return task == null ? this.jobService.finalizedConflict(taskId, jobType)
                    : this.jobService.finalizedConflict(task, jobType);
        } catch (ResourceNotFoundException ex) {
            log.warn("Finalized conflict probe found no task taskId={} jobType={}", taskId, jobType, ex);
            return null; // 存在性由"任务存在"检查负责，这里不重复判
        }
    }

    /**
     * 本轮回答语言（与系统提示、错误体同一个取值点；缺失/异常一律中文）。
     */
    private static boolean isEnglish() {
        return ReplyLanguage.of(RequestContextUtils.currentLocale()).isEnglish();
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
         * 是否来自 ReviewReadiness 的预期业务状态冲突（结构化 blockReason 标记，不按错误码或文案猜测）。
         */
        public boolean isExpectedReviewStateConflict() {
            return this.checks.stream().anyMatch(check -> !check.pass()
                    && CheckCode.REVIEW_ASSIGNMENT.code().equals(check.code())
                    && check.args().get("reviewBlockReason") instanceof String reason
                    && StringUtils.isNotBlank(reason)
                    && !ReviewService.ReviewBlockReason.READY.name().equals(reason));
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
                    + "not execute. Failed checks:"
                    : NOT_APPROVED_NOT_EXECUTED + "（预检未通过）：本次未进入确认门、未执行。未通过项：");
            List<Check> failed = failures();
            for (int i = 0; i < failed.size(); i++) {
                Check check = failed.get(i);
                sb.append('\n').append(i + 1).append(". ").append(check.code()).append(" / ")
                        .append(check.name()).append(english ? ": " : "：").append(check.detail());
            }
            if (!isExpectedReviewStateConflict()) {
                sb.append(english
                        ? "\nFix the reasons above and retry. If data files changed, upload them again and complete a new "
                        + "precheck first."
                        : "\n请按上述原因修正后重试；如涉及数据文件变更，先重新上传并完成新的预检。");
            }
            return sb.toString();
        }

    }
}
