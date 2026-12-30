package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.run.CreateTaskDraftStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlotResolver.TaskLookup;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 工具批后的<b>运行上下文刷新</b>（多步工作流批）。
 *
 * <h2>它解决什么</h2>
 * 请求侧的披露面在<b>请求边界</b>按当时的 {@code AiContext} 算一次（{@code ToolRegistry#forContext}），
 * 而 {@code SpToolCallingManager} 执行路径复查 scope 用的是本轮快照里冻结的那一份。于是
 * "导航成功 → 向导工具可见"在过去根本走不通：上下文只在<b>新的一轮对话</b>才会变，同一轮里
 * 模型永远只看到任务中心/起始页的披露集。
 *
 * <p>本类只做一件事：把<b>已结算且成功</b>的页面动作翻译成新的 {@link AiContext}：
 * <ul>
 * <li>{@code navigate_to}：按入参更新 {@code page}/{@code taskId}；</li>
 * <li>{@code create_task}：从回执里取真实任务号；{@code defCodes} 写入会话级配置候选，
 * {@code conditions} 经固定 schema 转换后写入当前 session/run 的 ExportFilterDraftStore；
 * 两者都不写任务条目条件；</li>
 * <li>以上动作一旦拿到有效 {@code taskId}，就按
 * {@link TaskService} 的<b>权威值</b>读 {@code type/currentStep/status}（任务状态是上下文与域层事实，披露面不单独按 COMPLETED 收窄
 * 不能靠猜）；</li>
 * <li><b>无 taskId 的导航</b>清掉旧的 {@code taskType/step/taskStatus}（否则新页面仍带着旧任务的
 * 披露面）；<b>换页</b>删掉 {@code extra.uiRegionCount}（旧页的区域数不代表新页）；</li>
 * <li>无变化返回 {@link Optional#empty()} —— 调用方据此跳过写回。</li>
 * </ul>
 *
 * <h2>失败口径</h2>
 * 任务读不到/读取异常一律<b>抛出</b>（{@code IllegalStateException}），由调用方保留旧上下文并 WARN：
 * 刷新是"让下一步更准"的增强，不是授权面，<b>绝不能因为一次读库失败让整轮工具执行失败</b>；
 * 也绝不拿猜出来的 type/step 去替换权威值。
 *
 * <p>本类不改任务条目；除配置候选与当前导出筛选草案外，只产出 {@link AiContext}。
 */
@Slf4j
@Component
public class RunContextRefresher {

    private static final ObjectReader MODEL_ARGUMENTS_READER = ProtocolJson.READER
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .with(JsonNodeFactory.withExactBigDecimals(true));

    /**
     * 页面导航工具名（唯一注册定义在 {@link AiToolNames}；前端通道，成功回执代表"页面真的到了"）。
     */
    public static final String TOOL_NAVIGATE = AiToolNames.NAVIGATE_TO;

    /**
     * 任务创建工具名（后端确认门；回执里带真实任务号）。
     */
    public static final String TOOL_CREATE_TASK = AiToolNames.CREATE_TASK;

    /**
     * 页面里已注册 AI 区域的数量（{@code ui:on} 标签的判据）。键名与 {@code ToolRegistry} 同源。
     */
    public static final String EXTRA_UI_REGION_COUNT = "uiRegionCount";


    /**
     * 结构化 create_task 参数里的候选配置项（宿主槽位/表单放行判定用，不落任务条目）。
     */
    public static final String EXTRA_CREATE_TASK_DEF_CODES = TaskSlotResolver.CREATE_TASK_DEF_CODES_KEY;

    /**
     * create_task 配置候选所属的任务号：候选只对创建它的任务有效。
     */
    public static final String EXTRA_CREATE_TASK_TASK_ID = TaskSlotResolver.CREATE_TASK_TASK_ID_KEY;

    /**
     * create_task 候选来源的运行号；跨轮草案回读仍按当前会话与任务号归属。
     */
    public static final String EXTRA_CREATE_TASK_RUN_ID = "createTaskRunId";

    /**
     * 当前 run 的导出草案写入失败：启动必须保持阻断，不得初始化空表单。
     */
    public static final String EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED = "exportFilterDraftWriteFailed";

    /**
     * 创建时解析出的筛选条件：保留到选择完成，出卡时按任务实际选择重建草案；
     * 随 run 快照的 context extra 存储，不新增独立存储。
     */
    public static final String EXTRA_CREATE_TASK_CONDITIONS = "createTaskConditions";

    /**
     * 显式续接带来新 defCodes：选择卡预填用候选覆盖旧持久化集合，用户提交后清除。
     */
    public static final String EXTRA_CREATE_TASK_SELECTION_UPDATE =
            TaskSlotResolver.CREATE_TASK_SELECTION_UPDATE_KEY;

    private final TaskService taskService;

    /**
     * 会话级 defCodes 候选（可选依赖），供后续轮次配置选择卡预选。
     */
    private CreateTaskDraftStore draftStore;

    private RunStore runStore;

    private ExportFilterDraftStore exportFilterDraftStore;

    private ExportFilterConditionValidator exportFilterConditionValidator;

    public RunContextRefresher(TaskService taskService) {
        this.taskService = taskService;
    }

    @Autowired(required = false)
    public void setDraftStore(CreateTaskDraftStore draftStore) {
        this.draftStore = draftStore;
    }

    @Autowired
    public void setExportFilterDependencies(RunStore runStore, ExportFilterDraftStore exportFilterDraftStore,
                                            ExportFilterConditionValidator exportFilterConditionValidator) {
        this.runStore = runStore;
        this.exportFilterDraftStore = exportFilterDraftStore;
        this.exportFilterConditionValidator = exportFilterConditionValidator;
    }

    /**
     * 该工具是否会推进运行上下文（调用方据此跳过无谓的 Redis 读）。
     */
    public static boolean isSupported(String toolName) {
        return TOOL_NAVIGATE.equals(toolName) || TOOL_CREATE_TASK.equals(toolName);
    }

    public static boolean hasExportFilterDraftWriteFailure(AiContext context) {
        return context != null && context.getExtra() != null
                && context.getExtra().get(EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED) instanceof Boolean failed
                && BooleanUtils.isTrue(failed);
    }

    /**
     * 按一条<b>已结算</b>工具结果算下一份运行上下文。
     *
     * @param runId   本轮 id（{@code create_task} 结算时写任务级草案要用它解析会话号；null = 不写草案）
     * @param current 当前上下文（null 按空上下文处理）
     * @param settled 已结算的待决条目：只认 {@code outcome=OK} 的
     *                {@code navigate_to}/{@code create_task}
     * @return 新上下文；{@code empty} = 这个结果不改变上下文
     * @throws IllegalStateException 权威任务读不到/读取失败（调用方必须保留旧上下文）
     */
    public Optional<AiContext> next(String runId, AiContext current, PendingToolCall settled) {
        return apply(runId, current, settled, null).context();
    }

    /**
     * 同操作刷新：返回新上下文与本次实际使用的任务读取结果，便于后续装配步骤复用同一 Task。
     */
    public ApplyResult apply(String runId, AiContext current, PendingToolCall settled, TaskLookup prior) {
        if (settled == null || !isSupported(settled.getName())) {
            return new ApplyResult(Optional.empty(), null);
        }
        // 已结算 + 成功，二者缺一不可：只有"前端真的做了/后端真的建了"才是页面事实
        if (!settled.isResolved() || settled.effectiveOutcome() != ToolOutcome.OK) {
            return new ApplyResult(Optional.empty(), null);
        }
        AiContext before = ObjectUtils.getIfNull(current, AiContext::empty);
        AiContext base = copyOf(before);
        TaskLookup used = TOOL_NAVIGATE.equals(settled.getName())
                ? applyNavigate(runId, base, settled, prior)
                : applyCreateTask(runId, base, settled, prior);
        return new ApplyResult(base.equals(before) ? Optional.empty() : Optional.of(base), used);
    }

    /**
     * 刷新结果：{@code context} 为上下文变化（空 = 未变），{@code taskLookup} 为本次使用的任务读取结果。
     */
    public record ApplyResult(Optional<AiContext> context, TaskLookup taskLookup) {
    }

    /**
     * 读取同操作任务：无 taskId 不查询；任务不存在返回 {@code notFound}；读取异常以
     * {@link IllegalStateException} 在读取边界抛出，不降级为不存在或空任务。
     */
    public TaskLookup readTask(AiContext current) {
        if (current == null || current.getTaskId() == null || current.getTaskId() <= 0L) {
            return TaskLookup.notRequired();
        }
        return readTask(current.getTaskId());
    }

    private TaskLookup readTask(long taskId) {
        Optional<Task> found;
        try {
            found = this.taskService.findByIdRaw(taskId);
        } catch (RuntimeException ex) {
            throw new TaskReadException(taskId, "Failed to read task #" + taskId + "; run context unchanged", ex);
        }
        if (found == null || found.isEmpty()) {
            return TaskLookup.notFound(taskId);
        }
        return TaskLookup.found(taskId, found.get());
    }

    /**
     * 任务读取失败（保留原异常边界与 cause，供调用方按 taskId 记录本操作不可用状态而不再重读）。
     */
    public static final class TaskReadException extends IllegalStateException {

        private final long taskId;

        private TaskReadException(long taskId, String message, RuntimeException cause) {
            super(message, cause);
            this.taskId = taskId;
        }

        public long taskId() {
            return taskId;
        }
    }

    /**
     * 续跑交棒前的<b>任务权威同步</b>：只按 {@code current.taskId} 读任务，覆盖
     * {@code taskType / step / taskStatus}（页面与 extra 不动）。
     *
     * <p><b>为什么必须有</b>：挂起期内用户可以在向导里手动改步骤/状态；而续跑批里可能没有任何
     * {@code navigate_to / create_task} 结算（{@link #isSupported(String)} 全不命中）
     * ⇒ 批间刷新什么都不做，下一跳永远带挂起那一刻的旧步骤。调用方（{@code ResumeService}）
     * 只在<b>交棒前</b>用它，批内判定用的上下文仍冻结在批首。
     *
     * @param current 当前上下文（无 taskId = 无事可同步）
     * @return 新上下文；无 taskId 或值未变化 ⇒ {@code empty}
     * @throws IllegalStateException 任务读不到/读取失败（调用方必须 WARN 并保留旧值）
     */
    public Optional<AiContext> syncTask(AiContext current) {
        return syncTask(current, null);
    }

    /**
     * 同操作任务同步：可复用调用方已读取的同任务结果，避免重复查询。
     */
    public Optional<AiContext> syncTask(AiContext current, TaskLookup prior) {
        if (current == null || current.getTaskId() == null || current.getTaskId() <= 0L) {
            return Optional.empty();
        }
        AiContext base = copyOf(current);
        applyTask(null, base, resolveTask(current.getTaskId(), prior).task());
        return base.equals(current) ? Optional.empty() : Optional.of(base);
    }

    /**
     * 导航：page/taskId 来自入参；有 taskId 时 type/step/status 来自任务权威值。
     */
    private TaskLookup applyNavigate(String runId, AiContext base, PendingToolCall settled, TaskLookup prior) {
        JsonNode args = parse(settled.getArguments());
        String page = text(args == null ? null : args.get("page"));
        Long taskId = JsonValues.longValueExact(args == null ? null : args.get("taskId"));
        TaskLookup used = TaskLookup.notRequired();
        if (taskId == null) {
            // 无任务导航：旧任务的类型/步骤/状态必须清掉，否则新页面仍在旧任务的披露面里；
            // 任务作用域的服务端 extra（槽位/创建候选）同样作废。
            base.setTaskId(null);
            base.setTaskType(null);
            base.setStep(null);
            base.setTaskStatus(null);
            clearTaskScopedState(runId, base);
        } else {
            TaskResolution resolved = resolveTask(taskId, prior);
            applyTask(runId, base, resolved.task());
            used = resolved.lookup();
            if (page == null) {
                page = pageOf(resolved.task().getType());
            }
        }
        applyPage(base, page);
        return used;
    }

    /**
     * 创建：任务号只读结构化 createdTaskId；字段仍以任务权威值为准，文本仅展示。
     * openWizard=false 时只绑定任务事实，不推断向导页；以后用户明确导航仍由 applyNavigate 打开。
     */
    private TaskLookup applyCreateTask(String runId, AiContext base, PendingToolCall settled, TaskLookup prior) {
        Long taskId = settled.getCreatedTaskId();
        if (taskId == null) {
            // 回执里没有任务号：不编造 ID，也不动上下文
            log.warn("create_task receipt has no task id; run context unchanged toolCallId={}",
                    settled.getToolCallId());
            return null;
        }
        TaskResolution resolved = resolveTask(taskId, prior);
        Task task = resolved.task();
        applyTask(runId, base, task);
        // applyTask 已在切换任务时清空旧任务槽位与页面事实；同一任务的幂等重放/跨 run 继续
        // 必须保留这些事实，只记录本次 create_task 的候选，不重复触发收集。
        clearCreateTaskCandidates(base);
        bindCreateTaskCandidates(runId, base, taskId);
        applyCreateTaskDefCodes(base, settled, task);
        if (task.getType() != Task.TaskType.IMPORT) {
            bindCreateTaskConditions(base, settled);
            try {
                persistExportFilterDraft(runId, settled, task);
            } catch (RuntimeException ex) {
                throw markExportFilterDraftWriteFailure(runId, base, ex, resolved.lookup());
            }
        }
        persistCreateTaskDraft(runId, task, settled);
        if (isOpenWizard(settled.getArguments()) && (StringUtils.isBlank(base.getPage()))) {
            applyPage(base, pageOf(task.getType()));
        }
        return resolved.lookup();
    }

    /**
     * 候选记录来源 run 并绑定 task；同任务重放不越过已有草案与表单的历史边界。
     */
    private static void bindCreateTaskCandidates(String runId, AiContext base, Long taskId) {
        Map<String, Object> extra = ObjectUtils.getIfNull(base.getExtra(), LinkedHashMap::new);
        extra.put(EXTRA_CREATE_TASK_TASK_ID, String.valueOf(taskId));
        if (StringUtils.isNotBlank(runId)) {
            extra.put(EXTRA_CREATE_TASK_RUN_ID, StringUtils.trim(runId));
        }
        base.setExtra(extra);
    }

    /**
     * 结构化 {@code create_task(defCodes=…)} 的候选配置项：只写进运行上下文（{@code extra}），
     * 供 {@code TaskSlotResolver}/表单放行判定当作"已知配置"使用。
     *
     * <p><b>不落任务条目</b>：条目由宿主配置选择卡提交后经 {@code TaskService.selectDefs} 保存
     * （创建≠选配置项）。{@code defCodes} 缺失/null/空数组且未清空 = 未修改，仍以任务最新集合为权威；
     * 只有 {@code clearDefinitions=true} 才写成 0 勾选的显式空候选，明确修改则精确使用最终集合。
     */
    private static void applyCreateTaskDefCodes(AiContext base, PendingToolCall settled, Task task) {
        JsonNode args = parse(settled.getArguments());
        Optional<RequestedDefCodes> requested = requestedDefCodes(args);
        boolean clear = isClearDefinitions(args);
        List<String> defCodes = TaskService.effectiveDefinitionCodes(task,
                requested.map(RequestedDefCodes::codes).orElse(List.of()), clear);
        if (defCodes.isEmpty() && requested.isEmpty() && !clear) {
            return;
        }
        Map<String, Object> extra = ObjectUtils.getIfNull(base.getExtra(), LinkedHashMap::new);
        extra.put(EXTRA_CREATE_TASK_DEF_CODES, defCodes);
        boolean selectionUpdate = isContinuation(settled, task.getId())
                && (clear || (requested.isPresent() && CollectionUtils.isNotEmpty(requested.get().codes())
                && ObjectUtils.notEqual(defCodes, TaskSlotResolver.savedDefCodes(task))));
        if (selectionUpdate) {
            // 续接的明确修改/清空是用户期望的最终集合：选择卡精确预填，提交后写回任务。
            // 明确清空必须 0 勾选（selectionInitialized=true），不能回落成默认全选。
            extra.put(EXTRA_CREATE_TASK_SELECTION_UPDATE, true);
            extra.put(TaskSlots.EXTRA_KEY,
                    new TaskSlots(base.getTaskType(), defCodes, false, defCodes.isEmpty()).toMap());
        } else {
            extra.remove(EXTRA_CREATE_TASK_SELECTION_UPDATE);
            // 新任务尚未首次持久化时才用候选；续接无修改时仍以任务最新集合为权威。
            if (!TaskSlotResolver.hasPersistedSelection(task)) {
                extra.put(TaskSlots.EXTRA_KEY, new TaskSlots(base.getTaskType(), defCodes).toMap());
            }
        }
        base.setExtra(extra);
    }

    /**
     * 本次 create_task 的显式续接目标是否就是该任务。
     */
    private static boolean isContinuation(PendingToolCall settled, long taskId) {
        JsonNode args = parse(settled.getArguments());
        Long continuationTaskId = args == null ? null
                : JsonValues.longValueExact(args.get("continuationOfTaskId"));
        return continuationTaskId != null && Objects.equals(continuationTaskId, taskId);
    }

    /**
     * 创建条件保留在 run 快照中，供选择完成后按实际 defCodes 重建筛选草案。
     */
    private static void bindCreateTaskConditions(AiContext base, PendingToolCall settled) {
        JsonNode args = parse(settled.getArguments());
        JsonNode conditions = args == null ? null : args.get("conditions");
        if (conditions == null || !conditions.isObject() || conditions.isEmpty()) {
            return;
        }
        Map<String, Object> extra = ObjectUtils.getIfNull(base.getExtra(), LinkedHashMap::new);
        extra.put(EXTRA_CREATE_TASK_CONDITIONS, writeProtocol(conditions));
        base.setExtra(extra);
    }

    /**
     * 创建阶段的条件只用于预填：按固定 schema 宽松重建草案，解析失败按无条件处理，
     * 不因条件形状或取值不可用阻断创建后的筛选卡。
     *
     * <p>后台批后续跑按单个配置隔离层级读取失败：该配置记录 WARN 并跳过本次条件更新，
     * 保留其已有草案条件，其他正常配置继续；不按非 TAX_UNIT 静默清理公共条件。
     *
     * <p>续接先读任务最新条目与当前 run 草案，再把本次条件合并进去；只覆盖本次明确给出的
     * 配置项条件，其他已有条目的条件保留，不用旧 run 快照。
     */
    private void persistExportFilterDraft(String runId, PendingToolCall settled, Task task) {
        JsonNode args = parse(settled.getArguments());
        if (isClearDefinitions(args)) {
            // 明确清空配置：不保留任何旧筛选草案，避免重新勾选同一配置后旧字段/公共计税单元复活。
            writeExportFilterDraft(runId, List.of());
            return;
        }
        JsonNode conditions = args == null ? null : args.get("conditions");
        if (conditions == null || conditions.isNull()) {
            return;
        }
        List<String> defCodes = TaskService.effectiveDefinitionCodes(task,
                requestedDefCodes(args).map(RequestedDefCodes::codes).orElse(List.of()), false);
        if (CollectionUtils.isEmpty(defCodes)) {
            // 归一后的有效最终集合为空且非明确清空：不写空 draft，保留创建条件供后续选择消费。
            return;
        }
        List<ExportJobInput.Item> items = mergedDraftItems(runId, task, defCodes, conditions);
        writeExportFilterDraft(runId, items);
    }

    private List<ExportJobInput.Item> mergedDraftItems(String runId, Task task, List<String> defCodes,
                                                       JsonNode conditions) {
        Map<String, Map<String, Object>> conditionsByCode = new LinkedHashMap<>();
        for (TaskItem item : ObjectUtils.getIfNull(task.getItems(), List.<TaskItem>of())) {
            if (item != null && StringUtils.isNotBlank(item.getDefCode())) {
                conditionsByCode.put(item.getDefCode(), Map.of());
            }
        }
        Set<String> drafted = new LinkedHashSet<>();
        applyCurrentExportFilterDraft(runId, conditionsByCode, drafted);
        if (!conditions.isObject() || conditions.isEmpty()) {
            for (String defCode : defCodes) {
                conditionsByCode.put(defCode, Map.of());
            }
        } else {
            if (this.exportFilterConditionValidator == null) {
                throw new IllegalStateException("Export filter validation is unavailable");
            }
            applyValidatedExportConditions(defCodes, conditions, conditionsByCode, drafted);
        }
        return assembleExportFilterDraftItems(defCodes, conditionsByCode);
    }

    private void applyCurrentExportFilterDraft(String runId, Map<String, Map<String, Object>> conditionsByCode,
                                               Set<String> drafted) {
        ExportFilterDraftStore.Draft current = readExportFilterDraft(runId);
        if (current != null) {
            for (ExportJobInput.Item item : current.items()) {
                if (item != null) {
                    conditionsByCode.put(item.defCode(), item.conditions());
                    drafted.add(item.defCode());
                }
            }
        }
    }

    private void applyValidatedExportConditions(List<String> defCodes, JsonNode conditions,
                                                Map<String, Map<String, Object>> conditionsByCode,
                                                Set<String> drafted) {
        Set<String> named = namedDefCodes(conditions);
        Map<String, Map<String, Object>> built = new LinkedHashMap<>();
        for (ExportJobInput.Item item : this.exportFilterConditionValidator
                .buildDraftItemsForBatch(defCodes, conditions)) {
            if (item != null) {
                built.put(item.defCode(), item.conditions());
            }
        }
        for (String defCode : defCodes) {
            Map<String, Object> target = built.get(defCode);
            if (target == null) {
                // 后台单项层级不可确认：跳过该配置本次更新，保留已有草案条件（不按非 TAX_UNIT 清理）
                continue;
            }
            if (!named.contains(defCode) && drafted.contains(defCode)) {
                // 已有草案条目（包括显式空条件）继续优先于创建候选。
                continue;
            }
            Map<String, Object> existing = conditionsByCode.getOrDefault(defCode, Map.of());
            if (named.contains(defCode)) {
                conditionsByCode.put(defCode, target);
            } else {
                Map<String, Object> merged = new LinkedHashMap<>(existing);
                merged.putAll(target);
                conditionsByCode.put(defCode, merged);
            }
        }
    }

    private static List<ExportJobInput.Item> assembleExportFilterDraftItems(List<String> defCodes,
                                                                            Map<String, Map<String, Object>> conditionsByCode) {
        List<ExportJobInput.Item> items = new ArrayList<>(defCodes.size());
        for (String defCode : defCodes) {
            items.add(new ExportJobInput.Item(defCode, conditionsByCode.getOrDefault(defCode, Map.of())));
        }
        return items;
    }

    /**
     * 本次条件明确点名的配置项：只有这些配置整体替换条件；未点名配置保留已有条件，
     * 公共字段条目按合并方式叠加，不清掉其他字段。
     */
    private static Set<String> namedDefCodes(JsonNode conditions) {
        Set<String> named = new LinkedHashSet<>();
        if (conditions == null || !conditions.isObject() || conditions.isEmpty()) {
            return named;
        }
        JsonNode fields = conditions.get("fields");
        if (fields == null || !fields.isArray()) {
            return named;
        }
        for (JsonNode entry : fields) {
            if (entry == null || !entry.isObject()) {
                continue;
            }
            String owner = text(entry.get("defCode"));
            if (owner != null) {
                named.add(owner);
            }
        }
        return named;
    }

    private ExportFilterDraftStore.Draft readExportFilterDraft(String runId) {
        RunStore.SnapshotOwner owner = this.runStore.snapshotOwner(runId);
        if (owner.state() != RunStore.SnapshotOwner.State.ATTRIBUTED || StringUtils.isBlank(owner.sessionId())) {
            throw new IllegalStateException("Cannot resolve the current session for the export filter draft");
        }
        return this.exportFilterDraftStore.read(owner.sessionId(), runId);
    }

    private void writeExportFilterDraft(String runId, List<ExportJobInput.Item> items) {
        RunStore.SnapshotOwner owner = this.runStore.snapshotOwner(runId);
        if (owner.state() != RunStore.SnapshotOwner.State.ATTRIBUTED || StringUtils.isBlank(owner.sessionId())) {
            throw new IllegalStateException("Cannot resolve the current session for the export filter draft");
        }
        this.exportFilterDraftStore.write(owner.sessionId(), runId, items);
    }

    private static ExportFilterDraftWriteException markExportFilterDraftWriteFailure(String runId, AiContext base,
                                                                                     RuntimeException failure,
                                                                                     TaskLookup taskLookup) {
        log.warn("export filter draft write failed; export launch remains blocked runId={}", runId, failure);
        return exportFilterDraftWriteFailure(base, failure, taskLookup);
    }

    public static ExportFilterDraftWriteException exportFilterDraftWriteFailure(AiContext context,
                                                                                RuntimeException failure) {
        return exportFilterDraftWriteFailure(context, failure, null);
    }

    private static ExportFilterDraftWriteException exportFilterDraftWriteFailure(AiContext context,
                                                                                 RuntimeException failure,
                                                                                 TaskLookup taskLookup) {
        AiContext marked = copyOf(context == null ? AiContext.empty() : context);
        Map<String, Object> extra = ObjectUtils.getIfNull(marked.getExtra(), LinkedHashMap::new);
        extra.put(EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED, Boolean.TRUE);
        marked.setExtra(extra);
        return new ExportFilterDraftWriteException(marked, failure, taskLookup);
    }

    public static final class ExportFilterDraftWriteException extends IllegalStateException {

        private final AiContext context;

        private final TaskLookup taskLookup;

        private ExportFilterDraftWriteException(AiContext context, RuntimeException cause, TaskLookup taskLookup) {
            super("Export filter draft write failed", cause);
            this.context = context;
            this.taskLookup = taskLookup;
        }

        public AiContext context() {
            return this.context;
        }

        public TaskLookup taskLookup() {
            return this.taskLookup;
        }
    }

    /**
     * 配置项候选按会话与任务号保存，供后续轮次预选；筛选条件只进入当前 run 的导出草案。
     */
    private void persistCreateTaskDraft(String runId, Task task, PendingToolCall settled) {
        CreateTaskDraftStore store = this.draftStore;
        if (store == null || runId == null || task == null || task.getId() == null) {
            return;
        }
        JsonNode args = parse(settled.getArguments());
        List<String> defCodes = TaskService.effectiveDefinitionCodes(task,
                requestedDefCodes(args).map(RequestedDefCodes::codes).orElse(List.of()),
                isClearDefinitions(args));
        if (defCodes.isEmpty()) {
            return;
        }
        try {
            store.save(runId, task.getId(), defCodes);
        } catch (RuntimeException ex) {
            log.warn("create_task definition candidates could not be written to the session draft taskId={}",
                    task.getId(), ex);
        }
    }

    /**
     * 任务权威值落到上下文。**任务号变化时清掉任务作用域的服务端 extra 与当前 run 的导出筛选草案**
     * （旧任务槽位与 create_task 候选），下一跳由 {@link TaskSlotResolver} 按目标任务重算 ——
     * 防止旧任务的配置/条件压掉新任务的选择表或条件收集。
     */
    private void applyTask(String runId, AiContext base, Task task) {
        Long previous = base.getTaskId();
        base.setTaskId(task.getId());
        base.setTaskType(task.getType() == null ? null : task.getType().name());
        base.setStep(task.getCurrentStep());
        base.setTaskStatus(task.getStatus() == null ? null : task.getStatus().name());
        if (ObjectUtils.notEqual(previous, task.getId())) {
            clearTaskScopedState(runId, base);
        }
    }

    public void clearTaskScopedState(String runId, AiContext base) {
        if (StringUtils.isNotBlank(runId)) {
            if (this.runStore == null || this.exportFilterDraftStore == null) {
                throw new IllegalStateException("Export filter draft cleanup is unavailable");
            }
            RunStore.SnapshotOwner owner = this.runStore.snapshotOwner(runId);
            if (owner.state() != RunStore.SnapshotOwner.State.ATTRIBUTED || StringUtils.isBlank(owner.sessionId())) {
                throw new IllegalStateException("Cannot resolve the current session for export filter draft cleanup");
            }
            this.exportFilterDraftStore.delete(owner.sessionId(), runId);
        }
        clearTaskScopedExtra(base);
    }

    /**
     * 任务作用域的服务端 extra：换任务/新建任务后一律作废（槽位由 resolver 按目标任务重算）。
     *
     * <p>同时清掉页面勾选事实（{@code selectedDefs}/{@code selectionSynced}）：它们属于旧任务的
     * 向导页面，留着会把旧任务的瞬时勾选展示到新任务上。清掉后 resolver 按目标任务已持久化选择
     * 与本次 create_task 候选重算，等客户端上报新页勾选再展示。
     */
    public static void clearTaskScopedExtra(AiContext base) {
        Map<String, Object> extra = base.getExtra();
        if (extra == null) {
            return;
        }
        extra.remove(TaskSlots.EXTRA_KEY);
        clearCreateTaskCandidates(base);
        extra.remove("selectedDefs");
        extra.remove(ContextBuilder.SELECTION_SYNCED_KEY);
        extra.remove("workbookId");
        extra.remove("workbooks");
    }

    private static void clearCreateTaskCandidates(AiContext base) {
        Map<String, Object> extra = base.getExtra();
        if (extra == null) {
            return;
        }
        extra.remove(EXTRA_CREATE_TASK_DEF_CODES);
        extra.remove(EXTRA_CREATE_TASK_TASK_ID);
        extra.remove(EXTRA_CREATE_TASK_RUN_ID);
        extra.remove(EXTRA_CREATE_TASK_CONDITIONS);
        extra.remove(EXTRA_CREATE_TASK_SELECTION_UPDATE);
        extra.remove(EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED);
    }

    /**
     * 页面事实：只在真的换页时改写，并清掉旧页的 {@code uiRegionCount}。
     *
     * <p>为什么是"删键"而不是写 0：新语义下 {@code ToolRegistry#hasUiRegions} 只认真实上送的
     * 有限数值 >0；删键 = 换页后本 run 剩余步骤暂无可确认的 UI 区域，直到客户端上送新页上下文。
     * 写 0 会拿旧页的数字冒充新页事实，也会在后续上送前制造一个假的"确定无 UI"。
     */
    private static void applyPage(AiContext base, String page) {
        if (StringUtils.isBlank(page) || page.equals(base.getPage())) {
            return;
        }
        base.setPage(page);
        Map<String, Object> extra = base.getExtra();
        if (extra != null) {
            extra.remove(EXTRA_UI_REGION_COUNT);
        }
    }

    /**
     * 任务权威值（{@code type/currentStep/status}）。
     *
     * <p>用 {@link TaskService#findByIdRaw} 而不是 {@code findById}：披露只需要这三个标量，
     * 不该为一次刷新把整份任务条目集合（含文件/暂存行）都水合出来。
     */
    private TaskResolution resolveTask(long taskId, TaskLookup prior) {
        if (prior != null && prior.isForTask(taskId) && prior.isUnavailable()) {
            throw new TaskReadException(taskId,
                    "Task #" + taskId + " read unavailable; run context unchanged", null);
        }
        TaskLookup lookup = prior != null && prior.isForTask(taskId) && (prior.isFound() || prior.isNotFound())
                ? prior : readTask(taskId);
        if (!lookup.isFound()) {
            throw new IllegalStateException("Task #" + taskId + " does not exist (or was deleted); run context unchanged");
        }
        return new TaskResolution(lookup.task(), lookup);
    }

    private record TaskResolution(Task task, TaskLookup lookup) {
    }

    /**
     * 任务类型 → 向导页（{@code navigate_to} 的 page 取值同源）。
     */
    private static String pageOf(Task.TaskType type) {
        if (type == null) {
            return null;
        }
        return switch (type) {
            case EXPORT -> "export";
            case IMPORT -> "import";
        };
    }

    private static AiContext copyOf(AiContext source) {
        Map<String, Object> extra = source.getExtra() == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(source.getExtra());
        return AiContext.of(source.getPage(), source.getTaskType(), source.getStep(), source.getTaskId(),
                source.getTaskStatus(), extra);
    }

    private static JsonNode parse(String argumentsJson) {
        if (StringUtils.isBlank(argumentsJson)) {
            return null;
        }
        try {
            return MODEL_ARGUMENTS_READER.readTree(argumentsJson);
        } catch (Exception ex) {
            log.warn("Failed to parse tool arguments JSON", ex);
            return null;
        }
    }

    private static String writeProtocol(JsonNode node) {
        try {
            return ProtocolJson.WRITER.writeValueAsString(node);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize create_task conditions", ex);
        }
    }

    /**
     * 是否续接打开向导：省略 = true；只有模型按原始意图明确传 false 才关闭。
     * 非布尔值一律 false，避免把未知值误当成允许自动续接。
     */
    public static boolean isOpenWizard(String argumentsJson) {
        JsonNode args = parse(argumentsJson);
        JsonNode raw = args == null ? null : args.get("openWizard");
        if (raw == null || raw.isNull()) {
            return true;
        }
        return raw.isBoolean() && raw.asBoolean();
    }

    /**
     * {@code clearDefinitions}：缺省或非布尔 = false；{@code true} 才表示明确清空（预检负责拒绝非布尔）。
     */
    private static boolean isClearDefinitions(JsonNode args) {
        return args != null && args.has("clearDefinitions") && args.get("clearDefinitions").isBoolean()
                && args.get("clearDefinitions").asBoolean();
    }

    /**
     * {@code defCodes}：缺失/null = 未修改（{@code empty}）；存在（含空数组/非数组）= 明确提交的集合。
     */
    private static Optional<RequestedDefCodes> requestedDefCodes(JsonNode args) {
        if (args == null || !args.has("defCodes")) {
            return Optional.empty();
        }
        JsonNode raw = args.get("defCodes");
        if (raw == null || raw.isNull()) {
            return Optional.empty();
        }
        if (!raw.isArray()) {
            return Optional.of(new RequestedDefCodes(List.of()));
        }
        return Optional.of(new RequestedDefCodes(defCodesOf(args)));
    }

    /**
     * create_task 请求中明确给出的配置项集合（存在但为空与非空由内容区分；未提供由外层 {@link Optional} 承载）。
     */
    private record RequestedDefCodes(List<String> codes) {

        private RequestedDefCodes {
            codes = List.copyOf(Objects.requireNonNull(codes, "codes must not be null"));
        }
    }

    private static List<String> defCodesOf(JsonNode args) {
        if (args == null) {
            return List.of();
        }
        JsonNode raw = args.get("defCodes");
        if (raw == null || !raw.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode element : raw) {
            String value = element == null || !element.isTextual() ? null : StringUtils.trim(element.asText());
            if (StringUtils.isNotBlank(value) && !out.contains(value)) {
                out.add(value);
            }
        }
        return out;
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String value = node.asText();
        return StringUtils.isBlank(value) ? null : StringUtils.trim(value);
    }

}
