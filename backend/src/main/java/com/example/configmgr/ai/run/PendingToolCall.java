package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.ProtocolJson;
import com.example.configmgr.ai.gate.HostLaunchFinalFact;
import com.example.configmgr.ai.tool.ToolOutcome;
import com.example.configmgr.job.entity.Job;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.deser.std.StringDeserializer;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.BooleanUtils;
import org.apache.commons.lang3.EnumUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单个工具调用的外置待决条目（{@code ai:pending:<runId>} HASH 的 field 值）。
 *
 * <p>
 * 这是"挂起态 Redis 外置"的最小单元：进程重启后，新实例只靠 Redis 里这一条就能知道
 * 谁在等（toolCallId/name/arguments）、等到没有（status）、已经执行过没有
 * （executed/executedBy/executedAtMs —— 跨进程防重放的判据），以及结果文本
 * （resultText，用于重建 {@code role:tool} 消息）。
 */
@Slf4j
@Getter
@Setter
@ToString(onlyExplicitlyIncluded = true)
public class PendingToolCall {

    private static final ObjectReader DISPLAY_ARGUMENTS_READER = ProtocolJson.READER
            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonNodeFactory.withExactBigDecimals(true));

    public static final String CREATED_TASK_ID = "createdTaskId";

    public static final String CREATED_JOB_ID = "createdJobId";

    /**
     * 宿主启动工具已确认的结构化作业状态在持久化条目与台账中的键。
     */
    public static final String JOB_STATUS = "jobStatus";

    /**
     * 宿主 toolCallId 的保留命名空间：模型工具调用不得使用此前缀。
     */
    public static final String HOST_TOOL_CALL_ID_NAMESPACE = "host-";

    /**
     * 模型伪造宿主 toolCallId 时的拒绝码（确定性命名空间，不按 purpose/content 猜测来源）。
     */
    public static final String CODE_HOST_TOOL_CALL_ID_RESERVED = "HOST_TOOL_CALL_ID_RESERVED";

    public static boolean isHostToolCallId(String toolCallId) {
        return toolCallId != null && toolCallId.startsWith(HOST_TOOL_CALL_ID_NAMESPACE);
    }

    /**
     * 等待外部输入（人工确认或前端回灌）。
     */
    public static final String PENDING = "PENDING";

    /**
     * 人工已放行（未必已执行 —— 执行与标记的先后见 {@link RunStore#markExecuting}）。
     */
    public static final String APPROVED = "APPROVED";

    /**
     * 人工已拒绝：恢复准入将当前 run 终止为 {@link RunSnapshot#CANCELLED}，不再驱动模型。
     */
    public static final String REJECTED = "REJECTED";

    /**
     * 确认门超时（未执行）。
     */
    public static final String TIMEOUT = "TIMEOUT";

    /**
     * 导入受理的 DB/Redis 跨存储中间态：Redis 决策已按 APPROVED+COMMITTING 原子落入，
     * 但 DB 正式行尚未提交；对外 AI 投影必须先核对正式行/hash，未提交统一按 PENDING 处理。
     */
    public static final String ACCEPTANCE_COMMITTING = "COMMITTING";

    /**
     * 前端工具结果已回灌。
     */
    public static final String FRONTEND_RESULT = "FRONTEND_RESULT";

    /**
     * 前端用户主动放弃（关闭/取消表单等）：<b>明确终态</b> —— 未获得任何数据，恢复准入将当前 run
     * 终止为 {@link RunSnapshot#CANCELLED}，不重建工具、不驱动模型，也不再发同类卡。
     * 与 {@link #CANCELLED} 分开记：前者保留用户放弃的是哪次工具调用，后者是整轮取消事实。
     */
    public static final String FRONTEND_CANCELLED = "FRONTEND_CANCELLED";

    /**
     * 前端工具的入参被后端安全闸拒绝（DC-15）：<b>未下发、未挂起、未执行</b>，
     * 结论只回填模型（如生成式表单 schema 越白名单）。与 {@link #BLOCKED}（越 scope）分开记 ——
     * "参数不合规"和"上下文不该用它"在排障时是两件事。
     */
    public static final String REJECTED_ARGUMENTS = "REJECTED_ARGUMENTS";

    /**
     * 本轮被用户取消（未执行；取消即落库，跨进程续跑不会把它当"待外部输入"）。
     */
    public static final String CANCELLED = "CANCELLED";

    /**
     * 后端工具已执行完成（无外部等待）。
     */
    public static final String EXECUTED = "EXECUTED";

    /**
     * 防线③拦截（DC-14 T1）：工具在当前上下文里本就不该被披露（越 scope），
     * 因此<b>未执行</b>、也不会执行。与 {@link #REJECTED}（人拒绝）分开记 ——
     * "模型越权"和"人拒绝"在排障时是两件事。
     */
    public static final String BLOCKED = "BLOCKED";

    /**
     * 批策略跳过：同批次里上游 W/J/P 工具确定性失败（{@code outcome=failed 且
     * retryable=false}），本调用<b>未执行</b>。这是有着落的终态 —— 有信封（outcome=skipped、
     * code=UPSTREAM_FAILED）、有帧、有历史，模型侧每个 toolCallId 都有对应 ToolResponse。
     */
    public static final String SKIPPED = "SKIPPED";

    /**
     * 只读预检未通过（F5）：工具<b>未进入确认门、未弹卡、未执行</b>，结构化失败（outcome=failed、
     * code={@code PRECHECK_FAILED}、retryable=true）回给模型由它向用户解释。
     *
     * <p>为什么不复用 {@link #BLOCKED}：前端对 BLOCKED 的卡面文案是写死的"不在披露范围内"
     * （{@code frontend/src/utils/parts.ts} 的 tool_result 分支），预检失败挂到这个状态上会显示错误原因；
     * 而本状态在 tool_result 帧上落到既有的 {@code outcome=failed} 分支（前端不 switch status），
     * 因此<b>前端无需改动</b>即可正确显示"失败 + 完整原因文本"。
     * 与 {@link #SKIPPED}（上游失败被跳过）分开记：两者都是"没做"，但一个是"不该轮到它"，
     * 一个是"试过了、条件不满足、修好可重试"。
     */
    public static final String PRECHECK_FAILED = "PRECHECK_FAILED";

    /**
     * 挂起种类：确认门（DANGER 风险）。只有 {@code /api/ai/confirm} 能结算它。
     */
    public static final String KIND_CONFIRM = "CONFIRM";

    /**
     * 挂起种类：前端工具。只有 {@code /api/ai/frontend-tool-result} 能结算它
     * （{@code APPROVED} 对本 kind 无意义：那是"历史假批准"，续跑会显式结算成 blocked）。
     */
    public static final String KIND_FRONTEND = "FRONTEND";

    /**
     * 挂起种类：后端直接执行（不挂起，仅留台账）。
     */
    public static final String KIND_BACKEND = "BACKEND";

    @JsonProperty("toolCallId")
    @JsonDeserialize(using = StringDeserializer.class)
    @ToString.Include
    private String toolCallId;

    @JsonProperty("name")
    @JsonDeserialize(using = StringDeserializer.class)
    @ToString.Include
    private String name;

    /**
     * {@code AssistantMessage.ToolCall.type()} 原文（OpenAI 协议下为 function）。
     */
    @JsonProperty("type")
    @JsonDeserialize(using = StringDeserializer.class)
    private String type = "function";

    /**
     * 挂起种类，取值见 {@link #KIND_CONFIRM} / {@link #KIND_FRONTEND} / {@link #KIND_BACKEND}。
     */
    @JsonProperty("kind")
    @ToString.Include
    private String kind;

    @JsonProperty("arguments")
    @JsonDeserialize(using = StringDeserializer.class)
    private String arguments;

    @JsonProperty("conditionPrefillAudit")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, Object> conditionPrefillAudit = Map.of();

    @JsonProperty("draftRunId")
    private String draftRunId;

    @JsonProperty("draftTaskId")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long draftTaskId;

    @JsonProperty("status")
    @ToString.Include
    private String status = PENDING;

    /**
     * 导入受理中间态标记；仅 Redis 内部读写使用，不进入外部 asMap/提交值投影。
     */
    @JsonProperty("acceptance")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String acceptance;

    /**
     * 导入受理中间态对应的候选 attempt；决定 guarded undo 与重复确认核对。
     */
    @JsonProperty("acceptanceAttempt")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String acceptanceAttempt;

    /**
     * 终态转录是否必须存在对应的公开 SSE 工具段。仅系统内部拒绝且无需用户帧的结算写 false；
     * 缺省、未知和其他工具一律为 true，缺帧继续失败关闭。
     */
    @JsonProperty("transcriptSegmentRequired")
    private boolean transcriptSegmentRequired = true;

    /**
     * 工具条目是否拥有协议 assistant 上的可见思考。模型调用缺省 true；宿主合成工具不继承模型思考。
     */
    @JsonProperty("transcriptReasoningVisible")
    private boolean transcriptReasoningVisible = true;

    /**
     * 结果信封的结局（终态写点必填；缺失不得推断成成功）。
     */
    @JsonProperty("outcome")
    @ToString.Include
    private String outcome;

    /**
     * 结果信封的机器可读码（null = 无码；当前只接受显式持久化 code，不再按 status/reason 推导）。
     * 批 A 起前端也可自报 {@code UI_*} 机器码（回灌体 additive 字段，入口已归一）：
     * {@link #effectiveCode()} 只返回本字段的明确非空白值，因此前端码与后端码在帧/台账/卡面同源。
     */
    @JsonProperty("code")
    @ToString.Include
    private String code;

    @JsonProperty("reason")
    private String reason;

    @JsonProperty("resultText")
    @JsonDeserialize(using = StringDeserializer.class)
    private String resultText;

    /**
     * create_task 已落库任务号（结构化控制流事实；不从 resultText 反解）。
     */
    @JsonProperty("createdTaskId")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long createdTaskId;

    /**
     * 作业发起工具已创建作业号（当前 = start_export；不从 resultText 反解）。
     */
    @JsonProperty("createdJobId")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long createdJobId;

    /**
     * 宿主启动工具已确认的结构化作业状态（不从 resultText 反解）。
     */
    @JsonProperty("jobStatus")
    private String jobStatus;

    @JsonProperty("executed")
    @ToString.Include
    private boolean executed;

    /**
     * 执行者实例标识 —— 跨进程"重放与否"的直接判据。
     */
    @JsonProperty("executedBy")
    private String executedBy;

    /**
     * 认领时刻：执行<b>之前</b>由 {@link RunStore#tryClaimExecution} 写入，
     * 与 {@link #executedAtMs}（执行完成时刻）分列，不再互相覆写。
     */
    @JsonProperty("claimedAtMs")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private long claimedAtMs;

    /**
     * 执行完成时刻（认领先于执行，故 {@code claimedAtMs ≤ executedAtMs}）。
     */
    @JsonProperty("executedAtMs")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private long executedAtMs;

    /**
     * 认领所用的租约 epoch：{@code ai:claim:} 的值现在是
     * {@code <epoch>|<instanceId>}，本字段是它读回后的结构化副本（0 = 无租约/旧数据）。
     *
     * <p>用途：换主之后的"旧认领"要能跟当前 fence 对账（旧 epoch 的执行权已失效），
     * 因此 epoch 必须随条目可读，而不是只能从 claim 哈希的原始串里剥。
     */
    @JsonProperty("claimedEpoch")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private long claimedEpoch;

    @JsonProperty("requestedAtMs")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private long requestedAtMs;

    @JsonProperty("resolvedAtMs")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private long resolvedAtMs;

    /**
     * 挂起等待的绝对到期时刻（epoch 毫秒；只有有时限的前端工具才算定）。
     * 包装类型：null = 无期限（确认门/表单/旧数据）。去超时裁决后前端不再据此倒计时或
     * 渲染「等待人工确认」静态兜底，本字段只作对账/取证口径。
     */
    @JsonProperty("expiresAt")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long expiresAt;

    /**
     * 算定 expiresAt 的构造时刻（同帧单点取值；仅作对账口径，前端不据此武装倒计时）。
     */
    @JsonProperty("atMs")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private Long atMs;

    /**
     * L0（2026-10-21 用户直裁）：<b>请求帧是否真的发过</b>。
     *
     * <p>一批多调用挂起时，请求帧是<b>逐条</b>发的（{@code ConfirmGate#await} 逐个发自己那张卡
     * 再断流）；{@code saveSuspended} 却把<b>整批</b>待决条目一起写进 Redis —— 于是"条目存在"
     * 不等于"卡已送达"。刷新恢复若按条目存在就建卡，用户会拿到一张请求帧还没发出的卡并提前点击
     * （决策早于帧，后端走到该条目时又补发一次请求帧 ⇒ 卡面瞬时复活再被收敛）。
     *
     * <p>取值 = {@code ConfirmGate#await} 在<b>发射请求帧之前</b>置位（{@link RunStore#markRequestEmitted}）；
     * {@code null} = 从未发射。刷新恢复只认 {@code true}
     * （{@code GET /api/ai/runs/current} 的 {@code req} 字段）。
     *
     * <p><b>存储位置</b>：位不回写进条目 JSON，而是落在独立 HASH
     * {@code ai:req:<runId>}（{@code HSETNX}，首写者胜），{@code RunStore} 读出条目后合并；
     * 本字段仍是它的读侧视图（回写会与并发决策互相覆盖）。
     */
    @JsonProperty("req")
    private Boolean req;

    /**
     * {@link #req} 置位的时刻（服务端钟；0 = 未发射）。
     */
    @JsonProperty("reqAtMs")
    @JsonFormat(shape = JsonFormat.Shape.STRING)
    private long reqAtMs;

    /**
     * F5 只读预检报告（{@code {target, checks, impact, reportHash}}，见
     * {@code gate/ToolPreflightService}）：进确认门的工具在挂起<b>之前</b>产出的那份结论，
     * 随 {@code suspended} 帧的 {@code toolCalls[]} 与 {@code confirm_request} 帧下发。
     *
     * <p>缺省为 null（非确认门工具、旧数据）—— 契约上它是可选字段，
     * 前端"没有就不显示预检区"，不改变既有卡面。
     */
    @JsonProperty("preflight")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, Object> preflight;

    @JsonProperty("preflightPresent")
    private boolean preflightPresent;

    /**
     * 服务端宿主来源事实：只由 {@code HostForm} 在挂起前置位，模型无法写入。
     *
     * <p>宿主卡的 toolCallId 属于 {@code host-} 保留命名空间，但模型可以伪造同名字符串；
     * 因此身份判定不能只看 id/name/kind，必须同时看这个由服务端置位的来源位。
     */
    @JsonProperty("hostIssued")
    private boolean hostIssued;

    public boolean isPreflightPresent() {
        return this.preflightPresent;
    }

    public Map<String, Object> getPreflight() {
        return MapUtils.isEmpty(this.preflight) ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(this.preflight));
    }

    public void setPreflight(Map<String, Object> preflight) {
        this.preflightPresent = preflight != null;
        this.preflight = MapUtils.isEmpty(preflight) ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(preflight));
    }

    @JsonIgnore
    public boolean isResolved() {
        return !PENDING.equals(this.status);
    }

    /**
     * 是否处于导入受理的 COMMITTING 中间态（必须核对正式行/hash 后才能对外投影为 APPROVED）。
     */
    @JsonIgnore
    public boolean isCommitting() {
        return APPROVED.equals(this.status) && ACCEPTANCE_COMMITTING.equals(this.acceptance);
    }

    /**
     * 条目当前结局：只认持久化的 {@code outcome}。
     *
     * <p>缺失时返回 {@link ToolOutcome#UNKNOWN}（未知不等于成功，也不按 status 反推成功）——
     * 终态写点必须显式落 outcome；"缺字段 ⇒ 已执行就是 ok"的旧推断已移除。
     */
    public ToolOutcome effectiveOutcome() {
        ToolOutcome persisted = ToolOutcome.fromWire(this.outcome);
        return ObjectUtils.getIfNull(persisted, ToolOutcome.UNKNOWN);
    }

    /**
     * 条目当前错误码：只取明确、非空白的持久化 {@code code}，不再按状态/原因推导。
     */
    public String effectiveCode() {
        return StringUtils.isNotBlank(this.code) ? this.code : null;
    }

    /**
     * 启动工具的结构化作业状态：允许成功与非成功结局读取已确认状态，但值必须属于真实枚举；不猜。
     */
    @JsonIgnore
    public String effectiveLaunchJobStatus() {
        if (!HostLaunchFinalFact.isHostLaunchTool(this.name) || StringUtils.isBlank(this.jobStatus)) {
            return null;
        }
        Job.JobStatus status = EnumUtils.getEnum(Job.JobStatus.class, this.jobStatus);
        return status == null ? null : status.name();
    }

    /**
     * 仅把最终事实附加到已有 preflight，保留批准时的 reportHash/checks/target/submission 等字段。
     */
    public void attachFinalFact(HostLaunchFinalFact fact) {
        if (fact == null) {
            throw new IllegalArgumentException("Host launch final fact is required");
        }
        Map<String, Object> merged = new LinkedHashMap<>(getPreflight());
        merged.put(HostLaunchFinalFact.PREFLIGHT_KEY, fact.toMap());
        setPreflight(merged);
    }

    /**
     * 移除旧 finalFact，保留批准 preflight 其他字段。
     */
    public void removeFinalFact() {
        if (!getPreflight().containsKey(HostLaunchFinalFact.PREFLIGHT_KEY)) {
            return;
        }
        Map<String, Object> merged = new LinkedHashMap<>(getPreflight());
        merged.remove(HostLaunchFinalFact.PREFLIGHT_KEY);
        setPreflight(merged);
    }

    /**
     * 该条目是否带挂起种类。
     *
     * <p>{@code kind} 是服务端写入的通道事实：缺失时无法证明该走确认门还是前端回灌 ⇒
     * 调用方必须按错入口/不可执行处理，<b>不得放行</b>。
     */
    public boolean hasKind() {
        return StringUtils.isNotBlank(this.kind);
    }

    /**
     * 该条目是否属于给定挂起种类（调用前先判 {@link #hasKind()}：缺失一律 {@code false}）。
     *
     * <p>入口校验只认这个值 —— 它是<b>服务端写入</b>的事实，客户端传来的任何 kind/字段都不参与。
     */
    public boolean isKind(String expected) {
        return expected != null && expected.equals(this.kind);
    }

    @JsonIgnore
    public String displayArguments() {
        return displayArguments(this.arguments);
    }

    /**
     * 前端展示投影：仅将根对象数值 taskId 转为十进制字符串；canonical arguments 保持不变。
     */
    public static String displayArguments(String arguments) {
        if (StringUtils.isBlank(arguments)) {
            return arguments;
        }
        try {
            JsonNode parsed = DISPLAY_ARGUMENTS_READER.readTree(arguments);
            if (!(parsed instanceof ObjectNode root)) {
                return arguments;
            }
            JsonNode taskId = root.get("taskId");
            if (taskId == null || !taskId.isNumber()) {
                return arguments;
            }
            root.put("taskId", taskId.asText());
            return ProtocolJson.write(root);
        } catch (JsonProcessingException ex) {
            log.warn("could not project pending tool arguments for display; keeping original argumentsLength={}",
                    StringUtils.length(arguments), ex);
            return arguments;
        }
    }

    public Map<String, Object> asMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("toolCallId", this.toolCallId);
        out.put("name", this.name);
        out.put("type", this.type);
        out.put("kind", this.kind);
        out.put("arguments", displayArguments());
        out.put("status", this.status);
        out.put("transcriptSegmentRequired", this.transcriptSegmentRequired);
        out.put("transcriptReasoningVisible", this.transcriptReasoningVisible);
        out.put("outcome", effectiveOutcome().wire());
        out.put("code", effectiveCode());
        out.put("reason", this.reason);
        out.put("resultText", this.resultText);
        out.put(CREATED_TASK_ID, this.createdTaskId == null ? null : String.valueOf(this.createdTaskId));
        out.put(CREATED_JOB_ID, this.createdJobId == null ? null : String.valueOf(this.createdJobId));
        out.put(JOB_STATUS, effectiveLaunchJobStatus());
        out.put("executed", this.executed);
        out.put("executedBy", this.executedBy);
        out.put("claimedAtMs", Long.toString(this.claimedAtMs));
        out.put("executedAtMs", Long.toString(this.executedAtMs));
        out.put("claimedEpoch", Long.toString(this.claimedEpoch));
        out.put("requestedAtMs", Long.toString(this.requestedAtMs));
        out.put("resolvedAtMs", Long.toString(this.resolvedAtMs));
        out.put("expiresAt", this.expiresAt == null ? null : String.valueOf(this.expiresAt));
        out.put("atMs", this.atMs == null ? null : String.valueOf(this.atMs));
        out.put("req", BooleanUtils.isTrue(this.req));
        out.put("reqAtMs", Long.toString(this.reqAtMs));
        if (MapUtils.isNotEmpty(getPreflight())) {
            out.put("preflight", getPreflight());
        }
        return out;
    }

}
