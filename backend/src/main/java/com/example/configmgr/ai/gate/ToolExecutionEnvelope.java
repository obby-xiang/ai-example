package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RunContextScope;
import com.example.configmgr.common.jackson.JsonValues;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 本轮<b>权威执行信封</b>：首轮请求边界冻结下来的那份"这一轮是谁、跑在哪个上下文、已经用掉多少预算"
 * 的只读快照，随 {@code ToolCallingChatOptions.toolContext} 一路带到工具执行点。
 *
 * <h2>它解决什么</h2>
 * 工具执行点（{@link SpToolCallingManager#executeToolCalls}）只认 {@code ai:run:<runId>} 里
 * 那份外置快照。快照读不到（键被清/TTL 边界/运维误删）而 runId 仍在时，若"回落官方默认执行"——
 * 于是 <b>DANGER 工具会绕过确认门直接执行</b>。本类让执行点在本轮请求里带上一份<b>权威执行信封</b>：
 * 跨实例可按它定位本轮记录身份读取活快照；只有本实例创建的信封才可在快照缺失时据此原地恢复，
 * 继续走正常预检 → 挂起 → 确认卡 → 批准续跑；恢复不了才按失败关闭处理（见 {@link SpToolCallingManager}）。
 *
 * <h2>信任边界（三条硬口径）</h2>
 * <ol>
 * <li><b>记录身份读取只认 runId 归属，缺失快照重建只认本实例创建</b>：{@link #isForRun(String)}
 * 只要求信封 runId 与本轮一致，跨实例可据此按信封的 tenantId/userId 读取活快照；
 * {@link #isRestorableBy(String, String)} 还要求 {@link #createdBy()} 等于 {@code RunStore#instanceId()}，
 * 只有本实例创建者才能凭信封重建缺失快照（它的续跑权、租约与 seq 空间不在别的实例手上）；</li>
 * <li><b>只恢复"运行事实"，不伪造审批/台账/认领</b>：信封里没有、也不承载
 * {@code PendingToolCall} 的任何决策态；恢复出的快照不会产生已批准、已执行或已认领的条目；</li>
 * <li><b>不重置序号 / 预算 / 步数</b>：{@link #toolSteps()}、{@link #round()}、
 * {@link #budgetArmedAtMs()}、{@link #budgetSkippedBatches()} 原值带回；{@link #seqFloor()} 只作
 * 诊断与续号下界证据，执行点<b>不写</b> {@code ai:seq}（序号只由帧存储发放）。</li>
 * </ol>
 *
 * <p>结构是不可变值对象；{@link #fromSnapshot(RunSnapshot, Long)} 是生产构造口，
 * {@link #fromToolContext(Map)} 是执行点的读取口（同时兼容对象与 Map 两种承载形态）。
 */
@Slf4j
public record ToolExecutionEnvelope(@JsonProperty("runId") String runId,
                                    @JsonProperty("sessionId") String sessionId,
                                    @JsonProperty("tenantId") @JsonFormat(shape = JsonFormat.Shape.STRING) Long tenantId,
                                    @JsonProperty("userId") @JsonFormat(shape = JsonFormat.Shape.STRING) Long userId,
                                    @JsonProperty("providerId") @JsonFormat(shape = JsonFormat.Shape.STRING) Long providerId,
                                    @JsonProperty("modelId") String modelId,
                                    @JsonProperty("context") @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> context,
                                    @JsonProperty("frozen") RunSnapshot.FrozenParams frozen,
                                    @JsonProperty("round") int round,
                                    @JsonProperty("toolSteps") int toolSteps,
                                    @JsonProperty("budgetArmedAtMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long budgetArmedAtMs,
                                    @JsonProperty("budgetSkippedBatches") int budgetSkippedBatches,
                                    @JsonProperty("createdAtMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long createdAtMs,
                                    @JsonProperty("createdBy") String createdBy,
                                    @JsonProperty("seqFloor") @JsonFormat(shape = JsonFormat.Shape.STRING) long seqFloor,
                                    @JsonProperty("requestExtraBody") @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, Object> requestExtraBody,
                                    @JsonProperty("requestExtraBodyPresent") boolean requestExtraBodyPresent,
                                    @JsonProperty("language") String language) {

    /**
     * {@code toolContext} 里的键名（写入方与读取方共用这一个常量）。
     */
    public static final String TOOL_CONTEXT_KEY = "executionEnvelope";

    public ToolExecutionEnvelope {
        context = copyOf(context);
        requestExtraBody = copyOf(requestExtraBody);
        if (tenantId == null || userId == null) {
            throw new IllegalArgumentException("Execution envelope requires non-null tenantId and userId");
        }
        if (!isCanonicalLanguage(language)) {
            throw new IllegalArgumentException("Execution envelope language must be exactly ZH or EN");
        }
    }

    /**
     * 从轮次快照冻结一份执行信封（<b>生产构造口</b>；调用点 = 请求边界）。
     *
     * <p>语言只拷贝快照记录语言，不读取当前线程上下文。
     *
     * @param snapshot 本轮快照（{@code null}、runId 为空或记录身份缺失 ⇒ 返回 {@code null}，不造无主信封）
     * @param seqFloor 本写出器已处置到的最大业务 seq（{@code null} = 未知，归一为 0）
     */
    public static ToolExecutionEnvelope fromSnapshot(RunSnapshot snapshot, Long seqFloor) {
        if (snapshot == null || StringUtils.isBlank(snapshot.getRunId())) {
            return null;
        }
        if (!RunContextScope.isUsable(snapshot.getTenantId(), snapshot.getUserId())) {
            log.warn("Refusing to build execution envelope from snapshot without record identity runId={}",
                    snapshot.getRunId());
            return null;
        }
        return new ToolExecutionEnvelope(snapshot.getRunId(), snapshot.getSessionId(), snapshot.getTenantId(),
                snapshot.getUserId(), snapshot.getProviderId(), snapshot.getModelId(),
                copyOf(snapshot.getContext()), snapshot.frozenParams(), snapshot.getRound(),
                snapshot.getToolSteps(), snapshot.getBudgetArmedAtMs(), snapshot.getBudgetSkippedBatches(),
                snapshot.getCreatedAtMs(), snapshot.getCreatedBy(), Math.max(0L, ObjectUtils.getIfNull(seqFloor, 0L)),
                snapshot.getRequestExtraBody(), snapshot.isRequestExtraBodyPresent(), snapshot.getLanguage());
    }

    /**
     * 从 {@code toolContext} 读取信封（<b>执行点读取口</b>）。
     *
     * <p>承载形态兼容两种：本类实例（生产写入方的形态）或同名键的 Map（跨进程/序列化转手的形态）。
     * 任何缺字段/类型不可解析（含身份字段缺失、非整数、溢出或非法字符串）⇒ 返回 {@code null}
     * （调用方按"不可恢复"失败关闭），<b>绝不抛异常</b> —— 一个坏信封不能把整轮工具执行打断。
     *
     * <p>{@code requestExtraBodyPresent} 与 {@code language} 是当前协议的<b>必需字段</b>：
     * Map 形态 {@code requestExtraBodyPresent} 缺失或类型不符，或 {@code language} 缺失、非字符串、
     * 空串/空白、大小写变体、区域标签、前后空白或未知值（必须精确为 {@code ZH}/{@code EN}）即判为坏信封，
     * 不做缺字段旧兼容或语言归一。
     */
    public static ToolExecutionEnvelope fromToolContext(Map<String, Object> toolContext) {
        if (toolContext == null) {
            return null;
        }
        Object raw = toolContext.get(TOOL_CONTEXT_KEY);
        if (raw instanceof ToolExecutionEnvelope envelope) {
            return envelope;
        }
        if (raw instanceof Map<?, ?> map) {
            return fromMap(map);
        }
        return null;
    }

    private static ToolExecutionEnvelope fromMap(Map<?, ?> map) {
        String runId = ObjectUtils.toString(map.get("runId"), (String) null);
        String createdBy = ObjectUtils.toString(map.get("createdBy"), (String) null);
        if (StringUtils.isBlank(runId) || StringUtils.isBlank(createdBy)) {
            return null;
        }
        Object presence = map.get("requestExtraBodyPresent");
        if (!(presence instanceof Boolean requestExtraBodyPresent)) {
            // 必需字段缺失/类型不符 ⇒ 坏信封（不冒充 present=false 去继承当前扩展）。
            return null;
        }
        Object rawLanguage = map.get("language");
        if (!(rawLanguage instanceof String language) || !isCanonicalLanguage(language)) {
            return null;
        }
        String sessionId = ObjectUtils.toString(map.get("sessionId"), (String) null);
        Long tenantId = JsonValues.longValueExact(map.get("tenantId"));
        Long userId = JsonValues.longValueExact(map.get("userId"));
        if (tenantId == null || userId == null) {
            log.warn("Rejecting execution envelope with missing or non-integer record identity runId={}", runId);
            return null;
        }
        Long providerId = longOrNull(map.get("providerId"));
        String modelId = ObjectUtils.toString(map.get("modelId"), (String) null);
        Map<String, Object> context = copyOf(asMap(map.get("context")));
        RunSnapshot.FrozenParams frozen = frozenOf(map.get("frozen"));
        int round = intOrZero(map.get("round"));
        int toolSteps = intOrZero(map.get("toolSteps"));
        long budgetArmedAtMs = longOrZero(map.get("budgetArmedAtMs"));
        int budgetSkippedBatches = intOrZero(map.get("budgetSkippedBatches"));
        long createdAtMs = longOrZero(map.get("createdAtMs"));
        long seqFloor = longOrZero(map.get("seqFloor"));
        Map<String, Object> requestExtraBody = copyOf(asMap(map.get("requestExtraBody")));
        return new ToolExecutionEnvelope(runId, sessionId, tenantId, userId, providerId, modelId, context, frozen,
                round, toolSteps, budgetArmedAtMs, budgetSkippedBatches, createdAtMs, createdBy,
                Math.max(0L, seqFloor), requestExtraBody, requestExtraBodyPresent, language);
    }

    /**
     * 恢复成一份轮次快照（只含运行事实：身份/上下文/冻结参数与请求扩展/轮次/步数/预算/创建者/创建时刻）。
     *
     * <p>{@code requestExtraBodyPresent=false} 不是可恢复状态（当前协议在创建快照时恒冻结 presence）：
     * 直接拒绝，绝不恢复成一份"未冻结扩展 ⇒ 续跑继承当前配置"的快照。
     *
     * <p>{@code createdAtMs}（以及 identity）原值带回 —— 恢复不是"新建一轮"，不能拿当前钟冒充；
     * {@code updatedAtMs} 才是本次落库时刻。记录语言（{@code language}）原值写入快照，
     * 恢复创建保留记录语言。
     *
     * <p>刻意<b>不</b>带：{@code messageJson}（挂起时会由 {@code RunStore#saveSuspended} 用模型真正
     * 看到的完整历史覆盖）、{@code inFlightToolCalls}、任何条目的审批/认领/台账状态 —— 于是"恢复"
     * 不可能伪造审批。状态写 {@code RUNNING}（调用点正在驱动这一轮），取消标志不置。
     */
    public RunSnapshot toSnapshot() {
        if (!this.requestExtraBodyPresent) {
            throw new IllegalStateException("Execution envelope lacks frozen request-extension presence runId="
                    + this.runId + " (required field; refusing to inherit the current extension on resume)");
        }
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(this.runId);
        snapshot.setSessionId(this.sessionId);
        snapshot.setTenantId(this.tenantId);
        snapshot.setUserId(this.userId);
        snapshot.setLanguage(this.language);
        snapshot.setProviderId(this.providerId);
        snapshot.setModelId(this.modelId);
        snapshot.setContext(copyOf(this.context));
        snapshot.setRound(this.round);
        snapshot.setToolSteps(this.toolSteps);
        snapshot.setBudgetArmedAtMs(this.budgetArmedAtMs);
        snapshot.setBudgetSkippedBatches(this.budgetSkippedBatches);
        snapshot.setCreatedBy(this.createdBy);
        snapshot.setStatus(RunSnapshot.RUNNING);
        // 创建时刻是本轮事实：原值带回（缺省 = 0 时只能落到当前钟，用于诊断）。
        long now = System.currentTimeMillis();
        snapshot.setCreatedAtMs(this.createdAtMs > 0L ? this.createdAtMs : now);
        snapshot.setUpdatedAtMs(now);
        if (this.frozen != null) {
            snapshot.freezeParams(this.frozen);
        }
        snapshot.freezeRequestExtraBody(this.requestExtraBody);
        return snapshot;
    }

    /**
     * 冻结的披露上下文（副本，外部修改不改本对象）。
     */
    @Override
    public Map<String, Object> context() {
        return copyOf(this.context);
    }

    @Override
    public String toString() {
        return "ToolExecutionEnvelope[runId=" + this.runId + ", sessionId=" + this.sessionId
                + ", tenantId=" + this.tenantId + ", userId=" + this.userId + ", providerId=" + this.providerId
                + ", modelId=" + this.modelId + ", contextCount=" + this.context.size() + ", round=" + this.round
                + ", toolSteps=" + this.toolSteps + ", budgetArmedAtMs=" + this.budgetArmedAtMs
                + ", budgetSkippedBatches=" + this.budgetSkippedBatches + ", createdAtMs=" + this.createdAtMs
                + ", createdBy=" + this.createdBy + ", seqFloor=" + this.seqFloor + "]";
    }

    /**
     * 该信封是否属于指定轮次：只按 runId 匹配，不限制创建实例。
     */
    @JsonIgnore
    public boolean isForRun(String expectedRunId) {
        return this.runId != null && this.runId.equals(expectedRunId);
    }

    /**
     * 该信封是否可用于重建缺失快照：runId 对得上，且由本实例创建。
     */
    @JsonIgnore
    public boolean isRestorableBy(String expectedRunId, String instanceId) {
        if (this.runId == null || this.createdBy == null) {
            return false;
        }
        if (expectedRunId != null && ObjectUtils.notEqual(expectedRunId, this.runId)) {
            return false;
        }
        return Objects.equals(this.createdBy, instanceId);
    }

    private static boolean isCanonicalLanguage(String language) {
        return Objects.equals(RequestContext.ZH, language) || Objects.equals(RequestContext.EN, language);
    }

    private static RunSnapshot.FrozenParams frozenOf(Object raw) {
        if (raw instanceof RunSnapshot.FrozenParams frozen) {
            return frozen;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        Double temperature = doubleOrNull(map.get("temperature"));
        Double topP = doubleOrNull(map.get("topP"));
        Integer maxTokens = intOrNull(map.get("maxTokens"));
        boolean paramsLocked = map.get("paramsLocked") instanceof Boolean locked && BooleanUtils.isTrue(locked);
        return new RunSnapshot.FrozenParams(temperature, topP, maxTokens, paramsLocked);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        return raw instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static Map<String, Object> copyOf(Map<String, Object> source) {
        return MapUtils.isEmpty(source) ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    private static Long longOrNull(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw == null) {
            return null;
        }
        try {
            return Long.valueOf(String.valueOf(raw));
        } catch (NumberFormatException ex) {
            log.warn("Ignoring non-numeric long value in execution envelope", ex);
            return null;
        }
    }

    private static long longOrZero(Object raw) {
        Long value = longOrNull(raw);
        return ObjectUtils.getIfNull(value, 0L);
    }

    private static Integer intOrNull(Object raw) {
        Long value = longOrNull(raw);
        return value == null ? null : value.intValue();
    }

    private static int intOrZero(Object raw) {
        Integer value = intOrNull(raw);
        return ObjectUtils.getIfNull(value, 0);
    }

    private static Double doubleOrNull(Object raw) {
        if (raw instanceof Number number) {
            return number.doubleValue();
        }
        if (raw == null) {
            return null;
        }
        try {
            return Double.valueOf(String.valueOf(raw));
        } catch (NumberFormatException ex) {
            log.warn("Ignoring non-numeric double value in execution envelope", ex);
            return null;
        }
    }

}
