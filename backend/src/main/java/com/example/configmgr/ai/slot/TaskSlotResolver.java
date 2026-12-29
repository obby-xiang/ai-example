package com.example.configmgr.ai.slot;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.tool.AiContext;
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
     * 同操作任务读取结果，四态语义：
     * <ul>
     * <li>{@link State#NOT_REQUIRED}：无 taskId 或无任务来源，未触发查询；</li>
     * <li>{@link State#FOUND}：读取成功，携带 taskId 与只读 Task 快照；</li>
     * <li>{@link State#NOT_FOUND}：任务不存在（沿用原缺失语义）；</li>
     * <li>{@link State#UNAVAILABLE}：读取异常已在本操作读取边界记录为不可用，仅用于同操作内阻止重读并
     * 传递失败关闭语义，不持久化、不进 extra、不跨请求。</li>
     * </ul>
     * 读取异常仍由读取边界直接抛出，不由本记录伪装成任务不存在或空 Task。
     */
    public record TaskLookup(State state, Long taskId, Task task) {

        public enum State {
            NOT_REQUIRED,
            FOUND,
            NOT_FOUND,
            UNAVAILABLE
        }

        public static TaskLookup notRequired() {
            return new TaskLookup(State.NOT_REQUIRED, null, null);
        }

        public static TaskLookup found(Long taskId, Task task) {
            return new TaskLookup(State.FOUND, taskId, task);
        }

        public static TaskLookup notFound(Long taskId) {
            return new TaskLookup(State.NOT_FOUND, taskId, null);
        }

        public static TaskLookup unavailable(Long taskId) {
            return new TaskLookup(State.UNAVAILABLE, taskId, null);
        }

        public boolean isFound() {
            return state == State.FOUND;
        }

        public boolean isNotRequired() {
            return state == State.NOT_REQUIRED;
        }

        public boolean isNotFound() {
            return state == State.NOT_FOUND;
        }

        public boolean isUnavailable() {
            return state == State.UNAVAILABLE;
        }

        public boolean isForTask(Long id) {
            return Objects.equals(taskId, id);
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
     * 读取同操作任务快照：无 taskId 或无任务来源时不触发查询；任务不存在返回
     * {@link TaskLookup#notFound(Long)}；其余读取异常直接抛出。
     */
    public TaskLookup readTask(AiContext context) {
        AiContext ctx = ObjectUtils.getIfNull(context, AiContext::empty);
        Long taskId = ctx.getTaskId();
        if (taskId == null || this.taskService == null) {
            return TaskLookup.notRequired();
        }
        Task task;
        try {
            task = this.taskService.findById(taskId);
        } catch (ResourceNotFoundException ex) {
            log.warn("task #{} not found; treating task slots as uninitialized", taskId, ex);
            return TaskLookup.notFound(taskId);
        }
        return task == null ? TaskLookup.notFound(taskId) : TaskLookup.found(taskId, task);
    }

    /**
     * 解析本轮槽位（旧单参入口：自行读取一次任务）。
     *
     * @param context 请求上下文（taskType/extra 是权威值来源）
     */
    public TaskSlots resolve(AiContext context) {
        return resolveWithTask(context, readTask(context));
    }

    /**
     * 解析本轮槽位：任务读取结果由调用方显式传入，本方法不再查询。
     *
     * @param context 请求上下文（taskType/extra 是权威值来源）
     * @param lookup  同操作任务读取结果（null 按无任务处理）
     */
    public TaskSlots resolveWithTask(AiContext context, TaskLookup lookup) {
        AiContext ctx = ObjectUtils.getIfNull(context, AiContext::empty);
        String taskType = StringUtils.defaultIfBlank(ctx.getTaskType(), null);
        Task task = lookup != null && lookup.isFound() ? lookup.task() : null;
        // 自然语言不经这里：可信事实只有任务已持久化选择与 create_task 结构化候选。
        // 页面选择只承载编辑与展示，不得覆盖已保存草稿。
        SelectionMarker marker = selectionMarker(task);
        if (marker == SelectionMarker.CORRUPT) {
            return TaskSlots.unavailable(taskType);
        }
        List<String> taskDefCodes = taskDefCodes(task);
        boolean persisted = marker == SelectionMarker.INITIALIZED || CollectionUtils.isNotEmpty(taskDefCodes);
        // 显式续接带来的草稿更新优先于旧持久化集合：选择卡必须预填“最新集合 + 本次新增”，
        // 用户提交后才写回任务；无本次更新时仍以任务持久化选择为权威。
        boolean selectionUpdate = isSelectionUpdatePending(ctx);
        List<String> authoritativeDefCodes = persisted && !selectionUpdate ? taskDefCodes : createTaskDefCodes(ctx);
        boolean initialized = selectionUpdate ? authoritativeDefCodes.isEmpty() : persisted;
        return new TaskSlots(taskType, authoritativeDefCodes, false, initialized);
    }

    /**
     * 首轮/续跑交棒前的槽位补齐：只读任务/工作区权威值，<b>不解析自由文本</b>
     * （自然语言只由模型工具调用输出结构化意图）。
     */
    public AiContext enrich(AiContext context) {
        return enrichWithTask(context, readTask(context));
    }

    /**
     * 槽位补齐：显式传入同操作任务读取结果，不再查询任务。
     */
    public AiContext enrichWithTask(AiContext context, TaskLookup lookup) {
        AiContext source = ObjectUtils.getIfNull(context, AiContext::empty);
        TaskSlots slots = resolveWithTask(source, lookup);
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
        return boundTaskId != null && boundTaskId.equals(context.getTaskId());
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
        if (boundTaskId == null || ObjectUtils.notEqual(boundTaskId, context.getTaskId())) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object element : raw) {
            if (element != null && StringUtils.isNotBlank(String.valueOf(element))
                    && !out.contains(String.valueOf(element))) {
                out.add(String.valueOf(element));
            }
        }
        return out.isEmpty() ? List.of() : out;
    }

    /**
     * 任务是否已持久化过选择：显式标记为 true，或已有非空条目。
     */
    public static boolean hasPersistedSelection(Task task) {
        return task != null && (isSelectionInitialized(task) || CollectionUtils.isNotEmpty(taskDefCodes(task)));
    }

    /**
     * 任务是否已显式初始化过选择（含用户明确清空的空集）。
     */
    public static boolean isSelectionInitialized(Task task) {
        return selectionMarker(task) == SelectionMarker.INITIALIZED;
    }

    private enum SelectionMarker {
        BLANK,
        INITIALIZED,
        UNINITIALIZED,
        CORRUPT
    }

    /**
     * 区分空白 settings、合法标记（true/false 或缺失）与损坏的非空 settings。
     */
    private static SelectionMarker selectionMarker(Task task) {
        if (task == null || StringUtils.isBlank(task.getSettingsJson())) {
            return SelectionMarker.BLANK;
        }
        try {
            Map<String, Object> settings = AiJsonUtils.OBJECT_MAPPER.readValue(task.getSettingsJson(),
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            if (settings == null) {
                log.warn("could not read the selection marker of task #{}; settings is not an object",
                        task.getId());
                return SelectionMarker.CORRUPT;
            }
            return settings.get("selectionInitialized") instanceof Boolean value && BooleanUtils.isTrue(value)
                    ? SelectionMarker.INITIALIZED : SelectionMarker.UNINITIALIZED;
        } catch (Exception ex) {
            log.warn("could not read the selection marker of task #{}", task.getId(), ex);
            return SelectionMarker.CORRUPT;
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
        return codes.isEmpty() ? List.of() : codes;
    }

}
