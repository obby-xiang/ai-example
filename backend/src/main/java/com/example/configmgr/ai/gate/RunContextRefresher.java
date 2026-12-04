package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;

import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.run.CreateTaskDraftStore;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * <li>{@code confirm_step}：<b>只按 {@link TaskService} 的权威 {@code currentStep} 更新步骤</b> ——
 * 绝不照抄入参里的 {@code step}（模型可能自报"已跳到 EXPORT"，而域层根本没前进：
 * 步骤决定 {@code start_export} 等工具的披露面，猜错就是把假入口给模型）；</li>
 * <li>以上动作一旦拿到有效 {@code taskId}（{@code confirm_step} 入参没有则沿用当前上下文的），就按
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

    /**
     * 页面导航工具名（唯一注册定义在 {@link AiToolNames}；前端通道，成功回执代表"页面真的到了"）。
     */
    public static final String TOOL_NAVIGATE = AiToolNames.NAVIGATE_TO;

    /**
     * 任务创建工具名（后端确认门；回执里带真实任务号）。
     */
    public static final String TOOL_CREATE_TASK = AiToolNames.CREATE_TASK;

    /**
     * 步骤推进工具名（前端通道；成功回执代表前端已把任务推进并落库）。
     */
    public static final String TOOL_CONFIRM_STEP = AiToolNames.CONFIRM_STEP;

    /**
     * 页面里已注册 AI 区域的数量（{@code ui:on} 标签的判据）。键名与 {@code ToolRegistry} 同源。
     */
    public static final String EXTRA_UI_REGION_COUNT = "uiRegionCount";

    private static final ObjectMapper JSON = AiJsonUtils.OBJECT_MAPPER;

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
        return TOOL_NAVIGATE.equals(toolName) || TOOL_CREATE_TASK.equals(toolName)
                || TOOL_CONFIRM_STEP.equals(toolName);
    }

    public static boolean supports(String toolName) {
        return isSupported(toolName);
    }

    public static boolean hasExportFilterDraftWriteFailure(AiContext context) {
        return context != null && context.getExtra() != null
                && Boolean.TRUE.equals(context.getExtra().get(EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED));
    }

    /**
     * 按一条<b>已结算</b>工具结果算下一份运行上下文（不带 runId 的兼容入口）。
     *
     * @see #next(String, AiContext, PendingToolCall)
     */
    public Optional<AiContext> next(AiContext current, PendingToolCall settled) {
        return next(null, current, settled);
    }

    /**
     * 按一条<b>已结算</b>工具结果算下一份运行上下文。
     *
     * @param runId   本轮 id（{@code create_task} 结算时写任务级草案要用它解析会话号；null = 不写草案）
     * @param current 当前上下文（null 按空上下文处理）
     * @param settled 已结算的待决条目：只认 {@code outcome=OK} 的
     *                {@code navigate_to}/{@code create_task}/{@code confirm_step}
     * @return 新上下文；{@code empty} = 这个结果不改变上下文
     * @throws IllegalStateException 权威任务读不到/读取失败（调用方必须保留旧上下文）
     */
    public Optional<AiContext> next(String runId, AiContext current, PendingToolCall settled) {
        if (settled == null || !supports(settled.getName())) {
            return Optional.empty();
        }
        // 已结算 + 成功，二者缺一不可：只有"前端真的做了/后端真的建了"才是页面事实
        if (!settled.resolved() || settled.effectiveOutcome() != ToolOutcome.OK) {
            return Optional.empty();
        }
        AiContext before = ObjectUtils.getIfNull(current, AiContext::empty);
        AiContext base = copyOf(before);
        if (TOOL_NAVIGATE.equals(settled.getName())) {
            applyNavigate(runId, base, settled);
        } else if (TOOL_CREATE_TASK.equals(settled.getName())) {
            applyCreateTask(runId, base, settled);
        } else {
            applyConfirmStep(runId, base, settled);
        }
        return base.equals(before) ? Optional.empty() : Optional.of(base);
    }

    /**
     * 续跑交棒前的<b>任务权威同步</b>：只按 {@code current.taskId} 读任务，覆盖
     * {@code taskType / step / taskStatus}（页面与 extra 不动）。
     *
     * <p><b>为什么必须有</b>：挂起期内用户可以在向导里手动改步骤/状态；而续跑批里可能没有任何
     * {@code navigate_to / create_task / confirm_step} 结算（{@link #supports} 全不命中）
     * ⇒ 批间刷新什么都不做，下一跳永远带挂起那一刻的旧步骤。调用方（{@code ResumeService}）
     * 只在<b>交棒前</b>用它，批内判定用的上下文仍冻结在批首。
     *
     * @param current 当前上下文（无 taskId = 无事可同步）
     * @return 新上下文；无 taskId 或值未变化 ⇒ {@code empty}
     * @throws IllegalStateException 任务读不到/读取失败（调用方必须 WARN 并保留旧值）
     */
    public Optional<AiContext> syncTask(AiContext current) {
        if (current == null || current.getTaskId() == null || current.getTaskId() <= 0L) {
            return Optional.empty();
        }
        AiContext base = copyOf(current);
        applyTask(null, base, requireTask(current.getTaskId()));
        return base.equals(current) ? Optional.empty() : Optional.of(base);
    }

    /**
     * 导航：page/taskId 来自入参；有 taskId 时 type/step/status 来自任务权威值。
     */
    private void applyNavigate(String runId, AiContext base, PendingToolCall settled) {
        JsonNode args = parse(settled.getArguments());
        String page = text(args == null ? null : args.get("page"));
        Long taskId = longOf(args == null ? null : args.get("taskId"));
        if (taskId == null) {
            // 无任务导航：旧任务的类型/步骤/状态必须清掉，否则新页面仍在旧任务的披露面里；
            // 任务作用域的服务端 extra（槽位/创建候选）同样作废。
            base.setTaskId(null);
            base.setTaskType(null);
            base.setStep(null);
            base.setTaskStatus(null);
            clearTaskScopedState(runId, base);
        } else {
            Task task = requireTask(taskId);
            applyTask(runId, base, task);
            if (page == null) {
                page = pageOf(task.getType());
            }
        }
        applyPage(base, page);
    }

    /**
     * 创建：任务号只读结构化 createdTaskId；字段仍以任务权威值为准，文本仅展示。
     * openWizard=false 时只绑定任务事实，不推断向导页；以后用户明确导航仍由 applyNavigate 打开。
     */
    private void applyCreateTask(String runId, AiContext base, PendingToolCall settled) {
        Long taskId = settled.getCreatedTaskId();
        if (taskId == null) {
            // 回执里没有任务号：不编造 ID，也不动上下文
            log.warn("create_task receipt has no task id; run context unchanged toolCallId={}",
                    settled.getToolCallId());
            return;
        }
        Long previousTaskId = base.getTaskId();
        Task task = requireTask(taskId);
        boolean sameTask = taskId.equals(previousTaskId);
        applyTask(runId, base, task);
        // applyTask 已在切换任务时清空旧任务槽位与页面事实；同一任务的幂等重放/跨 run 继续
        // 必须保留这些事实，只替换本次 create_task 的候选，不重复触发收集。
        clearCreateTaskCandidates(base);
        bindCreateTaskCandidates(runId, base, taskId);
        applyCreateTaskDefCodes(base, settled, sameTask);
        try {
            persistExportFilterDraft(runId, settled);
        } catch (RuntimeException ex) {
            throw markExportFilterDraftWriteFailure(runId, base, ex);
        }
        persistCreateTaskDraft(runId, taskId, settled);
        if (openWizard(settled.getArguments()) && (StringUtils.isBlank(base.getPage()))) {
            applyPage(base, pageOf(task.getType()));
        }
    }

    /**
     * 候选记录来源 run 并绑定 task；同任务重放不越过已有草案与表单的历史边界。
     */
    private static void bindCreateTaskCandidates(String runId, AiContext base, Long taskId) {
        Map<String, Object> extra = ObjectUtils.getIfNull(base.getExtra(), LinkedHashMap::new);
        extra.put(EXTRA_CREATE_TASK_TASK_ID, String.valueOf(taskId));
        if (StringUtils.isNotBlank(runId)) {
            extra.put(EXTRA_CREATE_TASK_RUN_ID, runId.trim());
        }
        base.setExtra(extra);
    }

    /**
     * 结构化 {@code create_task(defCodes=…)} 的候选配置项：只写进运行上下文（{@code extra}），
     * 供 {@code TaskSlotResolver}/表单放行判定当作"已知配置"使用。
     *
     * <p><b>不落任务条目</b>：条目仍由 {@code select_definitions} 创建（创建≠选配置项）。
     * 同批后续的 {@code generative_form(purpose=SELECT_DEFINITIONS)} 因此被
     * {@code FORM_SLOTS_ALREADY_KNOWN} 零副作用拒绝，模型直接 {@code select_definitions}；
     * 未传 {@code defCodes} 时这里什么都不写，宿主仍只弹一次配置表。
     */
    private static void applyCreateTaskDefCodes(AiContext base, PendingToolCall settled, boolean sameTask) {
        List<String> defCodes = defCodesOf(parse(settled.getArguments()));
        if (defCodes.isEmpty()) {
            return;
        }
        Map<String, Object> extra = ObjectUtils.getIfNull(base.getExtra(), LinkedHashMap::new);
        extra.put(EXTRA_CREATE_TASK_DEF_CODES, defCodes);
        TaskSlots existing = TaskSlots.fromExtra(extra);
        if (!sameTask || !defCodes.equals(existing.defCodes())) {
            extra.put(TaskSlots.EXTRA_KEY, new TaskSlots(base.getTaskType(), defCodes).toMap());
        }
        base.setExtra(extra);
    }

    private void persistExportFilterDraft(String runId, PendingToolCall settled) {
        JsonNode args = parse(settled.getArguments());
        JsonNode conditions = args == null ? null : args.get("conditions");
        if (conditions == null) {
            return;
        }
        if (!conditions.isObject()) {
            throw new IllegalArgumentException("Export filter conditions must be an object");
        }
        if (conditions.isEmpty()) {
            List<ExportJobInput.Item> items = new ArrayList<>();
            for (String defCode : defCodesOf(args)) {
                items.add(new ExportJobInput.Item(defCode, Map.of()));
            }
            writeExportFilterDraft(runId, items);
            return;
        }
        if (this.exportFilterConditionValidator == null) {
            throw new IllegalStateException("Export filter validation is unavailable");
        }
        List<String> defCodes = defCodesOf(args);
        List<ExportJobInput.Item> items = this.exportFilterConditionValidator
                .normalizeCreateConditions(defCodes, conditions);
        writeExportFilterDraft(runId, items);
    }

    private void writeExportFilterDraft(String runId, List<ExportJobInput.Item> items) {
        RunStore.SnapshotOwner owner = this.runStore.snapshotOwner(runId);
        if (owner.state() != RunStore.SnapshotOwner.State.ATTRIBUTED || StringUtils.isBlank(owner.sessionId())) {
            throw new IllegalStateException("Cannot resolve the current session for the export filter draft");
        }
        this.exportFilterDraftStore.write(owner.sessionId(), runId, items);
    }

    private static ExportFilterDraftWriteException markExportFilterDraftWriteFailure(String runId, AiContext base,
                                                                                     RuntimeException failure) {
        log.warn("export filter draft write failed; export launch remains blocked runId={}", runId, failure);
        return exportFilterDraftWriteFailure(base, failure);
    }

    public static ExportFilterDraftWriteException exportFilterDraftWriteFailure(AiContext context,
                                                                                RuntimeException failure) {
        AiContext marked = copyOf(context == null ? AiContext.empty() : context);
        Map<String, Object> extra = ObjectUtils.getIfNull(marked.getExtra(), LinkedHashMap::new);
        extra.put(EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED, Boolean.TRUE);
        marked.setExtra(extra);
        return new ExportFilterDraftWriteException(marked, failure);
    }

    public static final class ExportFilterDraftWriteException extends IllegalStateException {

        private final AiContext context;

        private ExportFilterDraftWriteException(AiContext context, RuntimeException cause) {
            super("Export filter draft write failed", cause);
            this.context = context;
        }

        public AiContext context() {
            return this.context;
        }
    }

    /**
     * 配置项候选按会话与任务号保存，供后续轮次预选；筛选条件只进入当前 run 的导出草案。
     */
    private void persistCreateTaskDraft(String runId, Long taskId, PendingToolCall settled) {
        CreateTaskDraftStore store = this.draftStore;
        if (store == null || runId == null || taskId == null) {
            return;
        }
        List<String> defCodes = defCodesOf(parse(settled.getArguments()));
        if (defCodes.isEmpty()) {
            return;
        }
        try {
            store.save(runId, taskId, defCodes);
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("run-context-create-task-draft")) {
                log.warn("create_task definition candidates could not be written to the session draft taskId={}", taskId, ex);
            }
        }
    }

    /**
     * 步骤推进：<b>步骤只认 {@link TaskService} 的权威 {@code currentStep}</b>。
     *
     * <p>为什么绝不按入参 {@code step} 猜：{@code confirm_step} 的 {@code step} 只是"希望推进到哪一步"，
     * 前端校验不过时根本不会前进；而步骤是 {@code start_export} 等工具的披露判据 —— 照抄入参会把
     * "模型以为到了 EXPORT"变成"确实给了 start_export 假入口"。因此 {@code args.step} 一律忽略，
     * 只读权威值。
     *
     * <p>任务定位：条目入参带 {@code taskId} 就用它，否则沿用<b>当前上下文</b>的 taskId；两者都没有 ⇒
     * 不动上下文（没有任务就没有可刷新的步骤事实，WARN 一条即可）。
     */
    private void applyConfirmStep(String runId, AiContext base, PendingToolCall settled) {
        JsonNode args = parse(settled.getArguments());
        Long taskId = longOf(args == null ? null : args.get("taskId"));
        if (taskId == null) {
            taskId = base.getTaskId();
        }
        if (taskId == null || taskId <= 0L) {
            log.warn("confirm_step has no usable taskId (neither in arguments nor context); run context unchanged toolCallId={}",
                    settled.getToolCallId());
            return;
        }
        Task task = requireTask(taskId);
        applyTask(runId, base, task);
        if (StringUtils.isBlank(base.getPage())) {
            applyPage(base, pageOf(task.getType()));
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
        if (previous == null || !previous.equals(task.getId())) {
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
     * 向导页面，留着会让 {@link TaskSlotResolver} 把旧任务的勾选当成新任务的"页面权威值"。
     * 清掉后 resolver 按目标任务条目/本次 create_task 候选重算，等客户端上报新页勾选再覆盖。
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
    }

    private static void clearCreateTaskCandidates(AiContext base) {
        Map<String, Object> extra = base.getExtra();
        if (extra == null) {
            return;
        }
        extra.remove(EXTRA_CREATE_TASK_DEF_CODES);
        extra.remove(EXTRA_CREATE_TASK_TASK_ID);
        extra.remove(EXTRA_CREATE_TASK_RUN_ID);
        extra.remove(EXTRA_EXPORT_FILTER_DRAFT_WRITE_FAILED);
    }

    /**
     * 页面事实：只在真的换页时改写，并清掉旧页的 {@code uiRegionCount}。
     *
     * <p>为什么是"删键"而不是写 0：{@code ToolRegistry#hasUiRegions} 把<b>缺失</b>当"存在"
     * （fail-open，旧客户端/桩不带该键时工具不得静默消失），写 0 会变成确定的"本页没有 AI 区域"，
     * 那是拿旧页的数字冒充新页的事实。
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
    private Task requireTask(long taskId) {
        Optional<Task> found;
        try {
            found = this.taskService.findByIdRaw(taskId);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Failed to read task #" + taskId + "; run context unchanged", ex);
        }
        if (found == null || found.isEmpty()) {
            throw new IllegalStateException("Task #" + taskId + " does not exist (or was deleted); run context unchanged");
        }
        return found.get();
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
            return JSON.readTree(argumentsJson);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 是否续接打开向导：省略 = true；只有模型按原始意图明确传 false 才关闭。
     * 非布尔值一律 false，避免把未知值误当成允许自动续接。
     */
    public static boolean openWizard(String argumentsJson) {
        JsonNode args = parse(argumentsJson);
        JsonNode raw = args == null ? null : args.get("openWizard");
        if (raw == null || raw.isNull()) {
            return true;
        }
        return raw.isBoolean() && raw.asBoolean();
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
            if (element != null && element.isTextual() && !element.asText().isBlank()
                    && !out.contains(element.asText().trim())) {
                out.add(element.asText().trim());
            }
        }
        return out;
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String value = node.asText();
        return StringUtils.isBlank(value) ? null : value.trim();
    }

    /**
     * JSON 取值 → long（只认整数与数字文本；小数/布尔/对象/数组/空一律 null，口径同 ToolTargetResolver）。
     */
    private static Long longOf(JsonNode node) {
        if (node == null || node.isNull() || node.isFloatingPointNumber() || node.isBoolean()) {
            return null;
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isTextual()) {
            try {
                return Long.parseLong(node.asText().trim());
            } catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }

}
