package com.example.configmgr.ai.slot;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.observe.LogSampling;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tool.ContextBuilder;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.common.jackson.JsonValues;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.service.TaskService;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 槽位解析器（小型、可测试，不引入新框架）。
 *
 * <p><b>自然语言信任边界</b>：任务推进与条件放行不解析用户原话，
 * 只认任务已持久化选择与结构化回灌。
 *
 * <p><b>权威顺序</b>：任务已持久化选择（含 {@code selectionInitialized=true} 的显式空集）优先；
 * 仅当任务尚未首次持久化时使用本轮结构化 {@code create_task(defCodes=…)} 的非空候选；
 * 仍未初始化则由消费方按默认全选处理。页面/工作区的瞬时选中集只承载编辑与展示，
 * 不参与权威裁决，也不得覆盖已保存草稿。
 *
 * <p>解析结果写入 {@code AiContext.extra[taskSlots]}（{@link TaskSlots#EXTRA_KEY}），
 * 随 run 快照传递，并由 {@link ContextBuilder} 展示给模型。
 */
@Slf4j
@Component
public class TaskSlotResolver {

    /**
     * 结构化 create_task 参数里的候选配置项（服务端写入；不落任务条目）。
     */
    public static final String CREATE_TASK_DEF_CODES_KEY = "createTaskDefCodes";

    /**
     * create_task 候选（defCodes/conditions）所属的任务号：候选只对创建它的任务有效。
     */
    public static final String CREATE_TASK_TASK_ID_KEY = "createTaskTaskId";

    /**
     * 显式续接且本次请求带来新的 defCodes：候选是用户草稿更新，选择卡预填必须用它覆盖已持久化集合。
     * 用户提交选择后由 {@code ExportStartForm} 清除。
     */
    public static final String CREATE_TASK_SELECTION_UPDATE_KEY = "createTaskSelectionUpdate";

    /**
     * 页面选择三态：presence=false 表示未同步，defCodes 始终非空。
     */
    public record PageSelection(boolean isPresent, List<String> defCodes) {

        public PageSelection {
            defCodes = defCodes == null ? List.of() : List.copyOf(defCodes);
        }

        private static PageSelection absent() {
            return new PageSelection(false, List.of());
        }

        private static PageSelection present(List<String> defCodes) {
            return new PageSelection(true, defCodes);
        }
    }

    /**
     * 权威任务条目来源（可为 null：纯解析用例不读库）。
     */
    private final TaskService taskService;

    public TaskSlotResolver() {
        this(null);
    }

    @Autowired
    public TaskSlotResolver(TaskService taskService) {
        this.taskService = taskService;
    }

    /**
     * 解析本轮槽位。
     *
     * @param context             请求上下文（taskType/extra 是权威值来源）
     * @param currentMessage      本轮用户原文
     * @param historyUserMessages 历史用户原文（按时间顺序；只看用户说过的话）
     */
    public TaskSlots resolve(AiContext context, String currentMessage, List<String> historyUserMessages) {
        AiContext ctx = ObjectUtils.getIfNull(context, AiContext::empty);
        String taskType = StringUtils.defaultIfBlank(ctx.getTaskType(), null);
        Task task;
        try {
            task = task(ctx);
        } catch (ResourceNotFoundException ex) {
            log.warn("task referenced by the context no longer exists; task slots unavailable taskId={}",
                    ctx.getTaskId(), ex);
            task = null;
        } catch (RuntimeException ex) {
            if (LogSampling.canAcquire("task-slot-read")) {
                log.warn("could not read task #{}; task slots unavailable", ctx.getTaskId(), ex);
            }
            return TaskSlots.unavailable(taskType);
        }
        // 自然语言不经这里：可信事实只有任务已持久化选择与 create_task 结构化候选。
        // 页面选择只承载编辑与展示，不得覆盖已保存草稿。
        List<String> taskDefCodes = taskDefCodes(task);
        boolean persisted = hasPersistedSelection(task);
        // 显式续接带来的草稿更新优先于旧持久化集合：选择卡必须预填“最新集合 + 本次新增”，
        // 用户提交后才写回任务；无本次更新时仍以任务持久化选择为权威。
        boolean selectionUpdate = isSelectionUpdatePending(ctx);
        List<String> authoritativeDefCodes = persisted && !selectionUpdate ? taskDefCodes : createTaskDefCodes(ctx);
        boolean initialized = selectionUpdate ? CollectionUtils.isEmpty(authoritativeDefCodes) : persisted;
        return new TaskSlots(taskType, authoritativeDefCodes, false, initialized);
    }

    /**
     * 首轮/续跑交棒前的槽位补齐：只读任务/工作区权威值，<b>不解析自由文本</b>
     * （currentMessage/history 保留形参兼容；自然语言只由模型工具调用输出结构化意图）。
     */
    public AiContext enrich(AiContext context, String currentMessage, List<Message> history) {
        AiContext source = ObjectUtils.getIfNull(context, AiContext::empty);
        TaskSlots slots = resolve(source, null, List.of());
        Map<String, Object> extra = new LinkedHashMap<>(MapUtils.emptyIfNull(source.getExtra()));
        if (slots.isEmpty()) {
            extra.remove(TaskSlots.EXTRA_KEY);
        } else {
            extra.put(TaskSlots.EXTRA_KEY, slots.toMap());
        }
        return AiContext.of(source.getPage(), source.getTaskType(), source.getStep(), source.getTaskId(),
                source.getTaskStatus(), extra);
    }

    // ── 权威值（任务/工作区） ────────────────────────────────────────────────

    /**
     * 实例入口：与 {@link #pageSelectionOf(AiContext)} 同一口径，保留既有调用形态。
     */
    public PageSelection pageSelection(AiContext context) {
        return pageSelectionOf(context);
    }

    /**
     * 页面实时勾选（三态，与 {@code ContextBuilder#pageSelectedDefs} 同一口径）。
     *
     * <p><b>为什么对外可见</b>：续跑交棒前的槽位重算（{@code RecoveryCoordinator}）要用"页面有没有给出
     * 权威勾选"来决定能不能用用户原话补初始槽位；表单预填（{@code DefinitionSelectionForm}）也要用
     * 同一三态决定默认值来源 —— 这个判据只能有一份，否则"页面读法"多处各写一遍必然漂移
     * （一边当成权威空、另一边当成未同步）。
     *
     * @return presence=false = 页面从未同步（不带 {@code selectedDefs} 键、不在拥有选中集的向导页上，
     * 或列表为空但任务详情还没应用 —— 未水合的 {@code []} 只表示"不知道"）；
     * presence=true 且空列表 = 页面同步了空集合且详情已应用（用户取消了全部勾选，这是权威空值）
     */
    public static PageSelection pageSelectionOf(AiContext context) {
        Map<String, Object> extra = context.getExtra();
        if (MapUtils.isEmpty(extra)) {
            return PageSelection.absent();
        }
        // 类型口径与 ContextBuilder#pageSelectedDefs 统一为 String.valueOf。
        Object pageId = extra.get("pageId");
        if (pageId == null || !ContextBuilder.SELECTION_PAGE_IDS.contains(String.valueOf(pageId))) {
            return PageSelection.absent();
        }
        if (!(extra.get("selectedDefs") instanceof List<?> selected)) {
            return PageSelection.absent();
        }
        List<String> codes = new ArrayList<>();
        for (Object element : selected) {
            if (element != null && StringUtils.isNotBlank(String.valueOf(element))) {
                codes.add(String.valueOf(element));
            }
        }
        if (CollectionUtils.isEmpty(codes) && !(extra.get(ContextBuilder.SELECTION_SYNCED_KEY) instanceof Boolean synced
                && BooleanUtils.isTrue(synced))) {
            // 未水合：[] 不代表"用户清空"，按未同步处理（允许回落任务条目/历史）
            return PageSelection.absent();
        }
        return PageSelection.present(codes);
    }

    /**
     * 本次续接是否带着新的 defCodes（候选覆盖旧持久化集合的预填信号）。
     * 必须同时绑定当前任务，旧任务的更新标记不得污染新任务。
     */
    private static boolean isSelectionUpdatePending(AiContext context) {
        if (context == null || context.getExtra() == null
                || !(context.getExtra().get(CREATE_TASK_SELECTION_UPDATE_KEY) instanceof Boolean pending)
                || !BooleanUtils.isTrue(pending)) {
            return false;
        }
        Long boundTaskId = JsonValues.longValueExact(context.getExtra().get(CREATE_TASK_TASK_ID_KEY));
        return boundTaskId != null && Objects.equals(boundTaskId, context.getTaskId());
    }

    /**
     * 本 run 结构化 create_task 的候选配置项（任务条目尚未落库时使用）。
     *
     * <p><b>只对创建它的任务有效</b>：候选与 {@link #CREATE_TASK_TASK_ID_KEY} 绑定；上下文任务号不匹配
     * （切到别的任务）时视为没有候选 —— 旧任务的配置不得压掉新任务的选择表。
     */
    private static List<String> createTaskDefCodes(AiContext context) {
        if (context == null || context.getExtra() == null
                || !(context.getExtra().get(CREATE_TASK_DEF_CODES_KEY) instanceof List<?> raw)) {
            return List.of();
        }
        Long boundTaskId = JsonValues.longValueExact(context.getExtra().get(CREATE_TASK_TASK_ID_KEY));
        if (boundTaskId == null || !Objects.equals(boundTaskId, context.getTaskId())) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object element : raw) {
            if (element != null && StringUtils.isNotBlank(String.valueOf(element))
                    && !out.contains(String.valueOf(element))) {
                out.add(String.valueOf(element));
            }
        }
        return CollectionUtils.isEmpty(out) ? List.of() : out;
    }

    /**
     * 任务是否已持久化过选择：显式标记为 true，或已有非空条目。
     */
    public static boolean hasPersistedSelection(Task task) {
        return task != null && (isSelectionInitialized(task) || !CollectionUtils.isEmpty(taskDefCodes(task)));
    }

    /**
     * 任务是否已显式初始化过选择（含用户明确清空的空集）。
     */
    public static boolean isSelectionInitialized(Task task) {
        if (task == null || StringUtils.isBlank(task.getSettingsJson())) {
            return false;
        }
        try {
            Map<String, Object> settings = AiJsonUtils.OBJECT_MAPPER.readValue(task.getSettingsJson(),
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            return settings != null && settings.get("selectionInitialized") instanceof Boolean value
                    && BooleanUtils.isTrue(value);
        } catch (Exception ex) {
            if (LogSampling.canAcquire("task-selection-settings-read")) {
                log.warn("could not read the selection marker of task #{}; treating the selection as uninitialized",
                        task.getId(), ex);
            }
            return false;
        }
    }

    /**
     * 任务已保存的配置项编码（未初始化时可能为空；初始化空集也返回空列表）。
     */
    public static List<String> savedDefCodes(Task task) {
        return taskDefCodes(task);
    }

    /**
     * 任务已存条目（已持久化时的权威来源；没有任务 = 空）。
     */
    private static List<String> taskDefCodes(Task task) {
        if (task == null || task.getItems() == null) {
            return List.of();
        }
        List<String> codes = new ArrayList<>();
        for (TaskItem item : task.getItems()) {
            if (StringUtils.isNotBlank(item.getDefCode())) {
                codes.add(item.getDefCode());
            }
        }
        return CollectionUtils.isEmpty(codes) ? List.of() : codes;
    }

    private Task task(AiContext context) {
        if (this.taskService == null || context.getTaskId() == null) {
            return null;
        }
        return this.taskService.findById(context.getTaskId());
    }
}
