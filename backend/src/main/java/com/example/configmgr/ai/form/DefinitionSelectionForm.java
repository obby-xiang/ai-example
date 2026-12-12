package com.example.configmgr.ai.form;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.gate.ConfirmGate;
import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.TaskSlotResolver;
import com.example.configmgr.ai.slot.TaskSlots;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.common.GraphemeText;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.service.TaskSteps;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * <b>宿主确定性的定义选择表单</b>：新建或既有任务到达选择步骤后，由宿主挂起一张平铺多选表单
 * （{@code purpose=SELECT_DEFINITIONS}），不再把这一交互留给模型自由决定。
 *
 * <h2>被替换掉的自由裁量</h2>
 * 同一现场下模型的输出不可控：它可能写成文字反问（"请告诉我导出哪个配置"），也可能自己拼一份
 * 形状不稳定的表单。用户口径是确定性的：<b>任务停在选择步骤 ⇒ 宿主直接发
 * 平铺多选</b>，选项来自 {@link DefinitionCatalog}（{@code value=defCode}、{@code label=定义名称}），
 * 不需要模型先 {@code list_config_defs}。
 *
 * <h2>触发判据（全部成立才挂起）</h2>
 * <ol>
 * <li><b>当前任务</b>：权威上下文带真实 {@code taskId}，且任务状态为 {@code ACTIVE}；
 * 新建与既有任务使用同一判据；</li>
 * <li><b>页面归属证据</b>：{@code page}/{@code taskId}/{@code step} 的判定（见下一条）来自权威
 * 上下文；"当前页属于当前任务"可由本 run 成功导航到该任务的 {@code navigate_to} 回执证明，
 * 也可由回灌时持久化的 {@code pageId + selectionSynced} 当前页面事实证明（手工切任务没有导航条目）。
 * 两者都没有 ⇒ 交回模型路径，不猜页面；若本 run 有 {@code create_task} 记录，其任务号必须与
 * 当前 {@code taskId} 一致（A 的创建证据不能给 B 挂卡）；去重仍靠"同一 run 同一任务只挂一次"的确定性
 * {@code toolCallId}（最后一条）；</li>
 * <li><b>停在选择步骤</b>：上下文页是导出向导、任务号非空、权威步骤 {@code SELECT_DEFS}；</li>
 * <li><b>选择始终可见</b>：预填来源优先取页面已同步的勾选（含显式空集，三态见
 * {@link TaskSlotResolver#pageSelectionOf}），页面未同步时才用任务槽位里的 {@code defCodes} ——
 * 已持久化选择（含显式空集）精确使用；尚未初始化时的非空候选精确预选；两者都不成立才默认选中
 * 完整目录。已知候选也必须显示，
 * 配置选择由本卡提交后直接保存；{@code unavailable=true} 是读取失败，不得生成新表；</li>
 * <li><b>目录可枚举</b>：目录非空且可读，配置项编码完整（非空、不超长、不重复）。
 * 空目录/读取失败/编码不可平铺一律<b>不生成残缺表单</b> ——
 * 交回既有失败恢复与模型侧路径，绝不下发一张"选了也没用"的空表；</li>
 * <li><b>本批没有自己处理</b>：条目里已经有 {@code generative_form} 时不重复；同一 run 的同一任务
 * 也只挂一次（{@link #toolCallId(String, long)}）。</li>
 * </ol>
 *
 * <h2>复用的是既有机制，不新增中断路径</h2>
 * 挂起面与模型自己下发的 {@code generative_form} <b>完全一致</b>：
 * {@link RunStore#saveSuspended} → {@code suspended} 帧 → {@link ConfirmGate#publishRequestsForParkedBatch}
 * （置 {@code req} 并发 {@code frontend_tool_request}）→ 本轮收流。之后用户的<b>提交</b>与<b>取消</b>
 * 走既有 {@code POST /api/ai/frontend-tool-result}（{@link ConfirmGate#submitFrontendResult}）与既有续跑，
 * 值经既有回灌闸门（{@link GenerativeFormGuard#inspectResult}）复核后作为工具结果回填模型；
 * 提交值由宿主直接经 {@code TaskService.selectDefs} 保存 —— HITL 确认门、步骤守卫、任务状态机一字不动。
 *
 * <h2>两条挂起期的硬约束</h2>
 * <ol>
 * <li><b>沿用当前快照的 {@code assistantContent}/{@code assistantMetadata}</b>：{@code saveSuspended}
 * 会把这两项一起覆盖写，传 {@code ""}/{@code null} 等于抹掉模型刚产出的那一轮（正文可能非空，
 * 推理元数据还带着 {@code reasoningContent}/{@code encrypted_content} 等厂商私有键）。挂起只换
 * "谁在等"，故先读快照再原样带上（6 参重载）；</li>
 * <li><b>快照一旦挂起成功，本拍就不再交回模型</b>：随后的发帧/发布/收流只是观测面，任一失败
 * 都只 WARN 并<b>返回 true</b>（这一轮在等人，等恢复）。交回模型会形成
 * "SUSPENDED + 待决条目 + 模型在跑"的双驱动 —— 同一轮的帧与历史会分叉。
 * {@code saveSuspended} 本身的失败仍按原口径收敛成终态并返回 {@code false}。</li>
 * </ol>
 *
 * <p><b>只在 park 装配下生效</b>（{@code app.ai.park.enabled}，生产 yml = true）：阻塞式等待
 * （park=false）意味着"等人在同一个工作线程里"，把它用在这条<b>新增</b>的流程上就是新的中断路径，
 * 因此这里直接跳过（模型侧既有行为不变）。
 *
 * <h2>唯一的接入点：{@code ResumeService} 的批间交棒点</h2>
 * {@code navigate_to} 是前端工具 —— 生产 {@code park=true} 时它在等待处就结束了首轮执行
 * （{@code RunParkedException}），结算、批间上下文刷新与"下一跳"全部发生在
 * {@code ResumeService#resume}。于是"任务到达选择步骤之后、模型再被问之前"的确定点只有一个：
 * 续跑侧<b>整批结算 + 权威同步 + 工作区段重写之后、记忆窗口/压缩与交棒之前</b>（那里的
 * {@code nextHopContext} 才是"下一跳那份上下文"，槽位也已按新任务的权威值重算过）。
 * 首轮执行循环的尾部因此<b>不</b>另挂一处：park 下那条路只在"前端抢在 park 判定之前回灌"的
 * 竞态里才会走到，在那里再挂一处就要用另一份（可能未重算的）上下文做判据 —— 同一件事两套判据
 * 是更差的选择；竞态里本次不挂起时，用户得到的仍是既有行为。
 */
@Slf4j
@Component
public class DefinitionSelectionForm extends HostForm {

    /**
     * 表单唯一字段的 key（回灌值形如 {@code {"defCodes":["CONFIG_CODE",...]}}）。
     */
    public static final String FIELD_KEY = "defCodes";

    /**
     * 表单标题（与提示词同一语言；模型自发的表单也用同一句式）。
     */
    public static final String TITLE = "选择要导出的配置项";

    /**
     * 字段标签。
     */
    public static final String FIELD_LABEL = "配置项";

    /**
     * 宿主表单的 {@code toolCallId} 前缀（后接 {@code <runId>-<taskId>}）：同一 run 内稳定幂等，
     * 跨 run 不复用同 ID。
     */
    public static final String TOOL_CALL_ID_PREFIX = "host-def-form-";

    /**
     * 配置选择步骤（唯一注册定义见 {@code TaskSteps}；此处只是既有调用点的别名）。
     */
    static final String SELECT_DEFS_STEP = TaskSteps.SELECT_DEFS;

    /**
     * 导出向导页（{@link ContextBuilder#SELECTION_PAGE_IDS} 的成员）。
     */
    static final String EXPORT_PAGE = "export";

    /**
     * 只有 ACTIVE 任务才由宿主挂选择卡（COMPLETED/CANCELLED/FAILED 一律浏览态）。
     */
    private static final String TASK_STATUS_ACTIVE = "ACTIVE";

    /**
     * 回灌持久化的当前页面事实：{@code pageId=export} 且 {@code selectionSynced=true}。
     */
    private static final String EXTRA_PAGE_ID = "pageId";

    private static final String EXTRA_SELECTION_SYNCED = "selectionSynced";

    /**
     * 宿主导航的 {@code toolCallId} 前缀（后接 {@code <runId>-<taskId>}）：同一 run 内稳定幂等，
     * 跨 run 不复用同 ID。
     */
    public static final String NAVIGATE_TOOL_CALL_ID_PREFIX = "host-nav-";

    /**
     * 首次宿主导航非 OK 终结后的<b>唯一一次</b>重试后缀
     * （{@code host-nav-<runId>-<taskId>-r2}）。
     */
    public static final String NAVIGATE_RETRY_SUFFIX = "-r2";

    private final DefinitionCatalog catalog;

    private ExportStartForm exportStartForm;

    @Autowired
    public DefinitionSelectionForm(RunStore store, RunRegistry registry, ConfirmGate gate, MessageJsonCodec codec,
                                   AiProperties properties, DefinitionCatalog catalog) {
        super(store, registry, gate, codec, properties);
        this.catalog = catalog;
    }

    @Autowired
    public void setExportStartForm(ExportStartForm exportStartForm) {
        this.exportStartForm = exportStartForm;
    }

    /**
     * 宿主为某个任务生成的表单 {@code toolCallId}：同一 run 内稳定（天然去重），跨 run 不同。
     */
    public static String toolCallId(String runId, long taskId) {
        if (StringUtils.isBlank(runId)) {
            throw new IllegalArgumentException("Host form toolCallId requires a non-blank runId");
        }
        return TOOL_CALL_ID_PREFIX + runId + "-" + taskId;
    }

    /**
     * 由宿主经既有前端 {@code navigate_to} 通道把新建任务送进对应向导页（导出 / 导入）。
     *
     * <p><b>两个触发点（都只看当前 {@code settledBatch}）</b>：
     * <ol>
     * <li><b>本批成功结算 {@code create_task}</b>（{@code outcome=OK} 且回执带真实任务号）—— 首发
     *     {@code host-nav-<runId>-<taskId>}。台账里"曾经建过任务"不算，否则无在飞工具的旧 run 恢复时会仅凭
     *     历史台账把用户拉回向导页；页面相等也不作为"新任务已打开"的证据（旧任务 A 的 {@code export}
     *     页可能正开着）。本批已有成功或仍未决的导航时不重复；模型同批导航已失败时，创建现已成功，
     *     宿主用同一个确定性 id 接管一次，避免"批准前导航不存在任务"的失败永久截断后续宿主链；</li>
     * <li><b>本批里第一次宿主导航 {@code host-nav-<runId>-<taskId>} 刚以非 OK 终态结算</b> —— 只重发一次
     *     {@code host-nav-<runId>-<taskId>-r2}。这是"首次导航失败后没有 OK 证据、确定性 id 又永久去重"
     *     的唯一有界恢复：{@code PENDING} 不重发、模型自发导航或其它导航失败不触发、{@code -r2}
     *     再失败不再重发（第二次失败交回模型/UI），旧 run 恢复（本批没有这条失败条目）同样不触发。</li>
     * </ol>
     *
     * <p>{@code create_task(openWizard=false)} 表示只创建，禁止首发自动导航；以后用户明确打开或配置任务时，
     * 既有导航回执与配置链仍可正常使用。EXPORT 的选择向导弹卡是必需流程，不受该参数关闭影响。
     *
     * <p>两个触发点都要求 {@code createdTaskInRun} 与当前 {@code context.taskId} 绑定、任务类型
     * 可判定（首发优先取 {@code create_task} 入参 type，重试取上下文权威类型）；首发要求本批没有
     * 成功或仍未决的其它 {@code navigate_to}，重试要求本批除那条失败的首发外没有别的 {@code navigate_to}。
     *
     * @return {@code true} = 已挂起导航：调用方本拍<b>不得</b>再驱动模型（导航结果会经续跑回来）
     */
    public boolean parkNavigateIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch,
                                     List<Message> history) {
        if (runId == null || context == null || history == null || settledBatch == null || !isParkEnabled()) {
            return false;
        }
        try {
            Long createdTaskId = createdTaskInRun(runId);
            if (createdTaskId == null || ObjectUtils.notEqual(createdTaskId, context.getTaskId())) {
                // 不是本轮新建并已绑定的任务：不改既有页面（旧 run 恢复同口径）
                return false;
            }
            NavigationDecision decision = resolveNavigation(runId, context, settledBatch, createdTaskId);
            if (decision == null) {
                return false;
            }
            String toolCallId = NAVIGATE_TOOL_CALL_ID_PREFIX + runId + "-" + createdTaskId
                    + (decision.isRetry() ? NAVIGATE_RETRY_SUFFIX : "");
            if (hasIssued(runId, toolCallId)) {
                // 首发已发过；重试 id 只允许一次（-r2 再失败不会再发）
                return false;
            }
            Map<String, Object> arguments = new LinkedHashMap<>();
            arguments.put("page", decision.page());
            arguments.put("taskId", createdTaskId);
            Optional<String> json = toJson(arguments);
            if (json.isEmpty()) {
                return false;
            }
            log.info("{} task #{}, host sends navigate_to(page={}, id={}) runId={}", decision.isRetry() ? "retry after non-OK navigation" : "created in this batch", createdTaskId, decision.page(), toolCallId, runId);
            return shouldPark(runId, history,
                    withToolTimeout(frontendTool(toolCallId, AiToolNames.NAVIGATE_TO, json.get())));
        } catch (RuntimeException ex) {
            log.warn("host navigate_to was not sent (continue on existing path) runId={}", runId, ex);
            return false;
        }
    }

    private NavigationDecision resolveNavigation(String runId, AiContext context,
                                                 List<PendingToolCall> settledBatch, long createdTaskId) {
        PendingToolCall created = settledCreateTask(settledBatch);
        if (created != null) {
            Long createdInBatch = created.getCreatedTaskId();
            if (createdInBatch == null || createdTaskId != createdInBatch) {
                return null;
            }
            // create_task 固定创建 EXPORT；配置选择卡是必需流程，openWizard=false 也不能跳过。
            String page = EXPORT_PAGE;
            if (settledBatch.stream()
                    .filter(settled -> settled != null && Strings.CS.equals(AiToolNames.NAVIGATE_TO, settled.getName()))
                    .anyMatch(settled -> !settled.resolved() || settled.effectiveOutcome() == ToolOutcome.OK)) {
                // 成功或仍在等待的导航不重复；非 OK 终态由宿主在创建成功后接管一次
                return null;
            }
            return new NavigationDecision(failedFirstHostNavigation(runId, settledBatch, createdTaskId) != null, page);
        }
        PendingToolCall failed = failedFirstHostNavigation(runId, settledBatch, createdTaskId);
        if (failed == null) {
            // 本批没有"刚失败的第一次宿主导航"：不因历史台账/旧失败把用户拉回页面
            return null;
        }
        String page = wizardPage(context.getTaskType());
        if (page == null || hasOtherNavigateInBatch(settledBatch, failed.getToolCallId())) {
            // 本批还有模型自发/其它导航：不抢发第二次
            return null;
        }
        return new NavigationDecision(true, page);
    }

    private record NavigationDecision(boolean isRetry, String page) {
    }

    /**
     * 导出配置不自动代选；只有用户真实提交同 purpose 选择表单后，才用提交值接入既有选择/推进链。
     *
     * @return 已挂起用户提交值对应的选择工具时返回 {@code true}
     */
    public boolean parkSelectDefinitionsIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch,
                                              List<Message> history) {
        if (runId == null || context == null || history == null || !isParkEnabled()) {
            return false;
        }
        try {
            if (!Strings.CS.equals(EXPORT_PAGE, context.getPage()) || context.getTaskId() == null
                    || !Strings.CS.equals(SELECT_DEFS_STEP, context.getStep())) {
                return false;
            }
            SubmittedSelection submitted = submittedDefinitionCodes(settledBatch);
            if (!submitted.isPresent()) {
                return false;
            }
            if (this.exportStartForm == null) {
                throw new IllegalStateException("ExportStartForm is required after a submitted definition selection");
            }
            log.info("user submitted definitions; host saves them and parks export launch runId={} taskId={} codes={}",
                    runId, context.getTaskId(), submitted.codes());
            ExportStartForm.ParkResult result = this.exportStartForm.parkAfterSubmittedSelection(runId, context,
                    submitted.codes(), history);
            if (result == ExportStartForm.ParkResult.PARK_FAILED) {
                throw new IllegalStateException("Export launch confirmation could not be parked after definition save");
            }
            return result == ExportStartForm.ParkResult.PARKED;
        } catch (RuntimeException ex) {
            log.error("submitted definition selection failed; resume must not hand off runId={}", runId, ex);
            throw ex;
        }
    }

    private static SubmittedSelection submittedDefinitionCodes(List<PendingToolCall> settledBatch) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(settledBatch, List.<PendingToolCall>of())) {
            if (pending == null || !Strings.CS.equals(GenerativeFormRules.TOOL_NAME, pending.getName()) || !pending.resolved()
                    || !Strings.CS.equals(PendingToolCall.KIND_FRONTEND, pending.getKind())
                    || !Strings.CS.equals(PendingToolCall.FRONTEND_RESULT, pending.getStatus())
                    || pending.effectiveOutcome() != ToolOutcome.OK) {
                continue;
            }
            JsonNode arguments = parseJson(pending.getArguments());
            if (arguments == null || !Strings.CS.equals(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS,
                    arguments.path("form").path("purpose").asText())) {
                continue;
            }
            JsonNode result = parseJson(pending.getResultText());
            JsonNode values = result == null ? null : result.get(FIELD_KEY);
            if (values == null || !values.isArray() || values.isEmpty()) {
                return SubmittedSelection.absent();
            }
            Set<String> codes = new LinkedHashSet<>();
            for (JsonNode value : values) {
                if (!value.isTextual() || StringUtils.isBlank(value.asText()) || !codes.add(value.asText())) {
                    return SubmittedSelection.absent();
                }
            }
            return new SubmittedSelection(true, List.copyOf(codes));
        }
        return SubmittedSelection.absent();
    }

    private record SubmittedSelection(boolean isPresent, List<String> codes) {

        private SubmittedSelection {
            codes = List.copyOf(CollectionUtils.emptyIfNull(codes));
        }

        private static SubmittedSelection absent() {
            return new SubmittedSelection(false, List.of());
        }
    }

    /**
     * 任务类型 → 向导页（{@code navigate_to} 的同源取值）；未知类型 = {@code null}。
     */
    private static String wizardPage(String taskType) {
        if (StringUtils.isBlank(taskType)) {
            return null;
        }
        if (Task.TaskType.EXPORT.name().equalsIgnoreCase(StringUtils.trim(taskType))) {
            return EXPORT_PAGE;
        }
        return null;
    }

    /**
     * 前端工具入参序列化；失败 = {@code empty}（不下发半截参数）。
     */
    private static Optional<String> toJson(Map<String, Object> arguments) {
        try {
            return Optional.of(AiJsonUtils.OBJECT_MAPPER.writeValueAsString(arguments));
        } catch (JsonProcessingException ex) {
            log.warn("could not serialize host frontend tool arguments; not sent this time", ex);
            return Optional.empty();
        }
    }

    /**
     * 本批里成功创建任务的那条 {@code create_task}（回执带真实任务号）；没有 = {@code null}。
     */
    static PendingToolCall settledCreateTask(List<PendingToolCall> settledBatch) {
        if (settledBatch == null) {
            return null;
        }
        for (PendingToolCall settled : settledBatch) {
            if (settled == null || !Strings.CS.equals(AiToolNames.CREATE_TASK, settled.getName())
                    || !settled.resolved() || settled.effectiveOutcome() != ToolOutcome.OK) {
                continue;
            }
            if (settled.getCreatedTaskId() != null) {
                return settled;
            }
        }
        return null;
    }

    /**
     * 本批里"第一次宿主导航"（{@code host-nav-<runId>-<taskId>}）以<b>非 OK 终态</b>结算的那一条；
     * 没有 = {@code null}。
     *
     * <p>只认确定性的首发 id（后缀必须是纯数字）：{@code PENDING} 不算（{@code resolved()} 为假），
     * {@code -r2} 重试条目不算，模型自发的 {@code navigate_to}（别的 toolCallId）也不算 ——
     * 因此第二次失败不会再触发，模型/其它导航失败也不会被宿主误判为"该重试"。
     */
    private static PendingToolCall failedFirstHostNavigation(String runId, List<PendingToolCall> settledBatch,
                                                             long taskId) {
        if (settledBatch == null) {
            return null;
        }
        for (PendingToolCall settled : settledBatch) {
            if (settled == null || !Strings.CS.equals(AiToolNames.NAVIGATE_TO, settled.getName())
                    || !Strings.CS.equals(PendingToolCall.KIND_FRONTEND, settled.getKind())
                    || !settled.resolved() || settled.effectiveOutcome() == ToolOutcome.OK) {
                continue;
            }
            Long idTask = firstHostNavigationTaskId(runId, settled.getToolCallId());
            if (idTask == null || idTask != taskId) {
                continue;
            }
            JsonNode arguments = parseJson(settled.getArguments());
            Long argTask = JsonValues.longValueExact(arguments == null ? null : arguments.get("taskId"));
            if (argTask == null || argTask != taskId) {
                continue;
            }
            return settled;
        }
        return null;
    }

    /**
     * {@code host-nav-<runId>-<taskId>}（不含 {@code -r2}）里的任务号；非本 run 或非该形态 = {@code null}。
     */
    private static Long firstHostNavigationTaskId(String runId, String toolCallId) {
        String expectedPrefix = NAVIGATE_TOOL_CALL_ID_PREFIX + runId + "-";
        if (toolCallId == null || !Strings.CS.startsWith(toolCallId, expectedPrefix)) {
            return null;
        }
        String suffix = Strings.CS.removeStart(toolCallId, expectedPrefix);
        if (StringUtils.isEmpty(suffix)) {
            return null;
        }
        for (int i = 0; i < StringUtils.length(suffix); i++) {
            if (!Character.isDigit(suffix.charAt(i))) {
                // -r2 或任何非纯数字后缀都不是"第一次宿主导航"
                return null;
            }
        }
        try {
            return Long.valueOf(suffix);
        } catch (NumberFormatException ex) {
            log.warn("tool call id suffix overflows long; treating the receipt as not a first host navigation "
                    + "suffix={}", suffix, ex);
            return null;
        }
    }

    /**
     * 本批除给定条目外是否还有别的 {@code navigate_to}（模型自发或其它导航）；有则不抢发重试。
     */
    private static boolean hasOtherNavigateInBatch(List<PendingToolCall> settledBatch, String excludedToolCallId) {
        if (settledBatch == null) {
            return false;
        }
        for (PendingToolCall settled : settledBatch) {
            if (settled != null && Strings.CS.equals(AiToolNames.NAVIGATE_TO, settled.getName())
                    && (excludedToolCallId == null || !Strings.CS.equals(excludedToolCallId, settled.getToolCallId()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判据成立时挂起平铺多选表单。
     *
     * @param runId        本轮 id
     * @param context      <b>交棒那一份</b>上下文（批间刷新 + 任务权威同步之后）
     * @param settledBatch 本批已结算条目（结算后回读的真值）
     * @param history      交棒历史（本批工具结果已在内）
     * @return {@code true} = 已挂起表单：调用方本拍<b>不得</b>再驱动模型（这一轮在等人填表）
     */
    public boolean parkIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch,
                             List<Message> history) {
        if (runId == null || context == null || history == null) {
            return false;
        }
        if (!isParkEnabled()) {
            // 阻塞式等待不承接这条新增流程（见类注：不新增中断路径）
            return false;
        }
        try {
            Optional<String> arguments = argumentsIfDue(runId, context, settledBatch);
            if (arguments.isEmpty()) {
                return false;
            }
            return shouldPark(runId, history, frontendForm(toolCallId(runId, context.getTaskId()), arguments.get()));
        } catch (RuntimeException ex) {
            // fail-safe：这是"让交互确定"的增强，不是这一轮的判定面 —— 任何读库/写库/发帧异常
            // 都只 WARN，交回既有路径（模型照常决定），绝不把一轮正常续跑变成失败。
            log.warn("host definition selection form was not parked (continue on existing path) runId={}", runId, ex);
            return false;
        }
    }

    /**
     * 判据 + 表单正文（不含任何外置写）。
     *
     * <p>判据<b>按任务状态驱动</b>：上下文带任务号、
     * 页面归属有本 run 导航回执或已同步页面事实、页/步骤是导出向导的 {@code SELECT_DEFS}、
     * 本批未被处理、同一 run 的同一任务未挂过。明确槽位候选用于预填，未指定候选默认选中完整目录。
     *
     * @return {@code empty} = 不该由宿主发这张表单
     */
    Optional<String> argumentsIfDue(String runId, AiContext context, List<PendingToolCall> settledBatch) {
        Long taskId = context.getTaskId();
        if (taskId == null) {
            return Optional.empty();
        }
        if (!TASK_STATUS_ACTIVE.equalsIgnoreCase(StringUtils.defaultString(context.getTaskStatus()))) {
            // 只有 ACTIVE 任务才需要选择卡；COMPLETED/CANCELLED/FAILED 的旧任务浏览不得重新弹。
            return Optional.empty();
        }
        if (!Strings.CS.equals(EXPORT_PAGE, context.getPage())
                || !Strings.CS.equals(SELECT_DEFS_STEP, context.getStep())) {
            return Optional.empty();
        }
        if (!isCurrentTaskPageOwned(runId, context, settledBatch, taskId)) {
            return Optional.empty();
        }
        TaskSlots slots = TaskSlots.fromExtra(context.getExtra());
        if (slots.isUnavailable()) {
            // 读取不可用 ≠ 配置缺失：不得据此生成新的收集动作
            return Optional.empty();
        }
        if (isHostSelectionFormHandled(runId, settledBatch, taskId)) {
            return Optional.empty();
        }
        if (slots.selectionInitialized() && isSelectionFormSettled(settledBatch)) {
            // 模型已用选择 GF 承接本次增量（OK/取消/拒绝）：宿主不再自动补第二张卡
            return Optional.empty();
        }
        if (hasIssued(runId, toolCallId(runId, taskId))) {
            return Optional.empty();
        }
        TaskSlotResolver.PageSelection page = TaskSlotResolver.pageSelectionOf(context);
        List<String> selectedCodes = page.isPresent() ? page.defCodes() : slots.defCodes();
        boolean selectionInitialized = page.isPresent() || slots.selectionInitialized();
        return buildArguments(taskId, selectedCodes, selectionInitialized);
    }

    /**
     * 当前页确实属于当前任务：本 run 有成功导航到该任务的回执，或已持久化 {@code pageId+selectionSynced}
     * 的当前页事实。{@code createdTaskInRun} 存在但对不上当前任务 = 直接否决（A 的证据不能给 B 挂卡）。
     *
     * <p>不要求 {@code createdTaskInRun} 必须存在：既有任务手工切换后没有本 run 创建记录，合法路径由
     * 同步页面事实证明。
     */
    private boolean isCurrentTaskPageOwned(String runId, AiContext context, List<PendingToolCall> settledBatch,
                                           long taskId) {
        Long createdTaskId = createdTaskInRun(runId);
        if (createdTaskId != null && createdTaskId.longValue() != taskId) {
            return false;
        }
        if (hasSuccessfulExportNavigation(settledBatch, taskId)) {
            return true;
        }
        Object pageId = context.getExtra().get(EXTRA_PAGE_ID);
        Object selectionSynced = context.getExtra().get(EXTRA_SELECTION_SYNCED);
        return Strings.CS.equals(EXPORT_PAGE, String.valueOf(pageId))
                && BooleanUtils.toBoolean(String.valueOf(selectionSynced));
    }

    /**
     * 本批是否已有"导航到当前任务导出页"的成功回执（只认 OK 终态）。
     */
    private static boolean hasSuccessfulExportNavigation(List<PendingToolCall> settledBatch, long taskId) {
        for (PendingToolCall settled : ObjectUtils.getIfNull(settledBatch, List.<PendingToolCall>of())) {
            if (settled == null || !Strings.CS.equals(AiToolNames.NAVIGATE_TO, settled.getName())
                    || !settled.resolved() || settled.effectiveOutcome() != ToolOutcome.OK) {
                continue;
            }
            JsonNode arguments = parseJson(settled.getArguments());
            if (arguments == null || !Strings.CS.equals(EXPORT_PAGE, arguments.path("page").asText())
                    || arguments.path("taskId").asLong(-1L) != taskId) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * 本批是否已经处理过<b>当前任务真实宿主选择卡</b>：只认确定性 toolCallId 且已成功结算。
     * 模型自发的选择表/通用澄清/失败或取消的表单都不算。
     */
    private static boolean isHostSelectionFormHandled(String runId, List<PendingToolCall> settledBatch, long taskId) {
        String expected = toolCallId(runId, taskId);
        for (PendingToolCall pending : ObjectUtils.getIfNull(settledBatch, List.<PendingToolCall>of())) {
            if (pending != null && pending.isHostIssued() && Strings.CS.equals(GenerativeFormRules.TOOL_NAME, pending.getName())
                    && Strings.CS.equals(expected, pending.getToolCallId()) && pending.resolved()
                    && pending.effectiveOutcome() == ToolOutcome.OK) {
                return true;
            }
        }
        return false;
    }

    /**
     * 本批是否已有模型选择 GF 的结算记录（OK/取消/拒绝均可）；只认 SELECT_DEFINITIONS 用途。
     */
    private static boolean isSelectionFormSettled(List<PendingToolCall> settledBatch) {
        for (PendingToolCall pending : ObjectUtils.getIfNull(settledBatch, List.<PendingToolCall>of())) {
            if (pending == null || !Strings.CS.equals(GenerativeFormRules.TOOL_NAME, pending.getName()) || !pending.resolved()) {
                continue;
            }
            JsonNode arguments = parseJson(pending.getArguments());
            if (arguments != null && Strings.CS.equals(GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS,
                    arguments.path("form").path("purpose").asText())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 平铺多选的表单正文（<b>纯函数</b>）：选项就是 {@link DefinitionCatalog} 的配置项。
     *
     * <p>{@code defaultValue}：调用方给定的选择（页面已同步勾选或任务槽位，含显式空）精确使用；
     * 尚未初始化且选择非空时精确预选；两者都不成立时取完整目录。选项平铺为静态 {@code options}。
     *
     * @return {@code empty} = 目录为空 / 不可枚举 / 存在不可平铺的配置项编码（<b>不得</b>下发空表或残表）
     */
    private Optional<String> buildArguments(Long taskId, List<String> selectedCodes, boolean selectionInitialized) {
        List<SlotDefinition> definitions;
        try {
            definitions = this.catalog == null ? List.of() : this.catalog.list();
        } catch (RuntimeException ex) {
            log.warn("could not read definition catalog; host skips the definition selection form taskId={}", taskId, ex);
            return Optional.empty();
        }
        if (CollectionUtils.isEmpty(definitions)) {
            log.info("definition catalog is empty; host skips the empty form taskId={} (fall back to failure recovery and the model path)", taskId);
            return Optional.empty();
        }
        List<Map<String, Object>> options = new ArrayList<>(CollectionUtils.size(definitions));
        Set<String> seen = new LinkedHashSet<>();
        for (SlotDefinition definition : definitions) {
            String value = definition == null ? null : definition.code();
            if (StringUtils.isBlank(value) || StringUtils.length(value) > GenerativeFormRules.MAX_OPTION_TEXT_CHARS
                    || !seen.add(value)) {
                // 编码缺失/过长/重复：这不是"少一项"，而是"这张表选不全" —— 交给模型侧路径
                log.warn("definition code cannot be flattened (missing/too long/duplicate); host skips the truncated form taskId={} code={}",
                        taskId, value);
                return Optional.empty();
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("value", value);
            option.put("label", label(definition));
            options.add(option);
        }
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("key", FIELD_KEY);
        field.put("label", FIELD_LABEL);
        field.put("type", "multi_select");
        field.put("required", true);
        field.put("options", options);
        List<String> defaults = normalizedDefaults(selectionInitialized || CollectionUtils.isNotEmpty(selectedCodes)
                ? selectedCodes : new ArrayList<>(seen), seen);
        field.put("defaultValue", defaults);

        Map<String, Object> form = new LinkedHashMap<>();
        form.put("purpose", GenerativeFormRules.PURPOSE_SELECT_DEFINITIONS);
        form.put("title", TITLE);
        form.put("fields", List.of(field));
        return formArguments(form);
    }

    /**
     * 默认值 = 目录内、去重、保持目录/选择顺序的子集。
     */
    private static List<String> normalizedDefaults(List<String> codes, Set<String> catalogCodes) {
        Set<String> defaults = new LinkedHashSet<>();
        for (String code : ObjectUtils.getIfNull(codes, List.<String>of())) {
            if (StringUtils.isNotBlank(code) && catalogCodes.contains(code)) {
                defaults.add(code);
            }
        }
        return List.copyOf(defaults);
    }

    /**
     * 选项文案：定义名称（只作展示，回灌值是编码）；超长按选项文本上限截断。
     */
    private static String label(SlotDefinition definition) {
        String name = definition.name();
        if (StringUtils.isBlank(name)) {
            return definition.code();
        }
        String trimmed = StringUtils.trim(name);
        return StringUtils.left(trimmed,
                GraphemeText.precedingBoundary(trimmed, GenerativeFormRules.MAX_OPTION_TEXT_CHARS));
    }

}
